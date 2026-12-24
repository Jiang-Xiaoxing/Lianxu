package app.lianxu.independent

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal val WeChatGreenLight = Color(0xFF07C160)
internal val WeChatGreenDark = Color(0xFF19B865)

/** Monotonic import owner token: a late cancelled job can never reset a newer import's busy flag. */
internal class ChatPhotoImportGeneration {
    private var current = 0L
    @Synchronized fun next(): Long = ++current
    @Synchronized fun cancel() { current++ }
    @Synchronized fun isCurrent(token: Long): Boolean = token == current
}

@Composable internal fun weChatGreen(dark: Boolean = Paper.luminance() < .5f): Color =
    if (dark) WeChatGreenDark else WeChatGreenLight

/**
 * Stateful owner for the media drawer, permission fallback and single-flight import.
 * Composable launchers are wired in by [rememberChatPhotoController] so this class stays
 * independent from the ActivityResult registry and easy to reason about.
 */
internal data class PendingCameraCapture(
    val file:File,
    val uri:Uri,
    val role:String,
    val draftGeneration:Long,
    val selectedUris:List<String>,
    val original:Boolean,
)

internal data class ChatPhotoMode(
    val imagesOnly: Boolean = false,
    val maxImages: Int = ChatPhotoDrawerRules.MAX_IMAGES,
    val showOriginalToggle: Boolean = true,
    val existingImageCount: () -> Int = { 0 },
    val isBusy: () -> Boolean = { false },
    val onPickUris: ((List<Uri>) -> Unit)? = null,
    val onCameraCaptured: ((File, List<Uri>, () -> Unit) -> Unit)? = null,
    val onErrorMessage: ((String) -> Unit)? = null,
)

