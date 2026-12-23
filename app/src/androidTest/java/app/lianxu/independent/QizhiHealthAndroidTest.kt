package app.lianxu.independent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Device-side read-only health, channel and redacted turn-tool tests against synthetic data. */
@RunWith(AndroidJUnit4::class)
class QizhiHealthAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = System.nanoTime().toString()
    private val dbName = "qizhi-health-$id.db"
    private val namespace = "qizhi-health-$id"
    private val diagDir = File(context.cacheDir, "qizhi-diag-$id")
    private lateinit var store: Store
    private lateinit var repo: ProcessingRepository
    private lateinit var vault: ModelVault
    private lateinit var manager: NotificationManager

    @Before fun setup() {
        store = Store(context, dbName)
        repo = ProcessingRepository(store)
        vault = ModelVault(context, namespace, store)
        manager = context.getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel(CompanionNotifications.CHANNEL)
        diagDir.mkdirs()
    }

    @After fun cleanup() {
        vault.list().forEach { vault.delete(it.id) }
        store.close()
        context.deleteDatabase(dbName)
        diagDir.deleteRecursively()
        manager.deleteNotificationChannel(CompanionNotifications.CHANNEL)
    }

    @Test fun readinessUsesMetadataOnlyAndExplicitlyChecksCompanionChannelWithoutCreatingIt() = runBlocking {
        val empty = QizhiHealthCheck.inspect(context, vault, store, diagDir)
        assertEquals(QizhiReadiness.NEEDS_API, empty.readiness)
        assertNull(empty.messageChannelBlocked)
        assertNull("health check must not create the companion channel", manager.getNotificationChannel(CompanionNotifications.CHANNEL))

        manager.createNotificationChannel(NotificationChannel(CompanionNotifications.CHANNEL, "合成角色消息", NotificationManager.IMPORTANCE_NONE))
        val configured = ModelConfig("chat", "合成聊天", "custom", "https://example.invalid/v1", "synthetic-model", 64000, 4096)
        val key = "synthetic-secret-key-do-not-export"
        vault.save(configured, key)
        val purposeMissing = QizhiHealthCheck.inspect(context, vault, store, diagDir)
        assertEquals(QizhiReadiness.NEEDS_PURPOSE, purposeMissing.readiness)
        assertTrue(purposeMissing.chatCapableCount == 1 && !purposeMissing.chatKeyPresent)
        assertEquals(true, purposeMissing.messageChannelBlocked)
        assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(CompanionNotifications.CHANNEL).importance)

        vault.setPurpose(ModelPurpose.CHAT, configured.id)
        store.add(listOf(Friend("r1", "合成角色密名", "合成设定密文")), false)
        store.savePreference(ToolRegistry.PREF, JSONObject().put("search", true).put("read", false).put("browser-enabled-v1", true)
            .put("plugins", org.json.JSONArray().put(JSONObject().put("id", "bilibili").put("status", "enabled")
                .put("auth_state", "active").put("auth_cipher", "cipher-only").put("auth_key_gen", "gen"))).toString())
        store.savePreference(MemoryRules.KEY, MemoryRules(proactiveRecall = false, immediateWrite = true).json().put("version", 1).toString())
        repo.tx { db ->
            repo.saveMemory(db, StoredMemory("m1", "r1", MemoryCategory.STATE_FACT, "合成记忆密文", manual = true))
            db.execSQL("INSERT INTO memory_vectors(friend_id,memory_id,model,fingerprint,vector) VALUES(?,?,?,?,?)",
                arrayOf("r1", "m1", "stamp", "fp", "AAAA"))
        }
        val ready = QizhiHealthCheck.inspect(context, vault, store, diagDir)
        assertEquals(QizhiReadiness.READY, ready.readiness)
        assertEquals(1, ready.roles)
        assertEquals(1, ready.activeMemories)
        assertEquals(1, ready.indexedVectors)
        assertTrue(ready.chatKeyPresent)
        assertTrue(ready.bilibiliLoggedIn)
        assertTrue(ready.searchEnabled && !ready.readEnabled && ready.browserEnabled)
        assertFalse(ready.memoryRecall)
        assertTrue(ready.immediateWrite)
        val summary = ready.summaryText("v2.2.0")
        for (sentinel in listOf(key, "合成角色密名", "合成设定密文", "合成记忆密文", "cipher-only")) {
            assertFalse(sentinel, summary.contains(sentinel))
        }
        assertTrue(summary.contains("角色消息频道已关闭"))
        assertFalse(summary.contains("SESSDATA"))
    }

    @Test fun recentTurnsExcludeDeletedKeepsReasoningLengthsAndAttemptToolBuckets() = runBlocking {
        store.add(listOf(Friend("r1", "林间合成角色", "合成设定")), false)
        val ledger = ChatLedger(store)
        val reasoningSecret = "REASONING_TEXT_MUST_NOT_LEAK"
        val first = ledger.begin("r1", "第一轮原话，Authorization: Bearer secret-token", "fixture")
        assertTrue(ledger.finishWithMemory(first.id, first.attempt, "第一轮回复正文", onCompleted = {}, displayReasoning = reasoningSecret))
        repo.tx { db ->
            ChatToolJournal.put(db, first.id, ChatToolActivity("old-attempt", 2, "旧尝试工具", "failed", tool = "agent_history_search"))
            ChatToolJournal.put(db, first.id, ChatToolActivity("new-attempt", first.attempt, "本轮工具", "success", tool = "agent_recall_search"))
        }
        val second = ledger.begin("r1", "第二轮将删除", "fixture")
        assertTrue(ledger.finish(second.id, second.attempt, "第二轮回复将删除"))
        repo.tx { db ->
            db.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,?,1)", arrayOf<Any>(second.userMessageId.toString(), 2))
        }
        val third = ledger.begin("r1", "第三轮正常提问", "fixture")
        assertTrue(ledger.finish(third.id, third.attempt, "第三轮正常回复"))
        val dataEpoch = AppMutationGate.dataEpoch()
        val tools = QizhiReadTools(store, repo, diagDir, epoch = { AppMutationGate.dataEpoch() }, health = { error("unused") })
        val json = JSONObject(tools.readRecentTurns("林间", 3))
        assertEquals("ok", json.getString("status"))
        assertEquals("林间合成角色", json.getString("role"))
        assertEquals(dataEpoch, json.getLong("data_epoch"))
        val turns = json.getJSONArray("turns")
        assertEquals(2, turns.length())
        val newest = turns.getJSONObject(0)
        assertEquals("第三轮正常提问", newest.getString("user_text"))
        assertEquals("absent", newest.getString("reasoning_status"))
        val older = turns.getJSONObject(1)
        assertEquals("returned", older.getString("reasoning_status"))
        assertEquals(reasoningSecret.length, older.getInt("reasoning_chars"))
        assertFalse(json.toString().contains(reasoningSecret))
        assertTrue(older.getString("user_text").contains("[已脱敏]"))
        assertFalse(json.toString().contains("secret-token"))
        val listedTools = older.getJSONArray("tools")
        assertEquals(1, listedTools.length())
        assertEquals("agent_recall_search", listedTools.getJSONObject(0).getString("name"))
        assertFalse(json.toString().contains("第二轮"))
        val missing = JSONObject(tools.readRecentTurns("不存在的角色", 1))
        assertEquals("not_found", missing.getString("status"))
        assertTrue(tools.readRecentTurns("林间", 99).let { JSONObject(it).getInt("limit") == 3 })
        assertEquals("COMPLETED", older.getString("turn_state"))
        assertEquals("", older.getString("error_code"))
    }

    @Test fun failedAndInterruptedTurnsAreReturnedForDiagnosisWithoutAssistantBody() = runBlocking {
        store.add(listOf(
            Friend("r1", "林间合成角色", "合成设定"),
            Friend("r2", "时安合成角色", "合成设定"),
            Friend("r3", "已删失败角色", "合成设定"),
        ), false)
        val ledger = ChatLedger(store)
        val failed = ledger.begin("r1", "失败轮提问 Authorization: Bearer secret-token", "fixture")
        assertTrue(ledger.fail(failed.id, failed.attempt, ChatFailure.TIMEOUT))
        val interrupted = ledger.begin("r2", "中断轮提问原文", "fixture")
        repo.tx { db ->
            db.execSQL("UPDATE chat_turns SET state='INTERRUPTED', error_code='INTERRUPTED' WHERE id=?", arrayOf<Any>(interrupted.id))
        }
        val removed = ledger.begin("r3", "已删除的失败轮不应出现", "fixture")
        assertTrue(ledger.fail(removed.id, removed.attempt, ChatFailure.NETWORK))
        repo.tx { db ->
            db.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,?,1)",
                arrayOf<Any>(removed.userMessageId.toString(), 2))
        }
        val tools = QizhiReadTools(store, repo, diagDir, epoch = { AppMutationGate.dataEpoch() }, health = { error("unused") })

        val failedJson = JSONObject(tools.readRecentTurns("林间", 1))
        assertEquals("ok", failedJson.getString("status"))
        val failedTurns = failedJson.getJSONArray("turns")
        assertEquals(1, failedTurns.length())
        val failedTurn = failedTurns.getJSONObject(0)
        assertEquals("FAILED", failedTurn.getString("turn_state"))
        assertEquals("TIMEOUT", failedTurn.getString("error_code"))
        assertEquals("ok", failedTurn.getString("evidence"))
        assertEquals("", failedTurn.getString("assistant_text"))
        assertEquals("absent", failedTurn.getString("reasoning_status"))
        assertEquals(0, failedTurn.getInt("reasoning_chars"))
        assertTrue(failedTurn.getString("user_text").contains("[已脱敏]"))
        assertFalse(failedJson.toString().contains("secret-token"))

        val interruptedJson = JSONObject(tools.readRecentTurns("时安", 1))
        val interruptedTurns = interruptedJson.getJSONArray("turns")
        assertEquals(1, interruptedTurns.length())
        val interruptedTurn = interruptedTurns.getJSONObject(0)
        assertEquals("INTERRUPTED", interruptedTurn.getString("turn_state"))
        assertEquals("INTERRUPTED", interruptedTurn.getString("error_code"))
        assertEquals("ok", interruptedTurn.getString("evidence"))
        assertEquals("中断轮提问原文", interruptedTurn.getString("user_text"))
        assertEquals("", interruptedTurn.getString("assistant_text"))

        val removedJson = JSONObject(tools.readRecentTurns("已删失败角色", 1))
        assertEquals(0, removedJson.getJSONArray("turns").length())
        assertFalse(removedJson.toString().contains("已删除的失败轮不应出现"))
    }

    @Test fun freeTextFieldsRedactJsonEscapedSecretsAndRoleNameOnDevice() = runBlocking {
        store.add(listOf(Friend("r-sec", """林间 {"SESSDATA": "raw_sess_secret_999"}""", "合成设定")), false)
        val ledger = ChatLedger(store)
        val turn = ledger.begin(
            "r-sec",
            """问到 {"SESSDATA": "raw_sess_secret_999"} 和 \"token\":\"raw_tok_888\" 以及 api_key=raw_unreg_777""",
            "fixture",
        )
        assertTrue(ledger.finish(
            turn.id, turn.attempt,
            """回复 'api_key': 'raw_api_secret_555' 与 \"SESSDATA\":\"raw_sess_777\"。""",
        ))
        val tools = QizhiReadTools(store, repo, diagDir, epoch = { AppMutationGate.dataEpoch() }, health = { error("unused") })
        val json = JSONObject(tools.readRecentTurns("林间", 1))
        val text = json.toString()
        for (sentinel in listOf("raw_sess_secret_999", "raw_tok_888", "raw_unreg_777", "raw_api_secret_555", "raw_sess_777")) {
            assertFalse(sentinel, text.contains(sentinel))
        }
        assertTrue(text.contains("[已脱敏]"))
        assertFalse(json.getString("role").contains("raw_sess_secret_999"))
        val missing = JSONObject(tools.readRecentTurns("""无人 {"SESSDATA": "raw_sess_secret_999"}""", 1))
        assertEquals("not_found", missing.getString("status"))
        assertFalse(missing.toString().contains("raw_sess_secret_999"))
        assertTrue(missing.getString("query").contains("[已脱敏]"))
    }

    @Test fun readTurnSnapshotsRejectDirectWithdrawalBodyEditAndEpochMutation() = runBlocking {
        store.add(listOf(Friend("r-snap", "快照角色", "合成设定")), false)
        val ledger = ChatLedger(store)
        val turn = ledger.begin("r-snap", "原始提问", "fixture")
        assertTrue(ledger.finish(turn.id, turn.attempt, "原始回复"))
        val assistantId = requireNotNull(ledger.all().single { it.id == turn.id }.assistantMessageId)
        val tools = QizhiReadTools(store, repo, diagDir, epoch = { AppMutationGate.dataEpoch() }, health = { error("unused") })
        tools.resetReadSnapshots()
        val first = JSONObject(tools.readRecentTurns("快照角色", 1))
        assertEquals("ok", first.getString("status"))
        assertEquals(1, first.getJSONArray("turns").length())
        assertTrue(tools.verifyReadSnapshots())

        // Direct SQL withdrawal does not advance dataEpoch; revision/deleted/body verification must still catch it.
        repo.tx { db ->
            db.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,?,1)", arrayOf<Any>(assistantId.toString(), 2))
        }
        assertFalse(tools.verifyReadSnapshots())
        tools.resetReadSnapshots()

        // Restore visibility with new revision/body, read a fresh snapshot, then edit body directly.
        repo.tx { db ->
            db.update("messages", android.content.ContentValues().apply { put("body", "已经被改写的回复") }, "id=?", arrayOf(assistantId.toString()))
            db.execSQL("UPDATE message_state SET deleted=0 WHERE message_id=?", arrayOf<Any>(assistantId.toString()))
        }
        val second = JSONObject(tools.readRecentTurns("快照角色", 1))
        assertEquals("ok", second.getString("status"))
        assertEquals(1, second.getJSONArray("turns").length())
        assertTrue(tools.verifyReadSnapshots())
        repo.tx { db ->
            db.update("messages", android.content.ContentValues().apply { put("body", "第二次直接改写") }, "id=?", arrayOf(assistantId.toString()))
        }
        assertFalse(tools.verifyReadSnapshots())

        // A data transaction advances AppMutationGate.dataEpoch() as well.
        repo.txData { db ->
            db.update("messages", android.content.ContentValues().apply { put("body", "第三次改写") }, "id=?", arrayOf(assistantId.toString()))
        }
        assertFalse(tools.verifyReadSnapshots())
    }

    @Test fun readRecentTurnsReturnsEmptyEpochChangedTurnsWhenEpochMoves() = runBlocking {
        store.add(listOf(Friend("r-move", "移动角色", "合成设定")), false)
        val ledger = ChatLedger(store)
        val turn = ledger.begin("r-move", "原始提问哨兵", "fixture")
        assertTrue(ledger.finish(turn.id, turn.attempt, "不应残留的正文哨兵"))
        var calls = 0
        val moving = QizhiReadTools(store, repo, diagDir, epoch = { if (calls++ == 0) 100L else 101L }, health = { error("unused") })
        val json = JSONObject(moving.readRecentTurns("移动角色", 1))
        assertEquals("epoch_changed", json.getString("status"))
        assertEquals(0, json.getJSONArray("turns").length())
        assertFalse(json.toString().contains("不应残留的正文哨兵"))
        assertFalse("an epoch move must keep read snapshots invalidated", moving.verifyReadSnapshots())
    }

    @Test fun stylePreferenceStaysPrivateAndOutsideBackupAndSqlite(): Unit = runBlocking {
        val prefs = QizhiPreferences(context)
        prefs.saveStyle(QizhiStyle.GENTLE)
        assertEquals(QizhiStyle.GENTLE, QizhiPreferences(context).style())
        val privatePrefs = context.getSharedPreferences(QizhiPreferences.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals("gentle", privatePrefs.getString(QizhiPreferences.KEY_STYLE, null))
        val dbKeys = store.readableDatabase.rawQuery("SELECT key FROM preferences WHERE key LIKE '%qizhi%'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertTrue("steward preference must not be stored in SQLite: $dbKeys", dbKeys.isEmpty())
        val backup = BackupRepository(store, vault)
        backup.export(null, false).use { export ->
            val raw = export.root.toString()
            assertFalse(raw.contains(QizhiPreferences.PREFS_NAME))
            assertFalse(raw.contains("qizhi-steward"))
            assertFalse(raw.contains("gentle"))
        }
        privatePrefs.edit().clear().commit()
    }
}
