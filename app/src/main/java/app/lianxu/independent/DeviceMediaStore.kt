package app.lianxu.independent

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.net.toUri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.InputStream

internal enum class MediaKind { IMAGE, VIDEO }

/** A pure metadata record; [uri] is only parsed when device IO needs it. */
internal data class DeviceMediaItem(
    val id: Long,
    val uriString: String,
    val mime: String,
    val kind: MediaKind,
    val sizeBytes: Long,
    val durationMillis: Long = 0L,
    val dateModified: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val bucketId: String = "",
    val bucketName: String = "",
) {
    val key: String get() = (if (kind == MediaKind.VIDEO) "v:" else "i:") + id
    val uri: Uri get() = uriString.toUri()
}

internal data class DeviceMediaBucket(val id: String, val name: String, val count: Int, val latest: Long = 0L)

internal data class DeviceMediaPage(val items: List<DeviceMediaItem>, val hasMore: Boolean)

/** Connects the per-kind +1 overfetch cursors into one strictly ordered page without losing the 81st item. */
internal fun mergeDeviceMediaPage(
    images: List<DeviceMediaItem>,
    videos: List<DeviceMediaItem>,
    offset: Int,
    limit: Int,
): DeviceMediaPage {
    if (limit <= 0) return DeviceMediaPage(emptyList(), false)
    val merged = (images + videos).sortedWith(
        compareByDescending<DeviceMediaItem> { it.dateModified }
            .thenByDescending { it.id }
            .thenBy { it.kind.ordinal },
    )
    return DeviceMediaPage(merged.drop(offset).take(limit), merged.size > offset + limit)
}

/** Bounded legacy preview decoder: power-of-two inSampleSize keeping both max edge and pixels safe. */
internal fun previewSampleSize(width: Int, height: Int, maxEdge: Int = 1600): Int {
    if (width <= 0 || height <= 0) return 1
    var sample = 1
    while (width / sample > maxEdge || height / sample > maxEdge ||
        (width / sample).toLong() * (height / sample).toLong() > maxEdge.toLong() * maxEdge.toLong()) {
        sample = sample shl 1
    }
    return sample
}

/** Legacy preview uses two passes: probe bounds on one stream, then sample-decode a fresh stream. */
internal fun <T : Any> legacyPreviewTwoPass(
    open: () -> InputStream?,
    readBounds: (InputStream) -> Pair<Int, Int>,
    decodeSampled: (InputStream, Int) -> T?,
): T? {
    val first = open() ?: return null
    val (width, height) = first.use(readBounds)
    if (width <= 0 || height <= 0) return null
    val sample = previewSampleSize(width, height)
    return open()?.use { stream -> decodeSampled(stream, sample) }
}

internal data class DeviceMediaAccess(
    val images: Boolean,
    val videos: Boolean,
    val partial: Boolean,
) {
    val any: Boolean get() = images || videos
    val full: Boolean get() = images && videos && !partial
}

/**
 * Pure batch/selection rules shared by the drawer, composer strip and tests.
 * No Android types are touched here, so the whole contract stays JVM-deterministic.
 */
internal object ChatPhotoDrawerRules {
    const val MAX_IMAGES = 9
    const val PAGE_SIZE = 80

    fun isVideo(item: DeviceMediaItem) = item.kind == MediaKind.VIDEO

    /** Tapping a video or image cell toggles selection while keeping video/image exclusivity. */
    fun toggle(selected: List<String>, items: Map<String, DeviceMediaItem>, key: String, limit: Int = MAX_IMAGES): List<String> {
        val item = items[key] ?: return selected
        if (key in selected) return selected - key
        if (selected.isNotEmpty()) {
            val hasVideo = selected.any { items[it]?.kind == MediaKind.VIDEO }
            if (hasVideo || item.kind == MediaKind.VIDEO) return selected
            if (selected.size >= limit) return selected
        } else if (limit <= 0) return selected
        return selected + key
    }

