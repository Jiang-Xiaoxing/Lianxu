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
        var verifyResult = true
        var verifyCalls = 0
        var resetCalls = 0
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
        assertEquals(setOf(QizhiAction.OPEN_THINKING_DISPLAY, QizhiAction.OPEN_GUIDE), reply.actions.toSet())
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
        val reply = runtime.ask(emptyList(), "状态", QizhiStyle.GENTLE) { emissions += it }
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
}
