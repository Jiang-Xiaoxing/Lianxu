package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Targeted Android 15 verification for v2.3.7-preview.9 batch 1 fixes. */
class V237Preview9FixAndroidTest {
    @get:Rule val ui = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dbName: String
    private lateinit var store: Store
    private lateinit var repo: ProcessingRepository
    private val friend = Friend("p9-role", "晚风", "合成角色")

    @Before fun setUp(): Unit = runBlocking {
        dbName = "v237p9-${System.nanoTime()}"
        store = Store(context, "$dbName.db")
        repo = ProcessingRepository(store)
        store.add(listOf(friend), false)
        store.savePreference(
            MemoryRules.KEY,
            MemoryRules(recentRounds = 40, summaryRounds = 20, proactiveRecall = true, immediateWrite = true)
                .json().put("version", 1).toString(),
        )
    }

    @After fun tearDown() {
        runCatching { Stickers.directory(store).deleteRecursively() }
        store.close()
        context.deleteDatabase("$dbName.db")
    }

    private fun testConfig() = ModelConfig("m", "Synthetic", "custom", "https://example.invalid/v1", "fake", 64000, 4096)

    private fun addSticker(label: String, color: Int): StickerSnapshot {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
        assertTrue(Stickers.add(store, bytes.inputStream()))
        val db = store.writableDatabase
        val entry = Stickers.list(db).first { it.label.isEmpty() }
        assertTrue(Stickers.update(db, entry, label))
        val updated = Stickers.list(db).first { it.id == entry.id }
        return StickerSnapshot(updated.hash, updated.label, updated.origin)
    }

    private fun stickerCallArgs(label: String) =
        JSONObject()
            .put("segments", JSONArray().put(JSONObject().put("type", "sticker").put("label", label)))
            .put("sticker_only", true)
            .toString()

    private fun messageCreatedAt(id: Long): Long =
        store.readableDatabase.rawQuery("SELECT created FROM messages WHERE id=?", arrayOf(id.toString())).use { c ->
            check(c.moveToFirst())
            c.getLong(0)
        }