internal class ChatPhotoController(
    private val vm: AppState?,
    val role: String,
    val draft: ChatDraftState?,
    private val context: Context,
    val mode: ChatPhotoMode = ChatPhotoMode(),
) {
    val imagesOnly: Boolean get() = mode.imagesOnly
    val showOriginalToggle: Boolean get() = mode.showOriginalToggle
    private val maxImages: Int get() = mode.maxImages
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var open by mutableStateOf(false)
    var access by mutableStateOf(DeviceMediaAccess(false, false, false))
    var selected by mutableStateOf<List<String>>(emptyList())
    var items by mutableStateOf<Map<String, DeviceMediaItem>>(emptyMap())
    var loaded by mutableStateOf<List<DeviceMediaItem>>(emptyList())
    var buckets by mutableStateOf<List<DeviceMediaBucket>>(emptyList())
    var bucketId by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var hasMore by mutableStateOf(false)
    var error by mutableStateOf("")
    var preview by mutableStateOf<Pair<List<DeviceMediaItem>, Int>?>(null)
    /** Drawer-local staged original toggle; committed to draft.sendOriginal only on 完成. */
    var original by mutableStateOf(false)
    private var pageOffset = 0
    private var loadJob: Job? = null
    private var importJob: Job? = null
    private val importLifecycle = ChatPhotoImportGeneration()
    var permissionLauncher: ((Array<String>) -> Unit)? = null
    var pickerLauncher: (() -> Unit)? = null
    var cameraLauncher: ((Uri) -> Unit)? = null
    var cameraPending by mutableStateOf<PendingCameraCapture?>(null)
        private set
    var onCameraPendingChanged: ((String?) -> Unit)? = null
    private var skipNextResumeRefresh = false

    private fun cameraDir(): File = File(context.cacheDir, "camera").apply { mkdirs() }

    private fun encodePendingCamera(p: PendingCameraCapture): String = JSONObject()
        .put("file", p.file.name).put("role", p.role).put("gen", p.draftGeneration)
        .put("original", p.original).put("uris", JSONArray(p.selectedUris)).toString()

    private fun setPendingCamera(p: PendingCameraCapture?) {
        cameraPending = p
        onCameraPendingChanged?.invoke(p?.let(::encodePendingCamera))
    }

    /** Restores the pending-camera marker saved across Activity recreation; never grants new access. */
    fun restorePendingCamera(token: String?) {
        if (cameraPending != null || token.isNullOrBlank()) return
        val parsed = runCatching {
            val j = JSONObject(token)
            val name = j.getString("file")
            val dir = cameraDir().canonicalFile
            val file = File(dir, name)
            require(file.canonicalFile.parentFile == dir)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val uris = j.optJSONArray("uris") ?: JSONArray()
            PendingCameraCapture(file, uri, j.getString("role"), j.getLong("gen"),
                (0 until uris.length()).map { uris.optString(it) }, j.optBoolean("original", false))
        }.getOrNull() ?: return
        cameraPending = parsed
    }

    private fun cleanupCameraPending(pending: PendingCameraCapture) {
        runCatching {
            context.revokeUriPermission(pending.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        runCatching { pending.file.delete() }
    }

    private fun cameraCaptureProblem(): String? {
        if (!imagesOnly && draftHasVideo()) return "视频与图片不能同时发送，且一次只能选择 1 个视频"
        if (!imagesOnly && selected.any { items[it]?.kind == MediaKind.VIDEO }) return "视频与图片不能同时发送，且一次只能选择 1 个视频"
        val selectedImages = selected.count { items[it]?.kind != MediaKind.VIDEO }
        if (draftImageCount() + selectedImages >= maxImages) {
            return if (imagesOnly) "最多添加 $maxImages 张截图" else "最多选择 $maxImages 张图片或 1 个视频"
        }
        return null
    }

    fun canCapture(): Boolean = cameraCaptureProblem() == null

    fun startCamera() {
        error = ""
        val blocked = cameraCaptureProblem()
        if (blocked != null) { error = blocked; return }
        val launcher = cameraLauncher
        if (launcher == null) { error = "系统相机暂不可用，请稍后再试"; return }
        val file = File(cameraDir(), "camera-${UUID.randomUUID()}.jpg")
        val uri = runCatching { FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file) }.getOrElse {
            error = "系统相机暂不可用，请稍后再试"; return
        }
        val pending = PendingCameraCapture(
            file, uri, role, draft?.version?.longValue ?: 0L,
            selected.mapNotNull { items[it]?.uriString }, original,
        )
        setPendingCamera(pending)
        try {
            launcher(uri)
        } catch (_: android.content.ActivityNotFoundException) {
            setPendingCamera(null); cleanupCameraPending(pending)
            error = "没有可用的系统相机应用，请先在系统安装相机后再试"
        } catch (_: Exception) {
            setPendingCamera(null); cleanupCameraPending(pending)
            error = "无法启动系统相机，请稍后再试"
        }
    }

    fun onCameraResult(success: Boolean) {
        val pending = cameraPending ?: return
        setPendingCamera(null)
        skipNextResumeRefresh = true
        if (!success) { cleanupCameraPending(pending); return }
        val hostDraft = draft
        val hostVm = vm
        val sameDraft = if (hostDraft != null && hostVm != null) {
            pending.role == role && hostVm.activeId == role && hostVm.chatDrafts[role] === hostDraft &&
                pending.draftGeneration == hostDraft.version.longValue
        } else pending.role == role
        if (!sameDraft) {
            cleanupCameraPending(pending)
            error = "角色或草稿已切换，本次拍摄已取消"
            return
        }
        if (!pending.file.isFile || pending.file.length() <= 0L) {
            cleanupCameraPending(pending)
            error = "拍摄没有生成有效照片，请重新拍摄"
            return
        }
        open = false
        preview = null
        selected = emptyList()
        original = false
        val externalCamera = mode.onCameraCaptured
        if (externalCamera != null) {
            externalCamera(pending.file, pending.selectedUris.map(Uri::parse)) { cleanupCameraPending(pending) }
            return
        }
        importCameraCapture(pending)
    }

    private fun importCameraCapture(pending: PendingCameraCapture) {
        val hostDraft = draft ?: run { cleanupCameraPending(pending); return }
        val hostVm = vm ?: run { cleanupCameraPending(pending); return }
        if (hostDraft.importing.value) { cleanupCameraPending(pending); return }
        if (hostVm.chatDrafts[role] !== hostDraft || hostVm.activeId != role) { cleanupCameraPending(pending); return }
        error = ""
        val generation = importLifecycle.next()
        val applyOriginal = pending.original
        hostDraft.importing.value = true
        importJob = scope.launch {
            val prepared = mutableListOf<PendingChatImage>()
            try {
                withContext(Dispatchers.IO) {
                    val ioContext = currentCoroutineContext()
                    ioContext.ensureActive()
                    val cameraPrepared = pending.file.inputStream().use { stream ->
                        ioContext.ensureActive()
                        ChatImages.prepare(stream, context.cacheDir)
                    }
                    prepared += cameraPrepared
                    for (uriString in pending.selectedUris) {
                        ioContext.ensureActive()
                        if (!importLifecycle.isCurrent(generation)) throw CancellationException("import superseded")
                        val uri = Uri.parse(uriString)
                        val mime = context.contentResolver.getType(uri).orEmpty()
                        if (VideoPolicy.isVideo(mime)) throw IllegalArgumentException("视频与图片不能同时发送，且一次只能选择 1 个视频")
                        val input = context.contentResolver.openInputStream(uri) ?: throw IllegalArgumentException("无法读取已选图片")
                        input.use { stream ->
                            ioContext.ensureActive()
                            prepared += ChatImages.prepare(stream, context.cacheDir)
                        }
                    }
                    // Keep the drawer's selected order, then append the freshly captured photo.
                    prepared.remove(cameraPrepared)
                    prepared += cameraPrepared
                }
                ensureActive()
                if (!importLifecycle.isCurrent(generation) || hostVm.chatDrafts[role] !== hostDraft || hostVm.activeId != role) {
                    prepared.forEach { runCatching { it.close() } }
                    return@launch
                }
                val existing = hostDraft.images.value
                val problem = ChatPhotoDrawerRules.mergeProblem(existing, prepared, applyOriginal)
                if (problem != null) {
                    error = problem
                    prepared.forEach { runCatching { it.close() } }
                } else {
                    val merged = existing + prepared
                    hostDraft.images.value = merged
                    hostDraft.sendOriginal.value = applyOriginal
                    hostDraft.version.longValue++
                    prepared.clear()
                    ChatPhotoDrawerRules.originalFallbackNotice(merged, applyOriginal)?.let { error = it }
                }
            } catch (e: CancellationException) {
                prepared.forEach { runCatching { it.close() } }
                throw e
            } catch (e: Exception) {
                prepared.forEach { runCatching { it.close() } }
                error = e.message?.takeIf { it.isNotBlank() } ?: "无法读取拍摄照片，请重新拍摄"
            } finally {
                cleanupCameraPending(pending)
                if (importLifecycle.isCurrent(generation) && hostVm.chatDrafts[role] === hostDraft) {
                    hostDraft.importing.value = false
                    importJob = null
                }
            }
        }
    }

    private fun clearMediaState() {
        loadJob?.cancel()
        loaded = emptyList()
        buckets = emptyList()
        items = emptyMap()
        selected = emptyList()
        pageOffset = 0
        hasMore = false
        preview = null
        original = false
        runCatching { DeviceMediaStore.clearThumbnails() }
    }

    private fun refreshAccess() {
        access = runCatching { DeviceMediaStore.access(context, imagesOnly) }
            .getOrDefault(DeviceMediaAccess(false, false, false))
    }

    /** The only entry point that may ask for media permissions: the composer plus button. */
    fun openFromPlus() {
        error = ""
        refreshAccess()
        original = if (showOriginalToggle) (draft?.sendOriginal?.value ?: false) else false
        if (access.any) showDrawer() else requestPermissions()
    }

    private fun requestPermissions() {
        val launcher = permissionLauncher
        if (launcher == null) launchSystemPicker()
        else launcher(DeviceMediaStore.requiredPermissions(Build.VERSION.SDK_INT, imagesOnly))
    }

    fun onPermissionResult(result: Map<String, Boolean> = emptyMap()) {
        val now = if (result.isNotEmpty()) {
            DeviceMediaStore.accessFor(Build.VERSION.SDK_INT, imagesOnly) { result[it] == true }
        } else {
            runCatching { DeviceMediaStore.access(context, imagesOnly) }
                .getOrDefault(DeviceMediaAccess(false, false, false))
        }
        access = now
        if (now.any) {
            // Android 14+ partial reselect can swap A→B while staying partial: drop old list,
            // selection, preview and thumbnails even though access booleans look identical.
            if (now.partial) clearMediaState()
            open = true
            load(reset = true)
        } else {
            // Denied album permission must not trap the user: keep the drawer's camera and system-picker entries.
            loaded = emptyList()
            buckets = emptyList()
            items = emptyMap()
            selected = emptyList()
            preview = null
            pageOffset = 0
            hasMore = false
            loading = false
            open = true
        }
    }

    fun requestMorePhotos() {
        requestPermissions()
    }

    private fun showDrawer() {
        open = true
        if (loaded.isEmpty() || buckets.isEmpty()) load(reset = true)
    }

    fun close() {
        open = false
        preview = null
        selected = emptyList()
        original = false
        cancelImport()
    }

    fun launchSystemPicker() {
        open = false
        preview = null
        selected = emptyList()
        original = false
        pickerLauncher?.invoke()
    }

    fun onSystemPick(uri: Uri?) {
        if (uri != null) importUris(listOf(uri), drawerOriginal = null)
    }

    fun selectBucket(id: String?) {
        if (bucketId == id) return
        bucketId = id
        load(reset = true)
    }

    fun currentBucketName(): String =
        bucketId?.let { id -> buckets.firstOrNull { it.id == id }?.name } ?: "最近项目"

    fun load(reset: Boolean) {
        loadJob?.cancel()
        if (reset) {
            loaded = emptyList()
            pageOffset = 0
            hasMore = true
        }
        if (!access.any) return
        val accessNow = access
        val bucketNow = bucketId
        val startOffset = pageOffset
        loadJob = scope.launch {
            loading = true
            try {
                val page = withContext(Dispatchers.IO) {
                    DeviceMediaStore.queryPage(context, accessNow, bucketNow, startOffset, ChatPhotoDrawerRules.PAGE_SIZE, imagesOnly)
                }
                val fresh = if (imagesOnly) page.items.filter { it.kind == MediaKind.IMAGE } else page.items
                items = items + fresh.associateBy { it.key }
                loaded = if (reset) fresh else (loaded + fresh).distinctBy { it.key }
                pageOffset = if (reset) fresh.size else pageOffset + fresh.size
                hasMore = page.hasMore && fresh.isNotEmpty()
                if (reset) {
                    buckets = withContext(Dispatchers.IO) { DeviceMediaStore.buckets(context, accessNow, imagesOnly) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "无法读取相册，请检查存储权限后重试"
                hasMore = false
            } finally {
                loading = false
            }
        }
    }

    fun loadMore() {
        if (loading || !hasMore) return
        load(false)
    }

    private fun draftImages() = draft?.images?.value.orEmpty()
    private fun draftHasVideo() = !imagesOnly && draftImages().any { VideoPolicy.isVideo(it.mime) }
    private fun draftImageCount() = if (draft != null) draftImages().count { !VideoPolicy.isVideo(it.mime) } else mode.existingImageCount()
    private fun selectionLimit(): Int =
        if (draftHasVideo()) 0 else (maxImages - draftImageCount()).coerceAtLeast(0)

    /** Mirrors the drawer exclusivity rules while accounting for media already attached to the composer. */
    fun selectable(item: DeviceMediaItem): Boolean {
        if (item.key in selected) return true
        if (imagesOnly && item.kind == MediaKind.VIDEO) return false
        if (draftHasVideo()) return false
        if (item.kind == MediaKind.VIDEO && draftImages().isNotEmpty()) return false
        return ChatPhotoDrawerRules.selectable(selected, items, item.key, selectionLimit())
    }

    fun toggle(item: DeviceMediaItem) {
        if (items[item.key] == null) items = items + (item.key to item)
        if (!selectable(item)) return
        val before = selected
        val next = ChatPhotoDrawerRules.toggle(before, items, item.key, selectionLimit())
        if (next != before) {
            selected = next
            if (next.isEmpty()) original = false
        }
    }

    fun togglePreviewItem(item: DeviceMediaItem) = toggle(item)

    fun openPreview(item: DeviceMediaItem) {
        if (items[item.key] == null) items = items + (item.key to item)
        val list = if (item.key in selected) selected.mapNotNull { items[it] }.ifEmpty { listOf(item) }
        else listOf(item)
        val index = list.indexOfFirst { it.key == item.key }.coerceAtLeast(0)
        preview = list to index
    }

    fun openPreviewSelected() {
        val list = selected.mapNotNull { items[it] }
        if (list.isNotEmpty()) preview = list to 0
    }

    fun closePreview() {
        preview = null
    }

    fun completeSelection() {
        val chosen = selected.mapNotNull { items[it] }
        val chosenOriginal = original
        preview = null
        if (chosen.isEmpty()) return
        open = false
        selected = emptyList()
        original = false
        importUris(chosen.map { it.uri }, chosenOriginal)
    }

    fun importUris(uris: List<Uri>, drawerOriginal: Boolean? = null) {
        if (uris.isEmpty()) return
        val externalPick = mode.onPickUris
        if (externalPick != null) {
            if (!mode.isBusy()) externalPick(uris)
            return
        }
        val hostDraft = draft ?: return
        val hostVm = vm ?: return
        if (hostDraft.importing.value) return
        if (hostVm.chatDrafts[role] !== hostDraft || hostVm.activeId != role) return
        error = ""
        val generation = importLifecycle.next()
        val applyOriginal = if (drawerOriginal != null) drawerOriginal else false
        hostDraft.importing.value = true
        importJob = scope.launch {
            val extractVideo = runCatching {
                ToolboxPreferences.videoMode(hostVm.processing.store) == ToolboxPreferences.VideoMode.FRAMES
            }.getOrDefault(false)
            val prepared = mutableListOf<PendingChatImage>()
            try {
                withContext(Dispatchers.IO) {
                    val ioContext = currentCoroutineContext()
                    for (uri in uris) {
                        ioContext.ensureActive()
                        if (!importLifecycle.isCurrent(generation)) throw CancellationException("import superseded")
                        val mime = context.contentResolver.getType(uri).orEmpty()
                        val video = VideoPolicy.isVideo(mime)
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IllegalArgumentException("无法打开图片或视频")
                        input.use { stream ->
                            ioContext.ensureActive()
                            val image = if (video) {
                                ChatVideos.prepare(stream, context.cacheDir, extractVideo) {
                                    ioContext.ensureActive()
                                }
                            } else {
                                ChatImages.prepare(stream, context.cacheDir)
                            }
                            prepared += image
                            ioContext.ensureActive()
                            if (!importLifecycle.isCurrent(generation)) throw CancellationException("import superseded")
                        }
                    }
                }
                ensureActive()
                if (!importLifecycle.isCurrent(generation) || hostVm.chatDrafts[role] !== hostDraft || hostVm.activeId != role) {
                    prepared.forEach { runCatching { it.close() } }
                    return@launch
                }
                val existing = hostDraft.images.value
                val problem = ChatPhotoDrawerRules.mergeProblem(existing, prepared, applyOriginal)
                if (problem != null) {
                    error = problem
                    prepared.forEach { runCatching { it.close() } }
                } else {
                    val merged = existing + prepared
                    hostDraft.images.value = merged
                    hostDraft.sendOriginal.value = applyOriginal
                    hostDraft.version.longValue++
                    prepared.clear()
                    ChatPhotoDrawerRules.originalFallbackNotice(merged, applyOriginal)
                        ?.let { error = it }
                }
            } catch (e: CancellationException) {
                prepared.forEach { runCatching { it.close() } }
                throw e
            } catch (e: Exception) {
                prepared.forEach { runCatching { it.close() } }
                error = e.message?.takeIf { it.isNotBlank() } ?: "无法读取图片或视频，请重新选择"
            } finally {
                if (importLifecycle.isCurrent(generation) && hostVm.chatDrafts[role] === hostDraft) {
                    hostDraft.importing.value = false
                    importJob = null
                }
            }
        }
    }

    fun cancelImport() {
        importLifecycle.cancel()
        importJob?.cancel()
        importJob = null
        val hostDraft = draft
        val hostVm = vm
        if (hostDraft != null && hostVm != null && hostVm.chatDrafts[role] === hostDraft) hostDraft.importing.value = false
    }

    fun onStop() {
        if (cameraPending == null) cancelImport()
    }

    fun onResume() {
        if (cameraPending != null) return
        if (skipNextResumeRefresh) { skipNextResumeRefresh = false; return }
        val before = access
        refreshAccess()
        val lost = (before.images && !access.images) || (before.videos && !access.videos) ||
            (before.full && !access.full) || (before.any && !access.any)
        if (lost || access.partial) {
            // Partial permission can switch its selected subset while access booleans stay the
            // same, so every foreground resume in partial state must refresh from scratch.
            clearMediaState()
            if (!access.any) {
                open = false
            } else if (open) {
                load(reset = true)
            }
        } else if (open && loaded.isEmpty() && access.any) {
            load(reset = true)
        }
    }

    fun dispose() {
        loadJob?.cancel()
        cancelImport()
        scope.cancel()
    }
}

@Composable
internal fun rememberChatPhotoController(vm: AppState, role: String, draft: ChatDraftState): ChatPhotoController {
    val context = LocalContext.current
    val controller = remember(vm, role, draft) { ChatPhotoController(vm, role, draft, context.applicationContext) }
    val savedCameraToken = rememberSaveable(role) { mutableStateOf<String?>(null) }
    controller.onCameraPendingChanged = { token -> savedCameraToken.value = token }
    controller.restorePendingCamera(savedCameraToken.value)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> controller.onPermissionResult(result) }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> controller.onSystemPick(uri) }
    val takePicture = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { ok -> controller.onCameraResult(ok) }
    SideEffect {
        controller.permissionLauncher = { permissions -> permissionLauncher.launch(permissions) }
        controller.pickerLauncher = {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
        controller.cameraLauncher = { uri -> takePicture.launch(uri) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.onResume()
                Lifecycle.Event.ON_STOP -> controller.onStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.dispose()
        }
    }
    return controller
}

@Composable
internal fun rememberQizhiPhotoController(session: QizhiSessionState): ChatPhotoController {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val mode = remember(session, appContext) {
        ChatPhotoMode(
            imagesOnly = true,
            maxImages = MAX_QIZHI_IMAGES,
            showOriginalToggle = false,
            existingImageCount = { session.pendingImages.size },
            isBusy = { session.busy || session.importingImages },
            onPickUris = { uris -> session.addImageUris(appContext, uris) },
            onCameraCaptured = { file, uris, done -> session.addCameraAndImageUris(appContext, file, uris, done) },
        )
    }
    val controller = remember(session) { ChatPhotoController(null, "qizhi-steward", null, appContext, mode) }
    val savedCameraToken = rememberSaveable("qizhi-camera") { mutableStateOf<String?>(null) }
    controller.onCameraPendingChanged = { token -> savedCameraToken.value = token }
    controller.restorePendingCamera(savedCameraToken.value)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> controller.onPermissionResult(result) }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) session.addImageUris(appContext, listOf(uri))
    }
    val pickTwo = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(2)) { uris ->
        if (uris.isNotEmpty()) session.addImageUris(appContext, uris)
    }
    val pickThree = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(3)) { uris ->
        if (uris.isNotEmpty()) session.addImageUris(appContext, uris)
    }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        controller.onCameraResult(ok)
    }
    SideEffect {
        controller.permissionLauncher = { permissions -> permissionLauncher.launch(permissions) }
        controller.pickerLauncher = {
            val remaining = MAX_QIZHI_IMAGES - session.pendingImages.size
            val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            when {
                remaining <= 0 -> Unit
                remaining == 1 -> pickOne.launch(request)
                remaining == 2 -> pickTwo.launch(request)
                else -> pickThree.launch(request)
            }
        }
        controller.cameraLauncher = { uri -> takePicture.launch(uri) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> controller.onResume()
                Lifecycle.Event.ON_STOP -> controller.onStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.dispose()
        }
    }
    return controller
}