    fun selectable(selected: List<String>, items: Map<String, DeviceMediaItem>, key: String, limit: Int = MAX_IMAGES): Boolean {
        if (key in selected) return true
        val item = items[key] ?: return false
        if (selected.isEmpty()) return limit > 0
        val hasVideo = selected.any { items[it]?.kind == MediaKind.VIDEO }
        if (hasVideo || item.kind == MediaKind.VIDEO) return false
        return selected.size < limit
    }

    fun order(selected: List<String>, key: String): Int? = selected.indexOf(key).takeIf { it >= 0 }?.plus(1)

    fun previewLabel(count: Int) = if (count >= 2) "预览 ($count)" else "预览"
    fun completeLabel(count: Int) = if (count > 0) "完成 ($count)" else "完成"

    fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000L -> {
            val value = bytes / 1_000_000.0
            val text = String.format(java.util.Locale.ROOT, "%.1f", value)
            text.removeSuffix(".0") + "M"
        }
        bytes >= 1_000L -> "${bytes / 1_000L}K"
        else -> "${bytes}B"
    }

    fun selectedBytes(selected: List<String>, items: Map<String, DeviceMediaItem>): Long =
        selected.sumOf { items[it]?.sizeBytes ?: 0L }

    fun selectedKinds(selected: List<String>, items: Map<String, DeviceMediaItem>): List<MediaKind> =
        selected.mapNotNull { items[it]?.kind }

    fun hasSelectedVideo(selected: List<String>, items: Map<String, DeviceMediaItem>) =
        selectedKinds(selected, items).any { it == MediaKind.VIDEO }

    fun originalEnabled(selected: List<String>, items: Map<String, DeviceMediaItem>): Boolean =
        selected.isNotEmpty() && !hasSelectedVideo(selected, items)

    fun originalLabel(selected: List<String>, items: Map<String, DeviceMediaItem>, original: Boolean): String {
        if (selected.isEmpty()) return "原图"
        if (hasSelectedVideo(selected, items)) return formatSize(selectedBytes(selected, items))
        return if (original) "原图 ${formatSize(selectedBytes(selected, items))}" else "原图"
    }

    fun previewOriginalLabel(selected: List<String>, items: Map<String, DeviceMediaItem>, original: Boolean, currentKey: String?): String {
        val chosen = currentKey?.let { listOf(it) }.takeUnless { it.isNullOrEmpty() } ?: selected
        return originalLabel(chosen, items, original)
    }

    data class BatchShape(val video: Boolean, val sizeBytes: Long)

    fun batchTooLargeOfShapes(items: List<BatchShape>, sendOriginal: Boolean): Boolean {
        if (items.isEmpty() || items.any { it.video }) return false
        val estimate = items.sumOf { item ->
            val served = if (sendOriginal && ImagePolicy.original(item.sizeBytes)) item.sizeBytes
            else minOf(item.sizeBytes, ImagePolicy.HD_SOFT_LIMIT + 512_000L)
            ImagePolicy.encodedLength(served)
        }
        return estimate > ImagePolicy.REQUEST_LIMIT
    }

    fun batchTooLargeOfItems(items: List<DeviceMediaItem>, sendOriginal: Boolean): Boolean =
        batchTooLargeOfShapes(items.map { BatchShape(it.kind == MediaKind.VIDEO, it.sizeBytes) }, sendOriginal)

    fun originalFallbackNoticeOfItems(items: List<DeviceMediaItem>, sendOriginal: Boolean): String? {
        if (!sendOriginal) return null
        val large = items.count { it.kind == MediaKind.IMAGE && it.sizeBytes > ImagePolicy.ORIGINAL_LIMIT }
        return if (large > 0) "有 $large 张超过 20 MB，将自动高清压缩发送（本机原图保留）" else null
    }

    fun batchTooLarge(images: List<PendingChatImage>, sendOriginal: Boolean): Boolean =
        batchTooLargeOfShapes(images.map { BatchShape(VideoPolicy.isVideo(it.mime), it.source.size) }, sendOriginal)

    fun originalFallbackNotice(images: List<PendingChatImage>, sendOriginal: Boolean): String? {
        if (!sendOriginal) return null
        val large = images.count { !VideoPolicy.isVideo(it.mime) && it.source.size > ImagePolicy.ORIGINAL_LIMIT }
        return if (large > 0) "有 $large 张超过 20 MB，将自动高清压缩发送（本机原图保留）" else null
    }

    fun batchProblem(images: List<PendingChatImage>, sendOriginal: Boolean): String? = when {
        images.size > MAX_IMAGES -> "最多选择 $MAX_IMAGES 张图片或 1 个视频"
        images.size > 1 && images.any { VideoPolicy.isVideo(it.mime) } -> "视频与图片不能同时发送，且一次只能选择 1 个视频"
        batchTooLarge(images, sendOriginal) -> "本批图片总体积偏大，可能超过单次 32 MB 请求上限，请减少原图数量或分次发送（草稿已保留）"
        else -> null
    }

    fun mergeProblem(existing: List<PendingChatImage>, incoming: List<PendingChatImage>, sendOriginal: Boolean): String? {
        val merged = existing + incoming
        if (existing.any { VideoPolicy.isVideo(it.mime) } || incoming.any { VideoPolicy.isVideo(it.mime) }) {
            if (existing.isNotEmpty() || incoming.size > 1) return "视频与图片不能同时发送，且一次只能选择 1 个视频"
        }
        return batchProblem(merged, sendOriginal)
    }
}

