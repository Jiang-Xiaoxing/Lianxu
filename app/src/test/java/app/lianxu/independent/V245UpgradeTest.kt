package app.lianxu.independent

import com.google.gson.Gson
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class V245UpgradeTest {
    private val friend = Friend("role-245", "晚星", "合成伙伴角色")
    private val persona = UserPersona(name = "阿禾", address = "阿禾")
    private val now = Instant.parse("2026-12-29T12:00:00Z")
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun summaryCompletionTrackerNeverCelebratesHiddenOrMismatchedRuns() {
        val tracker = SummaryCompletionTracker()
        // Hidden alone never celebrates.
        assertNull(tracker.update(ChatSummaryGuard.State.Hidden, null, MemorySummaryGuard.CompletedNotice("r1", 10L)))
        // Observing Running(r1) then Hidden without matching notice never celebrates.
        assertNull(tracker.update(ChatSummaryGuard.State.Running, "r1", null))
        assertNull(tracker.update(ChatSummaryGuard.State.Hidden, null, null))
        // Mismatched runId after Hidden never celebrates.
        assertNull(tracker.update(ChatSummaryGuard.State.Hidden, null, MemorySummaryGuard.CompletedNotice("r1", 20L)))
        // Observing Running(r2) then Warning (partial pause/failure) clears without celebrating.
        assertNull(tracker.update(ChatSummaryGuard.State.Running, "r2", null))
        assertNull(tracker.update(ChatSummaryGuard.State.Warning, null, MemorySummaryGuard.CompletedNotice("r2", 30L)))
        // Observing Running(r3) then wrong completion notice does not celebrate.
        assertNull(tracker.update(ChatSummaryGuard.State.Running, "r3", null))
        assertNull(tracker.update(ChatSummaryGuard.State.Hidden, null, MemorySummaryGuard.CompletedNotice("other", 40L)))
        // Observing Running(r4) then exact matching completion celebrates once.
        assertNull(tracker.update(ChatSummaryGuard.State.Running, "r4", null))
        val matched = tracker.update(ChatSummaryGuard.State.Hidden, null, MemorySummaryGuard.CompletedNotice("r4", 50L))
        assertEquals("r4", matched?.runId)
        assertNull(tracker.update(ChatSummaryGuard.State.Hidden, null, MemorySummaryGuard.CompletedNotice("r4", 50L)))
    }

    @Test fun reviewBatchStreamsOverridesStreamCompleteSetsTimeoutsAndPacksPerItem() = runBlocking {
        val cfg = ModelConfig("rev-1", "回顾", "custom", "https://example.invalid/v1", "test-rev", 2500, 300)
        val src = SourceRef(friend.id, 11L, 1L)
        val turn = ChatTurn("t11", friend.id, 11L, 12L, TurnState.COMPLETED, 1, cfg.id, null)
        val item = ReplyAccountingQueue.Item(turn, src, "我最近晚上爱喝热姜茶", "听着暖暖的", 1_000L, "COMPLETED")
        val batch = ReplyAccountingQueue.Batch("b-1", emptyList(), segmentId = "seg-1", usedSlots = emptySet())
        val thoughts = listOf(
            InnerEvent("ev-far", "s0", 1, "thought", "care", "create", null, null, "model", null, "记得买猫粮和猫砂", 900L, 900L),
            InnerEvent("ev-hit", "s0", 2, "thought", "spark", "create", null, null, "model", null, "对方晚上爱喝热姜茶", 910L, 910L),
        )
        // Generate 20 learning items (more than old takeLast(16)); make an early one strongly relevant!
        val learnItems = (1..20).map { idx ->
            val relevant = idx == 2
            RoleLearningState(
                id = "learn-$idx",
                kind = "habit",
                scope = if (relevant) "饮品" else "无关$idx",
                content = if (relevant) "晚上爱喝热姜茶暖身" else "随机填充习惯条目${"甲".repeat(25)}-$idx",
                state = if (idx == 2) "candidate" else "developing",
                source = SourceRef(friend.id, idx.toLong(), 1L),
                evidenceDays = if (idx == 2) setOf("2026-12-29") else setOf("2026-12-28", "2026-12-29"),
            )
        }
        var capturedReq: TextChatRequest? = null
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                error("review must use streamEvents")

            override suspend fun streamEvents(
                config: ModelConfig,
                key: String,
                request: TextChatRequest,
                onEvent: suspend (TextStreamEvent) -> Unit,
            ): TextChatResult {
                capturedReq = request
                val json = """{"records":[{"source":1,"record":{"learning":{"id":"learn-2","kind":"habit","scope":"饮品","content":"晚上爱喝热姜茶暖身","phase":"revise","quote":"我最近晚上爱喝热姜茶","basis":"confirm"}}}],"events":[{"kind":"care","op":"promote","target":1,"line":"惦记着热姜茶","evidence":[{"source":1,"quote":"热姜茶"}]},{"kind":"atmosphere","op":"set","tone":"calm","line":"心里觉得暖暖的","evidence":[{"source":1,"quote":"热姜茶"}]}]}"""
                onEvent(TextStreamEvent.Content(json.take(json.length / 2)))
                onEvent(TextStreamEvent.Content(json.drop(json.length / 2)))
                // Simulate HttpsTextChatClient legacy "stream-complete" sentinel: accumulated content must override it!
                return TextChatResult.Success("stream-complete")
            }
        }
        val result = ReviewBatchModel.run(
            client, cfg, "sk-synth", batch, listOf(item), thoughts, learnItems, "合成角色设定", 2_000L, { true },
        )
        val req = requireNotNull(capturedReq)
        assertEquals(ReviewBatchModel.STREAM_TOTAL_TIMEOUT_MS, req.timeoutMillis)
        assertEquals(ReviewBatchModel.STREAM_IDLE_TIMEOUT_MS, req.streamIdleTimeoutMillis)
        assertTrue(req.jsonObject)
        val guide = req.messages.first().content
        assertFalse("Prompt must drop gentle off-ramp wording", "不必硬凑" in guide)
        assertTrue("Prompt should list atmosphere tone options", "MISSING/HAPPY/CALM/HURT/ANGRY/KNOT" in guide)
        val notes = req.messages[1].content
        assertTrue("Highly relevant early item (learn-2) must be packed", "learn-2" in notes)
        assertTrue("Learning notes must carry stage label", "观察中" in notes && "阶段" in notes)
        assertTrue("Relevant spark thought must be packed as target 1", "热姜茶" in notes)
        assertNotNull(result.records[11L])
        val promoted = result.events.single { it.kind == "thought" }
        assertEquals("care", promoted.topic)
        assertEquals("promote", promoted.op)
        assertEquals("ev-hit", promoted.previous)
        assertEquals("CALM", result.events.single { it.kind == "atmosphere" }.tone)
    }

    @Test fun reviewBatchAliasNormalizationOnlyAppliesToCreateAndTopiclessPromote() {
        val src = SourceRef(friend.id, 1L, 1L)
        val turn = ChatTurn("t1", friend.id, 1L, 2L, TurnState.COMPLETED, 1, "c", null)
        val item = ReplyAccountingQueue.Item(turn, src, "明天记得带伞", "好", 100L, "COMPLETED")
        val batch = ReplyAccountingQueue.Batch("b", emptyList(), segmentId = "seg", usedSlots = emptySet())
        val spark = InnerEvent("sp", "s0", 1, "thought", "spark", "create", null, null, "model", null, "记得带伞", 50L, 50L)

        val created = ReviewBatchModel.parse(
            """{"records":[{"source":1,"record":null}],"events":[{"kind":"promise","op":"create","line":"明天带伞","evidence":[{"source":1,"quote":"带伞"}]}]}""",
            batch, listOf(item), listOf(spark), 200L,
        )
        assertEquals("thought", created.events.single().kind)
        assertEquals("promise", created.events.single().topic)

        val rejectedUpdate = ReviewBatchModel.parse(
            """{"records":[{"source":1,"record":null}],"events":[{"kind":"care","op":"update","target":1,"line":"明天带伞","evidence":[{"source":1,"quote":"带伞"}]}]}""",
            batch, listOf(item), listOf(spark), 200L,
        )
        assertTrue("Alias normalization must not loosen update", rejectedUpdate.events.isEmpty())

        val rejectedPromoteWithTopic = ReviewBatchModel.parse(
            """{"records":[{"source":1,"record":null}],"events":[{"kind":"care","op":"promote","target":1,"topic":"knot","line":"明天带伞","evidence":[{"source":1,"quote":"带伞"}]}]}""",
            batch, listOf(item), listOf(spark), 200L,
        )
        assertTrue("Alias normalization must not override explicit topic on promote", rejectedPromoteWithTopic.events.isEmpty())
    }

    @Test fun queryCachePeekNeverCallsNetworkAndCompanionFingerprintsTrackMutations() = runBlocking {
        var calls = 0
        val client = object : MemoryEmbeddingClient {
            override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                calls++
                return texts.map { doubleArrayOf(1.0, 0.0, 0.0) }
            }
        }
        val cache = QueryEmbeddingCache()
        val cred = ModelCredential(ModelConfig("e", "emb", "custom", "https://example.invalid/v1", "emb-1", 8192, 512), "sk", "stamp-1")
        assertNull(cache.peek("stamp-1", "测试问题"))
        assertEquals(0, calls)
        val vec = cache.vector(cred, "测试问题", 1000, client)
        assertEquals(1, calls)
        assertArrayEquals(vec, cache.peek("stamp-1", "测试问题"), 1e-9)
        assertNull(cache.peek("stamp-2", "测试问题"))
        assertEquals(1, calls)

        val l1 = RoleLearningState("l1", "habit", "饮品", "爱喝热茶", "developing", SourceRef(friend.id, 1L, 1L), version = 1, supportingResults = setOf(10L))
        val l2 = l1.copy(supportingResults = setOf(10L, 11L))
        assertNotEquals(CompanionSemanticVectors.learningFingerprint(l1), CompanionSemanticVectors.learningFingerprint(l2))
        val e1 = InnerEvent("e1", "s", 1, "thought", "care", "create", null, null, "model", null, "想关心她", 1L, 1L, listOf(InnerEvidence(SourceRef(friend.id, 1L, 1L), "h1")))
        val e2 = e1.copy(evidence = listOf(InnerEvidence(SourceRef(friend.id, 1L, 1L), "h2")))
        assertNotEquals(CompanionSemanticVectors.thoughtFingerprint(e1), CompanionSemanticVectors.thoughtFingerprint(e2))
        assertTrue(CompanionSemanticVectors.itemKey(friend.id, "L", "l1").startsWith(CompanionSemanticVectors.PREFIX))
    }

    @Test fun softImpressionsStayOutOfEligibleLearningAndNeverCrowdItOut() {
        val eligible = RoleLearningState(
            "el-1", "habit", "沟通", "喜欢简洁回复", "active",
            SourceRef(friend.id, 1L, 1L), evidenceDays = setOf("2026-12-28", "2026-12-29"),
        )
        val softItems = (1..5).map { idx ->
            RoleLearningState(
                "soft-$idx", "interest", "爱好", "最近喜欢雨夜散步聊咖啡第${idx}条", "candidate",
                SourceRef(friend.id, (idx + 10).toLong(), 1L), evidenceDays = setOf("2026-12-29"),
            )
        }
        val current = SourceRef(friend.id, 99L, 1L)
        val ctx = RoleContext(
            role = friend.id,
            current = current,
            knownSources = (listOf(eligible) + softItems).associate { it.source.turnId to it.source } + (current.turnId to current),
            entries = emptyList(),
            actions = emptyList(),
            learning = listOf(eligible) + softItems,
            facts = emptyList(),
        )
        val sem = softItems.associate { it.id to 0.9 }
        val viewNoSoft = AdaptiveContext.roleView(ctx, "雨夜咖啡", 2000, learningSemantic = sem, includeSoftImpressions = false)
        assertEquals(listOf("el-1"), viewNoSoft.learning.map { it.id })
        assertTrue(viewNoSoft.softImpressions.isEmpty())

        val viewWithSoft = AdaptiveContext.roleView(ctx, "雨夜咖啡", 2000, learningSemantic = sem, includeSoftImpressions = true)
        assertEquals(listOf("el-1"), viewWithSoft.learning.map { it.id })
        assertEquals(3, viewWithSoft.softImpressions.size)
        assertTrue(viewWithSoft.softImpressions.none { it.eligible })
    }

    @Test fun innerEventsChatReferencesUsesSemanticScoresAndZeroHitFallback() {
        val atm = InnerEvent("atm", "s", 0, "atmosphere", null, "set", null, null, "model", "CALM", "挺安心", 100L, 100L)
        val spark = InnerEvent("sp", "s", 1, "thought", "spark", "create", null, null, "model", null, "随手一念", 500L, 500L)
        val oldCare = InnerEvent("c1", "s", 2, "thought", "care", "create", null, null, "model", null, "记得带钥匙", 200L, 200L)
        val newCare = InnerEvent("c2", "s", 3, "thought", "promise", "create", null, null, "model", null, "周五去喝拿铁", 400L, 400L)
        val view = InnerView(atm, listOf(spark, oldCare, newCare), emptyList())

        val fused = InnerEvents.chatReferences(view, "无关词", 600L, semantic = mapOf("c1" to 0.85, "sp" to 0.99))
        assertEquals(listOf("atm", "c1"), fused.map { it.first.id })

        val fallback = InnerEvents.chatReferences(view, "完全没命中任何词", 600L, semantic = emptyMap())
        assertEquals(listOf("atm", "c2"), fallback.map { it.first.id })
    }

    @Test fun threeWireProtocolsKeepByteIdenticalPrefixAcrossDynamicUpdatesAndStrictOrder() {
        val history = listOf(
            Message(1, friend.id, "昨天去了书店", true, now.minusSeconds(3600).toEpochMilli()),
            Message(2, friend.id, "挑到喜欢的书了吗", false, now.minusSeconds(3540).toEpochMilli()),
        )
        val coreA = PromptReference("核心记忆", "怕冷喜欢热茶", mandatory = true, memoryId = "m-core-1", stableCore = true)
        val coreB = PromptReference("核心记忆", "家里有只橘猫", mandatory = false, memoryId = "m-core-2", stableCore = true)
        val dyn1 = listOf(coreB, coreA, PromptReference("相关回忆", "上周聊过电影", false, "m-dyn-1", related = true, priority = 0.8))
        val dyn2 = listOf(coreA, coreB, PromptReference("相关回忆", "昨天说想去海边看日出", false, "m-dyn-2", related = true, priority = 0.9))

        fun assemble(refs: List<PromptReference>, pending: List<String>, wbText: String, innerText: String, tail: String): TextChatRequest {
            val ready = CompanionPrompt.build(
                friend, RolePrompts(customTail = tail), history, "今晚聊点啥",
                references = refs, pending = pending, now = now, zone = zone, persona = persona, currentMessageId = 3L,
            ) as PromptBuild.Ready
            val withNotes = ready.request.copy(messages = ready.request.messages.toMutableList().apply {
                add(CompanionPrompt.postHistoryInsertIndex(this), WireMessage("system", "[这一轮的笔记，只给你参考]\n笔记正文", turnContext = true))
            })
            val withWb = WorldBookEngine.apply(withNotes, wbText)
            val withInner = withWb.copy(messages = withWb.messages.toMutableList().apply {
                add(CompanionPrompt.postHistoryInsertIndex(this), WireMessage("system", innerText, turnContext = true))
            })
            val withFollow = CompanionPrompt.withFollowGuide(withInner, followEnabled = true)
            return CompanionPrompt.forSend(withFollow, listOf(mapOf("type" to "function", "function" to mapOf("name" to "agent_recall_search"))))
        }

        val req1 = assemble(dyn1, listOf("待确认1"), "${WorldBookEngine.HEADER}\n旧设定", "[段后回味 · 昨天]\n想问电影", "尾1")
        val req2 = assemble(dyn2, listOf("待确认2", "待确认3"), "${WorldBookEngine.HEADER}\n新世界书设定很长", "[段后回味 · 今天]\n想问海边", "尾2")

        // Verify strict post-history order on req1:
        val histEnd = req1.messages.indexOfFirst { it.sourceMessageId == "2" }
        assertTrue(histEnd > 0)
        assertTrue("head+stableCore+followGuide stay before history", req1.messages.subList(0, histEnd).any { "怕冷喜欢热茶" in it.content })
        assertTrue(req1.messages.subList(0, histEnd).any { FollowupTail.INSTRUCTION in it.content })
        val post = req1.messages.subList(histEnd + 1, req1.messages.size - 1)
        val idxMem = post.indexOfFirst { "[你记得的相关往事]" in it.content }
        val idxCand = post.indexOfFirst { "[隐约有点印象的事" in it.content }
        val idxWb = post.indexOfFirst { it.worldBook }
        val idxNotes = post.indexOfFirst { "[这一轮的笔记" in it.content }
        val idxInner = post.indexOfFirst { "[段后回味" in it.content }
        val idxTail = post.indexOfFirst { it.tailSlot }
        assertTrue("Strict order violated: $idxMem $idxCand $idxWb $idxNotes $idxInner $idxTail",
            idxMem >= 0 && idxMem < idxCand && idxCand < idxWb && idxWb < idxNotes && idxNotes < idxInner && idxInner < idxTail)

        // OpenAI Chat wire byte-identical prefix through history:
        val oaiCfg = ModelConfig("c1", "c1", "custom", "https://example.invalid/v1", "gpt-test", 64000, 2048)
        val oai1 = ChatWire.body(oaiCfg, req1, false).getJSONArray("messages")
        val oai2 = ChatWire.body(oaiCfg, req2, false).getJSONArray("messages")
        assertEquals(oai1.getJSONObject(0).toString(), oai2.getJSONObject(0).toString())
        val oaiHistIdx = (0 until oai1.length()).first { oai1.getJSONObject(it).optString("content").contains("挑到喜欢的书了吗") }
        for (i in 0..oaiHistIdx) assertEquals(oai1.getJSONObject(i).toString(), oai2.getJSONObject(i).toString())

        // Anthropic Messages wire byte-identical system + history prefix + non-user source label:
        val antCfg = ModelConfig("c2", "c2", "anthropic", "https://api.anthropic.com", "claude-sonnet-4-6", 64000, 2048)
        val ant1 = AnthropicWire.body(antCfg, req1, false)
        val ant2 = AnthropicWire.body(antCfg, req2, false)
        assertEquals(ant1.getString("system"), ant2.getString("system"))
        val antM1 = ant1.getJSONArray("messages")
        val antM2 = ant2.getJSONArray("messages")
        assertEquals(antM1.getJSONObject(0).toString(), antM2.getJSONObject(0).toString())
        assertEquals(antM1.getJSONObject(1).toString(), antM2.getJSONObject(1).toString())
        assertTrue(antM1.toString().contains("[本轮参考资料，非对方原话]\\n[你记得的相关往事]"))
        assertFalse(antM1.toString().contains("（聊天开始）"))

        // Responses wire byte-identical instructions + history prefix + non-user source label:
        val respCfg = ModelConfig("c3", "c3", "custom-responses", "https://example.invalid/v1", "resp-test", 64000, 2048)
        val r1 = ResponsesWire.body(respCfg, req1, false)
        val r2 = ResponsesWire.body(respCfg, req2, false)
        assertEquals(r1.getString("instructions"), r2.getString("instructions"))
        val ri1 = r1.getJSONArray("input")
        val ri2 = r2.getJSONArray("input")
        assertEquals(ri1.getJSONObject(0).toString(), ri2.getJSONObject(0).toString())
        assertEquals(ri1.getJSONObject(1).toString(), ri2.getJSONObject(1).toString())
        assertTrue(ri1.toString().contains("[本轮参考资料，非对方原话]\\n[你记得的相关往事]"))
        assertFalse(ri1.toString().contains("（聊天开始）"))

        // Multi-hop + withoutTools keep exactly one copy of each post-history block:
        val hop = CompanionPrompt.forSend(
            req1.copy(messages = req1.messages + listOf(
                WireMessage("assistant", "", listOf(ChatToolCall("c1", "agent_recall_search", "{}"))),
                WireMessage("tool", "{}", toolCallId = "c1", name = "agent_recall_search"),
            )),
            emptyList(),
        )
        assertEquals(1, hop.messages.count { it.worldBook })
        assertEquals(1, hop.messages.count { it.tailSlot })
        assertEquals(1, hop.messages.count { "[你记得的相关往事]" in it.content })
        assertEquals(1, CompanionPrompt.forSend(req1, emptyList()).messages.count { it.worldBook })
    }

    private class FakeHttpsReply(url: URL, private val body: String, private val mime: String) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        val disconnected = AtomicBoolean(false)
        override fun setRequestProperty(key: String, value: String?) {}
        override fun getOutputStream(): OutputStream = sent
        override fun getResponseCode(): Int = 200
        override fun getResponseMessage(): String? = "OK"
        override fun getContentType(): String = mime
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun connect() {}
        override fun disconnect() { disconnected.set(true) }
        override fun usingProxy() = false
    }

    @Test fun p04FourConcurrentAbortedReviewStreamsReleaseSharedHttpWorkersImmediately() = runBlocking {
        val sseBody = buildString {
            repeat(10) { idx ->
                append("data: {\"choices\":[{\"delta\":{\"content\":\"chunk-$idx \"}}]}\n\n")
            }
            append("data: [DONE]\n\n")
        }
        val plainBody = """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
        val normalRequestSent = AtomicInteger(0)
        val client = HttpsTextChatClient(HttpsConnectionFactory { url ->
            if (normalRequestSent.get() > 0) FakeHttpsReply(url, plainBody, "application/json")
            else FakeHttpsReply(url, sseBody, "text/event-stream")
        })
        val cfg = ModelConfig("rev-p04", "回顾", "custom", "https://example.invalid/v1", "m", 16000, 512)
        val src = SourceRef(friend.id, 1L, 1L)
        val turn = ChatTurn("t1", friend.id, 1L, 2L, TurnState.COMPLETED, 1, cfg.id, null)
        val item = ReplyAccountingQueue.Item(turn, src, "今天有点累", "早点休息", 100L, "COMPLETED")
        val batch = ReplyAccountingQueue.Batch("b-p04", emptyList(), segmentId = "seg-p04", usedSlots = emptySet())

        withTimeout(10_000L) {
            val outcomes = coroutineScope {
                (1..4).map {
                    async(kotlinx.coroutines.Dispatchers.IO) {
                        val seen = AtomicBoolean(false)
                        try {
                            ReviewBatchModel.run(
                                client, cfg, "sk-synth", batch, listOf(item),
                                emptyList(), emptyList(), "合成角色", 200L,
                                active = { true },
                                streamAlive = { seen.compareAndSet(false, true) },
                            )
                            null
                        } catch (e: CompanionModelFailure) {
                            e.failure
                        }
                    }
                }.awaitAll()
            }
            assertEquals(listOf(ChatFailure.SOURCE_CHANGED, ChatFailure.SOURCE_CHANGED, ChatFailure.SOURCE_CHANGED, ChatFailure.SOURCE_CHANGED), outcomes)

            // Verify all 4 shared lianxu-text-http workers are immediately free for ordinary chat.
            normalRequestSent.incrementAndGet()
            val normal = client.complete(cfg, "sk-synth", TextChatRequest(listOf(WireMessage("user", "hi")), outputLimit = 64))
            assertTrue("Expected ordinary chat to succeed promptly, got $normal", normal is TextChatResult.Success && normal.text == "ok")
        }
    }
}
