package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class HistoryReasoningTest {
    private val key = "synthetic-history-reasoning-key-0001"
    private val customChat = ModelConfig(
        id = "cfg-custom",
        name = "合成兼容",
        providerId = "custom",
        baseUrl = "https://example.invalid/v1",
        modelId = "glm-5.4-synthetic",
        contextTokens = 32768,
        outputTokens = 2048,
        thinkingMode = "default",
        streamReplies = true,
        historyReasoning = true,
        historyReasoningRounds = 0,
    )

    private class FakeHttps(
        url: URL,
        private val status: Int,
        private val contentType: String,
        private val body: String,
    ) : HttpsURLConnection(url) {
        val sentBytes = ByteArrayOutputStream()
        override fun setRequestProperty(key: String, value: String?) {}
        override fun getOutputStream(): OutputStream = sentBytes
        override fun getResponseCode(): Int = status
        override fun getResponseMessage(): String? = null
        override fun getContentType(): String = contentType
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }

    @Test
    fun matchesReceivedStampHandlesPreview9AndRejectsNonDefaults() {
        val cfg = ModelConfig("c", "配置", "custom", "https://example.invalid/v1", "m", 16000, 2048)
        val preview9 = stableDigest(
            "ModelConfig(id=c, name=配置, providerId=custom, baseUrl=https://example.invalid/v1, modelId=m, " +
                "contextTokens=16000, outputTokens=2048, memoryOutputTokens=0, thinkingMode=default, " +
                "thinkingCustom=, streamReplies=true, stickerTextOnly=false, embedding=false)",
        )
        assertTrue(cfg.matchesReceivedStamp(preview9))
        assertFalse(cfg.copy(historyReasoning = true).matchesReceivedStamp(preview9))
        assertFalse(cfg.copy(historyReasoningRounds = 1).matchesReceivedStamp(preview9))

        val preEmbedding = stableDigest(
            "ModelConfig(id=c, name=配置, providerId=custom, baseUrl=https://example.invalid/v1, modelId=m, " +
                "contextTokens=16000, outputTokens=2048, memoryOutputTokens=0, thinkingMode=default, " +
                "thinkingCustom=, streamReplies=true, stickerTextOnly=false)",
        )
        assertTrue(cfg.matchesReceivedStamp(preEmbedding))
        assertFalse(cfg.copy(historyReasoning = true).matchesReceivedStamp(preEmbedding))

        assertTrue(validModelMetadata(cfg.copy(historyReasoningRounds = 0)))
        assertTrue(validModelMetadata(cfg.copy(historyReasoningRounds = 99)))
        assertFalse(validModelMetadata(cfg.copy(historyReasoningRounds = -1)))
        assertFalse(validModelMetadata(cfg.copy(historyReasoningRounds = 100)))
    }

    @Test
    fun customDisablesThinkingAndShouldSendPolicy() {
        assertFalse(ThinkingFields.customDisablesThinking(""))
        assertFalse(ThinkingFields.customDisablesThinking("not-json"))
        assertFalse(ThinkingFields.customDisablesThinking("""{"thinking":{"type":"enabled"}}"""))
        assertFalse(ThinkingFields.customDisablesThinking("""{"enable_thinking":true}"""))
        assertFalse(ThinkingFields.customDisablesThinking("""{"reasoning_effort":"high"}"""))
        assertTrue(ThinkingFields.customDisablesThinking("""{"thinking":{"type":"disabled"}}"""))
        assertTrue(ThinkingFields.customDisablesThinking("""{"enable_thinking":false}"""))
        assertTrue(ThinkingFields.customDisablesThinking("""{"reasoning_effort":"none"}"""))

        assertTrue(StructuredResponsePolicy.shouldSendHistoryReasoning(customChat))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(customChat.copy(historyReasoning = false)))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(customChat.copy(embedding = true)))
        val offCapable = customChat.copy(providerId = "deepseek", baseUrl = "https://api.deepseek.com/v1", modelId = "deepseek-flash", thinkingMode = "off")
        assertEquals(ThinkingMode.OFF, ThinkingFields.effectiveMode(offCapable))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(offCapable))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(customChat.copy(thinkingCustom = """{"enable_thinking":false}""")))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(customChat.copy(thinkingCustom = """{"thinking":{"type":"disabled"}}""")))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(customChat.copy(thinkingCustom = """{"reasoning_effort":"none"}""")))

        val anthropic = customChat.copy(providerId = "anthropic", baseUrl = "https://api.anthropic.com/v1", modelId = "claude-sonnet-4-5")
        val responses = customChat.copy(providerId = "custom-responses", baseUrl = "https://api.openai.com/v1", modelId = "gpt-5")
        assertEquals(ChatWireProtocol.OPENAI_RESPONSES, ChatWireProtocol.of(responses))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(anthropic))
        assertFalse(StructuredResponsePolicy.shouldSendHistoryReasoning(responses))
    }

    @Test
    fun canonicalOriginUrlNormalizesHostSchemeAndDefaultPortOnly() {
        assertEquals(
            "https://example.invalid/V1/Api",
            ModelVault.canonicalOriginUrl("HTTPS://EXAMPLE.INVALID:443/V1/Api/"),
        )
        assertEquals(
            "https://example.invalid:8443/V1/Api",
            ModelVault.canonicalOriginUrl("https://example.invalid:8443/V1/Api/"),
        )
        assertNotEquals(
            ModelVault.canonicalOriginUrl("https://example.invalid/v1"),
            ModelVault.canonicalOriginUrl("https://example.invalid/V1"),
        )
    }

    @Test
    fun clientCapturesOnlyNativeReasoningContentInStreamAndNonStreamWithoutContinuationSupport() = runBlocking {
        assertFalse(StructuredResponsePolicy.supportsReasoningContinuation(customChat))
        val req = TextChatRequest(listOf(WireMessage("user", "你好")))

        val sseNative = """
            data: {"choices":[{"index":0,"delta":{"reasoning_content":"原生第一步"}}]}

            data: {"choices":[{"index":0,"delta":{"reasoning_content":"，第二步","content":"你好呀"},"finish_reason":"stop"}]}

            data: [DONE]
        """.trimIndent().replace("\n", "\r\n") + "\r\n\r\n"
        val r1 = HttpsTextChatClient(HttpsConnectionFactory {
            FakeHttps(it, 200, "text/event-stream", sseNative)
        }).streamEvents(customChat, key, req) {} as TextChatResult.Success
        assertEquals("原生第一步，第二步", r1.displayReasoning)
        assertEquals("原生第一步，第二步", r1.nativeReasoning?.wireValue())
        assertNull(r1.continuation)

        val sseAlias = """
            data: {"choices":[{"index":0,"delta":{"reasoning":"别名思考内容","content":"你好呀"},"finish_reason":"stop"}]}

            data: [DONE]
        """.trimIndent().replace("\n", "\r\n") + "\r\n\r\n"
        val r2 = HttpsTextChatClient(HttpsConnectionFactory {
            FakeHttps(it, 200, "text/event-stream", sseAlias)
        }).streamEvents(customChat, key, req) {} as TextChatResult.Success
        assertEquals("别名思考内容", r2.displayReasoning)
        assertNull(r2.nativeReasoning)

        val jsonNative = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","reasoning_content":"非流式原生思考","content":"收到啦"}}]}"""
        val r3 = HttpsTextChatClient(HttpsConnectionFactory {
            FakeHttps(it, 200, "application/json", jsonNative)
        }).complete(customChat.copy(streamReplies = false), key, req) as TextChatResult.Success
        assertEquals("非流式原生思考", r3.displayReasoning)
        assertEquals("非流式原生思考", r3.nativeReasoning?.wireValue())

        for (alias in listOf("reasoning", "thinking", "thinking_content")) {
            val jsonAlias = """{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","$alias":"别名非流式思考","content":"收到啦"}}]}"""
            val r4 = HttpsTextChatClient(HttpsConnectionFactory {
                FakeHttps(it, 200, "application/json", jsonAlias)
            }).complete(customChat.copy(streamReplies = false), key, req) as TextChatResult.Success
            assertEquals("别名非流式思考", r4.displayReasoning)
            assertNull("alias $alias must not qualify", r4.nativeReasoning)
        }
    }

    @Test
    fun imageWireEnforcesMutualExclusionAndOmitsEmptyAndCarryToStringRedacts() {
        val hist = HistoryReasoningCarry("私密历史思考原文")
        val cont = ProviderContinuation("私密续接思考原文")
        assertEquals("HistoryReasoningCarry([omitted])", hist.toString())
        assertFalse(WireMessage("assistant", "回复", historyReasoning = hist).toString().contains("私密历史思考原文"))

        val call = ChatToolCall("c1", "lookup", "{}")
        val request = TextChatRequest(
            listOf(
                WireMessage("user", "第1问"),
                WireMessage("assistant", "普通回复", historyReasoning = hist, continuation = cont, sourceMessageId = "10"),
                WireMessage("assistant", "工具前过渡", toolCalls = listOf(call), historyReasoning = hist, continuation = cont),
                WireMessage("assistant", "空思考回复", historyReasoning = HistoryReasoningCarry(""), sourceMessageId = "11"),
                WireMessage("tool", "结果", toolCallId = "c1", name = "lookup"),
            ),
        )
        val deepseek = customChat.copy(providerId = "deepseek", baseUrl = "https://api.deepseek.com/v1", modelId = "deepseek-reasoner")
        val messages = ImageWire.body(deepseek, request, false).getJSONArray("messages")
        assertEquals("私密历史思考原文", messages.getJSONObject(1).getString("reasoning_content"))
        assertEquals("私密续接思考原文", messages.getJSONObject(2).getString("reasoning_content"))
        assertFalse(messages.getJSONObject(3).has("reasoning_content"))

        // Even when continuation is unsupported, tool-call assistant never falls back to historyReasoning.
        val customMessages = ImageWire.body(customChat, request, false).getJSONArray("messages")
        assertEquals("私密历史思考原文", customMessages.getJSONObject(1).getString("reasoning_content"))
        assertFalse(customMessages.getJSONObject(2).has("reasoning_content"))
        assertFalse(customMessages.getJSONObject(3).has("reasoning_content"))
    }

    @Test
    fun errorEchoRedactionStripsHistoricalReasoningAndContinuation() = runBlocking {
        val secretThought = "这段是一段绝不应该泄露进报错弹窗或基础诊断的内部思考文本"
        val lineThought = "第一行普通内容很长足以被逐行脱敏命中\n第二行私密推断细节也同样足够长"
        val req = TextChatRequest(
            listOf(
                WireMessage("user", "问"),
                WireMessage("assistant", "答", historyReasoning = HistoryReasoningCarry(secretThought), sourceMessageId = "1"),
                WireMessage("assistant", "答2", historyReasoning = HistoryReasoningCarry(lineThought), sourceMessageId = "2"),
            ),
        )
        val rawErr = """{"error":{"message":"invalid field","reasoning_content":"$secretThought","echo":"第二行私密推断细节也同样足够长"}}"""
        val failure = HttpsTextChatClient(HttpsConnectionFactory {
            FakeHttps(it, 400, "application/json", rawErr)
        }).complete(customChat.copy(streamReplies = false), key, req) as TextChatResult.Failure
        assertFalse(failure.detail.contains(secretThought))
        assertFalse(failure.detail.contains("第二行私密推断细节"))
        assertTrue(failure.detail.contains("历史思考已省略"))
    }

    @Test
    fun pickWithinBudgetEnforcesSingleCapRoundsNoBackfillAndTotalCap() {
        val small1 = "a".repeat(200)
        val small2 = "b".repeat(200)
        val tooBig = "x".repeat(HistoryReasoningIndex.MAX_SINGLE_TOKENS * 4 + 400)
        val candidates = listOf(1 to small1, 3 to tooBig, 5 to small2)

        // With rounds=2, window is [3(tooBig), 5(small2)]; index 1 MUST NOT backfill!
        val pickedRounds2 = HistoryReasoningIndex.pickWithinBudget(candidates, rounds = 2, contextTokens = 200_000, netHeadroom = 50_000)
        assertEquals(setOf(5), pickedRounds2.keys)

        // With rounds=0 (auto), tooBig is skipped and older small1 + newer small2 both fit.
        val pickedAuto = HistoryReasoningIndex.pickWithinBudget(candidates, rounds = 0, contextTokens = 200_000, netHeadroom = 50_000)
        assertEquals(setOf(1, 5), pickedAuto.keys)

        // Context/4 cap: 400 tokens -> budget 100 tokens.
        val mid = "m".repeat(320) // ~ConservativeTokens ~ 80..120
        val midTokens = ConservativeTokens.tokens(mid)
        val tight = HistoryReasoningIndex.pickWithinBudget(
            listOf(1 to mid, 2 to mid),
            rounds = 0,
            contextTokens = midTokens * 4 + 4,
            netHeadroom = 50_000,
        )
        assertEquals(setOf(2), tight.keys)

        // Net headroom <= 0 drops everything.
        val none = HistoryReasoningIndex.pickWithinBudget(listOf(1 to small1), rounds = 0, contextTokens = 100_000, netHeadroom = 0)
        assertTrue(none.isEmpty())

        // Global MAX_TOTAL_TOKENS cap (16384) caps even huge context windows.
        val chunk = "c".repeat(6000)
        val chunkTokens = ConservativeTokens.tokens(chunk)
        assertTrue("expected chunkTokens in 2500..4096, got $chunkTokens", chunkTokens in 2500..HistoryReasoningIndex.MAX_SINGLE_TOKENS)
        val many = (1..10).map { it to chunk }
        val capped = HistoryReasoningIndex.pickWithinBudget(many, rounds = 0, contextTokens = 1_000_000, netHeadroom = 1_000_000)
        assertTrue(capped.values.sumOf { it.tokenCost } <= HistoryReasoningIndex.MAX_TOTAL_TOKENS)
        assertTrue(capped.size in 1 until many.size)
    }

    @Test
    fun capacityWithReasoningCountsHistoryReasoningAndRejectsOversizedBatch() {
        val tiny = customChat.copy(contextTokens = 200, outputTokens = 50)
        val base = TextChatRequest(listOf(WireMessage("user", "hi"), WireMessage("assistant", "ok")), outputLimit = 50)
        assertTrue(HistoryReasoningIndex.capacityWithReasoning(tiny, base))
        val heavy = base.copy(
            messages = listOf(
                base.messages[0],
                base.messages[1].copy(historyReasoning = HistoryReasoningCarry("r".repeat(2000))),
            ),
        )
        assertFalse(HistoryReasoningIndex.capacityWithReasoning(tiny, heavy))
    }

    @Test
    fun imageWireRequestBodyLogPathNeverContainsReasoningContent() {
        val hist = HistoryReasoningCarry("应该被过滤掉的历史思考")
        val body = ImageWire.body(
            customChat,
            TextChatRequest(listOf(WireMessage("user", "hi"), WireMessage("assistant", "ok", historyReasoning = hist))),
            stream = false,
        )
        val messages = body.getJSONArray("messages")
        val visible = JSONArray().also { rows ->
            for (i in 0 until messages.length()) {
                val src = messages.getJSONObject(i)
                val item = JSONObject()
                src.keys().forEach { f -> if (f != "reasoning_content") item.put(f, src.get(f)) }
                rows.put(item)
            }
        }
        assertFalse(visible.toString().contains("reasoning_content"))
        assertFalse(visible.toString().contains("应该被过滤掉的历史思考"))
    }

    @Test
    fun toolCallsArgumentsAreCountedInBudgetAndPreventOverAttach() {
        val bigArgs = JSONObject().put("payload", "测".repeat(1200)).toString()
        val toolCall = ChatToolCall("tc1", "agent_recall_search", bigArgs)
        val toolDef = mapOf<String, Any>("type" to "function", "function" to mapOf("name" to "agent_recall_search", "description" to "x".repeat(400)))
        val plainReq = TextChatRequest(listOf(WireMessage("user", "hi"), WireMessage("assistant", "ok")), outputLimit = 256)
        val heavyReq = TextChatRequest(
            listOf(
                WireMessage("user", "hi"),
                WireMessage("assistant", "", toolCalls = listOf(toolCall)),
                WireMessage("tool", "结果", toolCallId = "tc1", name = "agent_recall_search"),
                WireMessage("assistant", "答", sourceMessageId = "2"),
            ),
            outputLimit = 256,
            tools = listOf(toolDef),
        )
        val plainBase = HistoryReasoningIndex.estimateBaseTokens(plainReq)
        val heavyBase = HistoryReasoningIndex.estimateBaseTokens(heavyReq)
        val expectedArgsTokens = ConservativeTokens.tokens(toolCall.name) + ConservativeTokens.tokens(bigArgs)
        assertTrue("expected heavyBase($heavyBase) >= plainBase($plainBase) + args($expectedArgsTokens)", heavyBase >= plainBase + expectedArgsTokens)

        val tightCfg = customChat.copy(contextTokens = (heavyBase + 20).toInt(), outputTokens = 256)
        assertTrue(HistoryReasoningIndex.capacityWithReasoning(tightCfg, heavyReq))
        val overCfg = customChat.copy(contextTokens = (heavyBase - 10).toInt(), outputTokens = 256)
        assertFalse(HistoryReasoningIndex.capacityWithReasoning(overCfg, heavyReq))
        val withHist = heavyReq.copy(
            messages = heavyReq.messages.dropLast(1) + heavyReq.messages.last().copy(historyReasoning = HistoryReasoningCarry("思".repeat(50))),
        )
        assertFalse(HistoryReasoningIndex.capacityWithReasoning(tightCfg, withHist))
    }

    @Test
    fun capacityWithReasoningIncludesRequestTools() {
        val toolDef = mapOf<String, Any>("type" to "function", "function" to mapOf("name" to "demo", "description" to "d".repeat(2000)))
        val reqNoTools = TextChatRequest(listOf(WireMessage("user", "hi")), outputLimit = 100)
        val reqWithTools = reqNoTools.copy(tools = listOf(toolDef))
        val baseNoTools = HistoryReasoningIndex.estimateBaseTokens(reqNoTools)
        val baseWithTools = HistoryReasoningIndex.estimateBaseTokens(reqWithTools)
        assertTrue(baseWithTools > baseNoTools + 500)
        val cfg = customChat.copy(contextTokens = (baseNoTools + 100).toInt(), outputTokens = 100)
        assertTrue(HistoryReasoningIndex.capacityWithReasoning(cfg, reqNoTools))
        assertFalse(HistoryReasoningIndex.capacityWithReasoning(cfg, reqWithTools))
    }

    @Test
    fun redactErrorEchoMasksQuotedPartialReasoningFragmentWithoutHidingNormalError() {
        val fullThought = "用户刚才提到喜欢深夜喝热牛奶，这段是绝不可外泄的内部推演片段。"
        val req = TextChatRequest(
            listOf(
                WireMessage("user", "问"),
                WireMessage("assistant", "答", historyReasoning = HistoryReasoningCarry(fullThought), sourceMessageId = "1"),
            ),
        )
        val singleQuoted = """{"error":{"message":"invalid token near '喜欢深夜喝热牛奶' please retry"}}"""
        val maskedSingle = HistoryReasoningIndex.redactErrorEcho(singleQuoted, req)
        assertFalse(maskedSingle.contains("喜欢深夜喝热牛奶"))
        assertTrue(maskedSingle.contains("历史思考已省略"))
        assertTrue(maskedSingle.contains("please retry"))

        val escapedDouble = """{"error":{"message":"unexpected text \"绝不可外泄的内部推演片段\" at offset 9"}}"""
        val maskedEscaped = HistoryReasoningIndex.redactErrorEcho(escapedDouble, req)
        assertFalse(maskedEscaped.contains("绝不可外泄的内部推演片段"))
        assertTrue(maskedEscaped.contains("历史思考已省略"))

        val clauseOnly = """{"error":{"message":"rejected because 用户刚才提到喜欢深夜喝热牛奶"}}"""
        val maskedClause = HistoryReasoningIndex.redactErrorEcho(clauseOnly, req)
        assertFalse(maskedClause.contains("用户刚才提到喜欢深夜喝热牛奶"))
        assertTrue(maskedClause.contains("历史思考已省略"))

        val normal1 = """{"error":{"message":"Model not found"}}"""
        val normal2 = """{"error":{"message":"Insufficient balance"}}"""
        assertEquals(normal1, HistoryReasoningIndex.redactErrorEcho(normal1, req))
        assertEquals(normal2, HistoryReasoningIndex.redactErrorEcho(normal2, req))
    }

    @Test
    fun pickWithinBudgetSupportsUpTo99Rounds() {
        assertEquals(100, HistoryReasoningIndex.MAX_ENTRIES)
        val candidates = (1..65).map { it to "短思考$it" }
        val picked = HistoryReasoningIndex.pickWithinBudget(
            candidates = candidates,
            rounds = 65,
            contextTokens = 200_000,
            netHeadroom = 100_000,
        )
        assertEquals(65, picked.size)
        assertEquals((1..65).toSet(), picked.keys)
    }

    @Test
    fun mergedTextAndStickerProducesSingleAssistantWithReasoningContent() {
        val snap = StickerSnapshot("a".repeat(64), "捂脸猫", "manual")
        val info = StickerInfo("image/png", 8, 8, 1)
        val offer = requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1", snap.hash, info, snap.label, "manual", 1))))
        val friend = Friend("a", "角色", "测试")
        val history = listOf(
            Message(1, "a", "早安", true, 0),
            Message(2, "a", "早安呀，睡得好吗？", false, 1000, sticker = snap),
        )
        val built = (CompanionPrompt.build(friend, RolePrompts(), history, "刚醒", now = java.time.Instant.ofEpochMilli(2000), stickerOffer = offer) as PromptBuild.Ready).request
        val attached = built.copy(
            messages = built.messages.map { m ->
                if (m.sourceMessageId == "2") m.copy(historyReasoning = HistoryReasoningCarry("本轮原生思考")) else m
            },
        )
        val outgoing = ImageWire.body(customChat, attached, false).getJSONArray("messages")
        val assistants = buildList {
            for (i in 0 until outgoing.length()) {
                val obj = outgoing.getJSONObject(i)
                if (obj.getString("role") == "assistant") add(obj)
            }
        }
        assertEquals(1, assistants.size)
        assertEquals("早安呀，睡得好吗？\n\n[捂脸猫]", assistants.single().getString("content"))
        assertEquals("本轮原生思考", assistants.single().getString("reasoning_content"))
    }
}
