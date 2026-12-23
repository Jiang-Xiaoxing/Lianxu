package app.lianxu.independent

import android.content.ClipData
import android.content.ClipboardManager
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner as ComposeLocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    val vaultVersion = models.vaultVersion
    val lifecycle = ComposeLocalLifecycleOwner.current.lifecycle
    val reducedMotion = rememberReducedMotion()

    val source = remember(store, vm, diagnosticsDirectory) {
        QizhiReadTools(
            store = store,
            repo = vm.processing,
            diagnosticsDirectory = diagnosticsDirectory,
            epoch = { AppMutationGate.dataEpoch() },
            health = { QizhiHealthCheck.inspect(context, vm.modelVault, store, diagnosticsDirectory) },
        )
    }
    val runtime = remember(source) {
        QizhiAgentRuntime(
            client = AppServices.createTextClient(),
            credential = { vm.modelAccess.credential(ModelPurpose.CHAT) },
            source = source,
        )
    }

    var messages by remember { mutableStateOf<List<QizhiChatMessage>>(emptyList()) }
    var nextKey by remember { mutableStateOf(1L) }
    var draft by remember { mutableStateOf(TextFieldValue("")) }
    var busy by remember { mutableStateOf(false) }
    var requestJob by remember { mutableStateOf<Job?>(null) }
    var requestGeneration by remember { mutableIntStateOf(0) }
    var liveSteps by remember { mutableStateOf<List<QizhiLiveStep>>(emptyList()) }
    var liveVisible by remember { mutableStateOf(false) }
    var liveExpanded by remember { mutableStateOf(false) }
    var liveCompleted by remember { mutableStateOf(false) }
    var liveGeneration by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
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
    LaunchedEffect(liveCompleted, liveVisible, liveExpanded) {
        if (liveCompleted && liveVisible && !liveExpanded) {
            delay(1500)
            liveVisible = false
        }
    }

    fun resetLive() {
        liveGeneration++
        liveSteps = emptyList()
        liveVisible = false
        liveExpanded = false
        liveCompleted = false
    }
    fun cancelInFlight() {
        requestGeneration++
        requestJob?.cancel()
        requestJob = null
        busy = false
        resetLive()
    }
    fun newConversation() {
        cancelInFlight()
        messages = emptyList()
        draft = TextFieldValue("")
        runtime.newConversation()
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
    fun toggleLive() {
        if (liveExpanded && liveCompleted) {
            liveVisible = false
            liveExpanded = false
        } else {
            liveExpanded = !liveExpanded
        }
    }
    fun send(raw: String) {
        val question = raw.trim()
        if (question.isEmpty() || busy || report?.readiness != QizhiReadiness.READY) return
        val history = messages
        messages = history + QizhiChatMessage.User(nextKey++, question)
        draft = TextFieldValue("")
        busy = true
        resetLive()
        val token = ++requestGeneration
        val liveToken = liveGeneration
        val answerStyle = style
        requestJob = scope.launch {
            var reply: QizhiReply? = null
            try {
                reply = runtime.ask(history, question, answerStyle) { steps ->
                    if (token == requestGeneration && liveToken == liveGeneration) {
                        liveSteps = steps
                        liveVisible = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reply = QizhiReply("这次没能顺利查下去，稍后再试一次。", failed = true)
            } finally {
                if (token == requestGeneration && reply != null) {
                    messages = messages + QizhiChatMessage.Assistant(
                        nextKey++, reply.text, reply.evidence, reply.actions,
                    )
                }
                if (token == requestGeneration) {
                    busy = false
                    requestJob = null
                    if (liveVisible) liveCompleted = true
                }
            }
        }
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

    val stopRef by rememberUpdatedState(newValue = { cancelInFlight() })
    DisposableEffect(lifecycle, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
            else if (event == Lifecycle.Event.ON_STOP) stopRef()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            requestGeneration++
            liveGeneration++
            requestJob?.cancel()
        }
    }

    Box(Modifier.fillMaxSize().background(Chrome)) {
        Column(Modifier.fillMaxSize()) {
            QizhiTopBar(
                style = style,
                hasMessages = messages.isNotEmpty(),
                onBack = { vm.back() },
                onStyle = ::chooseStyle,
                onNewChat = ::newConversation,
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
                    QizhiComposer(draft, { draft = it }, busy, { send(draft.text) }, { cancelInFlight() })
                }
                else -> {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        QizhiChatList(messages, busy, ::handleAction, onEvidence = { evidenceOpen = it }, topClearance = liveClearance)
                        if (liveVisible && liveSteps.isNotEmpty()) {
                            QizhiLiveOverlay(
                                steps = liveSteps,
                                busy = busy,
                                completed = liveCompleted,
                                expanded = liveExpanded,
                                reduced = reducedMotion,
                                onToggle = ::toggleLive,
                                modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp, start = 12.dp, end = 12.dp),
                            )
                        }
                    }
                    QizhiComposer(draft, { draft = it }, busy, { send(draft.text) }, { cancelInFlight() })
                }
            }
        }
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