    @Test fun toolBeforeBubblesAndActivitiesSplitBlankLinesAndPreserveFirstTags() {
        val act = ChatToolActivity(
            id = "act1",
            attempt = 1,
            title = "翻一下记录",
            state = "success",
            before = "先翻一下记录\n\n再核对一下细节\n\n马上回来",
            kind = ChatToolActivity.READ,
            tool = "agent_recall_search",
        )
        ui.setContent {
            LianxuTheme {
                Column {
                    ChatToolBeforeBubbles(friend, 320.dp, listOf(act), avatarPrefix = "p")
                    ChatToolActivities(listOf(act), capsules = false, renderBefore = true)
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithTag("tool-before-bubble-act1").assertIsDisplayed()
        ui.onNodeWithTag("tool-before-bubble-act1-1").assertIsDisplayed()
        ui.onNodeWithTag("tool-before-bubble-act1-2").assertIsDisplayed()
        ui.onNodeWithTag("tool-avatar-p-act1").assertIsDisplayed()
        ui.onNodeWithTag("tool-avatar-p-act1-1").assertIsDisplayed()
        ui.onNodeWithTag("tool-avatar-p-act1-2").assertIsDisplayed()
        ui.onAllNodes(androidx.compose.ui.test.hasTestTag("tool-before-act1")).fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }
        ui.onAllNodes(androidx.compose.ui.test.hasTestTag("tool-before-act1-1")).fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }
        ui.onAllNodes(androidx.compose.ui.test.hasTestTag("tool-before-act1-2")).fetchSemanticsNodes().let {
            assertEquals(2, it.size)
        }
        // Check exact text in the first (ChatToolBeforeBubbles) group.
        ui.onNode(
            androidx.compose.ui.test.hasTestTag("tool-before-act1") and
                androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("tool-before-bubble-act1")),
        ).assertTextEquals("先翻一下记录")
        ui.onNode(
            androidx.compose.ui.test.hasTestTag("tool-before-act1-1") and
                androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("tool-before-bubble-act1-1")),
        ).assertTextEquals("再核对一下细节")
        ui.onNode(
            androidx.compose.ui.test.hasTestTag("tool-before-act1-2") and
                androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("tool-before-bubble-act1-2")),
        ).assertTextEquals("马上回来")
    }

    @Test fun silentWriteWithPendingStickerDropsWastedDraftLocksShownAndKeepsReadBefore(): Unit = runBlocking {
        val ledger = ChatLedger(store)
        addSticker("笑嘻嘻", Color.rgb(255, 200, 120))
        val stickerOffer = requireNotNull(StickerCandidates.load(store))
        val cfg = testConfig()

        // Sub-case A: 3-hop online bug (Step 0 bad write + send_sticker -> Step 1 valid write -> Step 2 send_sticker final).
        val turnA = ledger.begin(friend.id, "记住我爱喝热可可", "cfg")
        val refsA = repo.references(friend.id, "记住我爱喝热可可", turnA.userMessageId)
        val baseA = CompanionPrompt.build(friend, RolePrompts(), emptyList(), "记住我爱喝热可可") as PromptBuild.Ready
        val activitiesA = CopyOnWriteArrayList<ChatToolActivity>()
        val lockedCallsA = AtomicInteger()
        val toolsA = MemoryTools(
            repo = repo,
            turn = turnA,
            input = "记住我爱喝热可可",
            initial = refsA,
            stickerOffer = stickerOffer,
            hopShown = { false },
            onSilentWriteLocked = { _, _ -> lockedCallsA.incrementAndGet() },
            active = { true },
        )
        var stepA = 0
        val clientA = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return when (stepA++) {
                    0 -> TextChatResult.Success(
                        "不好意思刚才记错了\n\n我马上改过来\n\n马上就好",
                        listOf(
                            ChatToolCall("w-bad", "agent_memory_update", JSONObject().put("op", "add").put("content", "爱喝热可可").put("quote", "根本不存在的原话").put("category", "PREFERENCE_BOUNDARY").put("about", "USER").toString()),
                            ChatToolCall("s-0", SendSticker.NAME, stickerCallArgs("笑嘻嘻")),
                        ),
                    )
                    1 -> TextChatResult.Success(
                        "",
                        listOf(
                            ChatToolCall("w-ok", "agent_memory_update", JSONObject().put("op", "add").put("content", "爱喝热可可").put("quote", "记住我爱喝热可可").put("category", "PREFERENCE_BOUNDARY").put("about", "USER").toString()),
                        ),
                    )
                    else -> TextChatResult.Success(
                        "好啦，记住了你爱喝热可可。",
                        listOf(ChatToolCall("s-final", SendSticker.NAME, stickerCallArgs("笑嘻嘻"))),
                    )
                }
            }
        }
        val resA = toolsA.run(cfg, "k", baseA.request, clientA, onToolActivity = { activitiesA += it }) as TextChatResult.Success
        assertEquals("好啦，记住了你爱喝热可可。", resA.text)
        assertEquals(0, lockedCallsA.get())
        val firstWriteA = activitiesA.first { it.tool == "agent_memory_update" }
        assertEquals("wasted draft from silentWrite+sticker hop must stay empty", "", firstWriteA.before)
        assertTrue(firstWriteA.id in toolsA.silentWriteActivityIds)
        assertTrue(activitiesA.none { "不好意思刚才记错了" in it.before })
        ledger.cancel(turnA.id, turnA.attempt)

        // Sub-case B: proseShown == true locks shown prose without exposing activity.before.
        val turnB = ledger.begin(friend.id, "记住我爱吃草莓", "cfg")
        val refsB = repo.references(friend.id, "记住我爱吃草莓", turnB.userMessageId)
        val baseB = CompanionPrompt.build(friend, RolePrompts(), emptyList(), "记住我爱吃草莓") as PromptBuild.Ready
        val activitiesB = CopyOnWriteArrayList<ChatToolActivity>()
        val lockedCallsB = AtomicInteger()
        val toolsB = MemoryTools(
            repo = repo,
            turn = turnB,
            input = "记住我爱吃草莓",
            initial = refsB,
            stickerOffer = stickerOffer,
            hopShown = { true },
            onSilentWriteLocked = { _, _ -> lockedCallsB.incrementAndGet() },
            active = { true },
        )
        var stepB = 0
        val clientB = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return when (stepB++) {
                    0 -> TextChatResult.Success(
                        "已经展示过的过渡话",
                        listOf(
                            ChatToolCall("wb-bad", "agent_memory_update", JSONObject().put("op", "add").put("content", "爱吃草莓").put("quote", "不存在的引用").put("category", "PREFERENCE_BOUNDARY").put("about", "USER").toString()),
                            ChatToolCall("sb-0", SendSticker.NAME, stickerCallArgs("笑嘻嘻")),
                        ),
                    )
                    else -> TextChatResult.Success("收尾完成")
                }
            }
        }
        toolsB.run(cfg, "k", baseB.request, clientB, onToolActivity = { activitiesB += it })
        assertEquals(1, lockedCallsB.get())
        assertEquals("", activitiesB.first { it.tool == "agent_memory_update" }.before)
        ledger.cancel(turnB.id, turnB.attempt)

        // Sub-case C: genuine read tool hop keeps beforeTool unchanged.
        val turnC = ledger.begin(friend.id, "查一下之前的事", "cfg")
        val refsC = repo.references(friend.id, "查一下之前的事", turnC.userMessageId)
        val baseC = CompanionPrompt.build(friend, RolePrompts(), emptyList(), "查一下之前的事") as PromptBuild.Ready
        val activitiesC = CopyOnWriteArrayList<ChatToolActivity>()
        val toolsC = MemoryTools(
            repo = repo,
            turn = turnC,
            input = "查一下之前的事",
            initial = refsC,
            active = { true },
        )
        var stepC = 0
        val clientC = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return when (stepC++) {
                    0 -> TextChatResult.Success(
                        "先帮你翻一下记忆",
                        listOf(ChatToolCall("r-0", "agent_recall_search", JSONObject().put("query", "草莓").toString())),
                    )
                    else -> TextChatResult.Success("查好啦")
                }
            }
        }
        toolsC.run(cfg, "k", baseC.request, clientC, onToolActivity = { activitiesC += it })
        assertEquals("先帮你翻一下记忆", activitiesC.first { it.tool == "agent_recall_search" }.before)
        ledger.cancel(turnC.id, turnC.attempt)
    }

    @Test fun batchCrossLineQuoteWithBlankStickerStagesCommitsAndRejectsTamperedExtra(): Unit = runBlocking {
        val ledger = ChatLedger(store)
        val catSticker = addSticker("猫猫", Color.rgb(180, 210, 255))
        val t1 = ledger.begin(friend.id, "周六一起去公园", "cfg")
        ledger.cancel(t1.id, t1.attempt)
        val t2 = ledger.begin(friend.id, "记得带野餐垫", "cfg")
        ledger.cancel(t2.id, t2.attempt)
        val t3 = ledger.begin(friend.id, "", "cfg", sticker = catSticker)
        val m1 = Message(t1.userMessageId, friend.id, "周六一起去公园", true, messageCreatedAt(t1.userMessageId))
        val m2 = Message(t2.userMessageId, friend.id, "记得带野餐垫", true, messageCreatedAt(t2.userMessageId))
        store.savePreference(ReplyDelay.BATCH_PREFIX + t3.id, t1.userMessageId.toString())

        val refs = repo.references(friend.id, "", t3.userMessageId)
        val built = CompanionPrompt.build(
            friend, RolePrompts(), listOf(m1, m2), " ",
            inputSticker = catSticker,
            currentMessageId = t3.userMessageId,
        ) as PromptBuild.Ready
        val tools = MemoryTools(repo, t3, "", refs, active = { true })
        var step = 0
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return when (step++) {
                    0 -> TextChatResult.Success(
                        "",
                        listOf(
                            ChatToolCall(
                                "batch-w1",
                                "agent_memory_update",
                                JSONObject()
                                    .put("op", "add")
                                    .put("content", "周六带野餐垫去公园")
                                    .put("quote", "周六一起去公园\n记得带野餐垫")
                                    .put("category", "COMMITMENT_OPEN")
                                    .put("about", "BOTH")
                                    .toString(),
                            ),
                        ),
                    )
                    else -> {
                        val toolOut = JSONObject(request.messages.last { it.role == "tool" }.content)
                        assertTrue("expected cross-line stage success: $toolOut", toolOut.getBoolean("success"))
                        TextChatResult.Success("记好啦，周六带野餐垫去公园。")
                    }
                }
            }
        }
        val res = tools.run(testConfig(), "k", built.request, client) as TextChatResult.Success
        assertEquals("记好啦，周六带野餐垫去公园。", res.text)
        val rawStage = store.preference("memory-tools:${t3.id}:${t3.attempt}", "")
        val stagedArr = JSONArray(rawStage)
        assertEquals(1, stagedArr.length())
        val stagedObj = stagedArr.getJSONObject(0)
        assertEquals(t2.userMessageId, stagedObj.getLong("source_turn"))
        assertEquals(1, stagedObj.getJSONArray("extra_sources").length())
        assertEquals(t1.userMessageId, stagedObj.getJSONArray("extra_sources").getJSONObject(0).getLong("source_turn"))

        val effects = tools.receivedEffects()
        assertTrue(
            ledger.finishWithMemory(
                t3.id,
                t3.attempt,
                res.text,
                onCompleted = { db -> assertTrue(tools.commit(db, effects)) },
            ),
        )
        val saved = repo.memories(friend.id).single { it.valid }
        assertEquals(listOf(t2.userMessageId, t1.userMessageId), saved.evidence.map { it.source.turnId })
        assertTrue(saved.evidence.none { it.source.turnId == t3.userMessageId })

        // Verify tampering with the extra source (t1) before commit strictly throws SOURCE_CHANGED.
        val t4 = ledger.begin(friend.id, "周五去河边", "cfg")
        ledger.cancel(t4.id, t4.attempt)
        val t5 = ledger.begin(friend.id, "带两杯奶茶", "cfg")
        ledger.cancel(t5.id, t5.attempt)
        val t6 = ledger.begin(friend.id, "", "cfg", sticker = catSticker)
        val m4 = Message(t4.userMessageId, friend.id, "周五去河边", true, messageCreatedAt(t4.userMessageId))
        val m5 = Message(t5.userMessageId, friend.id, "带两杯奶茶", true, messageCreatedAt(t5.userMessageId))
        store.savePreference(ReplyDelay.BATCH_PREFIX + t6.id, t4.userMessageId.toString())
        val refs2 = repo.references(friend.id, "", t6.userMessageId)
        val built2 = CompanionPrompt.build(
            friend, RolePrompts(), listOf(m4, m5), " ",
            inputSticker = catSticker,
            currentMessageId = t6.userMessageId,
        ) as PromptBuild.Ready
        val tools2 = MemoryTools(repo, t6, "", refs2, active = { true })
        var step2 = 0
        val client2 = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                return when (step2++) {
                    0 -> TextChatResult.Success(
                        "",
                        listOf(
                            ChatToolCall(
                                "batch-w2",
                                "agent_memory_update",
                                JSONObject()
                                    .put("op", "add")
                                    .put("content", "周五带奶茶去河边")
                                    .put("quote", "周五去河边\n带两杯奶茶")
                                    .put("category", "COMMITMENT_OPEN")
                                    .put("about", "BOTH")
                                    .toString(),
                            ),
                        ),
                    )
                    else -> TextChatResult.Success("好呀。")
                }
            }
        }
        tools2.run(testConfig(), "k", built2.request, client2)
        // Mutate extra source t4 before commit.
        repo.tx { db ->
            db.execSQL("UPDATE messages SET body=? WHERE id=?", arrayOf<Any>("周五改成去书店", t4.userMessageId))
        }
        val err = runCatching {
            val eff2 = tools2.receivedEffects()
            ledger.finishWithMemory(
                t6.id,
                t6.attempt,
                "好呀。",
                onCompleted = { db -> tools2.commit(db, eff2) },
            )
        }.exceptionOrNull() as? ProcessingRejected
        assertEquals("SOURCE_CHANGED", err?.code)
        assertNull(repo.memories(friend.id).firstOrNull { it.text == "周五带奶茶去河边" })
        assertFalse(repo.memories(friend.id).any { it.text == "周五带奶茶去河边" })
        ledger.cancel(t6.id, t6.attempt)
    }

    @Test fun assistantQuoteToolMixedDeleteRegenerateAndDeletedSource(): Unit = runBlocking {
        val ledger = ChatLedger(store)
        val smile = addSticker("开心", Color.rgb(245, 200, 150))
        val offer = requireNotNull(StickerCandidates.load(store))
        val t1 = ledger.begin(friend.id, "周六一起去海边看日落", "cfg")
        ledger.cancel(t1.id, t1.attempt)
        val t2 = ledger.begin(friend.id, "记得带上相机哦", "cfg")
        val m1 = Message(t1.userMessageId, friend.id, "周六一起去海边看日落", true, messageCreatedAt(t1.userMessageId))
        store.savePreference(ReplyDelay.BATCH_PREFIX + t2.id, t1.userMessageId.toString())

        val built = CompanionPrompt.build(
            friend, RolePrompts(), listOf(m1), "记得带上相机哦",
            currentMessageId = t2.userMessageId,
        ) as PromptBuild.Ready
        val refs = repo.references(friend.id, "记得带上相机哦", t2.userMessageId)
        val tools = MemoryTools(repo, t2, "记得带上相机哦", refs, stickerOffer = offer, active = { true })
        val mergedCalls = listOf(
            ChatToolCall(
                "q-1",
                AssistantReplyQuotes.TOOL_NAME,
                JSONObject().put(
                    "segments",
                    JSONArray()
                        .put(JSONObject().put("text", "好呀，五点半见").put("quote", "去海边看日落"))
                        .put(JSONObject().put("text", "装好胶片机了").put("quote", "带上相机"))
                        .put(JSONObject().put("text", "记得穿薄外套")),
                ).toString(),
            ),
            ChatToolCall(
                "s-1",
                SendSticker.NAME,
                JSONObject().put(
                    "segments",
                    JSONArray().put(JSONObject().put("type", "sticker").put("label", "开心").put("quote", "看日落")),
                ).toString(),
            ),
        )
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                TextChatResult.Success("", mergedCalls)
        }
        val res = tools.run(testConfig(), "k", built.request, client) as TextChatResult.Success
        val parsed = requireNotNull(tools.orderedReply)
        val parts = parsed.parts
        assertEquals(4, parts.size)
        assertEquals(listOf(t1.userMessageId, t2.userMessageId, null, t1.userMessageId), parts.map { it.quoteMessageId })
        val savedQuotes = AssistantReplyQuotes.fromParts(parts)
        assertEquals(mapOf(0 to t1.userMessageId, 1 to t2.userMessageId, 3 to t1.userMessageId), savedQuotes)
        val layout = OrderedChatReply.encode(parts)
        assertTrue(
            ledger.finishWithMemory(
                t2.id, t2.attempt, OrderedChatReply.body(parts),
                onCompleted = { db ->
                    OrderedChatReply.save(db, t2.id, layout)
                    AssistantReplyQuotes.save(db, t2.id, savedQuotes)
                    tools.commit(db, tools.receivedEffects())
                },
                displayReasoning = "",
                sticker = smile,
                layout = layout,
            ),
        )
        val loadedTurn = ledger.all().single { it.id == t2.id }
        assertEquals(savedQuotes, loadedTurn.assistantQuotes)

        // Delete bubble index 0 -> old [1, 2, 3] shift to [0, 1, 2], quotes become {0->t2, 2->t1}.
        val changes = SourceChanges(repo)
        val assistantMsg = store.messagesFor(friend.id).single { it.id == loadedTurn.assistantMessageId }
        val bubblePlan = changes.previewChatBubbleDeletion(assistantMsg, 0, "text", layout)
        assertFalse(changes.confirmChatDeletion(bubblePlan, false))
        val afterBubbleDelete = ledger.all().single { it.id == t2.id }
        assertEquals(mapOf(0 to t2.userMessageId, 2 to t1.userMessageId), afterBubbleDelete.assistantQuotes)

        // Regenerate assistant message while batch sources are intact -> clears chat-assistant-quotes:<turnId>.
        val latestAssistant = store.messagesFor(friend.id).single { it.id == afterBubbleDelete.assistantMessageId }
        val regenPlan = changes.previewRegeneration(latestAssistant)
        changes.confirmRegeneration(regenPlan, false, "cfg")
        val afterRegen = ledger.all().single { it.id == t2.id }
        assertTrue(afterRegen.assistantQuotes.isEmpty())

        // Delete quoted user message t1 -> resolveAssistantQuote returns deleted placeholder.
        val delUserPlan = changes.previewChatDeletion(friend.id, setOf(t1.userMessageId))
        assertFalse(changes.confirmChatDeletion(delUserPlan, false))
        val msgMap = store.messagesFor(friend.id).filterNot { it.deleted }.associateBy { it.id }
        val deletedIds = store.messagesFor(friend.id).filter { it.deleted }.mapTo(hashSetOf()) { it.id }
        val deletedQuote = resolveAssistantQuote(t1.userMessageId, msgMap, deletedIds)
        assertEquals("原消息已删除", deletedQuote.snippet)
    }

    @Test fun assistantQuoteBackupReplaceAndAddRemapMessageIds(): Unit = runBlocking {
        val ledger = ChatLedger(store)
        val t1 = ledger.begin(friend.id, "明早八点吃早饭", "cfg")
        ledger.cancel(t1.id, t1.attempt)
        val t2 = ledger.begin(friend.id, "想喝豆浆和油条", "cfg")
        val parts = listOf(
            ReplyPart("早饭我定好闹钟啦", false, quoteMessageId = t1.userMessageId),
            ReplyPart("豆浆要温的还是冰的？", false, quoteMessageId = t2.userMessageId),
            ReplyPart("早点睡哦", false),
        )
        val savedQuotes = AssistantReplyQuotes.fromParts(parts)
        val layout = OrderedChatReply.encode(parts)
        assertTrue(
            ledger.finishWithMemory(
                t2.id, t2.attempt, OrderedChatReply.body(parts),
                onCompleted = { db ->
                    OrderedChatReply.save(db, t2.id, layout)
                    AssistantReplyQuotes.save(db, t2.id, savedQuotes)
                },
                displayReasoning = "",
                layout = layout,
            ),
        )
        val vault = ModelVault(context, "p9-quote-backup-${System.nanoTime()}")
        val bytes = BackupRepository(store, vault).export(friend.id).use { exported ->
            ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
        }

        // Verify ADD restore remaps turnId and messageIds cleanly.
        val addDbName = "v237p9-add-${System.nanoTime()}.db"
        try {
            Store(context, addDbName).use { target ->
                val importer = BackupRepository(target, vault)
                val restoredRole = BackupArchive.read(bytes.inputStream()).use { pack ->
                    importer.commit(importer.preview(pack, "ADD")).single()
                }
                val restoredMsgs = target.messagesFor(restoredRole).filter { it.mine }.sortedBy { it.id }
                val restoredTurn = ChatLedger(target).all().single { it.friendId == restoredRole && it.assistantMessageId != null }
                assertEquals(mapOf(0 to restoredMsgs[0].id, 1 to restoredMsgs[1].id), restoredTurn.assistantQuotes)
                assertEquals(2, restoredTurn.assistantQuotes.size)
            }
        } finally {
            context.deleteDatabase(addDbName)
        }

        // Verify REPLACE restore remaps turnId and messageIds cleanly.
        val replaceDbName = "v237p9-rep-${System.nanoTime()}.db"
        try {
            Store(context, replaceDbName).use { target ->
                target.add(listOf(Friend("old-role", "旧角色", "待替换")), false)
                val importer = BackupRepository(target, vault)
                val restoredRole = BackupArchive.read(bytes.inputStream()).use { pack ->
                    importer.commit(importer.preview(pack, "REPLACE", "old-role"), confirmed = true).single()
                }
                val restoredMsgs = target.messagesFor(restoredRole).filter { it.mine }.sortedBy { it.id }
                val restoredTurn = ChatLedger(target).all().single { it.friendId == restoredRole && it.assistantMessageId != null }
                assertEquals(mapOf(0 to restoredMsgs[0].id, 1 to restoredMsgs[1].id), restoredTurn.assistantQuotes)
                assertEquals(2, restoredTurn.assistantQuotes.size)
            }
        } finally {
            context.deleteDatabase(replaceDbName)
            vault.list().forEach { vault.delete(it.id) }
        }
    }
}