internal interface DeviceMediaSource {
    fun access(context: Context): DeviceMediaAccess
    fun requiredPermissions(api: Int): Array<String>
    fun queryPage(context: Context, access: DeviceMediaAccess, bucketId: String?, offset: Int, limit: Int): DeviceMediaPage
    fun buckets(context: Context, access: DeviceMediaAccess): List<DeviceMediaBucket>
    fun access(context: Context, imagesOnly: Boolean): DeviceMediaAccess = access(context)
    fun requiredPermissions(api: Int, imagesOnly: Boolean): Array<String> = requiredPermissions(api)
    fun queryPage(context: Context, access: DeviceMediaAccess, bucketId: String?, offset: Int, limit: Int, imagesOnly: Boolean): DeviceMediaPage =
        queryPage(context, access, bucketId, offset, limit)
    fun buckets(context: Context, access: DeviceMediaAccess, imagesOnly: Boolean): List<DeviceMediaBucket> =
        buckets(context, access)
    suspend fun thumbnail(context: Context, item: DeviceMediaItem): Bitmap?
    suspend fun preview(context: Context, item: DeviceMediaItem): Bitmap?
    fun clearThumbnails()
}

internal object DeviceMediaStore {
    private const val READ_EXTERNAL = "android.permission.READ_EXTERNAL_STORAGE"
    private const val READ_IMAGES = "android.permission.READ_MEDIA_IMAGES"
    private const val READ_VIDEO = "android.permission.READ_MEDIA_VIDEO"
    private const val READ_VISUAL_SELECTED = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"

    @Volatile internal var source: DeviceMediaSource = AndroidDeviceMediaSource()

    fun access(context: Context, imagesOnly: Boolean = false): DeviceMediaAccess = source.access(context, imagesOnly)
    fun requiredPermissions(api: Int, imagesOnly: Boolean = false): Array<String> = source.requiredPermissions(api, imagesOnly)
    fun queryPage(context: Context, access: DeviceMediaAccess, bucketId: String?, offset: Int, limit: Int = ChatPhotoDrawerRules.PAGE_SIZE, imagesOnly: Boolean = false) =
        source.queryPage(context, access, bucketId, offset, limit, imagesOnly)
    fun buckets(context: Context, access: DeviceMediaAccess, imagesOnly: Boolean = false) = source.buckets(context, access, imagesOnly)
    suspend fun thumbnail(context: Context, item: DeviceMediaItem) = source.thumbnail(context, item)
    suspend fun preview(context: Context, item: DeviceMediaItem) = source.preview(context, item)
    fun clearThumbnails() = source.clearThumbnails()

