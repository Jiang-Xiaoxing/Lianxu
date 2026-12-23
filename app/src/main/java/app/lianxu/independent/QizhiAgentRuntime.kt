package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.util.UUID

internal data class QizhiLiveStep(val label: String, val done: Boolean = false)

/** Coarse live stages shown by the composer bubble while a single ask is in flight. */
internal enum class QizhiLiveStage(val label: String) {
    THINKING("正在查看…"),
    CHECKING("正在核对记录…"),
    WRITING("正在整理回复…"),
}

/** Conservative token estimate for tool JSON: 4 ASCII characters or 1 non-ASCII character per token. */
internal fun estimateToolTokens(text: String): Int {
    if (text.isEmpty()) return 0
    var ascii = 0
    var other = 0
    for (ch in text) if (ch.code <= 0x7F) ascii++ else other++
    return (ascii + 3) / 4 + other
}

internal data class QizhiReply(
    val text: String,
    val actions: List<QizhiAction> = emptyList(),
    val evidence: List<QizhiEvidenceEntry> = emptyList(),
    val modelRequests: Int = 0,
    val toolCalls: Int = 0,
    val toolTokensUsed: Int = 0,
    val failed: Boolean = false,
)

/** Independent single-flight read-only steward loop; it never touches chat owners, ledgers or write tools. */
internal class QizhiAgentRuntime(
    private val client: TextChatClient,
    private val credential: suspend () -> ModelCredential?,
    private val source: QizhiToolSource,
    private val maxRequests: Int = 3,
    private val maxToolCalls: Int = 4,
    private val toolTokenBudget: Int = 3000,
    initialConversationId: String = UUID.randomUUID().toString(),
) {
    var conversationId: String = initialConversationId
        private set

    fun newConversation() {
        conversationId = UUID.randomUUID().toString()
    }

    suspend fun ask(
        history: List<QizhiChatMessage>,
        question: String,
        style: QizhiStyle,
        onStage: (QizhiLiveStage) -> Unit = {},
        onProgress: (List<QizhiLiveStep>) -> Unit = {},
    ): QizhiReply {
        val trace = mutableListOf<QizhiEvidenceEntry>()
        val steps = mutableListOf<QizhiLiveStep>()
        source.resetReadSnapshots()
        var readRecentTurnsUsed = false
        val base = ArrayList<WireMessage>()
        base += WireMessage("system", QizhiPrompt.system(style))
        history.takeLast(12).forEach { item ->
            val text = when (item) {
                is QizhiChatMessage.User -> item.text
                is QizhiChatMessage.Assistant -> item.text
            }.take(4000)
            if (text.isNotBlank()) base += WireMessage(if (item is QizhiChatMessage.User) "user" else "assistant", text)
        }
        val cleanQuestion = question.trim().take(4000)
        if (cleanQuestion.isBlank()) return QizhiReply("直接说你想查什么就好。")
        base += WireMessage("user", cleanQuestion)
        val messages = base.toMutableList()
        var requests = 0
        var calls = 0
        var toolTokens = 0
        var initialStamp: String? = null
        while (requests < maxRequests) {
            val cred = try {
                credential()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (cred == null) {
                if (requests > 0) return privacyStopped(trace, requests, calls, toolTokens)
                return QizhiReply(
                    text = "还没有可用的聊天模型配置，先去「大模型配置」添加并指定「聊天」用途。",
                    actions = listOf(QizhiAction.OPEN_MODELS),
                    evidence = trace.toList(),
                    modelRequests = requests,
                    toolCalls = calls,
                    toolTokensUsed = toolTokens,
                    failed = true,
                )
            }
            if (requests == 0) {
                initialStamp = cred.stamp
            } else {
                if (cred.stamp != initialStamp) return privacyStopped(trace, requests, calls, toolTokens)
                if (readRecentTurnsUsed && !runCatching { source.verifyReadSnapshots() }.getOrDefault(false)) {
                    return privacyStopped(trace, requests, calls, toolTokens)
                }
            }
            val effectiveOutput = minOf(
                2048,
                cred.config.outputTokens.coerceAtLeast(1),
                (cred.config.contextTokens / 3).coerceAtLeast(256),
            )
            val effectiveBudget = minOf(
                toolTokenBudget,
                (cred.config.contextTokens - effectiveOutput - 600).coerceAtLeast(300),
            )
            val toolsClosed = calls >= maxToolCalls || toolTokens >= effectiveBudget || requests == maxRequests - 1
            val request = TextChatRequest(
                messages = messages.toList(),
                outputLimit = effectiveOutput,
                timeoutMillis = 60000,
                tools = if (toolsClosed) emptyList() else QizhiPrompt.toolDefinitions(),
                conversationId = conversationId,
                omitPayloadLogs = true,
                allowUnknownToolResults = true,
            )
            requests++
            onStage(if (requests == 1) QizhiLiveStage.THINKING else QizhiLiveStage.WRITING)
            val result = try {
                client.complete(cred.config, cred.key, request)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return QizhiReply(
                    text = "这次没能顺利连上模型，稍后再点发送试一次。",
                    evidence = trace.toList(), modelRequests = requests, toolCalls = calls,
                    toolTokensUsed = toolTokens, failed = true,
                )
            }
            if (result is TextChatResult.Failure) {
                val actions = if (result.reason in setOf(ChatFailure.MISSING_CONFIG, ChatFailure.INVALID_CONFIG, ChatFailure.UNAUTHORIZED, ChatFailure.FORBIDDEN)) listOf(QizhiAction.OPEN_MODELS) else emptyList()
                return QizhiReply(
                    QizhiPrompt.failureText(result.reason), actions, trace.toList(), requests, calls,
                    toolTokens, failed = true,
                )
            }
            val success = result as TextChatResult.Success
            if (success.toolCalls.isEmpty()) {
                if (readRecentTurnsUsed && !finalAnswerStillValid(initialStamp)) {
                    return privacyStopped(trace, requests, calls, toolTokens)
                }
                val (text, actions) = QizhiPrompt.parseActions(success.text)
                return QizhiReply(
                    text = text.ifBlank { "我查到了结果，但这次没整理成文字，稍后再试一次。" },
                    actions = actions, evidence = trace.toList(), modelRequests = requests,
                    toolCalls = calls, toolTokensUsed = toolTokens,
                )
            }
            if (toolsClosed || requests >= maxRequests) {
                if (readRecentTurnsUsed && !finalAnswerStillValid(initialStamp)) {
                    return privacyStopped(trace, requests, calls, toolTokens)
                }
                val (text, actions) = QizhiPrompt.parseActions(success.text)
                return QizhiReply(
                    text = text.ifBlank { "这次排查步骤有点多，我先按已经确认的内容收尾；也可以点下面的入口继续查看。" },
                    actions = actions, evidence = trace.toList(), modelRequests = requests,
                    toolCalls = calls, toolTokensUsed = toolTokens,
                )
            }
            messages += WireMessage(
                "assistant", success.text, toolCalls = success.toolCalls,
                continuation = success.continuation,
            )
            val batch = success.toolCalls
            onStage(QizhiLiveStage.CHECKING)
            var executed = 0
            var halted = false
            batch.forEachIndexed { index, call ->
                val remainingInBatch = batch.size - index
                if (calls >= maxToolCalls) {
                    val next = appendReceipt(messages, call, TOOL_LIMIT_RECEIPT, toolTokens, effectiveBudget)
                    if (next == null) halted = true else toolTokens = next
                    return@forEachIndexed
                }
                if (toolTokens >= effectiveBudget) {
                    val next = appendReceipt(messages, call, BUDGET_EXHAUSTED_RECEIPT, toolTokens, effectiveBudget)
                    if (next == null) halted = true else toolTokens = next
                    return@forEachIndexed
                }
                calls++
                if (call.name == "read_recent_turns") readRecentTurnsUsed = true
                steps += QizhiLiveStep(liveLabel(call), done = false)
                onProgress(steps.toList())
                val raw = executeTool(call, trace)
                steps[steps.lastIndex] = steps.last().copy(done = true)
                onProgress(steps.toList())
                val capped = capResult(raw, toolTokens, remainingInBatch, effectiveBudget)
                val cost = estimateToolTokens(capped)
                if (capped.isBlank() || toolTokens + cost > effectiveBudget) {
                    halted = true
                    return@forEachIndexed
                }
                toolTokens += cost
                messages += WireMessage("tool", capped, toolCallId = call.id, name = call.name)
                executed++
            }
            if (halted) {
                return QizhiReply(
                    text = "这次能查的步骤已经达到上限，我先按已经确认的内容说到这里；也可以点下面的入口继续处理。",
                    evidence = trace.toList(), modelRequests = requests, toolCalls = calls,
                    toolTokensUsed = toolTokens,
                )
            }
            if (executed == 0) {
                return QizhiReply(
                    text = "这次能查的步骤已经用完了，我先按已经确认的内容说到这里；也可以点下面的入口继续处理。",
                    evidence = trace.toList(), modelRequests = requests, toolCalls = calls,
                    toolTokensUsed = toolTokens,
                )
            }
        }
        return QizhiReply(
            text = "这次排查步骤有点多，我先停在这里。可以点下面的入口继续查看。",
            evidence = trace.toList(), modelRequests = requests, toolCalls = calls,
            toolTokensUsed = toolTokens,
        )
    }

    private fun privacyStopped(
        trace: List<QizhiEvidenceEntry>, requests: Int, calls: Int, toolTokens: Int,
    ) = QizhiReply(
        text = "刚才的聊天记录或模型配置刚发生了变动，为了保护隐私我先停下了，你重新发一次就好。",
        evidence = trace.toList(), modelRequests = requests, toolCalls = calls,
        toolTokensUsed = toolTokens, failed = true,
    )

    private suspend fun finalAnswerStillValid(initialStamp: String?): Boolean {
        if (initialStamp == null) return false
        val cred = try {
            credential()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return false
        if (cred.stamp != initialStamp) return false
        return runCatching { source.verifyReadSnapshots() }.getOrDefault(false)
    }

    private fun appendReceipt(
        messages: MutableList<WireMessage>, call: ChatToolCall, receipt: String, used: Int, budget: Int,
    ): Int? {
        val cost = estimateToolTokens(receipt)
        if (used + cost > budget) return null
        messages += WireMessage("tool", receipt, toolCallId = call.id, name = call.name)
        return used + cost
    }

    private suspend fun executeTool(call: ChatToolCall, trace: MutableList<QizhiEvidenceEntry>): String {
        val args = runCatching { JSONObject(call.arguments.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        return when (call.name) {
            "read_help_topic" -> {
                val id = args.optString("topic_id").trim().lowercase()
                val result = source.readHelpTopic(id)
                val topic = QizhiManual.find(id)
                if (topic != null) addTrace(trace, "已读使用指南 · ${topic.title}", "来自内置离线手册「${topic.title}」")
                result
            }
            "read_health_report" -> {
                addTrace(trace, "已查状态自检", "读取本机离线健康快照（不含密钥与正文）")
                source.readHealthReport()
            }
            "read_recent_diagnostics" -> {
                val limit = args.optInt("limit", 10).coerceIn(1, QizhiDiagnostics.MAX_ROWS)
                addTrace(trace, "已查最近诊断", "白名单投影 · 最近 $limit 条")
                source.readRecentDiagnostics(limit)
            }
            "read_recent_turns" -> {
                val limit = args.optInt("limit", 2).coerceIn(1, 3)
                val role = args.optString("role_query").trim().takeIf { it.isNotEmpty() }
                addTrace(trace, "已核对最近 $limit 轮记录", if (role == null) "默认最近活跃角色 · 已脱敏" else "角色「${QizhiRedaction.excerpt(role, 24)}」· 已脱敏")
                source.readRecentTurns(role, limit)
            }
            else -> JSONObject().put("error", "unknown_tool").toString()
        }
    }

    private fun addTrace(trace: MutableList<QizhiEvidenceEntry>, title: String, detail: String) {
        if (trace.none { it.title == title }) trace += QizhiEvidenceEntry(title, detail)
    }

    private fun liveLabel(call: ChatToolCall): String {
        val args = runCatching { JSONObject(call.arguments.ifBlank { "{}" }) }.getOrNull()
        return when (call.name) {
            "read_help_topic" -> {
                val id = args?.optString("topic_id").orEmpty().trim().lowercase()
                QizhiManual.find(id)?.let { "翻看使用指南 · ${it.title}" } ?: "翻看使用指南"
            }
            "read_health_report" -> "查看软件状态"
            "read_recent_diagnostics" -> "查看最近诊断"
            "read_recent_turns" -> {
                val limit = (args?.optInt("limit", 2) ?: 2).coerceIn(1, 3)
                "核对最近 $limit 轮记录"
            }
            else -> "只读查询"
        }
    }

    private fun capResult(raw: String, usedTokens: Int, remainingInBatch: Int, budget: Int): String {
        val remaining = (budget - usedTokens).coerceAtLeast(0)
        if (remaining <= 0) return "{}"
        if (raw.isBlank()) return "{}"
        val others = (remainingInBatch - 1).coerceAtLeast(0)
        val reserveForRest = if (others == 0) 0 else minOf(remaining / 2, 400 * others)
        val spendable = (remaining - reserveForRest).coerceAtLeast(1)
        if (estimateToolTokens(raw) <= spendable) return raw
        val note = "…[工具结果已截断：超出 $budget token 预算]"
        if (spendable <= estimateToolTokens(note)) return "{}"
        var low = 0
        var high = raw.length
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            val candidate = raw.substring(0, mid) + note
            if (estimateToolTokens(candidate) <= spendable) low = mid else high = mid - 1
        }
        var cut = low
        if (cut > 0 && raw[cut - 1].isHighSurrogate()) cut--
        return if (cut <= 0) "{}" else raw.substring(0, cut) + note
    }

    private companion object {
        const val TOOL_LIMIT_RECEIPT = "{\"error\":\"tool_limit\"}"
        const val BUDGET_EXHAUSTED_RECEIPT = "{\"error\":\"budget_exhausted\"}"
    }
}
