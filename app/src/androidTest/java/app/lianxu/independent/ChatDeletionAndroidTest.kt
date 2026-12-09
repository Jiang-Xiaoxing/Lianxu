package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ChatDeletionAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "chat-deletion-${System.nanoTime()}.db"
    private lateinit var store: Store
    private lateinit var repo: ProcessingRepository
    private lateinit var ledger: ChatLedger
    private lateinit var changes: SourceChanges

    @Before fun setup() = runBlocking {
        store = Store(context, name)
        repo = ProcessingRepository(store)
        ledger = ChatLedger(store)
        changes = SourceChanges(repo)
        store.add(listOf(Friend("a", "测试甲", "合成聊天角色"), Friend("b", "测试乙", "另一位合成角色")), false)
    }

    @After fun close() {
        store.close()
        context.deleteDatabase(name)
    }

    private suspend fun turn(input: String, reply: String): ChatTurn {
        val pending = ledger.begin("a", input, "mock")
        assertTrue(ledger.finish(pending.id, 1, reply))
        return ledger.all().single { it.id == pending.id }
    }

    private suspend fun ids(): Set<Long> = store.messagesFor("a").filter { it.deleted }.mapTo(hashSetOf()) { it.id }

    @Test fun mixedBatchKeepsUnselectedCounterpartAndExcludesAllDeletedSources() = runBlocking {
        val own = turn("要删的原话", "保留的角色回复")
        val role = turn("保留的用户原话", "要删的角色回复")
        val both = turn("一轮的原话", "一轮的回复")
        val failure = ledger.begin("a", "失败原话", "mock")
        assertTrue(ledger.fail(failure.id, 1, ChatFailure.NETWORK))
        val proactive = repo.tx { db ->
            db.execSQL("INSERT INTO messages(id,friend_id,body,mine,created) VALUES(500,'a','主动消息',0,10)")
            db.execSQL("INSERT INTO companion_receipts(message_id,role,delivery) VALUES(500,'a','sent')")
            db.execSQL("INSERT INTO messages(id,friend_id,body,mine,created) VALUES(501,'a','独立导入',0,11)")
            db.execSQL("INSERT INTO message_reasoning(message_id,display_reasoning) VALUES(500,'草稿')")
            500L
        }
        val before = ledger.begin("a", "下一条", "mock", quote = ChatReplyQuote(proactive, false, "主动消息"))
        assertEquals(proactive, ledger.context(before.id).quote?.messageId)
        val selected = setOf(own.userMessageId, requireNotNull(role.assistantMessageId), both.userMessageId,
            requireNotNull(both.assistantMessageId), failure.userMessageId, proactive, 501L)
        changes.confirmChatDeletion(changes.previewChatDeletion("a", selected), false)
        assertEquals(selected, ids())
        val messages = store.messagesFor("a")
        assertEquals(listOf("保留的角色回复", "保留的用户原话", "下一条"), messages.filterNot { it.deleted }.map { it.text })
        assertTrue(messages.filter { it.deleted }.all { it.text == "【已撤回】" })
        val revisions = repo.read { db ->
            db.rawQuery("SELECT source_revision FROM chat_turns WHERE id<>? ORDER BY user_message_id", arrayOf(before.id))
                .use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }
        }
        assertEquals(listOf(2L, 2L, 2L, 2L), revisions)
        assertTrue(repo.sources("a").isEmpty())
        assertTrue(ledger.context(before.id).recent.isEmpty())
        assertNull(ledger.context(before.id).quote)
        repo.read { db ->
            assertFalse(db.rawQuery("SELECT 1 FROM message_reasoning WHERE message_id=500", null).use { it.moveToFirst() })
        }
        assertNull(ledger.retry(failure.id, "mock"))
    }

    @Test fun pendingSummaryAndChangedPreviewLeaveEntireBatchUntouched() = runBlocking {
        val first = turn("第一条", "回答一")
        val second = turn("第二条", "回答二")
        val pending = ledger.begin("a", "生成中", "mock")
        val both = setOf(first.userMessageId, second.userMessageId)
        suspend fun rejected(code: String, action: suspend () -> Unit) {
            val error = runCatching { action() }.exceptionOrNull() as? ProcessingRejected
            assertEquals(code, error?.code)
            assertTrue(ids().isEmpty())
        }
        rejected("MESSAGE_REPLY_PENDING") { changes.previewChatDeletion("a", both + pending.userMessageId) }
        val plan = changes.previewChatDeletion("a", both)
        val ticket = requireNotNull(store.memorySummary.begin("a", ChatAttemptLease(), 60_000) {})
        try {
            rejected("MEMORY_SUMMARIZING") { changes.previewChatDeletion("a", both) }
            rejected("MEMORY_SUMMARIZING") { changes.confirmChatDeletion(plan, true) }
        } finally { store.memorySummary.finish(ticket) }
        changes.confirm(changes.preview("a", first.userMessageId, "user", "改过的第一条", false))
        rejected("SOURCE_CHANGED") { changes.confirmChatDeletion(plan, true) }
        rejected("SOURCE_CHANGED") { changes.previewChatDeletion("b", both) }
    }

    @Test fun memoryChoiceVersionsAndTombstonesSurviveBackup() = runBlocking {
        val keep = turn("想保留关联记忆", "好")
        val remove = turn("需要作废关联记忆", "好的")
        val memory = repo.sources("a").map { source ->
            StoredMemory("memory-${source.source.turnId}", "a", MemoryCategory.STATE_FACT, "保留的合成文字 ${source.source.turnId}",
                about = MemoryAbout.USER, evidence = listOf(MemoryEvidence(source.source, "user", source.user.text,
                    source.user.text, source.user.created, source.zone)))
        }
        val locked = memory[1].copy(id = "locked", locked = true)
        val manual = memory[1].copy(id = "manual", manual = true)
        repo.tx { db -> (memory + locked + manual).forEach { repo.saveMemory(db, it) } }
        val first = changes.previewChatDeletion("a", setOf(keep.userMessageId))
        assertEquals(listOf(memory[0].id), first.memories.map { it.id })
        changes.confirmChatDeletion(first, false)
        val second = changes.previewChatDeletion("a", setOf(requireNotNull(remove.assistantMessageId)))
        assertEquals(setOf(memory[1].id, locked.id, manual.id), second.memories.mapTo(hashSetOf()) { it.id })
        changes.confirmChatDeletion(second, true)
        assertEquals(listOf(memory[0].copy(version = 2, valid = false), memory[1].copy(version = 2, valid = false, life = MemoryLife.RETRACTED),
            locked.copy(version = 2, valid = false), manual.copy(version = 2, valid = false)).associateBy { it.id },
            repo.memories("a").associateBy { it.id })
        assertEquals(setOf(locked.id, manual.id), repo.candidates("a").mapTo(hashSetOf()) { it.targetId })

        val namespace = "chat-delete-backup-${System.nanoTime()}"
        val backup = BackupRepository(store, ModelVault(context, namespace))
        val bytes = backup.export("a").use { exported ->
            ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
        }
        Store(context, "$name-restored").use { target ->
            val importer = BackupRepository(target, ModelVault(context, "$namespace-restored"))
            BackupArchive.read(bytes.inputStream()).use { pack ->
                val role = importer.commit(importer.preview(pack, "ADD")).single()
                val restored = target.messagesFor(role)
                assertEquals(store.messagesFor("a").map { it.text to it.deleted }, restored.map { it.text to it.deleted })
                assertTrue(ProcessingRepository(target).sources(role).isEmpty())
            }
        }
        context.deleteDatabase("$name-restored")
        Unit
    }
}