    fun defaultPermissions(api: Int, imagesOnly: Boolean = false): Array<String> = when {
        api >= 34 -> if (imagesOnly) arrayOf(READ_IMAGES, READ_VISUAL_SELECTED) else arrayOf(READ_IMAGES, READ_VIDEO, READ_VISUAL_SELECTED)
        api >= 33 -> if (imagesOnly) arrayOf(READ_IMAGES) else arrayOf(READ_IMAGES, READ_VIDEO)
        else -> arrayOf(READ_EXTERNAL)
    }

    fun accessFor(api: Int, granted: (String) -> Boolean): DeviceMediaAccess = accessFor(api, false, granted)

    fun accessFor(api: Int, imagesOnly: Boolean, granted: (String) -> Boolean): DeviceMediaAccess = when {
        api >= 34 -> {
            val images = granted(READ_IMAGES)
            val videos = if (imagesOnly) false else granted(READ_VIDEO)
            val full = if (imagesOnly) images else images && videos
            val partial = granted(READ_VISUAL_SELECTED) && !full
            DeviceMediaAccess(images || partial, if (imagesOnly) false else videos || partial, partial)
        }
        api >= 33 -> DeviceMediaAccess(
            granted(READ_IMAGES),
            if (imagesOnly) false else granted(READ_VIDEO),
            false,
        )
        else -> {
            val ok = granted(READ_EXTERNAL)
            DeviceMediaAccess(ok, if (imagesOnly) false else ok, false)
        }
    }
}

private class AndroidDeviceMediaSource : DeviceMediaSource {
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val decodePermits = Semaphore(2)
    private val supportedImages = ImagePolicy.mimes.toList()
    private val supportedVideos = listOf(
        "video/mp4", "video/webm", "video/3gpp", "video/quicktime", "video/x-matroska",
    )

