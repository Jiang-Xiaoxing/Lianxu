package app.lianxu.independent

import android.content.Context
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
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
internal class ChatPhotoController(
    private val vm: AppState,
    val role: String,
    val draft: ChatDraftState,
    private val context: Context,
) {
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
        access = runCatching { DeviceMediaStore.access(context) }
            .getOrDefault(DeviceMediaAccess(false, false, false))
    }

    /** The only entry point that may ask for media permissions: the composer plus button. */
    fun openFromPlus() {
        error = ""
        refreshAccess()
        original = draft.sendOriginal.value
        if (access.any) showDrawer() else requestPermissions()
    }

    private fun requestPermissions() {
        val launcher = permissionLauncher
        if (launcher == null) launchSystemPicker()
        else launcher(DeviceMediaStore.requiredPermissions(Build.VERSION.SDK_INT))
    }

    fun onPermissionResult(result: Map<String, Boolean> = emptyMap()) {
        val now = if (result.isNotEmpty()) {
            DeviceMediaStore.accessFor(Build.VERSION.SDK_INT) { result[it] == true }
        } else {
            runCatching { DeviceMediaStore.access(context) }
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
            launchSystemPicker()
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
                    DeviceMediaStore.queryPage(context, accessNow, bucketNow, startOffset, ChatPhotoDrawerRules.PAGE_SIZE)
                }
                val fresh = page.items
                items = items + fresh.associateBy { it.key }
                loaded = if (reset) fresh else (loaded + fresh).distinctBy { it.key }
                pageOffset = if (reset) fresh.size else pageOffset + fresh.size
                hasMore = page.hasMore && fresh.isNotEmpty()
                if (reset) {
                    buckets = withContext(Dispatchers.IO) { DeviceMediaStore.buckets(context, accessNow) }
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

    private fun draftImages() = draft.images.value
    private fun draftHasVideo() = draftImages().any { VideoPolicy.isVideo(it.mime) }
    private fun draftImageCount() = draftImages().count { !VideoPolicy.isVideo(it.mime) }
    private fun selectionLimit(): Int =
        if (draftHasVideo()) 0 else (ChatPhotoDrawerRules.MAX_IMAGES - draftImageCount()).coerceAtLeast(0)

    /** Mirrors the drawer exclusivity rules while accounting for media already attached to the composer. */
    fun selectable(item: DeviceMediaItem): Boolean {
        if (item.key in selected) return true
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
        if (uris.isEmpty() || draft.importing.value) return
        if (vm.chatDrafts[role] !== draft || vm.activeId != role) return
        error = ""
        val generation = importLifecycle.next()
        val applyOriginal = if (drawerOriginal != null) drawerOriginal else false
        draft.importing.value = true
        importJob = scope.launch {
            val extractVideo = runCatching {
                ToolboxPreferences.videoMode(vm.processing.store) == ToolboxPreferences.VideoMode.FRAMES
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
                if (!importLifecycle.isCurrent(generation) || vm.chatDrafts[role] !== draft || vm.activeId != role) {
                    prepared.forEach { runCatching { it.close() } }
                    return@launch
                }
                val existing = draft.images.value
                val problem = ChatPhotoDrawerRules.mergeProblem(existing, prepared, applyOriginal)
                if (problem != null) {
                    error = problem
                    prepared.forEach { runCatching { it.close() } }
                } else {
                    val merged = existing + prepared
                    draft.images.value = merged
                    draft.sendOriginal.value = applyOriginal
                    draft.version.longValue++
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
                if (importLifecycle.isCurrent(generation) && vm.chatDrafts[role] === draft) {
                    draft.importing.value = false
                    importJob = null
                }
            }
        }
    }

    fun cancelImport() {
        importLifecycle.cancel()
        importJob?.cancel()
        importJob = null
        if (vm.chatDrafts[role] === draft) draft.importing.value = false
    }

    fun onStop() {
        cancelImport()
    }

    fun onResume() {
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
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result -> controller.onPermissionResult(result) }
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> controller.onSystemPick(uri) }
    SideEffect {
        controller.permissionLauncher = { permissions -> permissionLauncher.launch(permissions) }
        controller.pickerLauncher = {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }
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
internal fun ChatPhotoDrawerHost(controller: ChatPhotoController, draft: ChatDraftState) {
    if (controller.open || controller.preview != null) ChatPhotoDrawerDialog(controller, draft)
}

@Composable
private fun ChatPhotoDrawerDialog(controller: ChatPhotoController, draft: ChatDraftState) {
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
private fun ChatPhotoDrawerPanel(controller: ChatPhotoController, draft: ChatDraftState, modifier: Modifier) {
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
                } else if (!controller.loading && controller.loaded.isEmpty() && controller.access.any) {
                    Text(
                        "相册里还没有可发送的照片或视频",
                        Modifier.align(Alignment.Center).padding(horizontal = 24.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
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
    LaunchedEffect(gridState, controller) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged()
            .collect { last ->
                if (last >= controller.loaded.lastIndex - 6) controller.loadMore()
            }
    }
    val showPartial = controller.access.partial && controller.bucketId == null
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (showPartial) {
            item(key = "partial-more") { PartialAccessCell(controller) }
        }
        items(controller.loaded, key = { it.key }) { item ->
            ChatPhotoGridCell(controller, item)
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
private fun ChatPhotoBottomBar(controller: ChatPhotoController, draft: ChatDraftState) {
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
    draft: ChatDraftState,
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
    draft: ChatDraftState,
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