@Composable
internal fun ChatPhotoDrawerHost(controller: ChatPhotoController, draft: ChatDraftState? = null) {
    if (controller.open || controller.preview != null) ChatPhotoDrawerDialog(controller, draft)
}

@Composable
private fun ChatPhotoDrawerDialog(controller: ChatPhotoController, draft: ChatDraftState?) {
    val preview = controller.preview
    Dialog(
        onDismissRequest = { if (controller.preview != null) controller.closePreview() else controller.close() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize()) {
            if (controller.open) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = .30f))
                        .clickable(remember { MutableInteractionSource() }, null, onClick = { controller.close() })
                        .testTag("photo-drawer-scrim"),
                ) {
                    ChatPhotoDrawerPanel(
                        controller,
                        draft,
                        Modifier.align(Alignment.BottomCenter).clickable(
                            remember { MutableInteractionSource() }, null, onClick = {},
                        ),
                    )
                }
            }
            if (preview != null) {
                ChatPhotoPreviewOverlay(controller, draft, preview.first, preview.second)
            }
        }
    }
}

@Composable
private fun ChatPhotoDrawerPanel(controller: ChatPhotoController, draft: ChatDraftState?, modifier: Modifier) {
    val density = LocalDensity.current
    val screenPx = LocalWindowInfo.current.containerSize.height.toFloat().coerceAtLeast(1f)
    val screenHeight = with(density) { screenPx.toDp() }
    var fraction by remember { mutableFloatStateOf(.58f) }
    val shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    Surface(modifier.fillMaxWidth().height(screenHeight * fraction).testTag("photo-drawer"), shape = shape, color = Paper, shadowElevation = 18.dp) {
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxWidth().height(26.dp)
                    .pointerInput(screenPx) {
                        detectVerticalDragGestures(
                            onDragEnd = { fraction = if (fraction > .74f) .93f else .58f },
                            onDragCancel = { fraction = if (fraction > .74f) .93f else .58f },
                        ) { change, dragAmount ->
                            change.consume()
                            fraction = (fraction - dragAmount / screenPx).coerceIn(.46f, .94f)
                        }
                    }
                    .testTag("photo-drawer-handle"),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(38.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Muted.copy(alpha = .38f)))
            }
            ChatPhotoTopBar(controller)
            Box(
                Modifier.weight(1f).fillMaxWidth().testTag("photo-grid")
                    .semantics(mergeDescendants = true) { },
            ) {
                ChatPhotoGrid(controller)
                if (controller.loading && controller.loaded.isEmpty()) {
                    Text(
                        "正在读取相册…",
                        Modifier.align(Alignment.Center),
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                } else if (!controller.loading && controller.loaded.isEmpty()) {
                    Column(
                        Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            when {
                                !controller.access.any -> "未开启相册读取权限，可直接拍摄或从系统相册选择"
                                controller.imagesOnly -> "相册里还没有可发送的照片"
                                else -> "相册里还没有可发送的照片或视频"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Muted,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                        if (!controller.access.any) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(
                                    Modifier.clip(RoundedCornerShape(50)).background(SelectedBackground).border(.6.dp, Line, RoundedCornerShape(50))
                                        .clickable(role = Role.Button) { controller.startCamera() }
                                        .testTag("photo-empty-camera").padding(horizontal = 12.dp, vertical = 7.dp),
                                ) { Text("拍摄", style = MaterialTheme.typography.labelMedium, color = Ink) }
                                Box(
                                    Modifier.clip(RoundedCornerShape(50)).background(SelectedBackground).border(.6.dp, Line, RoundedCornerShape(50))
                                        .clickable(role = Role.Button) { controller.launchSystemPicker() }
                                        .testTag("photo-empty-system-pick").padding(horizontal = 12.dp, vertical = 7.dp),
                                ) { Text("从系统相册选择", style = MaterialTheme.typography.labelMedium, color = Ink) }
                            }
                        }
                    }
                }
            }
            if (controller.error.isNotBlank()) {
                Text(
                    controller.error,
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { controller.error = "" }
                        .testTag("photo-drawer-error").padding(horizontal = 14.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
            ChatPhotoBottomBar(controller, draft)
        }
    }
}

