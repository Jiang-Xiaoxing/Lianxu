package app.lianxu.independent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * ViewModel-scoped steward session. In-app page changes keep memory + in-flight ask alive;
 * only an explicit stop/new chat, a real host stop, restore cleanup or VM clear cancels it.
 */
internal class QizhiSessionState(
    private val scope: CoroutineScope,
    private val store: QizhiSessionStore,
    private val runtimeFactory: (String) -> QizhiAgentRuntime,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    var messages by mutableStateOf<List<QizhiChatMessage>>(emptyList())
        private set
    var nextKey by mutableLongStateOf(1L)
        private set
    var draft by mutableStateOf(TextFieldValue(""))
        private set
    var busy by mutableStateOf(false)
        private set
    var liveStage by mutableStateOf(QizhiLiveStage.THINKING)
        private set
    var liveSteps by mutableStateOf<List<QizhiLiveStep>>(emptyList())
        private set
    var liveVisible by mutableStateOf(false)
        private set
    var liveExpanded by mutableStateOf(false)
        private set
    var liveCompleted by mutableStateOf(false)
        private set
    var conversationId by mutableStateOf(UUID.randomUUID().toString())
        private set
    var sessionGeneration by mutableIntStateOf(0)
        private set
    var requestGeneration by mutableIntStateOf(0)
        private set

    private val persistence = Mutex()
    @Volatile private var sessionGenerationMirror = 0
    @Volatile private var latestSaveTicket = 0L
    private var saveTicket = 0L
    private var requestJob: Job? = null
    private var loadStarted = false

    fun updateDraft(value: TextFieldValue) {
        draft = value
    }

    /** Loads the private snapshot once when the steward first opens; stale loads never overwrite a new action. */
    fun ensureLoaded() {
        if (loadStarted) return
        loadStarted = true
        val startSession = sessionGenerationMirror
        val startRequest = requestGeneration
        scope.launch {
            val loaded = try {
                persistence.withLock {
                    withContext(ioDispatcher) { store.load() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (sessionGenerationMirror != startSession || requestGeneration != startRequest || busy || messages.isNotEmpty()) {
                return@launch
            }
            if (loaded == null) return@launch
            messages = loaded.messages
            nextKey = maxOf(nextKey, loaded.nextKey, (loaded.messages.maxOfOrNull { it.key } ?: 0L) + 1L, 1L)
            conversationId = loaded.conversationId
        }
    }

    fun send(raw: String, style: QizhiStyle): Boolean {
        val question = raw.trim()
        if (question.isEmpty() || busy) return false
        val history = messages
        val userKey = nextKey
        nextKey = userKey + 1L
        messages = history + QizhiChatMessage.User(userKey, question)
        draft = TextFieldValue("")
        busy = true
        resetLive()
        val sessionToken = sessionGenerationMirror
        val token = ++requestGeneration
        val answerStyle = style
        val askConversation = conversationId
        requestJob = scope.launch {
            var reply: QizhiReply? = null
            try {
                reply = runtimeFactory(askConversation).ask(
                    history = history,
                    question = question,
                    style = answerStyle,
                    onStage = { stage ->
                        if (isCurrent(sessionToken, token)) liveStage = stage
                    },
                    onProgress = { steps ->
                        if (isCurrent(sessionToken, token)) {
                            liveSteps = steps
                            liveVisible = true
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reply = QizhiReply("这次没能顺利查下去，稍后再试一次。", failed = true)
            } finally {
                val current = isCurrent(sessionToken, token)
                if (current && reply != null) {
                    val answer = reply
                    val assistantKey = nextKey
                    nextKey = assistantKey + 1L
                    messages = messages + QizhiChatMessage.Assistant(
                        assistantKey, answer.text, answer.evidence, answer.actions,
                        usedPrivateTurns = answer.usedPrivateTurns,
                    )
                    enqueueSave(sessionToken)
                }
                if (current) {
                    busy = false
                    requestJob = null
                    if (liveVisible) liveCompleted = true
                }
            }
        }
        return true
    }

    /** Stop button or real host backgrounding: discard the in-flight answer, keep completed history. */
    fun cancelInFlight() {
        requestGeneration++
        requestJob?.cancel()
        requestJob = null
        busy = false
        resetLive()
    }

    /** Explicit new conversation: clears memory and reliably removes the private snapshot. */
    fun newConversation() = resetSession()

    /** Called after a committed full-library restore; the vault generation check remains a crash fallback. */
    fun clearForRestore() = resetSession()

    fun toggleLive() {
        if (liveExpanded && liveCompleted) {
            liveVisible = false
            liveExpanded = false
        } else {
            liveExpanded = !liveExpanded
        }
    }

    fun autoHideCompletedLive() {
        if (liveCompleted && liveVisible && !liveExpanded) liveVisible = false
    }

    private fun resetSession() {
        requestJob?.cancel()
        requestJob = null
        requestGeneration++
        val nextSession = sessionGeneration + 1
        sessionGeneration = nextSession
        sessionGenerationMirror = nextSession
        messages = emptyList()
        draft = TextFieldValue("")
        nextKey = 1L
        busy = false
        resetLive()
        conversationId = UUID.randomUUID().toString()
        enqueueClear()
    }

    private fun resetLive() {
        liveSteps = emptyList()
        liveVisible = false
        liveExpanded = false
        liveCompleted = false
        liveStage = QizhiLiveStage.THINKING
    }

    private fun isCurrent(sessionToken: Int, requestToken: Int): Boolean =
        sessionToken == sessionGenerationMirror && requestToken == requestGeneration

    private fun enqueueSave(sessionToken: Int) {
        val snapshot = QizhiStoredSession(
            conversationId = conversationId,
            nextKey = nextKey,
            messages = messages.toList(),
        )
        val ticket = ++saveTicket
        latestSaveTicket = ticket
        scope.launch {
            withContext(NonCancellable) {
                persistence.withLock {
                    if (ticket < latestSaveTicket) return@withLock
                    withContext(ioDispatcher) {
                        if (sessionToken != sessionGenerationMirror) return@withContext
                        runCatching { store.save(snapshot) }
                    }
                }
            }
        }
    }

    private fun enqueueClear() {
        val clearGeneration = sessionGenerationMirror
        val ticket = ++saveTicket
        latestSaveTicket = ticket
        scope.launch {
            withContext(NonCancellable) {
                persistence.withLock {
                    withContext(ioDispatcher) {
                        if (clearGeneration == sessionGenerationMirror) runCatching { store.clear() }
                    }
                }
            }
        }
    }
}
