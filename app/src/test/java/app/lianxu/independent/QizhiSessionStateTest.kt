package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QizhiSessionStateTest {
    private val config = ModelConfig("qizhi", "合成栖枝", "custom", "https://example.invalid/v1", "synthetic-model", 64000, 4096)
    private val credential = ModelCredential(config, "synthetic-secret-key", "stamp")

    private class FakeSource : QizhiToolSource {
        override suspend fun readHelpTopic(topicId: String): String = """{"topic":"help"}"""
        override suspend fun readHealthReport(): String = """{"readiness":"READY"}"""
        override suspend fun readRecentDiagnostics(limit: Int): String = """{"items":[]}"""
        override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String = """{"turns":[]}"""
    }

    private class FakeClient(var responder: suspend (TextChatRequest) -> TextChatResult) : TextChatClient {
        val requests = mutableListOf<TextChatRequest>()
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
            requests += request
            return responder(request)
        }
    }

    private inner class Env(
        val root: File,
        val store: QizhiSessionStore,
        val client: FakeClient,
        val scope: CoroutineScope,
        val state: QizhiSessionState,
    ) {
        fun close() {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    private fun env(
        generation: () -> String = { "gen-1" },
        storeFile: File? = null,
        imageCacheRoot: File? = null,
        responder: suspend (TextChatRequest) -> TextChatResult = { TextChatResult.Success("好的。") },
    ): Env {
        val root = Files.createTempDirectory("qizhi-state-test").toFile()
        val file = storeFile ?: QizhiSessionStore.fileIn(root, "state.db", "state-ns")
        val sessionStore = QizhiSessionStore(
            file = file,
            generationKey = QizhiSessionStore.generationKeyFor("state-ns"),
            generationReader = { generation() },
        )
        val client = FakeClient(responder)
        val source = FakeSource()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val state = QizhiSessionState(
            scope = scope,
            store = sessionStore,
            runtimeFactory = { conversationId ->
                QizhiAgentRuntime(client, { credential }, source, initialConversationId = conversationId)
            },
            ioDispatcher = Dispatchers.Unconfined,
            imageCacheRoot = imageCacheRoot,
        )
        return Env(root, sessionStore, client, scope, state)
    }

    private suspend fun awaitUntil(timeoutMillis: Long = 5000, condition: suspend () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (!condition()) {
            if (System.nanoTime() > deadline) throw AssertionError("condition not met within ${timeoutMillis}ms")
            delay(10)
        }
    }

    @Test fun ensureLoadedRestoresSnapshotAndNextSendKeepsConversationAndPersistsLiveEvidenceOnlyInMemory() = runBlocking {
        val env = env()
        try {
            env.store.save(
                QizhiStoredSession(
                    "saved-conv", 5,
                    listOf(
                        QizhiChatMessage.User(3, "旧问题"),
                        QizhiChatMessage.Assistant(4, "旧回答", actions = listOf(QizhiAction.OPEN_THINKING_DISPLAY)),
                    ),
                ),
            )
            env.state.ensureLoaded()
            awaitUntil { env.state.messages.size == 2 }
            assertEquals("saved-conv", env.state.conversationId)
            assertEquals(5L, env.state.nextKey)
            val historical = env.state.messages[1] as QizhiChatMessage.Assistant
            assertTrue(historical.evidence.isEmpty())
            assertEquals(listOf(QizhiAction.OPEN_THINKING_DISPLAY), historical.actions)

            env.client.responder = { TextChatResult.Success("新回答 SESSDATA=raw_secret_state_999") }
            assertTrue(env.state.send("新问题", QizhiStyle.GENTLE))
            awaitUntil { !env.state.busy && env.state.messages.size == 4 && env.state.messages.last() is QizhiChatMessage.Assistant }
            assertEquals("saved-conv", env.client.requests.single().conversationId)
            assertEquals(7L, env.state.nextKey)
            awaitUntil { env.store.load()?.messages?.size == 4 }
            val persisted = requireNotNull(env.store.load())
            assertEquals("saved-conv", persisted.conversationId)
            assertEquals(listOf(3L, 4L, 5L, 6L), persisted.messages.map { it.key })
            assertFalse((persisted.messages.last() as QizhiChatMessage.Assistant).text.contains("raw_secret_state_999"))
        } finally {
            env.close()
        }
    }

    @Test fun privateTurnFlagAndBoldCleanupStayInMemoryAndNeverPersist() = runBlocking {
        val env = env()
        try {
            var calls = 0
            env.client.responder = {
                calls++
                if (calls == 1) {
                    TextChatResult.Success("先核对记录。", listOf(ChatToolCall("turn-1", "read_recent_turns", """{"limit":1}""")))
                } else {
                    TextChatResult.Success("**核对好了**。")
                }
            }
            assertTrue(env.state.send("刚才聊了什么", QizhiStyle.GENTLE))
            awaitUntil { !env.state.busy && env.state.messages.size == 2 }
            val assistant = env.state.messages[1] as QizhiChatMessage.Assistant
            assertTrue(assistant.usedPrivateTurns)
            assertEquals("核对好了。", assistant.text)
            awaitUntil { env.store.load()?.messages?.size == 2 }
            val persisted = requireNotNull(env.store.load()).messages[1] as QizhiChatMessage.Assistant
            assertTrue(persisted.usedPrivateTurns)
            assertEquals("核对好了。", persisted.text)
            val fileText = QizhiSessionStore.fileIn(env.root, "state.db", "state-ns").readText(Charsets.UTF_8)
            assertFalse("usedPrivateTurns" in fileText)
            assertTrue("\"privateTurns\":true" in fileText)
            assertFalse("**" in fileText)
        } finally {
            env.close()
        }
    }

    @Test fun coldLoadRestoresPrivateTurnsProvenance() = runBlocking {
        val root = Files.createTempDirectory("qizhi-state-private-load").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val file = QizhiSessionStore.fileIn(root, "state.db", "state-ns")
            val store = QizhiSessionStore(
                file = file,
                generationKey = QizhiSessionStore.generationKeyFor("state-ns"),
                generationReader = { "gen-1" },
            )
            store.save(
                QizhiStoredSession(
                    "conv-private", 5,
                    listOf(
                        QizhiChatMessage.User(1, "刚才聊了什么"),
                        QizhiChatMessage.Assistant(2, "私密摘要 SENTINEL_PRIVATE", usedPrivateTurns = true),
                        QizhiChatMessage.User(3, "普通问题"),
                        QizhiChatMessage.Assistant(4, "普通回答", usedPrivateTurns = false),
                    ),
                ),
            )
            val state = QizhiSessionState(
                scope = scope,
                store = store,
                runtimeFactory = { error("cold load only") },
                ioDispatcher = Dispatchers.Unconfined,
            )
            state.ensureLoaded()
            awaitUntil { state.messages.size == 4 }
            val messages = state.messages
            assertTrue((messages[1] as QizhiChatMessage.Assistant).usedPrivateTurns)
            assertFalse((messages[3] as QizhiChatMessage.Assistant).usedPrivateTurns)
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun webPageBodyNeverPersistsToPrivateSessionStore() = runBlocking {
        val root = Files.createTempDirectory("qizhi-web-state-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val file = QizhiSessionStore.fileIn(root, "state.db", "state-ns")
            val sessionStore = QizhiSessionStore(
                file = file,
                generationKey = QizhiSessionStore.generationKeyFor("state-ns"),
                generationReader = { "gen-1" },
            )
            val source = object : QizhiToolSource {
                override suspend fun readHelpTopic(topicId: String): String = "{}"
                override suspend fun readHealthReport(): String = "{}"
                override suspend fun readRecentDiagnostics(limit: Int): String = "{}"
                override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String = "{}"
                override suspend fun webTools(): QizhiWebTools = QizhiWebTools(readRevision = "rev-read")
                override suspend fun readPublicPage(url: String, revision: String): QizhiWebOutcome =
                    QizhiWebOutcome.Success(
                        listOf(ResearchEvidence("公开页面", url, "网页正文：WEB_BODY_SENTINEL", body = "WEB_BODY_SENTINEL", layer = "网页正文")),
                    )
            }
            var calls = 0
            val client = FakeClient {
                calls++
                if (calls == 1) {
                    TextChatResult.Success(
                        "先读网页。",
                        listOf(ChatToolCall("read-1", "read_public_page", """{"url":"https://docs.example.com/guide"}""")),
                    )
                } else {
                    TextChatResult.Success("读完了。")
                }
            }
            val state = QizhiSessionState(
                scope = scope,
                store = sessionStore,
                runtimeFactory = { id -> QizhiAgentRuntime(client, { credential }, source, initialConversationId = id) },
                ioDispatcher = Dispatchers.Unconfined,
            )
            assertTrue(state.send("看看 https://docs.example.com/guide", QizhiStyle.GENTLE))
            awaitUntil { !state.busy && state.messages.size == 2 }
            awaitUntil { sessionStore.load()?.messages?.size == 2 }
            val assistant = state.messages[1] as QizhiChatMessage.Assistant
            assertTrue(assistant.evidence.any { it.title == "已读取网页正文" && it.detail == "来源域名：docs.example.com" })
            val evidenceText = assistant.evidence.joinToString("\n") { "${it.title}|${it.detail}" }
            assertFalse("WEB_BODY_SENTINEL" in evidenceText)
            val persisted = requireNotNull(sessionStore.load()).messages[1] as QizhiChatMessage.Assistant
            assertTrue(persisted.evidence.isEmpty())
            assertFalse(persisted.usedPrivateTurns)
            assertEquals("读完了。", persisted.text)
            val fileText = file.readText(Charsets.UTF_8)
            assertFalse("WEB_BODY_SENTINEL" in fileText)
            assertFalse("已读取网页正文" in fileText)
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun sendReportsStagesKeepsEvidenceInMemoryAndPersistsOnlyRedactedTurns() = runBlocking {
        val env = env()
        try {
            val firstGate = CompletableDeferred<Unit>()
            val secondGate = CompletableDeferred<Unit>()
            env.client.responder = {
                if (env.client.requests.size == 1) {
                    firstGate.await()
                    TextChatResult.Success("先查状态。", listOf(ChatToolCall("call-health", "read_health_report", "{}")))
                } else {
                    secondGate.await()
                    TextChatResult.Success("查好了，SESSDATA=raw_secret_state_888\n[actions:open_models]", emptyList())
                }
            }
            assertTrue(env.state.send("帮我查状态", QizhiStyle.GENTLE))
            assertEquals(1, env.state.messages.size)
            assertTrue(env.state.busy)
            assertEquals(QizhiLiveStage.THINKING, env.state.liveStage)
            awaitUntil { env.client.requests.size == 1 }

            firstGate.complete(Unit)
            awaitUntil { env.client.requests.size == 2 }
            awaitUntil { env.state.liveStage == QizhiLiveStage.WRITING }
            assertTrue(env.state.liveVisible)
            assertTrue(env.state.liveSteps.isNotEmpty())

            secondGate.complete(Unit)
            awaitUntil { !env.state.busy && env.state.messages.size == 2 }
            val assistant = env.state.messages[1] as QizhiChatMessage.Assistant
            assertTrue(assistant.evidence.isNotEmpty())
            assertEquals(listOf(QizhiAction.OPEN_MODELS), assistant.actions)

            awaitUntil { env.store.load()?.messages?.size == 2 }
            val persisted = requireNotNull(env.store.load())
            val storedAssistant = persisted.messages[1] as QizhiChatMessage.Assistant
            assertTrue(storedAssistant.evidence.isEmpty())
            assertFalse(storedAssistant.text.contains("raw_secret_state_888"))
            assertEquals(listOf(QizhiAction.OPEN_MODELS), storedAssistant.actions)
            val fileText = QizhiSessionStore.fileIn(env.root, "state.db", "state-ns").readText(Charsets.UTF_8)
            assertFalse(fileText.contains("读取本机离线健康快照"))
            assertFalse(fileText.contains("raw_secret_state_888"))
        } finally {
            env.close()
        }
    }

    private suspend fun verifyResetDiscardsLateReply(clear: (QizhiSessionState) -> Unit) {
        val env = env()
        try {
            env.client.responder = { TextChatResult.Success("第一轮回答") }
            assertTrue(env.state.send("第一轮问题", QizhiStyle.GENTLE))
            awaitUntil { !env.state.busy && env.state.messages.size == 2 }
            awaitUntil { env.store.load()?.messages?.size == 2 }
            val oldConversation = env.state.conversationId
            val oldSessionGeneration = env.state.sessionGeneration
            val oldRequestGeneration = env.state.requestGeneration

            val gate = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            env.client.responder = {
                try {
                    gate.await()
                    TextChatResult.Success("LATE_REPLY_SENTINEL")
                } catch (_: CancellationException) {
                    cancelled.complete(Unit)
                    TextChatResult.Success("LATE_REPLY_SENTINEL")
                }
            }
            assertTrue(env.state.send("第二问", QizhiStyle.CRISP))
            awaitUntil { env.state.busy && env.client.requests.size == 2 }

            clear(env.state)
            assertTrue(env.state.messages.isEmpty())
            assertTrue(env.state.draft.text.isEmpty())
            assertFalse(env.state.busy)
            assertFalse(env.state.liveVisible)
            assertTrue(env.state.liveSteps.isEmpty())
            assertNotEquals(oldConversation, env.state.conversationId)
            assertTrue(env.state.sessionGeneration > oldSessionGeneration)
            assertTrue(env.state.requestGeneration > oldRequestGeneration + 1)

            gate.complete(Unit)
            awaitUntil { cancelled.isCompleted }
            delay(60)
            assertTrue(env.state.messages.isEmpty())
            assertFalse(env.state.busy)
            val file = QizhiSessionStore.fileIn(env.root, "state.db", "state-ns")
            awaitUntil { !file.exists() }
            assertNull(env.store.load())
        } finally {
            env.close()
        }
    }

    @Test fun newConversationDiscardsLateReplyAndClearsPersistedSnapshot() = runBlocking {
        verifyResetDiscardsLateReply { it.newConversation() }
    }

    @Test fun clearForRestoreDiscardsLateReplyAndClearsPersistedSnapshot() = runBlocking {
        verifyResetDiscardsLateReply { it.clearForRestore() }
    }

    @Test fun cancelInFlightKeepsCompletedHistoryAndDoesNotPersistLateReply() = runBlocking {
        val env = env()
        try {
            env.client.responder = { TextChatResult.Success("第一轮回答") }
            assertTrue(env.state.send("第一轮问题", QizhiStyle.GENTLE))
            awaitUntil { !env.state.busy && env.state.messages.size == 2 }
            awaitUntil { env.store.load()?.messages?.size == 2 }

            val gate = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            env.client.responder = {
                try {
                    gate.await()
                    TextChatResult.Success("LATE_REPLY_SENTINEL")
                } catch (_: CancellationException) {
                    cancelled.complete(Unit)
                    TextChatResult.Success("LATE_REPLY_SENTINEL")
                }
            }
            assertTrue(env.state.send("第二轮问题", QizhiStyle.CRISP))
            awaitUntil { env.state.busy && env.client.requests.size == 2 }
            val before = env.state.requestGeneration
            env.state.cancelInFlight()
            assertFalse(env.state.busy)
            assertFalse(env.state.liveVisible)
            assertTrue(env.state.requestGeneration > before)
            gate.complete(Unit)
            awaitUntil { cancelled.isCompleted }
            delay(60)
            assertEquals(3, env.state.messages.size)
            assertTrue(env.state.messages.none { it is QizhiChatMessage.Assistant && it.text.contains("LATE_REPLY_SENTINEL") })
            val persisted = requireNotNull(env.store.load())
            assertEquals(2, persisted.messages.size)
            assertTrue(persisted.messages.none { it is QizhiChatMessage.Assistant && it.text.contains("LATE_REPLY_SENTINEL") })
        } finally {
            env.close()
        }
    }

    @Test fun staleLoadIsDiscardedWhenUserSendsDuringLoad() = runBlocking {
        val root = Files.createTempDirectory("qizhi-state-load-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val file = QizhiSessionStore.fileIn(root, "state.db", "state-ns")
            var generationGate: CompletableDeferred<Unit>? = null
            val sessionStore = QizhiSessionStore(
                file = file,
                generationKey = QizhiSessionStore.generationKeyFor("state-ns"),
                generationReader = { generationGate?.await(); "gen-1" },
            )
            sessionStore.save(
                QizhiStoredSession(
                    "old-conv", 3,
                    listOf(QizhiChatMessage.User(1, "旧问题"), QizhiChatMessage.Assistant(2, "旧回答")),
                ),
            )
            val client = FakeClient { TextChatResult.Success("新回答") }
            val source = FakeSource()
            val state = QizhiSessionState(
                scope = scope,
                store = sessionStore,
                runtimeFactory = { id -> QizhiAgentRuntime(client, { credential }, source, initialConversationId = id) },
                ioDispatcher = Dispatchers.Unconfined,
            )
            generationGate = CompletableDeferred()
            state.ensureLoaded()
            val freshConversation = state.conversationId
            assertTrue(state.send("新问题", QizhiStyle.CRISP))
            awaitUntil { !state.busy && state.messages.size == 2 }
            generationGate.complete(Unit)
            delay(100)
            assertEquals(2, state.messages.size)
            assertEquals(listOf("新问题", "新回答"), state.messages.map {
                when (it) {
                    is QizhiChatMessage.User -> it.text
                    is QizhiChatMessage.Assistant -> it.text
                }
            })
            assertEquals(freshConversation, state.conversationId)
        } finally {
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun imageOnlySendPersistsLightweightCountMovesFilesAndNewConversationCleansPreviews() = runBlocking {
        val cacheRoot = Files.createTempDirectory("qizhi-state-images").toFile()
        val env = env(imageCacheRoot = cacheRoot)
        try {
            val pendingFile = File(cacheRoot, "pending-1.jpg").apply { writeBytes(byteArrayOf(2, 4, 6, 8)) }
            env.state.pendingImages = listOf(QizhiDraftImage(pendingFile, "image/jpeg", 320, 240))
            var seenImages = 0
            env.client.responder = {
                seenImages = it.messages.last { m -> m.role == "user" }.images.size
                TextChatResult.Success("看到截图里的报错了。")
            }
            assertTrue(env.state.send("", QizhiStyle.GENTLE))
            awaitUntil { !env.state.busy && env.state.messages.size == 2 }
            assertEquals(1, seenImages)
            val user = env.state.messages[0] as QizhiChatMessage.User
            assertEquals("", user.text)
            assertEquals(1, user.imageCount)
            assertTrue(env.state.pendingImages.isEmpty())
            val cached = requireNotNull(env.state.messageImages[1]).single()
            assertTrue(cached.isFile)
            assertTrue(cached.canonicalPath.startsWith(cacheRoot.canonicalPath))
            assertFalse(pendingFile.exists())
            assertTrue(env.client.requests.single().omitPayloadLogs)
            awaitUntil { env.store.load()?.messages?.size == 2 }
            val persisted = requireNotNull(env.store.load()).messages[0] as QizhiChatMessage.User
            assertEquals(1, persisted.imageCount)
            assertEquals("", persisted.text)
            val raw = QizhiSessionStore.fileIn(env.root, "state.db", "state-ns").readText(Charsets.UTF_8)
            assertTrue("\"imageCount\":1" in raw)
            assertFalse("preview-0.jpg" in raw)
            assertFalse("pending-1.jpg" in raw)
            assertFalse("images" in raw)

            env.state.newConversation()
            assertTrue(env.state.messageImages.isEmpty())
            assertFalse(cached.exists())
            assertTrue(cacheRoot.listFiles().orEmpty().isEmpty())
        } finally {
            env.close()
            cacheRoot.deleteRecursively()
        }
    }

    @Test fun coldStartRemovesOrphanImageFilesAndRemovingPendingDeletesOwnedFiles() = runBlocking {
        val cacheRoot = Files.createTempDirectory("qizhi-state-orphans").toFile()
        val orphan = File(cacheRoot, "orphan.jpg").apply { writeBytes(byteArrayOf(1)) }
        val env = env(imageCacheRoot = cacheRoot)
        try {
            assertFalse("cold start must delete orphan preview files", orphan.exists())
            val first = File(cacheRoot, "first.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
            val second = File(cacheRoot, "second.jpg").apply { writeBytes(byteArrayOf(3, 4)) }
            env.state.pendingImages = listOf(
                QizhiDraftImage(first, "image/jpeg", 100, 100),
                QizhiDraftImage(second, "image/jpeg", 100, 100),
            )
            env.state.removePendingImage(0)
            assertFalse(first.exists())
            assertEquals(1, env.state.pendingImages.size)
            env.state.clearPendingImages()
            assertFalse(second.exists())
            assertTrue(env.state.pendingImages.isEmpty())
        } finally {
            env.close()
            cacheRoot.deleteRecursively()
        }
    }

    @Test fun sendAndSendStickerWaitWhileImportingImagesToPreservePendingScreenshots() = runBlocking {
        val cacheRoot = Files.createTempDirectory("qizhi-state-importing").toFile()
        val env = env(imageCacheRoot = cacheRoot)
        try {
            val file = File(cacheRoot, "pending.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            env.state.pendingImages = listOf(QizhiDraftImage(file, "image/jpeg", 100, 100))
            val sticker = StickerEntry("s1", "hash-1", StickerInfo("image/png", 10, 10, 1), "摸鱼", "user", 1L)
            env.state.importingImages = true
            assertFalse(env.state.send("帮我看截图", QizhiStyle.GENTLE))
            assertFalse(env.state.sendSticker(sticker, QizhiStyle.GENTLE))
            assertTrue(env.state.messages.isEmpty())
            assertTrue(env.client.requests.isEmpty())
            assertEquals(1, env.state.pendingImages.size)
            assertTrue(file.exists())

            env.state.importingImages = false
            assertTrue(env.state.send("帮我看截图", QizhiStyle.GENTLE))
            awaitUntil { !env.state.busy && env.state.messages.size == 2 }
            assertEquals(1, env.client.requests.single().messages.last { it.role == "user" }.images.size)
        } finally {
            env.close()
            cacheRoot.deleteRecursively()
        }
    }

    @Test fun lastReportCachePersistsAcrossReentryWithoutClearingConversation() = runBlocking {
        val env = env()
        try {
            assertNull(env.state.lastReport)
            val report = QizhiHealthReport(
                readiness = QizhiReadiness.READY,
                configCount = 1,
                chatCapableCount = 1,
                embeddingCount = 0,
                chatPurposeSelected = true,
                chatKeyPresent = true,
                vaultReadError = false,
                purposes = emptyMap(),
                protocols = emptyList(),
                thinkingModes = emptyList(),
                background = BackgroundAccessState(false, false),
                messageChannelBlocked = false,
                roles = 1,
                activeMemories = 0,
                indexedVectors = 0,
                memoryRecall = true,
                immediateWrite = true,
                searchEnabled = false,
                readEnabled = false,
                browserEnabled = false,
                voiceConfigured = false,
                bilibiliLoggedIn = false,
                recentErrors = emptyMap(),
                processExits = emptyMap(),
                items = emptyList(),
                warningCount = 0,
            )
            env.state.lastReport = report
            env.state.ensureLoaded()
            assertEquals(report, env.state.lastReport)
        } finally {
            env.close()
        }
    }
}