@Composable
private fun ChatPhotoTopBar(controller: ChatPhotoController) {
    var menu by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    Row(
        Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button) { controller.close() }
                .testTag("photo-drawer-close")
                .semantics { contentDescription = "关闭相册" },
            contentAlignment = Alignment.Center,
        ) { Text("✕", color = Ink, fontSize = 18.sp) }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Row(
                Modifier.clip(shape).clickable(role = Role.Button) { menu = true }
                    .testTag("recent-projects-menu").padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    controller.currentBucketName() + " ▾",
                    color = Ink,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                ChatPhotoFolderRow("最近项目", null, controller, 0) { menu = false }
                controller.buckets.forEach { bucket ->
                    ChatPhotoFolderRow(bucket.name, bucket.id, controller, bucket.count) { menu = false }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Line))
                DropdownMenuItem(
                    text = {
                        Text(
                            "更多照片（系统相册） ›",
                            color = Ink,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("more-photos-system"),
                        )
                    },
                    onClick = {
                        menu = false
                        controller.launchSystemPicker()
                    },
                )
            }
        }
        Spacer(Modifier.width(44.dp))
    }
}

@Composable
private fun ChatPhotoFolderRow(
    label: String,
    id: String?,
    controller: ChatPhotoController,
    count: Int,
    dismiss: () -> Unit,
) {
    val active = controller.bucketId == id
    DropdownMenuItem(
        text = {
            Text(
                if (count > 0) "$label ($count)" else label,
                color = if (active) GreenText else Ink,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        onClick = {
            controller.selectBucket(id)
            dismiss()
        },
        modifier = Modifier.testTag("photo-folder-${id ?: "recent"}"),
    )
}

@Composable
private fun ChatPhotoGrid(controller: ChatPhotoController) {
    val gridState = rememberLazyGridState()
    val showPartial = controller.access.partial && controller.bucketId == null
    val cameraCell = controller.bucketId == null
    val headerCount = (if (cameraCell) 1 else 0) + (if (showPartial) 1 else 0)
    LaunchedEffect(gridState, controller, headerCount) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged()
            .collect { last ->
                val loadedIndex = last - headerCount
                if (loadedIndex >= controller.loaded.lastIndex - 6) controller.loadMore()
            }
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (cameraCell) {
            item(key = "camera-capture") { ChatPhotoCameraCell(controller) }
        }
        if (showPartial) {
            item(key = "partial-more") { PartialAccessCell(controller) }
        }
        items(controller.loaded, key = { it.key }) { item ->
            ChatPhotoGridCell(controller, item)
        }
    }
}

@Composable
private fun ChatPhotoCameraCell(controller: ChatPhotoController) {
    val canCapture = controller.canCapture()
    val tone = if (Paper.luminance() < .5f) Ink.copy(alpha = .78f) else Ink.copy(alpha = .72f)
    Box(
        Modifier.aspectRatio(1f).background(Chrome)
            .clickable(role = Role.Button) { controller.startCamera() }
            .testTag("photo-camera-cell").semantics { contentDescription = "拍摄" },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.alpha(if (canCapture) 1f else .48f),
        ) {
            Canvas(Modifier.size(34.dp)) {
                val stroke = 1.7.dp.toPx()
                val bodyLeft = size.width * .10f
                val bodyTop = size.height * .29f
                val bodyW = size.width * .80f
                val bodyH = size.height * .56f
                drawRoundRect(color = tone, topLeft = Offset(bodyLeft, bodyTop), size = Size(bodyW, bodyH),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()), style = Stroke(stroke))
                drawLine(tone, Offset(size.width * .32f, bodyTop), Offset(size.width * .39f, size.height * .18f), stroke, StrokeCap.Round)
                drawLine(tone, Offset(size.width * .39f, size.height * .18f), Offset(size.width * .61f, size.height * .18f), stroke, StrokeCap.Round)
                drawLine(tone, Offset(size.width * .61f, size.height * .18f), Offset(size.width * .68f, bodyTop), stroke, StrokeCap.Round)
                drawCircle(tone, size.width * .145f, Offset(size.width * .50f, bodyTop + bodyH * .50f), style = Stroke(stroke))
                drawCircle(tone, stroke * .55f, Offset(size.width * .78f, bodyTop + bodyH * .22f))
            }
            Text("拍摄", color = if (Paper.luminance() < .5f) Ink else Ink.copy(alpha = .82f), fontSize = 11.sp, lineHeight = 13.sp)
        }
    }
}

