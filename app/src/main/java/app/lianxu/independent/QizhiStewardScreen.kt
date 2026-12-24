package app.lianxu.independent

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner as ComposeLocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File

@Composable
internal fun QizhiStewardScreen(vm: AppState, models: ModelConfigState = viewModel()) {
    val context = LocalContext.current
    val store = vm.processing.store
    val prefs = remember(context) { QizhiPreferences(context) }
    val diagnosticsDirectory = remember(context) {
        File(context.filesDir, "diagnostics/${AppServices.vaultNamespace}")
    }
    val versionLabel = remember(context) { runCatching { InstalledBuild.read(context).versionLabel }.getOrNull() }
    var style by remember { mutableStateOf(prefs.style()) }
    var report by remember { mutableStateOf<QizhiHealthReport?>(null) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    val thinkingRevision by ThinkingDisplay.revision.collectAsState()
    var thinkingCurrent by remember { mutableStateOf(ThinkingDisplay.DEFAULT) }
    var thinkingOpen by remember { mutableStateOf(false) }
    var guideOpen by remember { mutableStateOf(false) }
    var evidenceOpen by remember { mutableStateOf<QizhiChatMessage.Assistant?>(null) }
    var imagePreview by remember { mutableStateOf<File?>(null) }
    val vaultVersion = models.vaultVersion
    val lifecycle = ComposeLocalLifecycleOwner.current.lifecycle
    val reducedMotion = rememberReducedMotion()
    val session = vm.qizhiSession
    val messages = session.messages
    val busy = session.busy
    val draft = session.draft
    val liveSteps = session.liveSteps
    val liveVisible = session.liveVisible
    val liveExpanded = session.liveExpanded
    val liveCompleted = session.liveCompleted
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) session.addImageUris(context, listOf(uri))
    }
    val pickTwo = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(2)) { uris ->
        if (uris.isNotEmpty()) session.addImageUris(context, uris)
    }
    val pickThree = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(3)) { uris ->
        if (uris.isNotEmpty()) session.addImageUris(context, uris)
    }
    fun pickImages() {
        val remaining = MAX_QIZHI_IMAGES - session.pendingImages.size
        val request = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        when {
            remaining <= 0 -> Unit
            remaining == 1 -> pickOne.launch(request)
            remaining == 2 -> pickTwo.launch(request)
            else -> pickThree.launch(request)
        }
    }

    LaunchedEffect(session) { session.ensureLoaded() }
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
        if (snapshot != null) report = snapshot
    }
    LaunchedEffect(store, thinkingRevision, resumeTick) {
        thinkingCurrent = ThinkingDisplay.current(store)
    }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }
    LaunchedEffect(session.liveCompleted, session.liveVisible, session.liveExpanded) {
        if (session.liveCompleted && session.liveVisible && !session.liveExpanded) {
            delay(1500)
            session.autoHideCompletedLive()
        }
    }

    fun copySummary() {
        val snapshot = report ?: return
        val text = snapshot.summaryText(versionLabel)
        runCatching {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                ClipData.newPlainText("恋叙栖枝排查摘要", text),
            )
        }
        copied = true
    }
    fun send(raw: String) {
        val question = raw.trim()
        if ((question.isEmpty() && session.pendingImages.isEmpty()) || session.busy || report?.readiness != QizhiReadiness.READY) return
        session.send(question, style)
    }
    fun chooseStyle(next: QizhiStyle) {
        style = next
        prefs.saveStyle(next)
    }
    fun handleAction(action: QizhiAction) {
        when (action) {
            QizhiAction.OPEN_MODELS -> vm.open("models")
            QizhiAction.OPEN_PURPOSES -> vm.open("models-purposes")
            QizhiAction.OPEN_THINKING_DISPLAY -> thinkingOpen = true
            QizhiAction.OPEN_TOOLBOX -> vm.open("toolbox")
            QizhiAction.OPEN_MEMORY_RULES -> vm.open("settings-memory")
            QizhiAction.OPEN_MEMORY_HUB -> vm.open("settings-memory-hub")
            QizhiAction.OPEN_ROLE_ARCHIVE -> vm.open("role-archive")
            QizhiAction.OPEN_BATTERY_SETTINGS -> openBackgroundAccessSettings(context)
            QizhiAction.OPEN_NOTIFICATION_SETTINGS -> openNotificationSettings(context)
            QizhiAction.OPEN_GUIDE -> guideOpen = true
            QizhiAction.COPY_SUMMARY -> copySummary()
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    Box(Modifier.fillMaxSize().background(Chrome)) {
        Column(Modifier.fillMaxSize()) {
            QizhiTopBar(
                style = style,
                hasMessages = messages.isNotEmpty(),
                onBack = { vm.back() },
                onStyle = ::chooseStyle,
                onNewChat = { session.newConversation() },
            )
            val snapshot = report
            val readiness = snapshot?.readiness
            when {
                snapshot == null || readiness == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = GreenText)
                }
                readiness != QizhiReadiness.READY -> Box(Modifier.weight(1f).fillMaxWidth()) {
                    QizhiReadinessPanel(
                        style = style, readiness = readiness,
                        onAction = ::handleAction, onGuide = { guideOpen = true },
                    )
                }
                messages.isEmpty() -> {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        QizhiHomePanel(style = style, onGuide = { guideOpen = true })
                    }
                    QizhiComposer(
                        draft, { session.updateDraft(it) }, busy, { send(draft.text) }, { session.cancelInFlight() },
                        images = session.pendingImages, onPickImage = ::pickImages,
                        onRemoveImage = { session.removePendingImage(it) },
                        onPreviewImage = { file -> if (file.isFile) imagePreview = file },
                        onPasteImages = { uris -> session.addImageUris(context, uris) },
                        imageNotice = session.imageNotice, onDismissImageNotice = { session.dismissImageNotice() },
                    )
                }
                else -> {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        QizhiChatList(
                            messages, busy, ::handleAction,
                            onEvidence = { evidenceOpen = it },
                            topClearance = liveClearance,
                            liveStage = session.liveStage,
                            reducedMotion = reducedMotion,
                            imagePreviews = session.messageImages,
                            onPreviewImage = { file -> if (file.isFile) imagePreview = file },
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
                    QizhiComposer(
                        draft, { session.updateDraft(it) }, busy, { send(draft.text) }, { session.cancelInFlight() },
                        images = session.pendingImages, onPickImage = ::pickImages,
                        onRemoveImage = { session.removePendingImage(it) },
                        onPreviewImage = { file -> if (file.isFile) imagePreview = file },
                        onPasteImages = { uris -> session.addImageUris(context, uris) },
                        imageNotice = session.imageNotice, onDismissImageNotice = { session.dismissImageNotice() },
                    )
                }
            }
        }
        imagePreview?.takeIf { it.isFile }?.let { file -> ChatSourceViewer(ImageSource(file)) { imagePreview = null } }
        if (guideOpen) {
            QizhiGuideSheet(copied = copied, onCopy = ::copySummary) { guideOpen = false }
        }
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
