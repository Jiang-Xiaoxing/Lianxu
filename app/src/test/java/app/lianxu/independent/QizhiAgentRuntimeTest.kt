package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

class QizhiAgentRuntimeTest {
    private val config = ModelConfig("qizhi", "合成栖枝", "custom", "https://example.invalid/v1", "synthetic-model", 64000, 4096)
    private val credential = ModelCredential(config, "synthetic-secret-key", "stamp")
    private val fakeHealth = QizhiHealthReport(
        readiness = QizhiReadiness.READY, configCount = 1, chatCapableCount = 1, embeddingCount = 0,
        chatPurposeSelected = true, chatKeyPresent = true, vaultReadError = false, purposes = emptyMap(),
        protocols = listOf("OPENAI_CHAT"), thinkingModes = listOf("跟随模型默认"),
        background = BackgroundAccessState(notificationsEnabled = true, chatChannelBlocked = false),
        messageChannelBlocked = false, roles = 1, activeMemories = 2, indexedVectors = 0,
        memoryRecall = true, immediateWrite = false, searchEnabled = false, readEnabled = false, browserEnabled = false,
        voiceConfigured = false, bilibiliLoggedIn = false, recentErrors = emptyMap(), processExits = emptyMap(),
        items = emptyList(), warningCount = 0,
    )

    private class FakeSource(private val longResult: String? = null) : QizhiToolSource {
        val calls = mutableListOf<String>()
        val searchQueries = mutableListOf<String>()
        val readUrls = mutableListOf<String>()
        var verifyResult = true
        var verifyCalls = 0
        var resetCalls = 0
        var web = QizhiWebTools()
        var searchOutcome: suspend (String, String) -> QizhiWebOutcome = { _, _ -> QizhiWebOutcome.Success(emptyList()) }
        var readOutcome: suspend (String, String) -> QizhiWebOutcome = { _, _ -> QizhiWebOutcome.Success(emptyList()) }
        override fun resetReadSnapshots() { resetCalls++ }
        override suspend fun verifyReadSnapshots(): Boolean { verifyCalls++; return verifyResult }
        override suspend fun readHelpTopic(topicId: String): String {
            calls += "help:$topicId"
            return QizhiManual.read(topicId) ?: """{"error":"unknown_topic"}"""
        }
        override suspend fun readHealthReport(): String {
            calls += "health"
            return """{"readiness":"READY","roles":1}"""
        }
        override suspend fun readRecentDiagnostics(limit: Int): String {
            calls += "diagnostics:$limit"
            return longResult ?: """{"items":[]}"""
        }
        override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String {
            calls += "turns:${roleQuery ?: "*"}:$limit"
            return """{"status":"ok","turns":[]}"""
        }
        override suspend fun webTools(): QizhiWebTools = web
        override suspend fun webSearch(query: String, revision: String): QizhiWebOutcome {
            calls += "web_search:$revision"
            searchQueries += query
            return searchOutcome(query, revision)
        }
        override suspend fun readPublicPage(url: String, revision: String): QizhiWebOutcome {
            calls += "web_read:$revision"
            readUrls += url
            return readOutcome(url, revision)
        }
    }