internal fun formatVideoDuration(millis: Long): String {
    val total = (millis.coerceAtLeast(0L) / 1000L)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

@Composable
private fun PartialAccessCell(controller: ChatPhotoController) {
    val line = Muted.copy(alpha = .55f)
    Box(
        Modifier.aspectRatio(1f).background(Paper)
            .clickable(role = Role.Button) { controller.requestMorePhotos() }
            .testTag("photo-partial-more").semantics { contentDescription = "更多照片" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize().padding(5.dp)) {
            drawRoundRect(
                color = line,
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                style = Stroke(1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))),
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("＋", color = Muted, fontSize = 22.sp, lineHeight = 24.sp)
            Text("更多照片", color = Muted, fontSize = 10.sp, lineHeight = 12.sp)
        }
    }
}

@Composable
private fun ChatPhotoGridCell(controller: ChatPhotoController, item: DeviceMediaItem) {
    val selected = controller.selected
    val order = ChatPhotoDrawerRules.order(selected, item.key)
    val selectable = controller.selectable(item)
    val dim = if (!selectable) .36f else 1f
    val green = weChatGreen()
    Box(
        Modifier.aspectRatio(1f).background(Line.copy(alpha = .25f))
            .clickable { controller.openPreview(item) }
            .testTag("photo-cell-${item.id}"),
    ) {
        DeviceThumbnail(item, Modifier.fillMaxSize().alpha(dim))
        if (item.kind == MediaKind.VIDEO) {
            Box(
                Modifier.align(Alignment.BottomStart).padding(5.dp).clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = .58f)).padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(formatVideoDuration(item.durationMillis), color = Color.White, fontSize = 10.sp, lineHeight = 11.sp)
            }
        }
        Box(
            Modifier.align(Alignment.TopEnd).size(38.dp)
                .clickable(enabled = selectable, role = Role.Checkbox) { controller.toggle(item) }
                .testTag("photo-select-${item.id}")
                .semantics { stateDescription = if (order != null) "已选第 $order 张" else if (selectable) "未选中" else "不可选" },
            contentAlignment = Alignment.Center,
        ) {
            if (order != null) {
                Box(
                    Modifier.size(22.dp).clip(CircleShape).background(green)
                        .semantics(mergeDescendants = true) { }.testTag("photo-order-${item.id}"),
                    contentAlignment = Alignment.Center,
                ) { Text("$order", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold, lineHeight = 13.sp) }
            } else {
                Box(
                    Modifier.size(22.dp).clip(CircleShape).border(1.6.dp, Color.White, CircleShape)
                        .background(Color.Black.copy(alpha = .16f)),
                )
            }
        }
    }
}

