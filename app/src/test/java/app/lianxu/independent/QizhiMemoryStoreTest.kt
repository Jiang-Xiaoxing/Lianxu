package app.lianxu.independent

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QizhiMemoryStoreTest {
    private val config = ModelConfig("qizhi-cfg", "栖枝专用", "custom", "https://example.invalid/v1", "qizhi-model", 64000, 4096)
    private val credential = ModelCredential(config, "synthetic-key", "stamp-1")

    private class FakeSource(private val web: QizhiWebTools = QizhiWebTools()) : QizhiToolSource {
        override suspend fun readHelpTopic(topicId: String): String = """{"topic":"help"}"""
        override suspend fun readHealthReport(): String = """{"readiness":"READY"}"""
        override suspend fun readRecentDiagnostics(limit: Int): String = """{"items":[]}"""
        override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String = """{"turns":[{"user":"私聊测试"}]}"""
        override suspend fun webTools(): QizhiWebTools = web
    }

    private class FakeClient(var responder: suspend (TextChatRequest) -> TextChatResult) : TextChatClient {
        val requests = mutableListOf<TextChatRequest>()
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
            requests += request
            return responder(request)
        }
    }

    @Test fun validationEnforcesLimitsAndRejectsCredentialsPathsMarkersAndStacks() {
        assertNull(QizhiMemoryRules.validate(""))
        assertNull(QizhiMemoryRules.validate("手机是小米，回答先给结论。"))
        assertNull(QizhiMemoryRules.validate("a".repeat(2000)))
        assertNotNull(QizhiMemoryRules.validate("a".repeat(2001)))
        // 3000 3-byte CJK chars > 8192 bytes; 2000 CJK chars is 6000 bytes (still valid).
        assertNull(QizhiMemoryRules.validate("记".repeat(2000)))
        // 4-byte emoji: 2000 * 4 = 8000 <= 8192 (valid); 1800 emojis + 1000 ASCII exceeds 2000 code points.
        assertNotNull(QizhiMemoryRules.validate("😀".repeat(2001)))
        assertNotNull(QizhiMemoryRules.validate("sk-synthetic123456789012"))
        assertNotNull(QizhiMemoryRules.validate("Bearer synthetic_token_abc"))
        assertNotNull(QizhiMemoryRules.validate("AIzaSySyntheticKeyValue123456789"))
        assertNotNull(QizhiMemoryRules.validate("路径 C:\\Users\\alice\\note.txt"))
        assertNotNull(QizhiMemoryRules.validate("含有 [已脱敏] 占位符"))
        assertNotNull(QizhiMemoryRules.validate("含有 [路径已省略] 占位符"))
        assertNotNull(QizhiMemoryRules.validate("FATAL EXCEPTION: main\n    at app.Test.run(Test.kt:12)"))
        assertNotNull(QizhiMemoryRules.validate("Caused by: java.lang.IllegalStateException"))
    }

    @Test fun storePersistsAtomicallyIsolatesNamespaceAndClearsOnVaultGenerationRotation() = runBlocking {
        val root = Files.createTempDirectory("qizhi-memory-test").toFile()
        try {
            var generation = "gen-1"
            val file = QizhiMemoryStore.fileIn(root, "app.db", "ns-a")
            val store = QizhiMemoryStore(file) { generation }
            val other = QizhiMemoryStore(QizhiMemoryStore.fileIn(root, "app.db", "ns-b")) { generation }

            val initial = store.load()
            assertEquals("", initial.content)
            assertEquals(0L, initial.version)

            val saved = store.save("手机是小米\r\n偏好先说结论") as QizhiMemorySaveResult.Saved
            assertEquals("手机是小米\n偏好先说结论", saved.snapshot.content)
            assertEquals(1L, saved.snapshot.version)
            assertFalse(File(file.parentFile, file.name + ".tmp").exists())
            assertEquals("", other.load().content)

            // Version conflict prevents stale overwrite.
            assertEquals(
                QizhiMemorySaveResult.Conflict,
                store.commitIfCurrent("旧覆盖", expectedVersion = 0L, expectedGeneration = "gen-1"),
            )
            // Generation rotation wipes stale private memory.
            generation = "gen-2"
            val rotated = store.load()
            assertEquals("", rotated.content)
            assertEquals(0L, rotated.version)
            assertFalse(file.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun runtimeBlocksMemoryInjectionAndWriteDuringWebAndPrivateTurnReads() = runBlocking {
        val root = Files.createTempDirectory("qizhi-rt-mem").toFile()
        try {
            val memStore = QizhiMemoryStore(QizhiMemoryStore.fileIn(root, "db", "ns")) { "g1" }
            memStore.save("用户设备：小米14")

            // 1) Web enabled: prompt omits memory text and tool list omits update_qizhi_memory; forced call is blocked.
            var webCallCount = 0
            val webClient = FakeClient {
                webCallCount++
                if (webCallCount == 1) TextChatResult.Success(
                    "",
                    toolCalls = listOf(ChatToolCall("c1", "update_qizhi_memory", """{"content":"试图注入"}""")),
                ) else TextChatResult.Success("查完啦。")
            }
            val webRuntime = QizhiAgentRuntime(
                webClient, { credential }, FakeSource(QizhiWebTools("rev-s", "rev-r")), memoryAccess = memStore,
            )
            val webReply = webRuntime.ask(emptyList(), "查公开资料", QizhiStyle.CRISP)
            assertFalse(webReply.memoryUpdated)
            assertFalse(webClient.requests.first().messages.first().content.contains("小米14"))
            assertFalse(webClient.requests.first().tools.any { it.toString().contains("update_qizhi_memory") })
            assertEquals("用户设备：小米14", memStore.load().content)

            // 2) Same-batch read_recent_turns + update_qizhi_memory is blocked.
            var batchCalls = 0
            val batchClient = FakeClient {
                batchCalls++
                if (batchCalls == 1) TextChatResult.Success(
                    "",
                    toolCalls = listOf(
                        ChatToolCall("t1", "read_recent_turns", """{"limit":1}"""),
                        ChatToolCall("t2", "update_qizhi_memory", """{"content":"混入私聊"}"""),
                    ),
                ) else TextChatResult.Success("查好了。")
            }
            val batchRuntime = QizhiAgentRuntime(batchClient, { credential }, FakeSource(), memoryAccess = memStore)
            val batchReply = batchRuntime.ask(emptyList(), "看看刚才聊天并记住", QizhiStyle.GENTLE)
            assertFalse(batchReply.memoryUpdated)
            assertEquals("用户设备：小米14", memStore.load().content)

            // 3) Offline turn with valid commit gate commits only on final reply.
            var okCalls = 0
            val okClient = FakeClient {
                okCalls++
                if (okCalls == 1) TextChatResult.Success(
                    "",
                    toolCalls = listOf(ChatToolCall("m1", "update_qizhi_memory", """{"content":"用户设备：小米14\n喜欢简洁步骤"}""")),
                ) else TextChatResult.Success("记好了。")
            }
            val okRuntime = QizhiAgentRuntime(okClient, { credential }, FakeSource(), memoryAccess = memStore)
            assertTrue(okClient.requests.isEmpty())
            val okReply = okRuntime.ask(emptyList(), "记住我喜欢简洁步骤", QizhiStyle.TSUNDERE)
            assertTrue(okReply.memoryUpdated)
            assertTrue(okClient.requests.first().messages.first().content.contains("小米14"))
            assertEquals("用户设备：小米14\n喜欢简洁步骤", memStore.load().content)

            // 4) Stale generation/gate rejects commit even if tool staged successfully.
            var gateCalls = 0
            val gateClient = FakeClient {
                gateCalls++
                if (gateCalls == 1) TextChatResult.Success(
                    "",
                    toolCalls = listOf(ChatToolCall("m2", "update_qizhi_memory", """{"content":"会被拦掉"}""")),
                ) else TextChatResult.Success("完成。")
            }
            val gateRuntime = QizhiAgentRuntime(gateClient, { credential }, FakeSource(), memoryAccess = memStore)
            val blockedReply = gateRuntime.ask(emptyList(), "改记忆", QizhiStyle.CRISP, commitMemoryGate = { false })
            assertFalse(blockedReply.memoryUpdated)
            assertEquals("用户设备：小米14\n喜欢简洁步骤", memStore.load().content)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun qizhiReadinessUsesIndependentModelEvenWithoutChatAndRejectsEmptyKey() {
        // Explicit QIZHI model with key is READY even when CHAT is unset or keyless.
        assertEquals(
            QizhiReadiness.READY,
            qizhiReadiness(readError = false, chatCapableCount = 1, chatSelected = false, keyPresent = false, qizhiSelected = true, qizhiKeyPresent = true),
        )
        assertEquals(
            QizhiReadiness.READY,
            qizhiReadiness(readError = false, chatCapableCount = 2, chatSelected = true, keyPresent = false, qizhiSelected = true, qizhiKeyPresent = true),
        )
        // Explicit QIZHI model missing key (e.g. keyless backup restore) routes to NEEDS_API.
        assertEquals(
            QizhiReadiness.NEEDS_API,
            qizhiReadiness(readError = false, chatCapableCount = 1, chatSelected = true, keyPresent = true, qizhiSelected = true, qizhiKeyPresent = false),
        )
        // Unset QIZHI inherits CHAT readiness.
        assertEquals(
            QizhiReadiness.NEEDS_PURPOSE,
            qizhiReadiness(readError = false, chatCapableCount = 1, chatSelected = false, keyPresent = false, qizhiSelected = false, qizhiKeyPresent = false),
        )
        // Old backup omitting qizhi parses cleanly with no entry.
        val old = backupPurposeSelections(JsonParser.parseString("""{"chat":"c1"}""").asJsonObject)
        assertNull(old[ModelPurpose.QIZHI])
        assertEquals("c1", old[ModelPurpose.CHAT])
        val withQizhi = backupPurposeSelections(JsonParser.parseString("""{"chat":"c1","qizhi":"q1"}""").asJsonObject)
        assertEquals("q1", withQizhi[ModelPurpose.QIZHI])
    }

    @Test fun sendStickerKeepsDraftAndImagesAndSendsTextLabelOnly() = runBlocking {
        val root = Files.createTempDirectory("qizhi-sticker-test").toFile()
        try {
            val sessionFile = QizhiSessionStore.fileIn(root, "s.db", "s-ns")
            val sessionStore = QizhiSessionStore(sessionFile, QizhiSessionStore.generationKeyFor("s-ns")) { "g1" }
            val memStore = QizhiMemoryStore(QizhiMemoryStore.fileIn(root, "s.db", "s-ns")) { "g1" }
            val imgFile = File(root, "draft.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val gate = CompletableDeferred<Unit>()
            val client = FakeClient {
                gate.await()
                TextChatResult.Success("哈哈。")
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val state = QizhiSessionState(
                    scope = scope,
                    store = sessionStore,
                    runtimeFactory = { id -> QizhiAgentRuntime(client, { credential }, FakeSource(), initialConversationId = id, memoryAccess = memStore) },
                    ioDispatcher = Dispatchers.Unconfined,
                    memoryStore = memStore,
                )
                state.updateDraft(androidx.compose.ui.text.input.TextFieldValue("未发草稿"))
                state.pendingImages = listOf(QizhiDraftImage(imgFile, "image/jpeg", 10, 10))
                val entry = StickerEntry("id1", "hash-abc", StickerInfo("image/png", 10, 10, 1), "摸鱼", "user", 1L)
                assertTrue(state.sendSticker(entry, QizhiStyle.GENTLE))
                assertEquals("未发草稿", state.draft.text)
                assertEquals(1, state.pendingImages.size)
                assertTrue(state.busy)
                val waitReq = System.nanoTime() + 5_000_000_000L
                while (client.requests.isEmpty() && System.nanoTime() < waitReq) delay(5)
                val req = client.requests.single()
                assertEquals("[表情：摸鱼]", req.messages.last().content)
                assertTrue(req.messages.last().images.isEmpty())
                gate.complete(Unit)
                val deadline = System.nanoTime() + 5_000_000_000L
                while (state.busy && System.nanoTime() < deadline) delay(10)
                val userMsg = state.messages.first() as QizhiChatMessage.User
                assertEquals("hash-abc", userMsg.stickerHash)
                assertEquals("摸鱼", userMsg.stickerLabel)
                val loaded = requireNotNull(sessionStore.load())
                assertEquals("hash-abc", (loaded.messages.first() as QizhiChatMessage.User).stickerHash)
                // New conversation clears chat but preserves long-term memory.
                memStore.save("保留偏好")
                state.newConversation()
                assertTrue(state.messages.isEmpty())
                assertEquals("保留偏好", memStore.load().content)
            } finally {
                scope.cancel()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun imagesOnlyMediaPermissionsDoNotRequireVideoOnApi33And34() {
        val images = "android.permission.READ_MEDIA_IMAGES"
        val visual = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
        val full34 = DeviceMediaStore.accessFor(34, imagesOnly = true) { it == images }
        assertTrue(full34.images)
        assertFalse(full34.videos)
        assertFalse(full34.partial)
        val partial34 = DeviceMediaStore.accessFor(34, imagesOnly = true) { it == visual }
        assertTrue(partial34.images)
        assertFalse(partial34.videos)
        assertTrue(partial34.partial)
        val perms34 = DeviceMediaStore.defaultPermissions(34, imagesOnly = true).toSet()
        assertEquals(setOf(images, visual), perms34)
        val perms33 = DeviceMediaStore.defaultPermissions(33, imagesOnly = true).toSet()
        assertEquals(setOf(images), perms33)
    }

    @Test fun redTeamP0_1_missingNullNonStringAndUnrequestedEmptyCannotClearMemory() = runBlocking {
        val root = Files.createTempDirectory("qizhi-p0-1").toFile()
        try {
            val memStore = QizhiMemoryStore(QizhiMemoryStore.fileIn(root, "db", "ns")) { "g1" }
            memStore.save("原有偏好")
            for (badArgs in listOf("{}", """{"content":null}""", """{"content":123}""", """{"content":""}""")) {
                var calls = 0
                val client = FakeClient {
                    calls++
                    if (calls == 1) TextChatResult.Success("", listOf(ChatToolCall("m-$calls", "update_qizhi_memory", badArgs)))
                    else TextChatResult.Success("没改。")
                }
                val runtime = QizhiAgentRuntime(client, { credential }, FakeSource(), memoryAccess = memStore)
                val reply = runtime.ask(emptyList(), "随便聊聊", QizhiStyle.CRISP)
                assertFalse("badArgs=$badArgs must not clear", reply.memoryUpdated)
                val toolReceipt = client.requests[1].messages.last { it.role == "tool" }.content
                val expected = if (badArgs == """{"content":""}""") "clear_requires_explicit_request" else "invalid_memory_content"
                assertTrue("expected $expected in $toolReceipt", toolReceipt.contains(expected))
                assertEquals("原有偏好", memStore.load().content)
            }
            var clearCalls = 0
            val clearClient = FakeClient {
                clearCalls++
                if (clearCalls == 1) TextChatResult.Success("", listOf(ChatToolCall("mc", "update_qizhi_memory", """{"content":""}""")))
                else TextChatResult.Success("已清空。")
            }
            val clearRuntime = QizhiAgentRuntime(clearClient, { credential }, FakeSource(), memoryAccess = memStore)
            val cleared = clearRuntime.ask(emptyList(), "请清空长期记忆", QizhiStyle.CRISP)
            assertTrue(cleared.memoryUpdated)
            assertEquals("", memStore.load().content)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun redTeamP0_2_crossTurnMemoryAndPrivateIsolationAndPersistence() = runBlocking {
        val root = Files.createTempDirectory("qizhi-p0-2").toFile()
        try {
            val sessionFile = QizhiSessionStore.fileIn(root, "db", "ns")
            val sessionStore = QizhiSessionStore(sessionFile, QizhiSessionStore.generationKeyFor("ns")) { "g1" }
            val memStore = QizhiMemoryStore(QizhiMemoryStore.fileIn(root, "db", "ns")) { "g1" }
            memStore.save("长期偏好_私密设备")

            // Direction A: usedLongTermMemory persists and web turn strips the whole pair.
            val saved = QizhiStoredSession(
                "conv-1", 3L,
                listOf(
                    QizhiChatMessage.User(1L, "之前问过偏好"),
                    QizhiChatMessage.Assistant(2L, "按你的长期偏好_私密设备回答", usedLongTermMemory = true),
                ),
            )
            sessionStore.save(saved)
            val reloaded = requireNotNull(sessionStore.load())
            assertTrue((reloaded.messages[1] as QizhiChatMessage.Assistant).usedLongTermMemory)

            val webClient = FakeClient { TextChatResult.Success("联网回答") }
            val webRuntime = QizhiAgentRuntime(webClient, { credential }, FakeSource(QizhiWebTools("s", "r")), memoryAccess = memStore)
            webRuntime.ask(reloaded.messages, "搜一下最新消息", QizhiStyle.CRISP)
            val webPrompt = webClient.requests.single().messages.joinToString("\n") { it.content }
            assertFalse(webPrompt.contains("长期偏好_私密设备"))
            assertFalse(webPrompt.contains("之前问过偏好"))

            // Direction B1: history with usedPrivateTurns + no write intent keeps context but hides write tool.
            val privateHistory = listOf(
                QizhiChatMessage.User(1L, "查刚才的私聊"),
                QizhiChatMessage.Assistant(2L, "她刚才说PRIVATE_BODY_TOKEN", usedPrivateTurns = true),
            )
            val followClient = FakeClient { TextChatResult.Success("继续解释") }
            val followRuntime = QizhiAgentRuntime(followClient, { credential }, FakeSource(), memoryAccess = memStore)
            followRuntime.ask(privateHistory, "她为什么这么说", QizhiStyle.GENTLE)
            assertTrue(followClient.requests.single().messages.any { it.content.contains("PRIVATE_BODY_TOKEN") })
            assertFalse(followClient.requests.single().tools.any { it.toString().contains("update_qizhi_memory") })

            // Direction B2: history with usedPrivateTurns + explicit write intent strips private pair before offering write tool.
            var wCalls = 0
            val writeClient = FakeClient {
                wCalls++
                if (wCalls == 1) TextChatResult.Success("", listOf(ChatToolCall("w1", "update_qizhi_memory", """{"content":"小米15"}""")))
                else TextChatResult.Success("已记住。")
            }
            val writeRuntime = QizhiAgentRuntime(writeClient, { credential }, FakeSource(), memoryAccess = memStore)
            val writeReply = writeRuntime.ask(privateHistory, "记住我用小米15", QizhiStyle.CRISP)
            assertTrue(writeReply.memoryUpdated)
            assertTrue(writeReply.usedLongTermMemory)
            assertFalse(writeClient.requests.first().messages.any { it.content.contains("PRIVATE_BODY_TOKEN") })
            assertTrue(writeClient.requests.first().tools.any { it.toString().contains("update_qizhi_memory") })
            assertEquals("小米15", memStore.load().content)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun redTeamP0_3_fullWidthSeparatorsBlockCredentialsInMemoryAndRedaction() {
        for (raw in listOf("SESSDATA：abcd1234567890", "token＝rawvalue12345", "api_key：secret_val_99", "cookie＝session=abc")) {
            assertNotNull("must reject $raw", QizhiMemoryRules.validate(raw))
            assertTrue("must redact $raw", QizhiRedaction.sanitize(raw).contains("[已脱敏]"))
        }
    }

    @Test fun redTeamP0_4_and_5_optimisticConflictFinalCheckAndRestoreEpoch() = runBlocking {
        val root = Files.createTempDirectory("qizhi-p0-45").toFile()
        try {
            val file = QizhiMemoryStore.fileIn(root, "db", "ns")
            val memStore = QizhiMemoryStore(file) { "g1" }
            val initial = (memStore.save("初稿") as QizhiMemorySaveResult.Saved).snapshot
            // External update bumps version to 2.
            val latest = (memStore.save("栖枝刚更新") as QizhiMemorySaveResult.Saved).snapshot
            assertEquals(2L, latest.version)

            val sessionStore = QizhiSessionStore(QizhiSessionStore.fileIn(root, "db", "ns"), QizhiSessionStore.generationKeyFor("ns")) { "g1" }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val state = QizhiSessionState(
                    scope = scope,
                    store = sessionStore,
                    runtimeFactory = { id -> QizhiAgentRuntime(FakeClient { TextChatResult.Success("ok") }, { credential }, FakeSource(), initialConversationId = id, memoryAccess = memStore) },
                    ioDispatcher = Dispatchers.Unconfined,
                    memoryStore = memStore,
                )
                var msg: String? = null
                val done = CompletableDeferred<Unit>()
                state.commitMemory("用户旧编辑", initial.version, initial.vaultGeneration) {
                    msg = it
                    done.complete(Unit)
                }
                done.await()
                assertEquals("长期记忆刚有更新，请返回重进后再保存。", msg)
                assertEquals("栖枝刚更新", memStore.load().content)

                // P0-5: finalCheck failing just before move deletes .tmp and preserves latest content.
                var checks = 0
                val rejected = memStore.commitIfCurrent("会被拦下", latest.version, latest.vaultGeneration) {
                    checks++
                    checks == 1 // first check passes, pre-move check fails
                }
                assertEquals(QizhiMemorySaveResult.Conflict, rejected)
                assertEquals("栖枝刚更新", memStore.load().content)
                assertFalse(File(file.parentFile, file.name + ".tmp").exists())

                // P0-5: clearForRestore invalidates stale in-flight load via memoryLoadEpoch.
                val slowGate = CompletableDeferred<Unit>()
                val slowStore = QizhiMemoryStore(file) {
                    slowGate.await()
                    "g1"
                }
                val slowState = QizhiSessionState(
                    scope = scope,
                    store = sessionStore,
                    runtimeFactory = { error("unused") },
                    ioDispatcher = Dispatchers.Unconfined,
                    memoryStore = slowStore,
                )
                slowState.ensureMemoryLoaded(force = true)
                slowState.clearForRestore()
                slowGate.complete(Unit)
                delay(50)
                assertEquals("", slowState.memoryContent)
                assertFalse(slowState.memoryLoaded)
            } finally {
                scope.cancel()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun redTeamP0_6_and_7_auxSwitchAbortsAndCorruptOtherConfigDoesNotLockHealthyQizhi() = runBlocking {
        // P0-6: switching model during AUX vision aborts before main request #1.
        var activeStamp = "stamp-A"
        val mainClient = FakeClient { TextChatResult.Success("不该发给 B") }
        val auxConfig = ModelConfig("aux", "视觉", "custom", "https://example.invalid/v1", "vision", 32000, 1024)
        val root = Files.createTempDirectory("qizhi-p0-6").toFile()
        try {
            val img = QizhiDraftImage(File(root, "s.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }, "image/png", 10, 10)
            val runtime = QizhiAgentRuntime(
                client = object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        if (config.id == "aux") {
                            activeStamp = "stamp-B"
                            return TextChatResult.Success("看到一张截图")
                        }
                        return mainClient.complete(config, key, request)
                    }
                },
                credential = { ModelCredential(config, "k", activeStamp) },
                source = FakeSource(),
                auxiliaryVisionEnabled = { true },
                auxiliaryCredential = { ModelCredential(auxConfig, "ak", "aux-1") },
            )
            val reply = runtime.ask(emptyList(), "看看图", QizhiStyle.CRISP, images = listOf(img))
            assertTrue(reply.failed)
            assertEquals("模型配置已切换，请重新发送。", reply.text)
            assertTrue(mainClient.requests.isEmpty())

            // Pure-text final answer also rejects switched model stamp.
            var textStamp = "stamp-1"
            val textRuntime = QizhiAgentRuntime(
                client = FakeClient {
                    textStamp = "stamp-2"
                    TextChatResult.Success("迟到的旧模型回复")
                },
                credential = { ModelCredential(config, "k", textStamp) },
                source = FakeSource(),
            )
            val textReply = textRuntime.ask(emptyList(), "你好", QizhiStyle.CRISP)
            assertTrue(textReply.failed)
            assertEquals("模型配置已切换，请重新发送。", textReply.text)
        } finally {
            root.deleteRecursively()
        }

        // P0-7: unrelated vaultReadError does not block healthy QIZHI or healthy CHAT.
        assertEquals(
            QizhiReadiness.READY,
            qizhiReadiness(readError = true, chatCapableCount = 1, chatSelected = false, keyPresent = false, qizhiSelected = true, qizhiKeyPresent = true),
        )
        assertEquals(
            QizhiReadiness.READY,
            qizhiReadiness(readError = true, chatCapableCount = 1, chatSelected = true, keyPresent = true),
        )
        assertEquals(
            QizhiReadiness.NEEDS_API,
            qizhiReadiness(readError = true, chatCapableCount = 1, chatSelected = false, keyPresent = false),
        )
    }
}