    private fun granted(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    override fun access(context: Context): DeviceMediaAccess = access(context, false)

    override fun access(context: Context, imagesOnly: Boolean): DeviceMediaAccess =
        DeviceMediaStore.accessFor(Build.VERSION.SDK_INT, imagesOnly) { granted(context, it) }

    override fun requiredPermissions(api: Int): Array<String> = DeviceMediaStore.defaultPermissions(api, false)

    override fun requiredPermissions(api: Int, imagesOnly: Boolean): Array<String> =
        DeviceMediaStore.defaultPermissions(api, imagesOnly)

    private fun pendingFilter(api: Int): String? = when {
        api >= 30 -> "${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0"
        api >= 29 -> "${MediaStore.MediaColumns.IS_PENDING} = 0"
        else -> null
    }

    private fun query(
        context: Context,
        collection: Uri,
        kind: MediaKind,
        mimes: List<String>,
        access: DeviceMediaAccess,
        bucketId: String?,
        offset: Int,
        limit: Int,
    ): List<DeviceMediaItem> {
        if ((kind == MediaKind.IMAGE && !access.images) || (kind == MediaKind.VIDEO && !access.videos)) return emptyList()
        val api = Build.VERSION.SDK_INT
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.WIDTH)
            add(MediaStore.MediaColumns.HEIGHT)
            add("bucket_id")
            add("bucket_display_name")
            if (kind == MediaKind.VIDEO) add(MediaStore.Video.Media.DURATION)
        }.toTypedArray()
        val where = buildList {
            add("${MediaStore.MediaColumns.SIZE} > 0")
            add("${MediaStore.MediaColumns.MIME_TYPE} IN (${mimes.joinToString(",") { "?" }})")
            pendingFilter(api)?.let { add(it) }
            if (!bucketId.isNullOrBlank()) add("bucket_id = ?")
        }.joinToString(" AND ")
        val args = buildList {
            addAll(mimes)
            if (!bucketId.isNullOrBlank()) add(bucketId)
        }.toTypedArray()
        val rows = mutableListOf<DeviceMediaItem>()
        val cursor = if (api >= 29) {
            val bundle = Bundle().apply {
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putStringArray(
                    android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS,
                    arrayOf(MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns._ID),
                )
                putInt(
                    android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION,
                    android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING,
                )
                putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, offset + limit)
                putInt(android.content.ContentResolver.QUERY_ARG_OFFSET, 0)
            }
            context.contentResolver.query(collection, projection, bundle, null)
        } else {
            context.contentResolver.query(
                collection, projection, where, args,
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC, ${MediaStore.MediaColumns._ID} DESC LIMIT ${offset + limit} OFFSET 0",
            )
        } ?: return emptyList()
        cursor.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val widthCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
            val heightCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
            val bucketIdCol = c.getColumnIndexOrThrow("bucket_id")
            val bucketNameCol = c.getColumnIndexOrThrow("bucket_display_name")
            val durationCol = if (kind == MediaKind.VIDEO) c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION) else -1
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val mime = c.getString(mimeCol).orEmpty()
                if (mime !in mimes) continue
                val uri = ContentUris.withAppendedId(collection, id).toString()
                rows += DeviceMediaItem(
                    id = id,
                    uriString = uri,
                    mime = mime,
                    kind = kind,
                    sizeBytes = c.getLong(sizeCol),
                    durationMillis = if (durationCol >= 0) c.getLong(durationCol).coerceAtLeast(0L) else 0L,
                    dateModified = c.getLong(dateCol),
                    width = c.getInt(widthCol),
                    height = c.getInt(heightCol),
                    bucketId = c.getString(bucketIdCol).orEmpty(),
                    bucketName = c.getString(bucketNameCol).orEmpty(),
                )
            }
        }
        return rows
    }

    override fun queryPage(
        context: Context,
        access: DeviceMediaAccess,
        bucketId: String?,
        offset: Int,
        limit: Int,
    ): DeviceMediaPage = queryPage(context, access, bucketId, offset, limit, false)

    override fun queryPage(
        context: Context,
        access: DeviceMediaAccess,
        bucketId: String?,
        offset: Int,
        limit: Int,
        imagesOnly: Boolean,
    ): DeviceMediaPage {
        // Ask each kind for offset+limit+1 rows before merging so a single-kind album with
        // exactly 81 photos (offset 0, limit 80) still reports hasMore and exposes item 81.
        val images = query(
            context,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaKind.IMAGE,
            supportedImages,
            access,
            bucketId,
            offset,
            limit + 1,
        )
        val videos = if (imagesOnly) emptyList() else query(
            context,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaKind.VIDEO,
            supportedVideos,
            access,
            bucketId,
            offset,
            limit + 1,
        )
        return mergeDeviceMediaPage(images, videos, offset, limit)
    }

    override fun buckets(context: Context, access: DeviceMediaAccess): List<DeviceMediaBucket> =
        buckets(context, access, false)

    override fun buckets(context: Context, access: DeviceMediaAccess, imagesOnly: Boolean): List<DeviceMediaBucket> {
        data class BucketAcc(val name: String, var count: Int, var latest: Long)
        val grouped = linkedMapOf<String, BucketAcc>()
        fun add(kind: DeviceMediaKindMarker, cursor: android.database.Cursor) {
            cursor.use { c ->
                val idCol = c.getColumnIndexOrThrow("bucket_id")
                val nameCol = c.getColumnIndexOrThrow("bucket_display_name")
                val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext()) {
                    val rawId = c.getString(idCol).orEmpty()
                    val name = c.getString(nameCol).orEmpty().ifBlank { "未分类" }
                    val key = if (rawId.isBlank()) name else rawId
                    val acc = grouped.getOrPut(key) { BucketAcc(name, 0, 0L) }
                    acc.count += 1
                    if (c.getLong(dateCol) > acc.latest) acc.latest = c.getLong(dateCol)
                }
            }
        }
        fun queryBuckets(uri: Uri, mimes: List<String>, kind: DeviceMediaKindMarker) {
            val api = Build.VERSION.SDK_INT
            val projection = arrayOf("bucket_id", "bucket_display_name", MediaStore.MediaColumns.DATE_MODIFIED)
            val where = buildList {
                add("${MediaStore.MediaColumns.SIZE} > 0")
                add("${MediaStore.MediaColumns.MIME_TYPE} IN (${mimes.joinToString(",") { "?" }})")
                pendingFilter(api)?.let { add(it) }
            }.joinToString(" AND ")
            runCatching {
                context.contentResolver.query(uri, projection, where, mimes.toTypedArray(), null)
            }.getOrNull()?.let { add(kind, it) }
        }
        if (access.images) queryBuckets(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, supportedImages, DeviceMediaKindMarker.IMAGE)
        if (!imagesOnly && access.videos) queryBuckets(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, supportedVideos, DeviceMediaKindMarker.VIDEO)
        return grouped.entries.map { (id, acc) -> DeviceMediaBucket(id, acc.name, acc.count, acc.latest) }
            .sortedWith(compareByDescending<DeviceMediaBucket> { it.latest }.thenByDescending { it.count }.thenBy { it.name })
    }

    private enum class DeviceMediaKindMarker { IMAGE, VIDEO }

    override suspend fun thumbnail(context: Context, item: DeviceMediaItem): Bitmap? {
        cache.get(item.key)?.let { if (!it.isRecycled) return it }
        return withContext(Dispatchers.IO) {
            decodePermits.withPermit {
                currentCoroutineContext().ensureActive()
                cache.get(item.key)?.let { if (!it.isRecycled) return@withPermit it }
                val signal = CancellationSignal()
                val completion = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) signal.cancel()
                }
                try {
                    val bitmap = if (Build.VERSION.SDK_INT >= 29) {
                        context.contentResolver.loadThumbnail(item.uri, Size(256, 256), signal)
                    } else {
                        legacyThumbnail(context, item, signal)
                    }
                    if (bitmap == null) return@withPermit null
                    currentCoroutineContext().ensureActive()
                    if (bitmap.width > 0 && bitmap.height > 0) {
                        cache.put(item.key, bitmap)
                        bitmap
                    } else {
                        bitmap.recycle()
                        null
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                } finally {
                    completion?.dispose()
                }
            }
        }
    }

    private fun legacyThumbnail(context: Context, item: DeviceMediaItem, signal: CancellationSignal): Bitmap? =
        if (item.kind == MediaKind.IMAGE) {
            MediaStore.Images.Thumbnails.getThumbnail(
                context.contentResolver, item.id, MediaStore.Images.Thumbnails.MINI_KIND, null,
            )
        } else {
            MediaStore.Video.Thumbnails.getThumbnail(
                context.contentResolver, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null,
            )
        }

    private fun legacyPreviewStream(context: Context, item: DeviceMediaItem): Bitmap? {
        val resolver = context.contentResolver
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        return legacyPreviewTwoPass(
            open = { resolver.openInputStream(item.uri) },
            readBounds = { stream ->
                android.graphics.BitmapFactory.decodeStream(stream, null, bounds)
                bounds.outWidth to bounds.outHeight
            },
            decodeSampled = { stream, sample ->
                val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                android.graphics.BitmapFactory.decodeStream(stream, null, options)
            },
        )
    }

    override suspend fun preview(context: Context, item: DeviceMediaItem): Bitmap? {
        val decoded = withContext(Dispatchers.IO) {
            decodePermits.withPermit {
                currentCoroutineContext().ensureActive()
                val signal = CancellationSignal()
                val completion = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) signal.cancel()
                }
                try {
                    val bitmap = if (item.kind == MediaKind.VIDEO) {
                        legacyThumbnail(context, item, signal)
                    } else if (Build.VERSION.SDK_INT >= 29) {
                        context.contentResolver.loadThumbnail(item.uri, Size(1600, 1600), signal)
                    } else {
                        legacyPreviewStream(context, item)
                    }
                    currentCoroutineContext().ensureActive()
                    bitmap
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // Corrupt/oversized legacy streams and BitmapFactory OOM must fall back safely.
                    null
                } finally {
                    completion?.dispose()
                }
            }
        }
        if (decoded != null) return decoded
        return runCatching { thumbnail(context, item) }.getOrNull()
    }

    override fun clearThumbnails() {
        cache.evictAll()
    }
}