@Composable
internal fun DeviceThumbnail(item: DeviceMediaItem, modifier: Modifier) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, item.key, item.uriString) {
        value = DeviceMediaStore.thumbnail(context, item)
    }
    val current = bitmap
    if (current != null) {
        Image(current.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
    } else {
        Box(modifier.background(Line.copy(alpha = .28f)))
    }
}

@Composable
private fun ChatPhotoBottomBar(controller: ChatPhotoController, draft: ChatDraftState?) {
    val selected = controller.selected
    val green = weChatGreen()
    val originalOn = controller.original
    val originalEnabled = ChatPhotoDrawerRules.originalEnabled(selected, controller.items)
    val completeEnabled = selected.isNotEmpty()
    Row(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp)
            .height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(10.dp))
                .clickable(enabled = completeEnabled, role = Role.Button) { controller.openPreviewSelected() }
                .testTag("photo-preview"),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                ChatPhotoDrawerRules.previewLabel(selected.size),
                color = if (completeEnabled) Ink else Muted.copy(alpha = .55f),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (controller.showOriginalToggle) {
            Row(
                Modifier.weight(1.25f).fillMaxHeight().clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = originalEnabled, role = Role.Checkbox) {
                        controller.original = !controller.original
                    }
                    .testTag("photo-original"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                OriginalRing(originalOn && originalEnabled, originalEnabled, green)
                Spacer(Modifier.width(6.dp))
                Text(
                    ChatPhotoDrawerRules.originalLabel(selected, controller.items, originalOn),
                    color = if (originalEnabled) Ink else Muted.copy(alpha = .55f),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            Spacer(Modifier.weight(1.25f))
        }
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) {
            Box(
                Modifier.height(36.dp).clip(RoundedCornerShape(18.dp))
                    .background(if (completeEnabled) green else green.copy(alpha = .34f))
                    .clickable(enabled = completeEnabled, role = Role.Button) { controller.completeSelection() }
                    .testTag("photo-complete").padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    ChatPhotoDrawerRules.completeLabel(selected.size),
                    color = Color.White.copy(alpha = if (completeEnabled) 1f else .78f),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun OriginalRing(checked: Boolean, enabled: Boolean, green: Color) {
    val ringColor = if (!enabled) Muted.copy(alpha = .45f) else if (checked) green else Muted
    Box(Modifier.size(16.dp).border(1.5.dp, ringColor, CircleShape), contentAlignment = Alignment.Center) {
        if (checked) Box(Modifier.size(8.dp).clip(CircleShape).background(green))
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ChatPhotoPreviewOverlay(
    controller: ChatPhotoController,
    draft: ChatDraftState?,
    pages: List<DeviceMediaItem>,
    startIndex: Int,
) {
    if (pages.isEmpty()) return
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, pages.lastIndex)) { pages.size }
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .clickable(remember { MutableInteractionSource() }, null, onClick = {})
            .testTag("photo-preview-clean"),
    ) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
            PhotoPreviewPage(pages[page])
        }
        PreviewTopBar(
            controller,
            pages,
            pager.currentPage,
            Modifier.align(Alignment.TopCenter).background(Color.Black.copy(alpha = .52f)),
        )
        PreviewBottomBar(
            controller,
            draft,
            pages,
            pager.currentPage,
            Modifier.align(Alignment.BottomCenter).background(Color.Black.copy(alpha = .72f)),
        )
    }
}

