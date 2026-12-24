package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QizhiSessionStoreTest {
    private fun tempRoot(): File = Files.createTempDirectory("qizhi-session-test").toFile()

    private fun store(root: File, generation: () -> String): QizhiSessionStore =
        QizhiSessionStore(
            file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns"),
            generationKey = QizhiSessionStore.generationKeyFor("synthetic-ns"),
            generationReader = { generation() },
        )

    @Test fun saveLoadSanitizesTextAndKeepsOnlyWhitelistedFields() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "generation-1" }
            val secretSess = "raw_secret_sessdata_123"
            val secretBearer = "raw_bearer_secret_456"
            sessionStore.save(
                QizhiStoredSession(
                    conversationId = "conv-abc",
                    nextKey = 3,
                    messages = listOf(
                        QizhiChatMessage.User(1, "问题 SESSDATA=$secretSess 还有 C:\\Users\\alice\\private.txt"),
                        QizhiChatMessage.Assistant(
                            key = 2,
                            text = "回复 Authorization: Bearer $secretBearer",
                            evidence = listOf(QizhiEvidenceEntry("evidence-title-SENTINEL", "evidence-detail-SENTINEL")),
                            actions = listOf(QizhiAction.OPEN_MODELS, QizhiAction.OPEN_THINKING_DISPLAY),
                            usedPrivateTurns = true,
                        ),
                    ),
                ),
            )
            val file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns")
            assertTrue(file.exists())
            assertFalse(File(file.parentFile, file.name + ".tmp").exists())
            val raw = file.readText(Charsets.UTF_8)
            val rootJson = JSONObject(raw)
            assertEquals(1, rootJson.getInt("version"))
            assertEquals("generation-1", rootJson.getString("vaultGeneration"))
            assertEquals("conv-abc", rootJson.getString("conversationId"))
            assertEquals(3L, rootJson.getLong("nextKey"))
            for (sentinel in listOf(secretSess, secretBearer, "alice", "private.txt", "evidence-title-SENTINEL", "evidence-detail-SENTINEL")) {
                assertFalse(sentinel, raw.contains(sentinel))
            }
            val array = rootJson.getJSONArray("messages")
            assertEquals(2, array.length())
            val userJson = array.getJSONObject(0)
            val assistantJson = array.getJSONObject(1)
            for (key in listOf("draft", "evidence", "liveSteps", "liveStage", "liveVisible", "continuation", "payload", "busy", "toolResults", "usedPrivateTurns")) {
                assertFalse("unexpected field $key", userJson.has(key))
                assertFalse("unexpected field $key", assistantJson.has(key))
            }
            assertFalse(userJson.has("actions"))
            assertEquals(listOf("open_models", "open_thinking_display"), (0 until assistantJson.getJSONArray("actions").length()).map {
                assistantJson.getJSONArray("actions").getString(it)
            })

            val loaded = requireNotNull(sessionStore.load())
            assertEquals("conv-abc", loaded.conversationId)
            assertEquals(3L, loaded.nextKey)
            assertEquals(2, loaded.messages.size)
            val user = loaded.messages[0] as QizhiChatMessage.User
            assertTrue(user.text.contains("[已脱敏]"))
            assertFalse(user.text.contains(secretSess))
            assertFalse(user.text.contains("alice"))
            val assistant = loaded.messages[1] as QizhiChatMessage.Assistant
            assertTrue(assistant.text.contains("[已脱敏]"))
            assertFalse(assistant.text.contains(secretBearer))
            assertTrue(assistant.evidence.isEmpty())
            assertEquals(listOf(QizhiAction.OPEN_MODELS, QizhiAction.OPEN_THINKING_DISPLAY), assistant.actions)
            assertTrue(assistant.usedPrivateTurns)
            assertTrue(assistantJson.optBoolean("privateTurns", false))
            assertFalse(userJson.has("privateTurns"))
            assertFalse("usedPrivateTurns" in raw)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun legacyFileWithoutPrivateTurnsFieldLoadsAsFalse() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "gen" }
            val file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns")
            file.writeText(
                """{"version":1,"vaultGeneration":"gen","conversationId":"old-conv","nextKey":3,"messages":[{"key":1,"role":"user","text":"旧问题"},{"key":2,"role":"assistant","text":"旧回答","actions":[]}]}""",
                Charsets.UTF_8,
            )
            val loaded = requireNotNull(sessionStore.load())
            assertEquals(2, loaded.messages.size)
            assertFalse((loaded.messages[1] as QizhiChatMessage.Assistant).usedPrivateTurns)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun fileNamesAreSanitizedAndIsolatedPerDatabaseAndVaultNamespace() = runBlocking {
        val root = tempRoot()
        try {
            val a = QizhiSessionStore.fileIn(root, "chat/../one.db", "vault one")
            val b = QizhiSessionStore.fileIn(root, "chat_two.db", "vault one")
            val c = QizhiSessionStore.fileIn(root, "chat/../one.db", "vault/other")
            assertEquals(root.canonicalFile, a.canonicalFile.parentFile)
            assertEquals(3, listOf(a, b, c).map { it.name }.distinct().size)
            for (file in listOf(a, b, c)) {
                assertTrue(file.name.startsWith("qizhi-session-"))
                assertTrue(file.name.endsWith(".json"))
                assertFalse(file.name.contains(".."))
                assertFalse(file.name.contains("/"))
                assertFalse(file.name.contains("\\"))
                assertFalse(file.name.contains(" "))
            }
            val first = QizhiSessionStore(a, "model-vault-generation:vault one", { "gen" })
            first.save(QizhiStoredSession("conv", 2, listOf(QizhiChatMessage.User(1, "只属于 A 的记录"))))
            val second = QizhiSessionStore(b, "model-vault-generation:vault one", { "gen" })
            val third = QizhiSessionStore(c, "model-vault-generation:vault/other", { "gen" })
            assertNull(second.load())
            assertNull(third.load())
            assertEquals(1, requireNotNull(first.load()).messages.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun saveKeepsOnlyLatestFortyCompletedMessages() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "gen" }
            val messages = (1..50).map { index ->
                if (index % 2 == 1) QizhiChatMessage.User(index.toLong(), "问题 $index")
                else QizhiChatMessage.Assistant(index.toLong(), "回答 $index")
            }
            sessionStore.save(QizhiStoredSession("conv-40", 51, messages))
            val loaded = requireNotNull(sessionStore.load())
            assertEquals(40, loaded.messages.size)
            assertEquals((11L..50L).toList(), loaded.messages.map { it.key })
            assertEquals(51L, loaded.nextKey)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun saveLimitsTextAfterSanitizingAndTrimsOldestPairsToSixtyFourKiB() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "gen" }
            val longText = "密".repeat(4200)
            val messages = (1..10).map { index ->
                if (index % 2 == 1) QizhiChatMessage.User(index.toLong(), "问题 SESSDATA=topsecret_$index $longText")
                else QizhiChatMessage.Assistant(index.toLong(), "回答 $longText", actions = listOf(QizhiAction.OPEN_THINKING_DISPLAY))
            }
            sessionStore.save(QizhiStoredSession("conv-big", 11, messages))
            val file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns")
            assertTrue(file.length() <= QizhiSessionStore.MAX_BYTES)
            val loaded = requireNotNull(sessionStore.load())
            assertTrue(loaded.messages.isNotEmpty())
            assertTrue(loaded.messages.size < messages.size)
            assertEquals(0, loaded.messages.size % 2)
            assertEquals(messages.takeLast(loaded.messages.size).map { it.key }, loaded.messages.map { it.key })
            for (message in loaded.messages) {
                val text = when (message) {
                    is QizhiChatMessage.User -> message.text
                    is QizhiChatMessage.Assistant -> message.text
                }
                assertTrue(text.length <= QizhiSessionStore.MAX_TEXT_CHARS)
                assertFalse(text.contains("topsecret_"))
            }
            assertEquals(QizhiSessionStore.MAX_TEXT_CHARS, (loaded.messages.last() as QizhiChatMessage.Assistant).text.length)
            assertEquals(listOf(QizhiAction.OPEN_THINKING_DISPLAY), (loaded.messages.last() as QizhiChatMessage.Assistant).actions)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun vaultGenerationMismatchDeletesStaleFileAndLoadsEmpty() = runBlocking {
        val root = tempRoot()
        try {
            var generation = "generation-old"
            val sessionStore = store(root) { generation }
            sessionStore.save(QizhiStoredSession("conv", 2, listOf(QizhiChatMessage.User(1, "旧记录"))))
            assertEquals(1, requireNotNull(sessionStore.load()).messages.size)
            generation = "generation-new"
            assertNull(sessionStore.load())
            assertFalse(QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun corruptUnsupportedOrOversizedFilesFallBackToEmptyAndAreDeleted() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "gen" }
            val file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns")
            val badSamples = listOf(
                "not json at all",
                """{"version":2,"conversationId":"x","messages":[]}""",
                """{"version":1,"conversationId":"","messages":[]}""",
                """{"version":1,"conversationId":"x"}""",
                """{"version":1,"conversationId":"x","messages":[{"key":"oops"}]""",
                "{" + "\"padding\":\"" + "x".repeat(QizhiSessionStore.MAX_BYTES) + "\"}",
            )
            for (sample in badSamples) {
                file.writeText(sample, Charsets.UTF_8)
                assertNull(sessionStore.load())
                assertFalse(file.exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun clearDeletesSnapshotAndTemporaryFile() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "gen" }
            sessionStore.save(QizhiStoredSession("conv", 2, listOf(QizhiChatMessage.User(1, "要清空的记录"))))
            val file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns")
            val temporary = File(file.parentFile, file.name + ".tmp")
            temporary.writeText("partial")
            sessionStore.clear()
            assertFalse(file.exists())
            assertFalse(temporary.exists())
            assertNull(sessionStore.load())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun imageCountPersistsWithoutBytesAndLegacyGuideActionsAreFiltered() = runBlocking {
        val root = tempRoot()
        try {
            val sessionStore = store(root) { "gen" }
            sessionStore.save(QizhiStoredSession("conv-img", 3, listOf(
                QizhiChatMessage.User(1, "", imageCount = 2),
                QizhiChatMessage.Assistant(2, "看到截图了。", actions = listOf(QizhiAction.OPEN_MODELS, QizhiAction.OPEN_GUIDE, QizhiAction.COPY_SUMMARY)),
            )))
            val raw = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns").readText(Charsets.UTF_8)
            assertTrue("\"imageCount\":2" in raw)
            assertFalse("file" in raw.lowercase() && "preview" in raw.lowercase())
            assertFalse("open_guide" in raw);assertFalse("copy_summary" in raw)
            val loaded = requireNotNull(sessionStore.load())
            val user = loaded.messages[0] as QizhiChatMessage.User
            assertEquals("", user.text);assertEquals(2, user.imageCount)
            assertEquals(listOf(QizhiAction.OPEN_MODELS), (loaded.messages[1] as QizhiChatMessage.Assistant).actions)

            val file = QizhiSessionStore.fileIn(root, "synthetic.db", "synthetic-ns")
            file.writeText(
                """{"version":1,"vaultGeneration":"gen","conversationId":"legacy","nextKey":4,"messages":[{"key":1,"role":"user","text":"","imageCount":1},{"key":2,"role":"user","text":""},{"key":3,"role":"assistant","text":"旧回复","actions":["open_guide","copy_summary","open_thinking_display"]}]}""",
                Charsets.UTF_8,
            )
            val legacy = requireNotNull(sessionStore.load())
            assertEquals(2, legacy.messages.size)
            assertEquals(1, (legacy.messages[0] as QizhiChatMessage.User).imageCount)
            assertEquals(listOf(QizhiAction.OPEN_THINKING_DISPLAY), (legacy.messages[1] as QizhiChatMessage.Assistant).actions)
        } finally {
            root.deleteRecursively()
        }
    }
}
