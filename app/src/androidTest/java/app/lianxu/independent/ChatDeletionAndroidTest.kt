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

    private suspend fun bubble(id: Long, index: Int, kind: String = "text"): ChatDeletion {
        val current = store.messagesFor("a").single { it.id == id }
        return changes.previewChatBubbleDeletion(current, index, kind,
            ledger.all().singleOrNull { it.assistantMessageId == id }?.replyLayout)
    }

    @Test fun bubbleDeletionReopensWithEditedHistoryAndKeepsUnchangedUserEvidence() = runBlocking {
        val turn = turn("I go by Lin.", "Drop this.\n\nKeep the middle.\n\nKeep the last.")
        val id = requireNotNull(turn.assistantMessageId)
        val source = repo.sources("a").single()
        val userProof = MemoryEvidence(source.source, "user", source.user.text, source.user.text, source.user.created, source.zone)
        val user = StoredMemory("user-proof", "a", MemoryCategory.STATE_FACT, "The user goes by Lin.",
            about = MemoryAbout.USER, evidence = listOf(userProof))
        val role = requireNotNull(source.assistant)
        val assistantProof = user.copy(id = "assistant-proof",
            evidence = listOf(MemoryEvidence(source.source, "assistant", "Drop this.", role.text, role.created, source.zone)))
        repo.tx { db ->
            repo.saveMemory(db, user)
            repo.saveMemory(db, assistantProof)
        }

        val stale = bubble(id, 1)
        val first = bubble(id, 0)
        assertNotNull(first.bubble)
        assertTrue(first.memories.isEmpty())
        changes.confirmChatDeletion(first, false)
        assertEquals("SOURCE_CHANGED", (runCatching { changes.confirmChatDeletion(stale, false) }
            .exceptionOrNull() as? ProcessingRejected)?.code)
        assertEquals(source.source.version + 1, repo.sources("a").single().source.version)
        val rebound = userProof.copy(source = source.source.copy(version = source.source.version + 1))
        assertEquals(user.copy(version = user.version + 1, evidence = listOf(rebound)), repo.memories("a").single { it.id == user.id })
        assertFalse(repo.memories("a").single { it.id == assistantProof.id }.valid)

        Store(context, name).use { reopened ->
            val saved = reopened.messagesFor("a").single { it.id == id }
            assertFalse(saved.deleted)
            assertEquals("Keep the middle.\n\nKeep the last.", saved.text)
            val newLedger = ChatLedger(reopened)
            val next = newLedger.begin("a", "Next turn", "mock")
            val modelContext = newLedger.context(next.id)
            val projected = modelContext.recent.single { it.id == id }
            assertEquals(saved.text, projected.text)
            val prompt = CompanionPrompt.build(modelContext.friend, RolePrompts(), modelContext.recent, modelContext.input) as PromptBuild.Ready
            val wire = CompanionPrompt.forSend(prompt.request, emptyList()).messages
            assertEquals(saved.text, wire.single { it.role == "assistant" && it.sourceMessageId == id.toString() }.content)
            assertTrue(wire.none { "Drop this." in it.content })
        }

        changes.confirmChatDeletion(bubble(id, 0), false)
        val last = bubble(id, 0)
        assertNull(last.bubble)
        assertEquals(listOf(user.id), last.memories.map { it.id })
        changes.confirmChatDeletion(last, false)
        assertEquals(setOf(id), ids())
    }

    @Test fun orderedStickerShiftAndRemovalBothSurviveBackup() = runBlocking {
        assertTrue(Stickers.add(store, StickerFixtures.stillGif.inputStream()))
        val entry = Stickers.list(store.readableDatabase).single()
        val sticker = StickerSnapshot(entry.hash, "sample", "manual")
        val text = listOf(ReplyPart("A\n\ninside one bubble", false), ReplyPart("B", false))
        val parts = listOf(text[0], ReplyPart("", false, true), text[1])
        suspend fun create(input: String): Long {
            val pending = ledger.begin("a", input, "mock")
            val layout = OrderedChatReply.encode(parts)
            assertTrue(ledger.finishWithMemory(pending.id, 1, OrderedChatReply.body(parts),
                onCompleted = { OrderedChatReply.save(it, pending.id, layout) },
                displayReasoning = "", sticker = sticker, layout = layout))
            return requireNotNull(ledger.all().single { it.id == pending.id }.assistantMessageId)
        }
        val shifted = create("Keep the sticker")
        val removed = create("Remove the sticker")
        assertFalse(changes.confirmChatDeletion(bubble(shifted, 0), false))
        assertTrue(changes.confirmChatDeletion(bubble(removed, 1, "sticker"), false))
        Stickers.collect(store)
        assertEquals(listOf(entry), Stickers.list(store.readableDatabase))

        suspend fun verify(current: Store, role: String) {
            val messages = current.messagesFor(role).filterNot { it.mine }
            val turns = ChatLedger(current).all().associateBy { it.assistantMessageId }
            assertEquals(2, messages.size)
            assertEquals(sticker, messages[0].sticker)
            assertEquals(0, messages[0].stickerPosition)
            assertEquals("B", messages[0].text)
            assertNull(messages[1].sticker)
            assertEquals(OrderedChatReply.body(text), messages[1].text)
            assertEquals(text, OrderedChatReply.forMessage(messages[1], turns.getValue(messages[1].id).replyLayout))
        }
        verify(store, "a")
        val vault = ModelVault(context, "bubble-backup-${System.nanoTime()}")
        val bytes = BackupRepository(store, vault).export("a").use { exported ->
            ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
        }
        try {
            Store(context, "$name-restored").use { target ->
                val importer = BackupRepository(target, vault)
                BackupArchive.read(bytes.inputStream()).use { pack ->
                    verify(target, importer.commit(importer.preview(pack, "ADD")).single())
                }
            }
        } finally {
            context.deleteDatabase("$name-restored")
        }
    }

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