    private class ScriptedClient(private val answers: MutableList<TextChatResult>) : TextChatClient {
        val requests = mutableListOf<TextChatRequest>()
        val configs = mutableListOf<ModelConfig>()
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
            configs += config
            requests += request
            if (answers.isEmpty()) return TextChatResult.Failure(ChatFailure.SERVER)
            return answers.removeAt(0)
        }
    }

    private fun call(name: String, args: String = "{}") = ChatToolCall("call-$name", name, args)

    private fun searchEvidence(url: String, text: String = "公开摘要", title: String = "公开文档") =
        ResearchEvidence(title, url, ("搜索结果：$text").take(1200), body = text.take(40000), layer = "搜索结果")

    private fun pageEvidence(url: String, text: String = "网页正文内容", title: String = "公开页面") =
        ResearchEvidence(title, url, ("网页正文：${text.take(1100)}").take(1200), body = text.take(40000), layer = "网页正文")

    @Test fun toolLoopKeepsReadOnlyToolsStableConversationAndWhitelistedActions() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查一下。", listOf(
                call("read_health_report"),
                call("read_help_topic", """{"topic_id":"thinking-display"}"""),
            )),
            TextChatResult.Success("已核对你的状态。\n[actions:open_thinking_display,evil,open_guide]", emptyList()),
        ))
        val source = FakeSource()
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "思考怎么显示？", QizhiStyle.GENTLE)
        assertFalse(reply.failed)
        assertEquals(2, reply.modelRequests)
        assertEquals(2, reply.toolCalls)
        assertEquals(setOf(QizhiAction.OPEN_THINKING_DISPLAY), reply.actions.toSet())
        assertEquals(listOf("health", "help:thinking-display"), source.calls)
        assertTrue(reply.evidence.any { it.title == "已查状态自检" })
        assertTrue(reply.evidence.any { it.title == "已读使用指南 · 思考显示" })
        assertTrue(reply.text.startsWith("已核对你的状态。"))
        assertFalse("[actions:" in reply.text)
        assertEquals(2, client.requests.size)
        assertEquals(1, client.requests.map { it.conversationId }.distinct().size)
        assertTrue(client.requests.all { it.omitPayloadLogs })
        assertTrue(client.requests.all { toolNameOf(it.tools[0]) == "read_help_topic" })
        assertEquals(setOf("read_help_topic", "read_health_report", "read_recent_diagnostics", "read_recent_turns"),
            client.requests.first().tools.map { toolNameOf(it) }.toSet())
        val toolMessages = client.requests.last().messages.filter { it.role == "tool" }
        assertEquals(2, toolMessages.size)
        assertEquals(setOf("call-read_health_report", "call-read_help_topic"), toolMessages.map { it.toolCallId }.toSet())
        val oldId = runtime.conversationId
        runtime.newConversation()
        assertNotEquals(oldId, runtime.conversationId)
    }

    @Test fun hardLimitsStopAtThreeRequestsAndFourToolCallsWithoutAutomaticRetry() = runBlocking {
        val answers = MutableList<TextChatResult>(10) {
            TextChatResult.Success("", (1..2).map { index -> call("read_health_report", "{}") })
        }
        val client = ScriptedClient(answers)
        val source = FakeSource()
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "一直查", QizhiStyle.CRISP)
        assertEquals(3, reply.modelRequests)
        assertEquals(3, client.requests.size)
        assertTrue(reply.toolCalls <= 4)
        assertTrue(source.calls.size <= 4)
        assertTrue("last allowed request must close tools", client.requests.last().tools.isEmpty())
    }

    @Test fun budgetExhaustionClosesToolsAndFinishesWithPlainText() = runBlocking {
        val longChinese = "汉".repeat(5000)
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查诊断。", listOf(
                call("read_recent_diagnostics", """{"limit":30}"""),
                call("read_recent_diagnostics", """{"limit":30}"""),
            )),
            TextChatResult.Success("预算用完了，结论如上。", emptyList()),
            TextChatResult.Success("SHOULD_NOT_REACH_THIRD", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(longResult = longChinese), toolTokenBudget = 3000)
        val reply = runtime.ask(emptyList(), "查诊断", QizhiStyle.CRISP)
        assertEquals("预算用完了，结论如上。", reply.text)
        assertEquals(2, client.requests.size)
        assertTrue("budget exhaustion must close tools", client.requests[1].tools.isEmpty())
        val toolMessages = client.requests[1].messages.filter { it.role == "tool" }
        assertEquals(2, toolMessages.size)
        assertTrue(toolMessages.all { it.content.isNotBlank() })
        assertTrue(toolMessages.sumOf { estimateToolTokens(it.content) } <= 3000)
        assertTrue(reply.toolTokensUsed in 1..3000)
        assertEquals(2, reply.toolCalls)
    }

    @Test fun closedToolsIgnoreUnexpectedToolCallsWithoutSendingAnotherRequest() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查诊断。", listOf(
                call("read_recent_diagnostics", """{"limit":30}"""),
                call("read_recent_diagnostics", """{"limit":30}"""),
            )),
            TextChatResult.Success("直接给结论。", listOf(call("read_health_report"))),
            TextChatResult.Success("SHOULD_NOT_REACH_THIRD", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(longResult = "汉".repeat(5000)), toolTokenBudget = 3000)
        val reply = runtime.ask(emptyList(), "查诊断", QizhiStyle.CRISP)
        assertEquals("直接给结论。", reply.text)
        assertEquals(2, client.requests.size)
        assertTrue(client.requests[1].tools.isEmpty())
        assertTrue(client.requests.flatMap { it.messages }.filter { it.role == "tool" }.all { it.content.isNotBlank() })
        assertTrue(reply.toolTokensUsed <= 3000)
    }

    @Test fun midBatchToolLimitReceiptsCountTowardBudgetAndCloseNextRequestTools() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查三轮。", (1..3).map { call("read_health_report") }),
            TextChatResult.Success("再查两轮。", listOf(call("read_health_report"), call("read_health_report"))),
            TextChatResult.Success("收尾完成。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource())
        val reply = runtime.ask(emptyList(), "查状态", QizhiStyle.GENTLE)
        assertEquals("收尾完成。", reply.text)
        assertEquals(3, client.requests.size)
        assertTrue(client.requests[2].tools.isEmpty())
        val toolMessages = client.requests[2].messages.filter { it.role == "tool" }
        assertEquals(5, toolMessages.size)
        assertTrue(toolMessages.any { it.content == """{"error":"tool_limit"}""" })
        assertTrue(toolMessages.all { it.content.isNotBlank() })
        val total = toolMessages.sumOf { estimateToolTokens(it.content) }
        assertEquals(total, reply.toolTokensUsed)
        assertTrue(total <= 3000)
        assertEquals(4, reply.toolCalls)
    }

    @Test fun tinyBudgetNeverConstructsEmptyToolMessageOrThrows() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查两项。", listOf(call("read_health_report"), call("read_health_report"))),
            TextChatResult.Success("SHOULD_NOT_REACH", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(longResult = "汉".repeat(5000)), toolTokenBudget = 1)
        val reply = runtime.ask(emptyList(), "查状态", QizhiStyle.CRISP)
        assertEquals(1, client.requests.size)
        assertTrue(reply.toolTokensUsed <= 1)
        assertTrue(reply.text.isNotBlank())
        assertTrue(reply.text.contains("上限") || reply.text.contains("说到这里"))
    }

    @Test fun credentialStampChangeBetweenHopsStopsBeforeSecondModelRequest() = runBlocking {
        val source = FakeSource()
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先核对。", listOf(call("read_recent_turns", """{"limit":1}"""))),
            TextChatResult.Success("SHOULD_NOT_BE_SENT", emptyList()),
        ))
        val credentials = listOf(
            ModelCredential(config.copy(id = "first"), "synthetic-secret-key", "stamp-first"),
            ModelCredential(config.copy(id = "second"), "synthetic-secret-key", "stamp-second"),
        )
        var credentialCalls = 0
        val runtime = QizhiAgentRuntime(client, { credentials[(credentialCalls++).coerceAtMost(1)] }, source)
        val reply = runtime.ask(emptyList(), "刚才聊了什么", QizhiStyle.CRISP)
        assertTrue(reply.failed)
        assertTrue(reply.text.contains("为了保护隐私我先停下了"))
        assertEquals(1, client.requests.size)
        assertEquals(1, reply.modelRequests)
        assertEquals(1, reply.toolCalls)
        assertEquals(1, source.resetCalls)
    }

    @Test fun invalidatedReadSnapshotsAfterSecondHopBlockThirdRequest() = runBlocking {
        val source = FakeSource()
        var modelCalls = 0
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                modelCalls++
                return when (modelCalls) {
                    1 -> TextChatResult.Success("先核对。", listOf(call("read_recent_turns", """{"limit":1}""")))
                    2 -> {
                        source.verifyResult = false
                        TextChatResult.Success("再查状态。", listOf(call("read_health_report")))
                    }
                    else -> TextChatResult.Success("STALE_DATA_SENTINEL", emptyList())
                }
            }
        }
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查聊天", QizhiStyle.GENTLE)
        assertTrue(reply.failed)
        assertTrue(reply.text.contains("为了保护隐私我先停下了"))
        assertEquals(2, modelCalls)
        assertEquals(2, reply.modelRequests)
        assertTrue(source.verifyCalls >= 2)
        assertFalse("STALE_DATA_SENTINEL" in reply.text)
    }

    @Test fun invalidatedReadSnapshotsImmediatelyAfterReadStopSecondRequest() = runBlocking {
        val source = FakeSource().apply { verifyResult = false }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先核对。", listOf(call("read_recent_turns", """{"limit":1}"""))),
            TextChatResult.Success("SHOULD_NOT_BE_SENT", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查聊天", QizhiStyle.GENTLE)
        assertTrue(reply.failed)
        assertTrue(reply.text.contains("为了保护隐私我先停下了"))
        assertEquals(1, client.requests.size)
        assertEquals(1, source.verifyCalls)
    }

    @Test fun assistantContinuationIsPassedToNextRequestAndPreservedByAnthropicAndResponsesWires() = runBlocking {
        val anthropicContinuation = ProviderContinuation(
            """[{"type":"thinking","thinking":"private-reason","signature":"sig-raw-1"},{"type":"tool_use","id":"call-read_health_report","name":"read_health_report","input":{}}]""",
        )
        val responsesContinuation = ProviderContinuation(
            """[{"type":"reasoning","id":"rs_1","encrypted_content":"enc-raw-1","summary":[]},{"type":"function_call","id":"fc_1","call_id":"call-read_health_report","name":"read_health_report","arguments":"{}"}]""",
        )
        for ((protocol, continuation) in listOf(
            ChatWireProtocol.ANTHROPIC_MESSAGES to anthropicContinuation,
            ChatWireProtocol.OPENAI_RESPONSES to responsesContinuation,
        )) {
            val item = config.copy(
                id = "wire", providerId = if (protocol == ChatWireProtocol.ANTHROPIC_MESSAGES) "custom-anthropic" else "custom-responses",
                baseUrl = "https://relay.example.com",
            )
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("先查状态。", listOf(call("read_health_report")), continuation = continuation),
                TextChatResult.Success("好了。", emptyList()),
            ))
            val runtime = QizhiAgentRuntime(client, { ModelCredential(item, "synthetic-secret-key", "stamp") }, FakeSource())
            val reply = runtime.ask(emptyList(), "查状态", QizhiStyle.CRISP)
            assertEquals("好了。", reply.text)
            assertEquals(2, client.requests.size)
            val assistant = client.requests[1].messages.last { it.role == "assistant" && it.toolCalls.isNotEmpty() }
            assertTrue(assistant.continuation === continuation)
            val body = if (protocol == ChatWireProtocol.ANTHROPIC_MESSAGES) {
                AnthropicWire.body(item, client.requests[1], false)
            } else {
                ResponsesWire.body(item, client.requests[1], false)
            }.toString()
            if (protocol == ChatWireProtocol.ANTHROPIC_MESSAGES) {
                assertTrue(body.contains("\"type\":\"thinking\""))
                assertTrue(body.contains("sig-raw-1"))
                assertTrue(body.contains("\"id\":\"call-read_health_report\""))
            } else {
                assertTrue(body.contains("enc-raw-1"))
                assertTrue(body.contains("\"call_id\":\"call-read_health_report\""))
            }
        }
    }

    @Test fun failureIsReportedOnceWithNoAutomaticRetry() = runBlocking {
        val client = ScriptedClient(mutableListOf(TextChatResult.Failure(ChatFailure.SERVER)))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource())
        val reply = runtime.ask(emptyList(), "查一下", QizhiStyle.CRISP)
        assertTrue(reply.failed)
        assertEquals(1, reply.modelRequests)
        assertEquals(1, client.requests.size)
        assertTrue(reply.text.isNotBlank())
        assertTrue(reply.text.contains("稍后") || reply.text.contains("没有返回"))
    }

    @Test fun toolResultBudgetCapsCombinedOutputAndMarksTruncation() = runBlocking {
        val huge = "X".repeat(20000)
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("", listOf(
                call("read_recent_diagnostics", """{"limit":30}"""),
                call("read_recent_diagnostics", """{"limit":30}"""),
            )),
            TextChatResult.Success("看完了。", emptyList()),
        ))
        val source = FakeSource(longResult = huge)
        val runtime = QizhiAgentRuntime(client, { credential }, source, toolTokenBudget = 3000)
        val reply = runtime.ask(emptyList(), "看诊断", QizhiStyle.TSUNDERE)
        assertEquals(2, reply.toolCalls)
        assertTrue(reply.toolTokensUsed <= 3000)
        val results = client.requests.last().messages.filter { it.role == "tool" }
        assertEquals(2, results.size)
        val total = results.sumOf { estimateToolTokens(it.content) }
        assertTrue("total tokens=$total", total <= 3000)
        assertTrue(results.any { "工具结果已截断" in it.content && "3000 token" in it.content })
        assertEquals("看完了。", reply.text)
    }

    @Test fun normalMultiToolJsonFitsTokenBudgetWithoutTruncation() = runBlocking {
        val payload = "{\"items\":\"" + "a".repeat(3600) + "\"}"
        assertTrue(estimateToolTokens(payload) in 850..1000)
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("", listOf(
                call("read_recent_diagnostics", """{"limit":30}"""),
                call("read_recent_diagnostics", """{"limit":30}"""),
            )),
            TextChatResult.Success("都在这里。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(longResult = payload), toolTokenBudget = 3000)
        val reply = runtime.ask(emptyList(), "再看诊断", QizhiStyle.CRISP)
        assertEquals(2, reply.toolCalls)
        assertTrue(reply.toolTokensUsed <= 3000)
        val results = client.requests.last().messages.filter { it.role == "tool" }
        assertEquals(listOf(payload, payload), results.map { it.content })
        assertTrue(results.none { "工具结果已截断" in it.content })
    }

    @Test fun stageCallbackReportsThinkingCheckingWritingAroundToolBatch() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查状态。", listOf(call("read_health_report"))),
            TextChatResult.Success("查好了。", emptyList()),
        ))
        val stages = mutableListOf<QizhiLiveStage>()
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource())
        val reply = runtime.ask(emptyList(), "状态", QizhiStyle.GENTLE, onStage = { stages += it })
        assertEquals("查好了。", reply.text)
        assertEquals(listOf(QizhiLiveStage.THINKING, QizhiLiveStage.CHECKING, QizhiLiveStage.WRITING), stages)
        assertEquals(listOf("正在查看…", "正在核对记录…", "正在整理回复…"), stages.map { it.label })

        val plainClient = ScriptedClient(mutableListOf(TextChatResult.Success("直接回答。", emptyList())))
        val plainStages = mutableListOf<QizhiLiveStage>()
        val plainRuntime = QizhiAgentRuntime(plainClient, { credential }, FakeSource())
        assertEquals("直接回答。", plainRuntime.ask(emptyList(), "你好", QizhiStyle.CRISP, onStage = { plainStages += it }).text)
        assertEquals(listOf(QizhiLiveStage.THINKING), plainStages)
        assertTrue(plainClient.requests.single().omitPayloadLogs)
    }

    @Test fun progressCallbackReportsRunningThenDoneForEachReadOnlyTool() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查一下。", listOf(
                call("read_health_report"),
                call("read_recent_turns", """{"limit":2}"""),
            )),
            TextChatResult.Success("查完了。", emptyList()),
        ))
        val emissions = mutableListOf<List<QizhiLiveStep>>()
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource())
        val reply = runtime.ask(emptyList(), "状态", QizhiStyle.GENTLE, onProgress = { emissions += it })
        assertEquals("查完了。", reply.text)
        assertEquals(4, emissions.size)
        assertEquals(listOf(QizhiLiveStep("查看软件状态", done = false)), emissions[0])
        assertEquals(listOf(QizhiLiveStep("查看软件状态", done = true)), emissions[1])
        assertEquals(
            listOf(QizhiLiveStep("查看软件状态", done = true), QizhiLiveStep("核对最近 2 轮记录", done = false)),
            emissions[2],
        )
        assertEquals(
            listOf(QizhiLiveStep("查看软件状态", done = true), QizhiLiveStep("核对最近 2 轮记录", done = true)),
            emissions[3],
        )
    }

    @Test fun cancelledRequestPropagatesCancellationAndDiscardsLateResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource())
        val job = async { runtime.ask(emptyList(), "取消我", QizhiStyle.GENTLE) }
        started.await()
        job.cancel()
        val error = runCatching { job.await() }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(1, job.let { if (it.isCancelled) 1 else 0 })
    }

    @Test fun threeWireProtocolConfigsAreAcceptedByRuntime() = runBlocking {
        val configs = listOf(
            config.copy(id = "chat", providerId = "custom", baseUrl = "https://example.invalid/v1"),
            config.copy(id = "anth", providerId = "custom-anthropic", baseUrl = "https://relay.example.com"),
            config.copy(id = "resp", providerId = "custom-responses", baseUrl = "https://relay.example.com"),
        )
        assertEquals(listOf(ChatWireProtocol.OPENAI_CHAT, ChatWireProtocol.ANTHROPIC_MESSAGES, ChatWireProtocol.OPENAI_RESPONSES),
            configs.map(ChatWireProtocol::of))
        val replies = listOf(
            """{"choices":[{"message":{"content":"好了"},"finish_reason":"stop"}]}""",
            """{"content":[{"type":"text","text":"好了"}],"stop_reason":"end_turn"}""",
            """{"id":"resp_1","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"好了"}]}]}""",
        )
        for ((index, item) in configs.withIndex()) {
            val fakeClient = HttpsTextChatClient(HttpsConnectionFactory { url ->
                object : javax.net.ssl.HttpsURLConnection(url) {
                    override fun setRequestProperty(key: String, value: String?) {}
                    override fun getOutputStream() = java.io.ByteArrayOutputStream()
                    override fun getResponseCode() = 200
                    override fun getResponseMessage(): String? = null
                    override fun getContentType() = "application/json"
                    override fun getInputStream() = replies[index].byteInputStream()
                    override fun getErrorStream() = replies[index].byteInputStream()
                    override fun getCipherSuite() = "fixture"
                    override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
                    override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                }
            })
            val runtime = QizhiAgentRuntime(fakeClient, { ModelCredential(item, "synthetic-secret-key", "stamp") }, FakeSource())
            val reply = runtime.ask(emptyList(), "问", QizhiStyle.CRISP)
            assertEquals("好了", reply.text)
            assertFalse(reply.failed)
            assertEquals(1, reply.modelRequests)
        }
        for (item in configs) {
            val client = ScriptedClient(mutableListOf(TextChatResult.Success("好了", emptyList())))
            val runtime = QizhiAgentRuntime(client, { ModelCredential(item, "synthetic-secret-key", "stamp") }, FakeSource())
            val reply = runtime.ask(emptyList(), "问", QizhiStyle.CRISP)
            assertEquals("好了", reply.text)
            assertEquals(item, client.configs.single())
            assertTrue(client.requests.single().omitPayloadLogs)
            val tools = client.requests.single().tools.map { toolNameOf(it) }
            assertTrue(tools.all { it in setOf("read_help_topic", "read_health_report", "read_recent_diagnostics", "read_recent_turns") })
        }
    }

    @Test fun sameBatchSecondReadEpochInvalidationKeepsWholeAskInvalidated() = runBlocking {
        val source = object : QizhiToolSource {
            var reads = 0
            var verifyCalls = 0
            var epochInvalidated = false
            override fun resetReadSnapshots() { epochInvalidated = false }
            override suspend fun verifyReadSnapshots(): Boolean {
                verifyCalls++
                return !epochInvalidated
            }
            override suspend fun readHelpTopic(topicId: String): String = "{}"
            override suspend fun readHealthReport(): String = "{}"
            override suspend fun readRecentDiagnostics(limit: Int): String = """{"items":[]}"""
            override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String {
                reads++
                if (reads >= 2) epochInvalidated = true
                return if (epochInvalidated) """{"status":"epoch_changed","turns":[]}"""
                else """{"status":"ok","turns":[{"user_text":"旧对话"}]}"""
            }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先核对两轮。", listOf(
                call("read_recent_turns", """{"limit":1}"""),
                call("read_recent_turns", """{"limit":1}"""),
            )),
            TextChatResult.Success("SHOULD_NOT_BE_SENT", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查记录", QizhiStyle.CRISP)
        assertTrue(reply.failed)
        assertTrue(reply.text.contains("为了保护隐私我先停下了"))
        assertEquals(2, source.reads)
        assertEquals(1, client.requests.size)
        assertEquals(1, reply.modelRequests)
        assertTrue(source.verifyCalls >= 1)
        assertFalse(source.verifyReadSnapshots())
    }

    @Test fun terminalAnswerIsDiscardedWhenSnapshotsOrStampChangeInFlight() = runBlocking {
        for (stampSwitch in listOf(false, true)) {
            val source = object : QizhiToolSource {
                var verifyResult = true
                var verifyCalls = 0
                override fun resetReadSnapshots() { verifyResult = true }
                override suspend fun verifyReadSnapshots(): Boolean {
                    verifyCalls++
                    return verifyResult
                }
                override suspend fun readHelpTopic(topicId: String): String = "{}"
                override suspend fun readHealthReport(): String = "{}"
                override suspend fun readRecentDiagnostics(limit: Int): String = """{"items":[]}"""
                override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String =
                    """{"status":"ok","turns":[{"user_text":"旧对话"}]}"""
            }
            var currentStamp = "stamp-old"
            var modelCalls = 0
            val seenRequests = mutableListOf<TextChatRequest>()
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    seenRequests += request
                    modelCalls++
                    return if (modelCalls == 1) {
                        TextChatResult.Success("先核对。", listOf(call("read_recent_turns", """{"limit":1}""")))
                    } else {
                        if (stampSwitch) currentStamp = "stamp-new" else source.verifyResult = false
                        TextChatResult.Success("模型刚复述了旧正文 STALE_REPLY", emptyList())
                    }
                }
            }
            val runtime = QizhiAgentRuntime(
                client,
                { ModelCredential(config, "synthetic-secret-key", currentStamp) },
                source,
            )
            val reply = runtime.ask(emptyList(), "刚聊了什么", QizhiStyle.GENTLE)
            assertTrue(reply.failed)
            assertTrue(reply.text.contains("为了保护隐私我先停下了"))
            assertFalse(reply.text.contains("STALE_REPLY"))
            assertEquals(2, modelCalls)
            assertEquals(2, reply.modelRequests)
            assertEquals(2, seenRequests.size)
            assertTrue(seenRequests[1].messages.any { it.role == "tool" && "旧对话" in it.content })
            if (stampSwitch) {
                assertTrue(source.verifyCalls >= 1)
            } else {
                assertTrue(source.verifyCalls >= 2)
            }
        }
    }

    @Test fun smallContextModelAdaptsOutputLimitAndToolBudget() = runBlocking {
        val small = config.copy(id = "small-context", contextTokens = 4096, outputTokens = 4096)
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先查诊断。", listOf(
                call("read_recent_diagnostics", """{"limit":30}"""),
                call("read_recent_diagnostics", """{"limit":30}"""),
            )),
            TextChatResult.Success("小上下文收尾。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(
            client,
            { ModelCredential(small, "synthetic-secret-key", "stamp") },
            FakeSource(longResult = "汉".repeat(4000)),
            toolTokenBudget = 3000,
        )
        val reply = runtime.ask(emptyList(), "查诊断", QizhiStyle.CRISP)
        val expectedOutput = minOf(2048, 4096, (4096 / 3).coerceAtLeast(256))
        val expectedBudget = minOf(3000, (4096 - expectedOutput - 600).coerceAtLeast(300))
        assertEquals(1365, expectedOutput)
        assertEquals(2131, expectedBudget)
        assertEquals("小上下文收尾。", reply.text)
        assertEquals(2, client.requests.size)
        assertEquals(expectedOutput, client.requests[0].outputLimit)
        assertEquals(expectedOutput, client.requests[1].outputLimit)
        assertEquals(expectedBudget, reply.toolTokensUsed)
        assertTrue(client.requests[1].tools.isEmpty())
        val toolMessages = client.requests[1].messages.filter { it.role == "tool" }
        assertEquals(2, toolMessages.size)
        assertTrue(toolMessages.all { it.content.isNotBlank() })
        assertEquals(expectedBudget, toolMessages.sumOf { estimateToolTokens(it.content) })
        assertTrue(toolMessages.all { "超出 2131 token 预算" in it.content })
    }

    @Test fun missingCredentialReturnsGuideWithoutNetworkRequest() = runBlocking {
        val client = ScriptedClient(mutableListOf())
        val runtime = QizhiAgentRuntime(client, { null }, FakeSource())
        val reply = runtime.ask(emptyList(), "在吗", QizhiStyle.TSUNDERE)
        assertTrue(reply.failed)
        assertEquals(0, reply.modelRequests)
        assertTrue(QizhiAction.OPEN_MODELS in reply.actions)
        assertTrue(client.requests.isEmpty())
    }

    @Test fun privateTurnsTaintBlocksPublicWebToolsForRestOfAsk() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先核对记录，再试联网。", listOf(
                call("read_recent_turns", """{"limit":1}"""),
                call("web_search", """{"query":"公开资料"}"""),
            )),
            TextChatResult.Success("已核对。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "刚才聊了什么", QizhiStyle.GENTLE)
        assertEquals("已核对。", reply.text)
        assertTrue(reply.usedPrivateTurns)
        assertFalse(reply.failed)
        assertEquals(2, client.requests.size)
        val firstTools = client.requests[0].tools.map { toolNameOf(it) }.toSet()
        assertTrue(firstTools.containsAll(setOf("read_recent_turns", "web_search", "read_public_page")))
        val secondTools = client.requests[1].tools.map { toolNameOf(it) }.toSet()
        assertFalse("web_search" in secondTools)
        assertFalse("read_public_page" in secondTools)
        assertTrue("read_recent_turns" in secondTools)
        assertTrue(source.searchQueries.isEmpty())
        assertTrue(source.readUrls.isEmpty())
        val toolMessages = client.requests[1].messages.filter { it.role == "tool" }
        assertTrue(toolMessages.any { it.toolCallId == "call-web_search" && "taint_blocked" in it.content })
        assertTrue(toolMessages.none { it.toolCallId == "call-web_search" && "公开资料" in it.content })
    }

    @Test fun publicWebToolsTaintBlockPrivateTurnLookupForRestOfAsk() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
            searchOutcome = { _, _ -> QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/guide"))) }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先搜公开资料，再试本机记录。", listOf(
                call("web_search", """{"query":"官方文档 用法"}"""),
                call("read_recent_turns", """{"limit":1}"""),
            )),
            TextChatResult.Success("查到了。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "官网文档怎么用", QizhiStyle.CRISP)
        assertEquals("查到了。", reply.text)
        assertFalse(reply.usedPrivateTurns)
        assertEquals(listOf("官方文档 用法"), source.searchQueries)
        assertTrue(source.calls.none { it.startsWith("turns:") })
        val secondTools = client.requests[1].tools.map { toolNameOf(it) }.toSet()
        assertFalse("read_recent_turns" in secondTools)
        assertFalse("web_search" in secondTools)
        assertTrue("read_public_page" in secondTools)
        val toolMessages = client.requests[1].messages.filter { it.role == "tool" }
        assertTrue(toolMessages.any { it.toolCallId == "call-read_recent_turns" && "taint_blocked" in it.content })
    }

    @Test fun webAvailableHistoryIsSanitizedAndDropsPrivateTurnAssistantsAndPairQuestion() = runBlocking {
        val history = listOf(
            QizhiChatMessage.User(1, "SENTINEL_PRIVATE_QUESTION SESSDATA=raw_hist_secret 还有 Bearer raw_bearer_hist"),
            QizhiChatMessage.Assistant(2, "私密摘录 SENTINEL_PRIVATE_EXCERPT", usedPrivateTurns = true),
            QizhiChatMessage.User(3, "普通问题"),
            QizhiChatMessage.Assistant(4, "普通回答 api_key=raw_hist_key SENTINEL_NORMAL"),
        )
        val source = FakeSource().apply { web = QizhiWebTools(searchRevision = "rev-search", readRevision = null) }
        val client = ScriptedClient(mutableListOf(TextChatResult.Success("好了。", emptyList())))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(history, "联网怎么用", QizhiStyle.CRISP)
        assertEquals("好了。", reply.text)
        val joined = client.requests.single().messages.joinToString("\n") { it.content }
        assertFalse("SENTINEL_PRIVATE_EXCERPT" in joined)
        assertFalse("SENTINEL_PRIVATE_QUESTION" in joined)
        assertFalse("raw_hist_secret" in joined)
        assertFalse("raw_bearer_hist" in joined)
        assertFalse("raw_hist_key" in joined)
        assertTrue("SENTINEL_NORMAL" in joined)
        assertTrue("普通问题" in joined)
        assertTrue("[已脱敏]" in joined)

        val localClient = ScriptedClient(mutableListOf(TextChatResult.Success("好了。", emptyList())))
        val localRuntime = QizhiAgentRuntime(localClient, { credential }, FakeSource())
        localRuntime.ask(history, "在吗", QizhiStyle.GENTLE)
        val localJoined = localClient.requests.single().messages.joinToString("\n") { it.content }
        assertTrue("SENTINEL_PRIVATE_EXCERPT" in localJoined)
        assertTrue("SENTINEL_PRIVATE_QUESTION" in localJoined)
        assertFalse("raw_hist_secret" in localJoined)
        assertFalse("raw_hist_key" in localJoined)
    }

    @Test fun revokedWebTargetStopsBeforeNextHopAndDiscardsInFlightTerminalAnswer() = runBlocking {
        // Revocation immediately after search blocks the next model hop.
        run {
            val source = FakeSource().apply {
                web = QizhiWebTools(searchRevision = "rev-search", readRevision = null)
                searchOutcome = { _, _ ->
                    web = QizhiWebTools(searchRevision = "rev-search-2", readRevision = null)
                    QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/a")))
                }
            }
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("先查。", listOf(call("web_search", """{"query":"公开文档"}"""))),
                TextChatResult.Success("SHOULD_NOT_BE_SENT", emptyList()),
            ))
            val reply = QizhiAgentRuntime(client, { credential }, source).ask(emptyList(), "查公开文档", QizhiStyle.GENTLE)
            assertTrue(reply.failed)
            assertTrue(reply.text.contains("联网工具刚刚关闭") || reply.text.contains("停下了"))
            assertEquals(listOf(QizhiAction.OPEN_TOOLBOX), reply.actions)
            assertEquals(1, client.requests.size)
            assertEquals(1, reply.modelRequests)
        }
        // Revocation while the terminal answer is in flight discards that late answer.
        run {
            val source = FakeSource().apply {
                web = QizhiWebTools(searchRevision = "rev-search", readRevision = null)
                searchOutcome = { _, _ -> QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/a"))) }
            }
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("先查。", listOf(call("web_search", """{"query":"公开文档"}"""))),
                TextChatResult.Success("LATE_TERMINAL_ANSWER", emptyList()),
            ))
            val lateClient = object : TextChatClient {
                var calls = 0
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    calls++
                    return if (calls == 1) client.complete(config, key, request)
                    else {
                        source.web = QizhiWebTools(searchRevision = "rev-search-2", readRevision = null)
                        client.complete(config, key, request)
                    }
                }
            }
            val reply = QizhiAgentRuntime(lateClient, { credential }, source).ask(emptyList(), "查公开文档", QizhiStyle.GENTLE)
            assertTrue(reply.failed)
            assertTrue(reply.text.contains("联网工具刚刚关闭") || reply.text.contains("停下了"))
            assertFalse("LATE_TERMINAL_ANSWER" in reply.text)
            assertEquals(listOf(QizhiAction.OPEN_TOOLBOX), reply.actions)
            assertEquals(2, reply.modelRequests)
        }
    }

    @Test fun unsafeQueriesAndSensitiveWebUrlsAreBlockedBeforeOutboundCalls() = runBlocking {
        // Encoded credential query is rejected without calling the search source.
        run {
            val source = FakeSource().apply { web = QizhiWebTools(searchRevision = "rev-search", readRevision = null) }
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("先查。", listOf(call("web_search", """{"query":"QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="}"""))),
                TextChatResult.Success("完成。", emptyList()),
            ))
            val reply = QizhiAgentRuntime(client, { credential }, source).ask(emptyList(), "查一下", QizhiStyle.CRISP)
            assertEquals("完成。", reply.text)
            assertTrue(source.searchQueries.isEmpty())
            assertTrue(client.requests.last().messages.any { it.role == "tool" && "query_blocked" in it.content })
        }
        // Sensitive search-result URL is filtered and its result_id cannot be read.
        run {
            val source = FakeSource().apply {
                web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
                searchOutcome = { _, _ ->
                    QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/leak?SESSDATA=raw_secret")))
                }
            }
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("先查。", listOf(call("web_search", """{"query":"公开文档"}"""))),
                TextChatResult.Success("再读。", listOf(call("read_public_page", """{"result_id":"R1"}"""))),
                TextChatResult.Success("完成。", emptyList()),
            ))
            val reply = QizhiAgentRuntime(client, { credential }, source).ask(emptyList(), "查公开文档", QizhiStyle.CRISP)
            assertEquals("完成。", reply.text)
            assertTrue(source.readUrls.isEmpty())
            assertTrue(client.requests.last().messages.any { it.role == "tool" && "url_not_allowed" in it.content })
            assertFalse("raw_secret" in client.requests.joinToString("\n") { it.messages.joinToString("\n") { m -> m.content } })
        }
        // User-pasted sensitive HTTPS link is not accepted as an explicit read target; clean link still works.
        run {
            val source = FakeSource().apply {
                web = QizhiWebTools(searchRevision = null, readRevision = "rev-read")
                readOutcome = { url, _ -> QizhiWebOutcome.Success(listOf(pageEvidence(url))) }
            }
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("读网页。", listOf(
                    ChatToolCall("bad", "read_public_page", """{"url":"https://docs.example.com/leak?token=raw_secret"}"""),
                    ChatToolCall("good", "read_public_page", """{"url":"https://docs.example.com/ok"}"""),
                )),
                TextChatResult.Success("完成。", emptyList()),
            ))
            val question = "看看 https://docs.example.com/leak?token=raw_secret 和 https://docs.example.com/ok"
            val reply = QizhiAgentRuntime(client, { credential }, source).ask(emptyList(), question, QizhiStyle.GENTLE)
            assertEquals("完成。", reply.text)
            assertEquals(listOf("https://docs.example.com/ok"), source.readUrls)
            val tools = client.requests.last().messages.filter { it.role == "tool" }
            assertTrue(tools.any { it.toolCallId == "bad" && "url_not_allowed" in it.content })
            assertTrue(tools.any { it.toolCallId == "good" && "网页正文" in it.content })
        }
    }

    @Test fun readPublicPageAllowsExplicitUserLinkAndShowsOnlyDomainStatus() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(readRevision = "rev-read")
            readOutcome = { url, _ -> QizhiWebOutcome.Success(listOf(pageEvidence(url, "PAGE_BODY_SENTINEL 详细步骤"))) }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("读一下。", listOf(call("read_public_page", """{"url":"https://docs.example.com/guide/start"}"""))),
            TextChatResult.Success("读完了。", emptyList()),
        ))
        val steps = mutableListOf<List<QizhiLiveStep>>()
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(
            emptyList(), "看看 https://docs.example.com/guide/start。", QizhiStyle.GENTLE,
            onProgress = { steps += it },
        )
        assertEquals("读完了。", reply.text)
        assertEquals(listOf("https://docs.example.com/guide/start"), source.readUrls)
        val toolMessage = client.requests[1].messages.first { it.role == "tool" }
        assertTrue("PAGE_BODY_SENTINEL" in toolMessage.content)
        assertTrue(reply.evidence.any { it.title == "已读取网页正文" && it.detail == "来源域名：docs.example.com" })
        val evidenceText = reply.evidence.joinToString("\n") { "${it.title}|${it.detail}" }
        assertFalse("/guide/start" in evidenceText)
        assertFalse("PAGE_BODY_SENTINEL" in evidenceText)
        val labels = steps.flatten().map { it.label }.distinct()
        assertTrue(labels.any { it == "读取网页正文 · docs.example.com" })
        assertTrue(labels.none { "/guide/start" in it || "PAGE_BODY_SENTINEL" in it })
        assertTrue(client.requests.all { it.omitPayloadLogs })
    }

    @Test fun readPublicPageRejectsInventedUrlsAndResultIdsButAcceptsSearchResult() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
            searchOutcome = { _, _ ->
                QizhiWebOutcome.Success(
                    listOf(
                        searchEvidence("https://docs.example.com/a", "A 摘要"),
                        searchEvidence("https://docs.example.com/b", "B 摘要"),
                    ),
                )
            }
            readOutcome = { url, _ -> QizhiWebOutcome.Success(listOf(pageEvidence(url))) }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先搜索。", listOf(ChatToolCall("call-search", "web_search", """{"query":"官方文档"}"""))),
            TextChatResult.Success("再读几页。", listOf(
                ChatToolCall("call-invented", "read_public_page", """{"url":"https://evil.example.com/phish"}"""),
                ChatToolCall("call-r9", "read_public_page", """{"result_id":"R9"}"""),
                ChatToolCall("call-r1", "read_public_page", """{"result_id":"R1"}"""),
            )),
            TextChatResult.Success("完成。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查官方文档", QizhiStyle.CRISP)
        assertEquals("完成。", reply.text)
        assertEquals(listOf("https://docs.example.com/a"), source.readUrls)
        val toolMessages = client.requests[2].messages.filter { it.role == "tool" }
        assertTrue(toolMessages.any { it.toolCallId == "call-invented" && "url_not_allowed" in it.content })
        assertTrue(toolMessages.any { it.toolCallId == "call-r9" && "url_not_allowed" in it.content })
        assertTrue(toolMessages.any { it.toolCallId == "call-r1" && "\"domain\":\"docs.example.com\"" in it.content })
        assertTrue(reply.evidence.any { it.title == "已搜索公开资料" && it.detail.contains("docs.example.com") })
        val evidenceText = reply.evidence.joinToString("\n") { "${it.title}|${it.detail}" }
        assertFalse("evil.example.com" in evidenceText)
        assertFalse("/a" in evidenceText)
    }

    @Test fun readPublicPageAllowsExactSearchResultUrl() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
            searchOutcome = { _, _ ->
                QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/only", "唯一摘要")))
            }
            readOutcome = { url, _ -> QizhiWebOutcome.Success(listOf(pageEvidence(url, "唯一正文"))) }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先搜。", listOf(ChatToolCall("call-search", "web_search", """{"query":"官方文档"}"""))),
            TextChatResult.Success("读原页。", listOf(
                ChatToolCall("call-exact", "read_public_page", """{"url":"https://docs.example.com/only"}"""),
            )),
            TextChatResult.Success("完成。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查文档", QizhiStyle.GENTLE)
        assertEquals("完成。", reply.text)
        assertEquals(listOf("https://docs.example.com/only"), source.readUrls)
        assertTrue(reply.evidence.any { it.title == "已读取网页正文" && it.detail == "来源域名：docs.example.com" })
    }

    @Test fun webSearchRejectsRedactionMarkersPathsAndOverlongQueries() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = null)
            searchOutcome = { _, _ -> QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/a"))) }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("试搜。", listOf(
                ChatToolCall("q1", "web_search", JSONObject().put("query", "SESSDATA=raw_q_secret").toString()),
                ChatToolCall("q2", "web_search", JSONObject().put("query", "看 C:\\Users\\alice\\secret.txt").toString()),
                ChatToolCall("q3", "web_search", JSONObject().put("query", "查".repeat(121)).toString()),
                ChatToolCall("q4", "web_search", JSONObject().put("query", "合法公开词").toString()),
            )),
            TextChatResult.Success("好了。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查一下", QizhiStyle.CRISP)
        assertEquals("好了。", reply.text)
        assertEquals(listOf("合法公开词"), source.searchQueries)
        val toolMessages = client.requests.last().messages.filter { it.role == "tool" }
        assertEquals(3, toolMessages.count { "query_blocked" in it.content })
        assertEquals(1, toolMessages.count { "\"result_id\":\"R1\"" in it.content })
    }

    @Test fun webSearchAndPublicPageReadsEnforcePerAskLimits() = runBlocking {
        val searchSource = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = null)
            searchOutcome = { _, _ -> QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/a"))) }
        }
        val searchClient = ScriptedClient(mutableListOf(
            TextChatResult.Success("搜两次。", listOf(
                ChatToolCall("s1", "web_search", """{"query":"公开一"}"""),
                ChatToolCall("s2", "web_search", """{"query":"公开二"}"""),
            )),
            TextChatResult.Success("搜完。", emptyList()),
        ))
        val searchReply = QizhiAgentRuntime(searchClient, { credential }, searchSource).ask(emptyList(), "查资料", QizhiStyle.CRISP)
        assertEquals("搜完。", searchReply.text)
        assertEquals(listOf("公开一"), searchSource.searchQueries)
        assertTrue(searchClient.requests[1].messages.any { it.role == "tool" && "web_search_limit" in it.content })

        val readSource = FakeSource().apply {
            web = QizhiWebTools(readRevision = "rev-read")
            readOutcome = { url, _ -> QizhiWebOutcome.Success(listOf(pageEvidence(url))) }
        }
        val readClient = ScriptedClient(mutableListOf(
            TextChatResult.Success("读三页。", listOf(
                ChatToolCall("p1", "read_public_page", """{"url":"https://a.example.com/1"}"""),
                ChatToolCall("p2", "read_public_page", """{"url":"https://b.example.com/2"}"""),
                ChatToolCall("p3", "read_public_page", """{"url":"https://c.example.com/3"}"""),
            )),
            TextChatResult.Success("读完。", emptyList()),
        ))
        val question = "看看 https://a.example.com/1 https://b.example.com/2 https://c.example.com/3"
        val readReply = QizhiAgentRuntime(readClient, { credential }, readSource).ask(emptyList(), question, QizhiStyle.GENTLE)
        assertEquals("读完。", readReply.text)
        assertEquals(listOf("https://a.example.com/1", "https://b.example.com/2"), readSource.readUrls)
        assertTrue(readClient.requests[1].messages.any { it.role == "tool" && "web_read_limit" in it.content })
    }

    @Test fun revokedWebTargetStopsAskImmediatelyWithToolboxAction() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
            searchOutcome = { _, _ -> QizhiWebOutcome.Revoked }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先搜。", listOf(call("web_search", """{"query":"公开资料"}"""))),
            TextChatResult.Success("SHOULD_NOT_BE_SENT", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查公开资料", QizhiStyle.GENTLE)
        assertTrue(reply.failed)
        assertTrue(reply.text.contains("停下了"))
        assertEquals(listOf(QizhiAction.OPEN_TOOLBOX), reply.actions)
        assertEquals(1, client.requests.size)
        assertEquals(1, reply.modelRequests)
        assertTrue(source.searchQueries.isNotEmpty())
        assertFalse("SHOULD_NOT_BE_SENT" in reply.text)
    }

    @Test fun webToolsTriggerRelaxedBudgetAndFourRequestCeiling() = runBlocking {
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
            searchOutcome = { _, _ ->
                QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/a", "汉".repeat(3000))))
            }
            readOutcome = { url, _ ->
                QizhiWebOutcome.Success(listOf(pageEvidence(url, "汉".repeat(5000))))
            }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先搜索。", listOf(ChatToolCall("call-search", "web_search", """{"query":"官方文档"}"""))),
            TextChatResult.Success("再读正文并看状态。", listOf(
                ChatToolCall("call-read", "read_public_page", """{"result_id":"R1"}"""),
                ChatToolCall("call-health-1", "read_health_report", "{}"),
            )),
            TextChatResult.Success("再查一次状态。", listOf(ChatToolCall("call-health-2", "read_health_report", "{}"))),
            TextChatResult.Success("收尾。", emptyList()),
            TextChatResult.Success("SHOULD_NOT_REACH_FIFTH", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, source)
        val reply = runtime.ask(emptyList(), "查官方文档", QizhiStyle.CRISP)
        assertEquals("收尾。", reply.text)
        assertEquals(4, client.requests.size)
        assertEquals(4, reply.toolCalls)
        assertTrue(reply.toolTokensUsed <= 4500)
        val toolMessages = client.requests.flatMap { it.messages }.filter { it.role == "tool" }.distinctBy { it.toolCallId }
        assertEquals(4, toolMessages.size)
        assertTrue(toolMessages.sumOf { estimateToolTokens(it.content) } <= 4500)
        assertTrue(toolMessages.any { "超出 4500 token 预算" in it.content })
        assertTrue(client.requests.all { it.omitPayloadLogs })
        assertEquals(emptyList<String>(), client.requests.last().tools.map { toolNameOf(it) })
        val secondTools = client.requests[1].tools.map { toolNameOf(it) }.toSet()
        assertTrue("read_public_page" in secondTools)
        assertFalse("web_search" in secondTools)
        assertFalse("read_recent_turns" in secondTools)
    }

    @Test fun webAvailabilityAloneKeepsNormalThreeRequestBudgetUntilTriggered() = runBlocking {
        val source = FakeSource().apply { web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read") }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("查。", listOf(ChatToolCall("h1", "read_health_report", "{}"))),
            TextChatResult.Success("再查。", listOf(ChatToolCall("h2", "read_health_report", "{}"))),
            TextChatResult.Success("收尾。", listOf(ChatToolCall("h3", "read_health_report", "{}"))),
            TextChatResult.Success("SHOULD_NOT_BE_SENT", emptyList()),
        ))
        val reply = QizhiAgentRuntime(client, { credential }, source).ask(emptyList(), "查状态", QizhiStyle.CRISP)
        assertEquals("收尾。", reply.text)
        assertEquals(3, client.requests.size)
        assertEquals(3, reply.modelRequests)
        assertEquals(emptyList<String>(), client.requests.last().tools.map { toolNameOf(it) })
        assertTrue(reply.toolTokensUsed <= 3000)
    }

    @Test fun smallContextWebBudgetStillAdaptsBelow4500() = runBlocking {
        val small = config.copy(id = "small-web", contextTokens = 4096, outputTokens = 4096)
        val source = FakeSource().apply {
            web = QizhiWebTools(searchRevision = "rev-search", readRevision = "rev-read")
            searchOutcome = { _, _ ->
                QizhiWebOutcome.Success(
                    (1..5).map { index ->
                        searchEvidence("https://docs.example.com/$index", "汉".repeat(600), "文档$index")
                    },
                )
            }
        }
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success("先搜。", listOf(ChatToolCall("call-search", "web_search", """{"query":"公开"}"""))),
            TextChatResult.Success("收尾。", emptyList()),
        ))
        val runtime = QizhiAgentRuntime(client, { ModelCredential(small, "synthetic-secret-key", "stamp") }, source)
        val reply = runtime.ask(emptyList(), "查公开资料", QizhiStyle.CRISP)
        val expectedOutput = minOf(2048, 4096, (4096 / 3).coerceAtLeast(256))
        val expectedBudget = minOf(4500, (4096 - expectedOutput - 600).coerceAtLeast(300))
        assertEquals(2131, expectedBudget)
        assertEquals(expectedOutput, client.requests[0].outputLimit)
        assertEquals("收尾。", reply.text)
        assertEquals(2, client.requests.size)
        val toolMessage = client.requests[1].messages.first { it.role == "tool" }
        val toolTokens = estimateToolTokens(toolMessage.content)
        assertEquals(toolTokens, reply.toolTokensUsed)
        assertTrue(toolTokens <= expectedBudget)
        assertTrue(toolTokens > 1800)
        assertTrue("超出 2131 token 预算" in toolMessage.content)
    }

    @Test fun markdownBoldMarkersAreCleanedWithoutTouchingSingleStarsOrOrnaments() = runBlocking {
        val client = ScriptedClient(mutableListOf(
            TextChatResult.Success(
                "**先看结论**：单星号 *保留*，装饰 ✦ 栖枝 ✦，空 **** 与 ** 空格 ** 保持。\n[actions:open_guide]",
                emptyList(),
            ),
        ))
        val runtime = QizhiAgentRuntime(client, { credential }, FakeSource())
        val reply = runtime.ask(emptyList(), "你好", QizhiStyle.GENTLE)
        assertEquals("先看结论：单星号 *保留*，装饰 ✦ 栖枝 ✦，空 **** 与 ** 空格 ** 保持。", reply.text)
        assertEquals(emptyList<QizhiAction>(), reply.actions)
        assertEquals("重点内容", QizhiPrompt.cleanBoldMarkers("**重点内容**"))
        assertEquals("这是 加粗 和 另一处", QizhiPrompt.cleanBoldMarkers("这是 **加粗** 和 **另一处**"))
        assertEquals("*斜体* 和 2 * 3 与 ✦ 星 ✦", QizhiPrompt.cleanBoldMarkers("*斜体* 和 2 * 3 与 ✦ 星 ✦"))
        assertEquals("****", QizhiPrompt.cleanBoldMarkers("****"))
    }

    @Test fun screenshotOnlySendUsesAllThreeWireEncodersAndKeepsImageBytesOutOfPayloadLogs() = runBlocking {
        val bytes = byteArrayOf(1, 2, 3, 4, 5)
        val file = File.createTempFile("qizhi-vision-", ".jpg")
        try {
            file.writeBytes(bytes)
            val image = QizhiDraftImage(file, "image/jpeg", 320, 240)
            val client = ScriptedClient(mutableListOf(TextChatResult.Success("看到报错提示了。")))
            val reply = QizhiAgentRuntime(client, { credential }, FakeSource()).ask(emptyList(), "", QizhiStyle.CRISP, images = listOf(image))
            assertEquals("看到报错提示了。", reply.text)
            val request = client.requests.single()
            assertTrue(request.omitPayloadLogs)
            val user = request.messages.last { it.role == "user" }
            assertEquals("", user.content)
            assertEquals(1, user.images.size)
            assertEquals("image/jpeg", user.images.single().mime)
            for ((provider, marker) in listOf("custom" to "image_url", "custom-anthropic" to "image", "custom-responses" to "input_image")) {
                val config = ModelConfig("w-$provider", "协议合成", provider, "https://example.invalid/v1", "synthetic-model", 64000, 2048)
                val wireBody = ChatWire.body(config, request, false)
                assertEquals("image/jpeg", request.messages.last { it.role == "user" }.images.single().mime)
                val out = ByteArrayOutputStream()
                ChatWire.write(config, wireBody, request, out)
                val body = out.toString("UTF-8").replace("\\/", "/")
                assertTrue("$provider wire missing $marker", marker in body)
                assertTrue("$provider wire missing base64 payload", Base64.getEncoder().encodeToString(bytes) in body)
                assertTrue("$provider wire missing mime", "image/jpeg" in body)
            }
        } finally {
            file.delete()
        }
    }

    @Test fun imageCapabilityFailureFallsBackOnceToAuxiliaryVisionWhileAuthAndRateLimitDoNot() = runBlocking {
        val file = File.createTempFile("qizhi-vision-fallback-", ".jpg").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        try {
            val image = QizhiDraftImage(file, "image/jpeg", 320, 240)
            val visionConfig = ModelConfig("vision", "合成视觉", "custom", "https://example.invalid/v1", "vision-model", 64000, 2048)
            val visionCred = ModelCredential(visionConfig, "synthetic-vision-key", "vision-stamp")
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Failure(ChatFailure.REJECTED, httpStatus = 400, detail = "unsupported image content type"),
                TextChatResult.Success("截图是设置页，电池优化未关闭。"),
                TextChatResult.Success("可以到电池设置里放开限制。"),
            ))
            val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(), auxiliaryCredential = { visionCred })
            val reply = runtime.ask(emptyList(), "截图里为什么会失败", QizhiStyle.GENTLE, images = listOf(image))
            assertEquals("可以到电池设置里放开限制。", reply.text)
            assertEquals(1, client.requests.count { it.messages.first().content.contains("只读观察") })
            assertEquals(3, client.requests.size)
            assertTrue(client.requests[0].messages.last { it.role == "user" }.images.isNotEmpty())
            val visionRequest = client.requests[1]
            assertTrue(visionRequest.omitPayloadLogs)
            assertTrue(visionRequest.messages.first().content.contains("只读观察"))
            assertTrue(visionRequest.messages.last { it.role == "user" }.images.isNotEmpty())
            val retried = client.requests[2]
            assertTrue(retried.omitPayloadLogs)
            assertTrue(retried.messages.none { it.images.isNotEmpty() })
            assertTrue(retried.messages.last { it.role == "user" }.content.contains("截图是设置页"))
            assertTrue(client.requests.all { it.omitPayloadLogs })

            for (failure in listOf(
                TextChatResult.Failure(ChatFailure.UNAUTHORIZED, httpStatus = 401, detail = "invalid api key for image request"),
                TextChatResult.Failure(ChatFailure.RATE_LIMIT, httpStatus = 429, detail = "too many image requests"),
            )) {
                var never = 0
                val deniedClient = ScriptedClient(mutableListOf(failure))
                val denied = QizhiAgentRuntime(deniedClient, { credential }, FakeSource(), auxiliaryCredential = { never++; visionCred })
                    .ask(emptyList(), "看图", QizhiStyle.CRISP, images = listOf(image))
                assertTrue(denied.failed)
                assertEquals(0, never)
                assertEquals(1, deniedClient.requests.size)
                assertTrue(deniedClient.requests.single().messages.last { it.role == "user" }.images.isNotEmpty())
            }
        } finally {
            file.delete()
        }
    }

    @Test fun auxiliaryVisionSwitchRoutesBeforeDirectChatAndOldImageTurnsAreStrippedWhenWebIsAvailable() = runBlocking {
        val file = File.createTempFile("qizhi-vision-aux-", ".jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        try {
            val image = QizhiDraftImage(file, "image/jpeg", 320, 240)
            val visionConfig = ModelConfig("vision", "合成视觉", "custom", "https://example.invalid/v1", "vision-model", 64000, 2048)
            val visionCred = ModelCredential(visionConfig, "synthetic-vision-key", "vision-stamp")
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("画面是报错弹窗，提示配置超时。"),
                TextChatResult.Success("这是连接超时，可以检查服务地址。"),
            ))
            val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(),
                auxiliaryVisionEnabled = { true }, auxiliaryCredential = { visionCred })
            val reply = runtime.ask(emptyList(), "这是什么报错", QizhiStyle.CRISP, images = listOf(image))
            assertEquals("这是连接超时，可以检查服务地址。", reply.text)
            assertEquals(2, client.requests.size)
            assertTrue(client.requests[0].messages.first().content.contains("只读观察"))
            assertTrue(client.requests[0].messages.last { it.role == "user" }.images.isNotEmpty())
            assertTrue(client.requests[1].messages.none { it.images.isNotEmpty() })
            assertTrue(client.requests[1].messages.last { it.role == "user" }.content.contains("画面是报错弹窗"))
            assertTrue(client.requests.all { it.omitPayloadLogs })
        } finally {
            file.delete()
        }
        val source = FakeSource().apply { web = QizhiWebTools(searchRevision = "rev-s", readRevision = "rev-r") }
        val history = listOf(
            QizhiChatMessage.User(1, "", imageCount = 1),
            QizhiChatMessage.Assistant(2, "SENTINEL_IMAGE_DERIVED_ANSWER"),
            QizhiChatMessage.User(3, "普通旧问题"),
            QizhiChatMessage.Assistant(4, "普通旧回答"),
        )
        val client = ScriptedClient(mutableListOf(TextChatResult.Success("好了。")))
        val reply = QizhiAgentRuntime(client, { credential }, source).ask(history, "公开联网查一下", QizhiStyle.GENTLE)
        assertEquals("好了。", reply.text)
        val joined = client.requests.single().messages.joinToString("\n") { it.content }
        assertFalse("SENTINEL_IMAGE_DERIVED_ANSWER" in joined)
        assertTrue("普通旧问题" in joined && "普通旧回答" in joined)
        assertTrue("联网可用时不能重新附带旧图片字节", client.requests.single().messages.none { it.images.isNotEmpty() })
    }

    @Test fun screenshotTurnCanStillUsePublicWebSearchAndReadOnlyWhitelistedUrls() = runBlocking {
        val file = File.createTempFile("qizhi-vision-web-", ".jpg").apply { writeBytes(byteArrayOf(7, 7, 7)) }
        try {
            val image = QizhiDraftImage(file, "image/jpeg", 320, 240)
            val source = FakeSource().apply {
                web = QizhiWebTools(searchRevision = "rev-s", readRevision = "rev-r")
                searchOutcome = { _, _ -> QizhiWebOutcome.Success(listOf(searchEvidence("https://docs.example.com/official"))) }
                readOutcome = { url, _ -> QizhiWebOutcome.Success(listOf(pageEvidence(url, "官方说明正文"))) }
            }
            val client = ScriptedClient(mutableListOf(
                TextChatResult.Success("先查公开资料。", listOf(call("web_search", """{"query":"官方 报错 解决"}"""))),
                TextChatResult.Success("再读网页。", listOf(
                    ChatToolCall("bad", "read_public_page", """{"url":"https://image-ocr.example/secret"}"""),
                    ChatToolCall("good", "read_public_page", """{"url":"https://docs.example.com/user-link"}"""),
                )),
                TextChatResult.Success("查好了。", emptyList()),
            ))
            val question = "截图里报错了，查公开资料 https://docs.example.com/user-link"
            val reply = QizhiAgentRuntime(client, { credential }, source).ask(emptyList(), question, QizhiStyle.CRISP, images = listOf(image))
            assertEquals("查好了。", reply.text)
            assertEquals(listOf("官方 报错 解决"), source.searchQueries)
            assertEquals(listOf("https://docs.example.com/user-link"), source.readUrls)
            val tools = client.requests.last().messages.filter { it.role == "tool" }
            assertTrue(tools.any { it.toolCallId == "bad" && "url_not_allowed" in it.content })
            assertTrue(tools.any { it.toolCallId == "good" && "官方说明正文" in it.content })
            assertTrue(client.requests.all { it.omitPayloadLogs })
            assertTrue("带图当轮应正常提供 web_search", client.requests.first().tools.any { toolNameOf(it) == "web_search" })
        } finally {
            file.delete()
        }
    }
}
