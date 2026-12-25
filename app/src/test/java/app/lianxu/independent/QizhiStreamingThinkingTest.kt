package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QizhiStreamingThinkingTest {
    private val streamConfig = ModelConfig(
        "qizhi-stream", "合成流式栖枝", "custom",
        "https://example.invalid/v1", "synthetic-model", 64000, 4096, streamReplies = true,
    )
    private val nonStreamConfig = streamConfig.copy(id = "qizhi-plain", streamReplies = false)

    private class FakeSource : QizhiToolSource {
        var verifyResult = true
        var web = QizhiWebTools()
        var searchOutcome: suspend (String, String) -> QizhiWebOutcome = { _, _ -> QizhiWebOutcome.Success(emptyList()) }
        override fun resetReadSnapshots() {}
        override suspend fun verifyReadSnapshots(): Boolean = verifyResult
        override suspend fun readHelpTopic(topicId: String): String = """{"topic":"help"}"""
        override suspend fun readHealthReport(): String = """{"readiness":"READY"}"""
        override suspend fun readRecentDiagnostics(limit: Int): String = """{"items":[]}"""
        override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String = """{"status":"ok","turns":[]}"""
        override suspend fun webTools(): QizhiWebTools = web
        override suspend fun webSearch(query: String, revision: String): QizhiWebOutcome = searchOutcome(query, revision)
    }

    @Test fun streamRepliesUsesStreamEventsRedactsAcrossChunksAndNonStreamUsesComplete() = runBlocking {
        val emitted = mutableListOf<String>()
        var streamCalls = 0
        var completeCalls = 0
        val streamClient = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                completeCalls++
                return TextChatResult.Success("非流式回复", displayReasoning = "非流式思考 SESSDATA=secret_nonstream_9")
            }

            override suspend fun streamEvents(
                config: ModelConfig,
                key: String,
                request: TextChatRequest,
                onEvent: suspend (TextStreamEvent) -> Unit,
            ): TextChatResult {
                streamCalls++
                onEvent(TextStreamEvent.Reasoning("先检查 "))
                onEvent(TextStreamEvent.Reasoning("SESSDATA="))
                onEvent(TextStreamEvent.Reasoning("secret_split_12345。"))
                return TextChatResult.Success(
                    "第一段。\n\n第二段。",
                    displayReasoning = "先检查 SESSDATA=secret_split_12345。",
                )
            }
        }
        val streamReply = QizhiAgentRuntime(
            streamClient,
            { ModelCredential(streamConfig, "synthetic-key", "stamp-1") },
            FakeSource(),
        ).ask(emptyList(), "帮我看看", QizhiStyle.GENTLE, onReasoning = { emitted += it })
        assertEquals(1, streamCalls)
        assertEquals(0, completeCalls)
        assertTrue(emitted.any { it.contains("先检查") })
        assertTrue(emitted.none { it.contains("secret_split_12345") })
        assertFalse(streamReply.displayReasoning.contains("secret_split_12345"))
        assertTrue(streamReply.displayReasoning.contains("[已脱敏]"))
        assertEquals("第一段。\n\n第二段。", streamReply.text)

        val plainEmitted = mutableListOf<String>()
        val plainReply = QizhiAgentRuntime(
            streamClient,
            { ModelCredential(nonStreamConfig, "synthetic-key", "stamp-2") },
            FakeSource(),
        ).ask(emptyList(), "再看看", QizhiStyle.CRISP, onReasoning = { plainEmitted += it })
        assertEquals(1, streamCalls)
        assertEquals(1, completeCalls)
        assertFalse(plainReply.displayReasoning.contains("secret_nonstream_9"))
        assertTrue(plainReply.displayReasoning.contains("[已脱敏]"))
        assertEquals(plainReply.displayReasoning, plainEmitted.last())
    }

    @Test fun multiHopToolCallsMergeReasoningWithoutDuplicationAndIgnorePrematureContent() = runBlocking {
        val emitted = mutableListOf<String>()
        var hop = 0
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                error("expected streamEvents")

            override suspend fun streamEvents(
                config: ModelConfig,
                key: String,
                request: TextChatRequest,
                onEvent: suspend (TextStreamEvent) -> Unit,
            ): TextChatResult {
                hop++
                return if (hop == 1) {
                    onEvent(TextStreamEvent.Reasoning("第一跳草稿思考"))
                    onEvent(TextStreamEvent.Content("抢跑正文_SENTINEL"))
                    TextChatResult.Success(
                        "先查一下状态。",
                        toolCalls = listOf(ChatToolCall("h1", "read_health_report", "{}")),
                        displayReasoning = "第一跳权威思考",
                    )
                } else {
                    // Simulate delta-only provider that omits displayReasoning in terminal result.
                    onEvent(TextStreamEvent.Reasoning("第二跳"))
                    onEvent(TextStreamEvent.Reasoning("增量思考"))
                    onEvent(TextStreamEvent.Content("最终段落一。\n\n最终段落二。"))
                    TextChatResult.Success("最终段落一。\n\n最终段落二。", displayReasoning = "")
                }
            }
        }
        val reply = QizhiAgentRuntime(
            client,
            { ModelCredential(streamConfig, "synthetic-key", "stamp") },
            FakeSource(),
        ).ask(emptyList(), "检查状态", QizhiStyle.GENTLE, onReasoning = { emitted += it })
        assertEquals(2, hop)
        assertEquals("第一跳权威思考\n\n第二跳增量思考", reply.displayReasoning)
        assertEquals(reply.displayReasoning, emitted.last())
        assertFalse(reply.displayReasoning.contains("第一跳草稿思考"))
        assertEquals("最终段落一。\n\n最终段落二。", reply.text)
        assertFalse(reply.text.contains("抢跑正文_SENTINEL"))
    }

    @Test fun switchSnapshotInvalidationWebRevocationCancelAndAuxFallbackClearHalfReasoning() = runBlocking {
        // 1. Direct image capability rejection falls back to AUX vision and clears failed hop reasoning.
        val imageFile = File.createTempFile("qizhi-aux-clear-", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        try {
            val image = QizhiDraftImage(imageFile, "image/jpeg", 200, 200)
            val visionConfig = nonStreamConfig.copy(id = "vision", modelId = "vision-model")
            val emitted = mutableListOf<String>()
            var hop = 0
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    TextChatResult.Success("截图显示电池限制开启。")

                override suspend fun streamEvents(
                    config: ModelConfig,
                    key: String,
                    request: TextChatRequest,
                    onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult {
                    hop++
                    return if (hop == 1) {
                        onEvent(TextStreamEvent.Reasoning("失败跳半截思考"))
                        TextChatResult.Failure(ChatFailure.REJECTED, httpStatus = 400, detail = "unsupported image modality")
                    } else {
                        onEvent(TextStreamEvent.Reasoning("AUX 后正常思考"))
                        TextChatResult.Success("可以去电池设置放开。")
                    }
                }
            }
            val reply = QizhiAgentRuntime(
                client,
                { ModelCredential(streamConfig, "synthetic-key", "stamp") },
                FakeSource(),
                auxiliaryCredential = { ModelCredential(visionConfig, "synthetic-vision-key", "v-stamp") },
            ).ask(emptyList(), "为什么没通知", QizhiStyle.GENTLE, images = listOf(image), onReasoning = { emitted += it })
            assertEquals("可以去电池设置放开。", reply.text)
            assertEquals("AUX 后正常思考", reply.displayReasoning)
            assertTrue("failed hop must clear before AUX retry: $emitted", "" in emitted)
            assertFalse(reply.displayReasoning.contains("失败跳半截思考"))
        } finally {
            imageFile.delete()
        }

        // 2. Model switch on terminal hop clears reasoning and returns no dirty reply.
        run {
            var currentStamp = "old"
            val emitted = mutableListOf<String>()
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    error("expected streamEvents")
                override suspend fun streamEvents(
                    config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult {
                    onEvent(TextStreamEvent.Reasoning("切模型前的半截思考"))
                    currentStamp = "new"
                    return TextChatResult.Success("脏终答")
                }
            }
            val reply = QizhiAgentRuntime(
                client, { ModelCredential(streamConfig, "synthetic-key", currentStamp) }, FakeSource(),
            ).ask(emptyList(), "问一下", QizhiStyle.CRISP, onReasoning = { emitted += it })
            assertTrue(reply.failed)
            assertEquals("", reply.displayReasoning)
            assertEquals("", emitted.last())
            assertFalse(reply.text.contains("脏终答"))
        }

        // 3. Stale private-turn snapshot clears reasoning.
        run {
            val source = FakeSource()
            val emitted = mutableListOf<String>()
            var hop = 0
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    error("expected streamEvents")
                override suspend fun streamEvents(
                    config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult {
                    hop++
                    return if (hop == 1) {
                        onEvent(TextStreamEvent.Reasoning("私聊排查思考"))
                        TextChatResult.Success("", listOf(ChatToolCall("t1", "read_recent_turns", """{"limit":1}""")))
                    } else {
                        onEvent(TextStreamEvent.Reasoning("快照失效后的脏思考"))
                        source.verifyResult = false
                        TextChatResult.Success("私密脏回复")
                    }
                }
            }
            val reply = QizhiAgentRuntime(
                client, { ModelCredential(streamConfig, "synthetic-key", "stamp") }, source,
            ).ask(emptyList(), "刚聊了什么", QizhiStyle.GENTLE, onReasoning = { emitted += it })
            assertTrue(reply.failed)
            assertEquals("", reply.displayReasoning)
            assertEquals("", emitted.last())
            assertFalse(reply.text.contains("私密脏回复"))
        }

        // 4. Revoked web target clears reasoning.
        run {
            val source = FakeSource().apply {
                web = QizhiWebTools(searchRevision = "rev-1", readRevision = null)
                searchOutcome = { _, _ -> QizhiWebOutcome.Success(listOf(ResearchEvidence("文档", "https://docs.example.com/a", "搜索结果：摘要", "摘要"))) }
            }
            val emitted = mutableListOf<String>()
            var hop = 0
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    error("expected streamEvents")
                override suspend fun streamEvents(
                    config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult {
                    hop++
                    return if (hop == 1) {
                        TextChatResult.Success("", listOf(ChatToolCall("w1", "web_search", """{"query":"官方文档"}""")))
                    } else {
                        onEvent(TextStreamEvent.Reasoning("关联网后的脏思考"))
                        source.web = QizhiWebTools(searchRevision = "rev-2", readRevision = null)
                        TextChatResult.Success("联网脏回复")
                    }
                }
            }
            val reply = QizhiAgentRuntime(
                client, { ModelCredential(streamConfig, "synthetic-key", "stamp") }, source,
            ).ask(emptyList(), "查文档", QizhiStyle.CRISP, onReasoning = { emitted += it })
            assertTrue(reply.failed)
            assertEquals("", reply.displayReasoning)
            assertEquals("", emitted.last())
        }

        // 5. Cancellation propagates cleanly.
        run {
            val started = CompletableDeferred<Unit>()
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    error("expected streamEvents")
                override suspend fun streamEvents(
                    config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult {
                    onEvent(TextStreamEvent.Reasoning("取消前的思考"))
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            val job = async {
                QizhiAgentRuntime(
                    client, { ModelCredential(streamConfig, "synthetic-key", "stamp") }, FakeSource(),
                ).ask(emptyList(), "取消", QizhiStyle.GENTLE)
            }
            started.await()
            job.cancel()
            assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
        }
    }

    @Test fun sessionStoreCompatSanitizesLimitsAndEvictsOldReasoningBeforeDialogueTurns() = runBlocking {
        val root = Files.createTempDirectory("qizhi-reasoning-store-").toFile()
        try {
            val file = QizhiSessionStore.fileIn(root, "r.db", "r-ns")
            val store = QizhiSessionStore(file, QizhiSessionStore.generationKeyFor("r-ns"), { "gen-1" })
            // Legacy v1 without "reasoning" stays readable without deleting the archive.
            file.writeText(
                """{"version":1,"vaultGeneration":"gen-1","conversationId":"legacy","nextKey":3,"messages":[{"key":1,"role":"user","text":"问"},{"key":2,"role":"assistant","text":"答","actions":[]}]}""",
                Charsets.UTF_8,
            )
            val legacy = requireNotNull(store.load())
            assertEquals("", (legacy.messages[1] as QizhiChatMessage.Assistant).reasoning)

            // Redaction + 2000 char high-surrogate-safe truncation + omission when blank.
            val over = "思".repeat(1999) + "🌙" + "多余"
            store.save(
                QizhiStoredSession(
                    "c1", 5,
                    listOf(
                        QizhiChatMessage.User(1, "一"),
                        QizhiChatMessage.Assistant(2, "答一", reasoning = "api_key=raw_secret_r $over"),
                        QizhiChatMessage.User(3, "二"),
                        QizhiChatMessage.Assistant(4, "答二", reasoning = "   "),
                    ),
                ),
            )
            val raw = file.readText(Charsets.UTF_8)
            assertFalse(raw.contains("raw_secret_r"))
            val arr = JSONObject(raw).getJSONArray("messages")
            assertTrue(arr.getJSONObject(1).has("reasoning"))
            assertFalse(arr.getJSONObject(3).has("reasoning"))
            val loaded = requireNotNull(store.load())
            val r0 = (loaded.messages[1] as QizhiChatMessage.Assistant).reasoning
            assertTrue(r0.length <= QizhiSessionStore.MAX_REASONING_CHARS)
            assertTrue(r0.contains("[已脱敏]"))
            assertFalse(r0.last().isHighSurrogate())

            // Exceeding 64 KiB evicts oldest assistant reasoning first while keeping ALL dialogue turns & privacy markers.
            val bigMessages = (1..24).map { idx ->
                if (idx % 2 == 1) QizhiChatMessage.User(idx.toLong(), "问$idx " + "话".repeat(700))
                else QizhiChatMessage.Assistant(
                    idx.toLong(), "答$idx " + "说".repeat(700),
                    usedPrivateTurns = idx == 2,
                    memoryUpdated = idx == 4,
                    usedLongTermMemory = idx == 6,
                    reasoning = "想$idx " + "思".repeat(1100),
                )
            }
            store.save(QizhiStoredSession("c-evict", 25, bigMessages))
            assertTrue(file.length() <= QizhiSessionStore.MAX_BYTES)
            val evicted = requireNotNull(store.load())
            assertEquals("all dialogue turns should survive after evicting old reasoning", 24, evicted.messages.size)
            val firstAssistant = evicted.messages[1] as QizhiChatMessage.Assistant
            val lastAssistant = evicted.messages.last() as QizhiChatMessage.Assistant
            assertEquals("", firstAssistant.reasoning)
            assertTrue(lastAssistant.reasoning.isNotEmpty())
            assertTrue(firstAssistant.usedPrivateTurns)
            assertTrue((evicted.messages[3] as QizhiChatMessage.Assistant).memoryUpdated)
            assertTrue((evicted.messages[5] as QizhiChatMessage.Assistant).usedLongTermMemory)

            // Even after clearing all reasoning, still > 64 KiB falls back to dropping oldest pairs with markers kept on survivors.
            val hugeMessages = (1..12).map { idx ->
                if (idx % 2 == 1) QizhiChatMessage.User(idx.toLong(), "问$idx " + "话".repeat(3800))
                else QizhiChatMessage.Assistant(
                    idx.toLong(), "答$idx " + "说".repeat(3800),
                    usedPrivateTurns = true,
                    usedLongTermMemory = true,
                    reasoning = "思".repeat(1500),
                )
            }
            store.save(QizhiStoredSession("c-huge", 13, hugeMessages))
            assertTrue(file.length() <= QizhiSessionStore.MAX_BYTES)
            val trimmed = requireNotNull(store.load())
            assertTrue(trimmed.messages.size in 2 until 12)
            assertEquals(0, trimmed.messages.size % 2)
            assertTrue(trimmed.messages.filterIsInstance<QizhiChatMessage.Assistant>().all { it.reasoning.isEmpty() && it.usedPrivateTurns && it.usedLongTermMemory })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun modelHistoryNeverIncludesSavedReasoningAndSessionStateTracksEntranceOnce() = runBlocking {
        val root = Files.createTempDirectory("qizhi-state-reasoning-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val file = QizhiSessionStore.fileIn(root, "s.db", "s-ns")
            val store = QizhiSessionStore(file, QizhiSessionStore.generationKeyFor("s-ns"), { "gen-1" })
            store.save(
                QizhiStoredSession(
                    "conv-hist", 3,
                    listOf(
                        QizhiChatMessage.User(1, "旧问题"),
                        QizhiChatMessage.Assistant(2, "旧正文", reasoning = "OLD_REASONING_SENTINEL"),
                    ),
                ),
            )
            var seenRequest: TextChatRequest? = null
            val gate = CompletableDeferred<Unit>()
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    error("expected streamEvents")
                override suspend fun streamEvents(
                    config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult {
                    seenRequest = request
                    onEvent(TextStreamEvent.Reasoning("实时思考内容"))
                    gate.await()
                    return TextChatResult.Success("新段一。\n\n新段二。", displayReasoning = "实时思考内容")
                }
            }
            val state = QizhiSessionState(
                scope = scope,
                store = store,
                runtimeFactory = { id ->
                    QizhiAgentRuntime(client, { ModelCredential(streamConfig, "synthetic-key", "stamp") }, FakeSource(), initialConversationId = id)
                },
                ioDispatcher = Dispatchers.Unconfined,
            )
            state.ensureLoaded()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (state.messages.size != 2 && System.nanoTime() < deadline) delay(10)
            // Loaded historical assistant never replays entrance animation.
            assertFalse(state.claimAssistantBubbleEntrance(2L, 0))

            assertTrue(state.send("新问题", QizhiStyle.GENTLE))
            while (state.liveReasoning.isEmpty() && System.nanoTime() < deadline) delay(10)
            assertEquals("实时思考内容", state.liveReasoning)
            gate.complete(Unit)
            while (state.busy && System.nanoTime() < deadline) delay(10)
            assertEquals("", state.liveReasoning)

            val historyJoined = requireNotNull(seenRequest).messages.joinToString("\n") { it.content }
            assertFalse("saved reasoning must never be sent back to model", historyJoined.contains("OLD_REASONING_SENTINEL"))
            assertTrue(historyJoined.contains("旧正文"))

            val newest = state.messages.last() as QizhiChatMessage.Assistant
            assertEquals("实时思考内容", newest.reasoning)
            assertTrue(state.claimAssistantBubbleEntrance(newest.key, 0))
            assertFalse(state.claimAssistantBubbleEntrance(newest.key, 0))
            assertTrue(state.claimAssistantBubbleEntrance(newest.key, 1))
            assertFalse(state.claimAssistantBubbleEntrance(newest.key, 1))

            state.newConversation()
            assertEquals("", state.liveReasoning)
            assertTrue(state.claimAssistantBubbleEntrance(2L, 0))
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun haltedFallbackRechecksSnapshotValidityAndClearsCommittedPrivateReasoning() = runBlocking {
        val source = object : QizhiToolSource {
            var verifyResult = true
            override fun resetReadSnapshots() {}
            override suspend fun verifyReadSnapshots(): Boolean = verifyResult
            override suspend fun readHelpTopic(topicId: String): String = "{}"
            override suspend fun readHealthReport(): String {
                verifyResult = false
                return "{}"
            }
            override suspend fun readRecentDiagnostics(limit: Int): String = "{}"
            override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String = "{}"
        }
        val emitted = mutableListOf<String>()
        var hop = 0
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                error("expected streamEvents")
            override suspend fun streamEvents(
                config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit,
            ): TextChatResult {
                hop++
                return if (hop == 1) {
                    onEvent(TextStreamEvent.Reasoning("第一跳准备查私聊"))
                    TextChatResult.Success("", listOf(ChatToolCall("t1", "read_recent_turns", """{"limit":1}""")))
                } else {
                    onEvent(TextStreamEvent.Reasoning("第二跳私聊推导思考"))
                    TextChatResult.Success(
                        "",
                        listOf(
                            ChatToolCall("h1", "read_health_report", "{}"),
                            ChatToolCall("h2", "read_health_report", "{}"),
                        ),
                    )
                }
            }
        }
        val reply = QizhiAgentRuntime(
            client = client,
            credential = { ModelCredential(streamConfig, "synthetic-key", "stamp") },
            source = source,
            maxRequests = 4,
            maxToolCalls = 2,
            toolTokenBudget = 7,
        ).ask(emptyList(), "刚才聊了什么", QizhiStyle.GENTLE, onReasoning = { emitted += it })
        assertEquals(2, hop)
        assertTrue(reply.failed)
        assertTrue(reply.usedPrivateTurns)
        assertEquals("", reply.displayReasoning)
        assertTrue(emitted.any { it.contains("第二跳私聊推导思考") })
        assertEquals("", emitted.last())
        assertTrue(reply.text.contains("为了保护隐私我先停下了"))
    }
}