@Composable
private fun PreviewTopBar(
    controller: ChatPhotoController,
    pages: List<DeviceMediaItem>,
    page: Int,
    modifier: Modifier,
) {
    val current = pages.getOrNull(page) ?: return
    val order = ChatPhotoDrawerRules.order(controller.selected, current.key)
    val selectable = controller.selectable(current)
    val green = weChatGreen(true)
    Row(
        modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 6.dp, vertical = 6.dp).height(46.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button) { controller.closePreview() }
                .testTag("photo-preview-back").semantics { contentDescription = "返回相册" },
            contentAlignment = Alignment.Center,
        ) { Text("‹", color = Color.White, fontSize = 28.sp, lineHeight = 28.sp) }
        Text(
            "${page + 1} / ${pages.size}",
            Modifier.weight(1f),
            color = Color.White,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Box(
            Modifier.size(44.dp).clickable(enabled = selectable, role = Role.Checkbox) {
                controller.togglePreviewItem(current)
            }.testTag("photo-preview-select"),
            contentAlignment = Alignment.Center,
        ) {
            if (order != null) {
                Box(Modifier.size(24.dp).clip(CircleShape).background(green), contentAlignment = Alignment.Center) {
                    Text("$order", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            } else {
                Box(Modifier.size(24.dp).clip(CircleShape).border(1.6.dp, Color.White, CircleShape))
            }
        }
    }
}

@Composable
private fun PreviewBottomBar(
    controller: ChatPhotoController,
    draft: ChatDraftState?,
    pages: List<DeviceMediaItem>,
    page: Int,
    modifier: Modifier,
) {
    val selected = controller.selected
    val current = pages.getOrNull(page)
    val green = weChatGreen(true)
    val originalOn = controller.original
    val chosenForLabel = selected.ifEmpty { listOfNotNull(current?.key) }
    val originalEnabled = ChatPhotoDrawerRules.originalEnabled(chosenForLabel, controller.items)
    val completeEnabled = selected.isNotEmpty()
    Row(
        modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp, vertical = 14.dp).height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (controller.showOriginalToggle) {
            Row(
                Modifier.weight(1f).fillMaxHeight().clickable(enabled = originalEnabled, role = Role.Checkbox) {
                    controller.original = !controller.original
                }.testTag("photo-preview-original"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OriginalRing(originalOn && originalEnabled, originalEnabled, green)
                Spacer(Modifier.width(8.dp))
                Text(
                    ChatPhotoDrawerRules.previewOriginalLabel(selected, controller.items, originalOn, current?.key),
                    color = if (originalEnabled) Color.White else Color.White.copy(alpha = .45f),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                )
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        Box(
            Modifier.height(38.dp).clip(RoundedCornerShape(19.dp))
                .background(if (completeEnabled) green else green.copy(alpha = .38f))
                .clickable(enabled = completeEnabled, role = Role.Button) { controller.completeSelection() }
                .testTag("photo-preview-complete").padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                ChatPhotoDrawerRules.completeLabel(selected.size),
                color = Color.White,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

@Composable
private fun PhotoPreviewPage(item: DeviceMediaItem) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(null, item.key, item.uriString) {
        value = DeviceMediaStore.preview(context, item) ?: DeviceMediaStore.thumbnail(context, item)
    }
    var scale by remember(item.key) { mutableFloatStateOf(1f) }
    var offset by remember(item.key) { mutableStateOf(Offset.Zero) }
    val current = bitmap
    Box(
        Modifier.fillMaxSize().pointerInput(item.key) {
            detectTapGestures(onDoubleTap = {
                scale = if (scale > 1.05f) 1f else 2.2f
                offset = Offset.Zero
            })
        }.pointerInput(item.key) {
            detectTransformGestures { _, pan, zoom, _ ->
                scale = (scale * zoom).coerceIn(1f, 5f)
                offset = if (scale <= 1.01f) Offset.Zero else {
                    val limit = maxOf(size.width, size.height) * (scale - 1f) / 2f
                    Offset((offset.x + pan.x).coerceIn(-limit, limit), (offset.y + pan.y).coerceIn(-limit, limit))
                }
            }
        },
        contentAlignment = Alignment.Center,
    ) {
        if (current != null) {
            Image(
                current.asImageBitmap(),
                contentDescription = "预览图片",
                modifier = Modifier.fillMaxSize().graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
                contentScale = ContentScale.Fit,
            )
        }
    }
}
