package app.lianxu.independent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner as ComposeLocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun QizhiStewardScreen(
    vm: AppState,
    models: ModelConfigState = viewModel(),
    onSettingsBounds: (Rect) -> Unit = {},
    onPrimaryBounds: (Rect) -> Unit = {},
    onReadinessChanged: (QizhiReadiness?) -> Unit = {},
    onPrimaryActionInvoked: () -> Unit = {},
) {
    val context = LocalContext.current
    val store = vm.processing.store
    val prefs = remember(context) { QizhiPreferences(context) }
    val diagnosticsDirectory = remember(context) {
        File(context.filesDir, "diagnostics/${AppServices.vaultNamespace}")
    }
    var report by remember(vm.qizhiSession) { mutableStateOf(vm.qizhiSession.lastReport) }
    var resumeTick by remember { mutableIntStateOf(0) }
    val thinkingRevision by ThinkingDisplay.revision.collectAsState()
    var thinkingCurrent by remember { mutableStateOf(ThinkingDisplay.DEFAULT) }
    var thinkingOpen by remember { mutableStateOf(false) }
    var evidenceOpen by remember { mutableStateOf<QizhiChatMessage.Assistant?>(null) }
    var imagePreview by remember { mutableStateOf<File?>(null) }
    var trayOpen by remember { mutableStateOf(false) }
    var stickerRows by remember { mutableStateOf<List<StickerEntry>?>(null) }
    val keyboard = LocalSoftwareKeyboardController.current
    val vaultVersion = models.vaultVersion
    val lifecycle = ComposeLocalLifecycleOwner.current.lifecycle
    val reducedMotion = rememberReducedMotion()
    val session = vm.qizhiSession
    val photo = rememberQizhiPhotoController(session)
    val messages = session.messages
    val busy = session.busy
    val draft = session.draft
    val liveSteps = session.liveSteps
    val liveVisible = session.liveVisible
    val liveExpanded = session.liveExpanded
    val liveCompleted = session.liveCompleted

    LaunchedEffect(session) {
        session.ensureLoaded()
        session.ensureMemoryLoaded()
    }
    LaunchedEffect(trayOpen, resumeTick) {
        if (trayOpen) {
            stickerRows = withContext(Dispatchers.IO) {
                runCatching { Stickers.list(store.readableDatabase) }.getOrDefault(emptyList())
            }
        }
    }
    val liveClearance by animateDpAsState(
        targetValue = if (liveVisible && liveSteps.isNotEmpty()) 48.dp else 0.dp,
        animationSpec = if (reducedMotion) snap() else tween(180, easing = FastOutSlowInEasing),
        label = "栖枝悬空胶囊让位",
    )

    LaunchedEffect(vaultVersion, vm.processingRevision, resumeTick) {
        try {
            models.loadDirectory()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val snapshot = try {
            QizhiHealthCheck.inspect(context, vm.modelVault, store, diagnosticsDirectory)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (snapshot != null) {
            session.lastReport = snapshot
            report = snapshot
            onReadinessChanged(snapshot.readiness)
        }
    }
    LaunchedEffect(store, thinkingRevision, resumeTick) {
        thinkingCurrent = ThinkingDisplay.current(store)
    }
    LaunchedEffect(session.liveCompleted, session.liveVisible, session.liveExpanded) {
        if (session.liveCompleted && session.liveVisible && !session.liveExpanded) {
            delay(1500)
            session.autoHideCompletedLive()
        }
    }

    fun send(raw: String) {
        val question = raw.trim()
        if ((question.isEmpty() && session.pendingImages.isEmpty()) || session.busy || session.importingImages || report?.readiness != QizhiReadiness.READY) return
        trayOpen = false
        session.send(question, prefs.style())
    }
    fun handleAction(action: QizhiAction) {
        when (action) {
            QizhiAction.OPEN_MODELS -> {
                onPrimaryActionInvoked()
                vm.open("models")
            }
            QizhiAction.OPEN_PURPOSES -> {
                onPrimaryActionInvoked()
                vm.open("models-purposes")
            }
            QizhiAction.OPEN_THINKING_DISPLAY -> thinkingOpen = true
            QizhiAction.OPEN_TOOLBOX -> vm.open("toolbox")
            QizhiAction.OPEN_MEMORY_RULES -> vm.open("settings-memory")
            QizhiAction.OPEN_MEMORY_HUB -> vm.open("settings-memory-hub")
            QizhiAction.OPEN_ROLE_ARCHIVE -> vm.open("role-archive")
            QizhiAction.OPEN_BATTERY_SETTINGS -> openBackgroundAccessSettings(context)
            QizhiAction.OPEN_NOTIFICATION_SETTINGS -> openNotificationSettings(context)
            QizhiAction.OPEN_GUIDE, QizhiAction.COPY_SUMMARY -> vm.open("qizhi-settings")
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    CompositionLocalProvider(LocalThinkingDisplay provides thinkingCurrent) {
    Box(Modifier.fillMaxSize().background(Chrome)) {
        Column(Modifier.fillMaxSize()) {
            QizhiTopBar(
                onBack = { vm.back() },
                onOpenSettings = {
                    trayOpen = false
                    vm.open("qizhi-settings")
                },
                onNewChat = {
                    trayOpen = false
                    session.newConversation()
                },
                newChatEnabled = messages.isNotEmpty() && !busy,
                onSettingsBounds = onSettingsBounds,
            )
            val snapshot = report
            val readiness = snapshot?.readiness
            when {
                snapshot == null || readiness == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = GreenText)
                }
                readiness != QizhiReadiness.READY -> Box(Modifier.weight(1f).fillMaxWidth()) {
                    QizhiReadinessPanel(
                        style = prefs.style(),
                        readiness = readiness,
                        onAction = ::handleAction,
                        onGuide = { vm.open("qizhi-settings") },
                        onPrimaryBounds = onPrimaryBounds,
                    )
                }
                else -> {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        if (messages.isEmpty()) {
                            QizhiHomePanel(style = prefs.style(), onGuide = { vm.open("qizhi-settings") })
                        } else {
                            QizhiChatList(
                                messages, busy, ::handleAction,
                                onEvidence = { evidenceOpen = it },
                                topClearance = liveClearance,
                                liveStage = session.liveStage,
                                reducedMotion = reducedMotion,
                                imagePreviews = session.messageImages,
                                onPreviewImage = { file -> if (file.isFile) imagePreview = file },
                                store = store,
                                onOpenMemory = { vm.open("qizhi-memory") },
                                liveReasoning = session.liveReasoning,
                                sessionGeneration = session.sessionGeneration,
                                requestGeneration = session.requestGeneration,
                                claimBubbleEntrance = { key, idx -> session.claimAssistantBubbleEntrance(key, idx) },
                            )
                            if (liveVisible && liveSteps.isNotEmpty()) {
                                QizhiLiveOverlay(
                                    steps = liveSteps,
                                    busy = busy,
                                    completed = liveCompleted,
                                    expanded = liveExpanded,
                                    reduced = reducedMotion,
                                    onToggle = { session.toggleLive() },
                                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp, start = 12.dp, end = 12.dp),
                                )
                            }
                        }
                    }
                    QizhiComposer(
                        draft = draft,
                        onDraftChange = { session.updateDraft(it) },
                        busy = busy,
                        importingImages = session.importingImages,
                        onSend = { send(draft.text) },
                        onStop = { session.cancelInFlight() },
                        images = session.pendingImages,
                        onPickImage = {
                            trayOpen = false
                            photo.openFromPlus()
                        },
                        onRemoveImage = { session.removePendingImage(it) },
                        onPreviewImage = { file -> if (file.isFile) imagePreview = file },
                        onPasteImages = { uris -> session.addImageUris(context, uris) },
                        imageNotice = session.imageNotice.ifBlank { photo.error },
                        onDismissImageNotice = {
                            session.dismissImageNotice()
                            photo.error = ""
                        },
                        trayOpen = trayOpen,
                        onToggleTray = {
                            val next = !trayOpen
                            if (next) keyboard?.hide()
                            trayOpen = next
                        },
                        onFocused = { focused -> if (focused && trayOpen) trayOpen = false },
                    )
                    if (trayOpen) {
                        ChatExpressionTray(
                            store = store,
                            items = stickerRows.orEmpty(),
                            height = 280.dp,
                            draftEmpty = draft.text.isEmpty(),
                            onInsertEmoji = { emoji -> session.updateDraft(insertChatEmoji(draft, emoji)) },
                            onBackspace = { session.updateDraft(backspaceChatCluster(draft)) },
                            onOpenManager = {
                                trayOpen = false
                                vm.openStickersFromQizhi()
                            },
                            tap = { entry ->
                                if (!busy && !session.importingImages && session.sendSticker(entry, prefs.style())) {
                                    trayOpen = false
                                }
                            },
                        )
                    }
                }
            }
        }
        ChatPhotoDrawerHost(photo)
        imagePreview?.takeIf { it.isFile }?.let { file -> ChatSourceViewer(ImageSource(file)) { imagePreview = null } }
        evidenceOpen?.let { message ->
            QizhiEvidenceSheet(message) { evidenceOpen = null }
        }
        if (thinkingOpen) {
            ThinkingDisplaySheet(thinkingCurrent, { thinkingOpen = false }) { value ->
                ThinkingDisplay.save(store, value)
                thinkingCurrent = value
                thinkingOpen = false
            }
        }
    }
    }
}
