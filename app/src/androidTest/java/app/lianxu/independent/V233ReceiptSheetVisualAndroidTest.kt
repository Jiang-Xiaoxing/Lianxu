package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class V233ReceiptSheetVisualAndroidTest {
    @get:Rule val ui = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val evidence get() = File(context.getExternalFilesDir(null), "research-233").apply { mkdirs() }
    private val dark = mutableStateOf(false)

    private fun shot(name: String) {
        ui.waitForIdle()
        android.os.SystemClock.sleep(450)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try {
            File(evidence, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun sameTurnRetractTrimsRecallRefsPreservesBeforeAndScrubsOnDeleteOrForget() = runBlocking {
        val dbName = "v233-receipt-${System.nanoTime()}.db"
        val store = Store(context, dbName)
        try {
            val repo = ProcessingRepository(store)
            val role = "r-233"
            store.addConfigured(Friend(role, "晚星", "温和"), RolePrompts(characterDefinition = "合成角色"))
            val ledger = ChatLedger(store)
            val turn = ledger.begin(role, "帮我删掉旧习惯", "cfg")

            val memDeleted = "mem-del"
            val longBody = "合成被删旧记忆：" + "甲乙丙丁戊己庚辛".repeat(80)
            val refDel = RecallContentRef("memory", memDeleted, 1, "full", stableDigest("d0"), 0, 4)
            val refKeep1 = RecallContentRef("memory", "mem-k1", 1, "full", stableDigest("d1"), 0, 4)
            val refKeep2 = RecallContentRef("memory", "mem-k2", 1, "full", stableDigest("d2"), 0, 4)
            val refMsg = RecallContentRef("message", "77", 1, "full", stableDigest("d3"), 0, 4)

            val recall4 = ChatToolActivity(
                "rec-4", 1, "让我想一想", "success", before = "先翻四条",
                kind = ChatToolActivity.READ, tool = "agent_recall_search",
                recallRefs = listOf(refDel, refKeep1, refKeep2, refMsg),
            )
            val recall1 = ChatToolActivity(
                "rec-1", 1, "让我想一想", "success", before = "只翻到即将删掉的那条",
                kind = ChatToolActivity.READ, tool = "agent_memory_read",
                recallRefs = listOf(refDel),
            )
            val writeDup = ChatToolActivity(
                "w-dup", 1, "正在记住", "staged",
                kind = ChatToolActivity.WRITE, tool = "agent_memory_update",
                operation = "dig-dup", retracts = false,
            )
            val writeRet = ChatToolActivity(
                "w-ret", 1, "正在撤掉这条", "staged",
                kind = ChatToolActivity.WRITE, tool = "agent_memory_update",
                operation = "dig-ret", retracts = true,
            )
            repo.tx { db ->
                listOf(recall4, recall1, writeDup, writeRet).forEach { ChatToolJournal.put(db, turn.id, it) }
                ChatToolJournal.linkMemory(
                    db = db,
                    turn = turn.id,
                    attempt = 1,
                    written = emptyMap(),
                    retracted = setOf("dig-dup", "dig-ret"),
                    retractedTexts = mapOf(
                        "dig-dup" to longBody.take(460),
                        "dig-ret" to longBody.take(460),
                    ),
                    retractedMemoryIds = setOf(memDeleted),
                )
            }
            val savedRows = repo.read { db -> ChatToolJournal.read(db, turn.id) }.associateBy { it.id }
            val r4 = savedRows.getValue("rec-4")
            val r4Refs = r4.recallRefs.orEmpty()
            assertEquals("must remove only deleted memory ref and keep 2 memories + 1 message", 3, r4Refs.size)
            assertTrue(r4Refs.none { it?.kind == "memory" && it.id == memDeleted })
            assertTrue(r4Refs.any { it?.kind == "message" && it.id == "77" })

            val r1 = savedRows.getValue("rec-1")
            assertNull("1->0 recall row must clear recallRefs", r1.recallRefs)
            assertEquals(ChatToolActivity.RETRACTED_ONLY_RECALL, r1.operation)
            assertEquals("只翻到即将删掉的那条", r1.before)

            val wRet = savedRows.getValue("w-ret")
            assertEquals(ChatToolActivity.RETRACTED, wRet.state)
            assertEquals(460, wRet.detail.length)
            assertNull(wRet.memoryId)

            val finished = savedRows.values.filter { it.belowReply() }
            val writes = replyReceiptWrites(finished)
            assertEquals("same-attempt add-then-retract sharing detail must dedupe to 1", 1, writes.size)
            assertEquals("w-ret", writes.single().id)
            val recallsOnly = finished.filter { it.tool in ChatToolActivity.RECALL_TOOLS && it.operation != ChatToolActivity.RETRACTED_ONLY_RECALL }
            assertEquals(listOf("rec-4"), recallsOnly.map { it.id })

            // Backup must scrub RETRACTED detail and pass validateBackup + remapBackup.
            val backupRaw = repo.read { db -> ChatToolJournal.forBackup(com.google.gson.Gson().toJson(ChatToolJournal.read(db, turn.id)), setOf("mem-k1", "mem-k2"), setOf(77L)) }
            assertFalse("backup must not leak deleted memory body", backupRaw.contains("合成被删旧记忆"))
            ChatToolJournal.validateBackup(backupRaw, setOf("mem-k1", "mem-k2"), setOf(77L))
            val remapped = ChatToolJournal.remapBackup(backupRaw, mapOf("mem-k1" to "new-k1", "mem-k2" to "new-k2"), mapOf(77L to 99L))
            ChatToolJournal.validateBackup(remapped, setOf("new-k1", "new-k2"), setOf(99L))

            // SourceChanges.confirm(retract = true) must scrub local RETRACTED detail snapshot.
            assertTrue(ledger.finish(turn.id, turn.attempt, "已帮你删掉。"))
            val srcChanges = SourceChanges(repo)
            val impact = srcChanges.preview(role, turn.userMessageId, "user", "", retract = true)
            srcChanges.confirm(impact)
            val afterForget = repo.read { db -> ChatToolJournal.read(db, turn.id) }.single { it.id == "w-ret" }
            assertEquals("forgetting source must scrub local retracted detail", "", afterForget.detail)

            // SourceChanges.confirmChatDeletion must also scrub local RETRACTED detail snapshot.
            val turn2 = ledger.begin(role, "第二轮撤回", "cfg")
            repo.tx { db ->
                ChatToolJournal.put(db, turn2.id, ChatToolActivity(
                    "w-ret-2", 1, "正在撤掉这条", ChatToolActivity.RETRACTED,
                    detail = "删除消息时应同步擦除的原文",
                    kind = ChatToolActivity.WRITE, tool = "agent_memory_update",
                    operation = "dig-2", retracts = true,
                ))
            }
            assertTrue(ledger.finish(turn2.id, turn2.attempt, "好的。"))
            val assistant2Id = requireNotNull(ledger.all().single { it.id == turn2.id }.assistantMessageId)
            val delPlan = srcChanges.previewChatDeletion(role, setOf(turn2.userMessageId, assistant2Id))
            srcChanges.confirmChatDeletion(delPlan, deleteMemories = false)
            val afterChatDel = repo.read { db -> ChatToolJournal.read(db, turn2.id) }.single { it.id == "w-ret-2" }
            assertEquals("deleting chat messages must scrub local retracted detail", "", afterChatDel.detail)
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test fun singleOnlyRetractedRecallDoesNotRenderEmptyRecallTabOrUnavailable() {
        val rOnly = ChatToolActivity(
            "rec-only", 1, "让我想一想", "success", before = "先想一下",
            kind = ChatToolActivity.READ, tool = "agent_recall_search",
            operation = ChatToolActivity.RETRACTED_ONLY_RECALL, recallRefs = null,
        )
        val retracted = ChatToolActivity(
            "ret-only", 1, "正在撤掉这条", ChatToolActivity.RETRACTED,
            detail = "每周四去西街买肉桂卷",
            kind = ChatToolActivity.WRITE, tool = "agent_memory_update",
            operation = "dig-only", retracts = true,
        )
        ui.setContent {
            LianxuTheme {
                val receipt = rememberReplyReceipt(listOf(rOnly, retracted), null, emptyList())
                ReplyReceiptSheet(receipt, { listOf(RecallContentPart.Unavailable) }, { null }, { MemoryPillDetails.Unavailable }) {}
            }
        }
        ui.onNodeWithTag("receipt-tab-recall").assertDoesNotExist()
        ui.onNodeWithText("详情不可用").assertDoesNotExist()
        ui.onNodeWithTag("write-memory-retracted-ret-only").assertIsDisplayed()
        ui.onNodeWithText("已删除记忆").assertIsDisplayed()
        ui.onNodeWithText("每周四去西街买肉桂卷").assertIsDisplayed()
    }

    @Test fun captureReceiptRecallThreadAndWriteCardLightAndDark() {
        val recallLong = "喜欢在下雨的周五傍晚绕去河边那家老书店，坐在二楼靠窗的木桌边慢慢翻看旧散文集，顺手点一杯不加糖的热桂花乌龙，等外面的石板路被路灯照得发亮再慢慢走回家。路过巷口花店时还会买一小束洋甘菊插在书桌角的玻璃瓶里，顺便记下当天值得留着的小事，周末上午如果有阳光再泡一壶淡茶把本周读完的句子整理一遍。"
        val recallParts = listOf(
            RecallContentPart.Text("平时喝咖啡偏爱冰美式，不加糖也不加奶，上午一般只喝半杯。"),
            RecallContentPart.Text(recallLong),
            RecallContentPart.Text("家里窗台上养着两盆耐阴的小蕨类，每周三晚上喷一次水。"),
        )
        val r1 = ChatToolActivity(
            "r1", 1, "让我想一想", "success",
            kind = ChatToolActivity.READ, tool = "agent_recall_search",
            recallRefs = listOf(
                RecallContentRef("memory", "k1", 1, "full", "a", 0, 1),
                RecallContentRef("memory", "k2", 1, "full", "b", 0, 1),
                RecallContentRef("memory", "k3", 1, "full", "c", 0, 1),
            ),
        )
        val retracted = ChatToolActivity(
            "ret-1", 1, "正在撤掉这条", ChatToolActivity.RETRACTED,
            detail = "每周二晚上去南街游泳馆练自由泳，游完喝热豆浆。",
            kind = ChatToolActivity.WRITE, tool = "agent_memory_update",
            operation = "dig-r", retracts = true,
        )
        val batch = MemoryPill("b-233", "role", 1, 2, 1)
        val batchDetails = MemoryPillDetails.Available(listOf(
            BatchMemoryDetail("upd-1", 2, "周五傍晚现在改去街角新开的小茶室看书。", updated = true),
            BatchMemoryDetail("new-2", 1, "最近开始在睡前记三行简短的日常手帐。", updated = false),
        ))
        val source = ResearchEvidence("老书店营业时间公告", "https://example.invalid/hours", "周二至周日 10:00-21:00 开放。")
        val task = ResearchTask(
            "rt", "role", "turn", 1, 1, 1, "public", "书店营业时间", "stamp", "done", 3, false,
            JSONArray(listOf(source.json())).toString(), "九点关门", 2, 1,
        )
        ui.setContent {
            LianxuTheme(dark.value) {
                Box(Modifier.fillMaxSize().background(ChatBackground)) {
                    val receipt = rememberReplyReceipt(listOf(r1, retracted), task, listOf(batch))
                    ReplyReceiptSheet(
                        receipt = receipt,
                        loadRecall = { recallParts },
                        loadMemory = { null },
                        loadBatch = { batchDetails },
                        ownerId = "v233-visual",
                    ) {}
                }
            }
        }
        // Verify tabs and capture all 4 light/dark screens.
        ui.onNodeWithTag("receipt-tab-record").assertIsDisplayed().assertTextContains("记忆变动")
        ui.onNodeWithTag("receipt-tab-recall").assertIsDisplayed().assertTextContains("想起的回忆").assertTextContains("3")
        // Default tab prioritizes RECALL over RECORD when no pure WRITE tab exists.
        ui.waitUntil(5000) { ui.onAllNodesWithTag("recall-toggle-1").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("recall-toggle-1").assertIsDisplayed().assertTextEquals("展开全文")
        shot("receipt-recall-light")

        ui.onNodeWithTag("receipt-tab-record").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("write-memory-retracted-ret-1").fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithTag("receipt-total-count").assertCountEquals(0)
        ui.onNodeWithTag("write-memory-retracted-ret-1").assertIsDisplayed()
        ui.onNodeWithTag("batch-memory-updated-upd-1").assertIsDisplayed()
        ui.onNodeWithTag("batch-memory-added-new-2").assertIsDisplayed()
        (1..3).forEach { idx ->
            ui.onNodeWithTag("memory-change-index-$idx").assertIsDisplayed().assertTextEquals("$idx")
        }
        ui.onNodeWithText("已删除记忆").assertIsDisplayed()
        ui.onNodeWithText("已更新旧记忆").assertIsDisplayed()
        ui.onNodeWithText("新记下").assertIsDisplayed()
        shot("receipt-write-light")

        ui.runOnIdle { dark.value = true }
        ui.waitForIdle()
        ui.onNodeWithText("已删除记忆").assertIsDisplayed()
        ui.onNodeWithText("已更新旧记忆").assertIsDisplayed()
        ui.onNodeWithText("新记下").assertIsDisplayed()
        shot("receipt-write-dark")
        shot("receipt-changes-b-dark")

        ui.onNodeWithTag("receipt-tab-recall").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("recall-toggle-1").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("recall-toggle-1").assertIsDisplayed()
        shot("receipt-recall-dark")
    }

    @Test fun crossTurnDeletingSourceTurnScrubsRetractedDetailAndRoleDeletionClearsIndex() {
        val dbName = "v233-xturn-${System.nanoTime()}.db"
        val vaultName = "v233-xturn-${System.nanoTime()}"
        val store = Store(context, dbName)
        val vault = ModelVault(context, vaultName, store)
        val cfg = ModelConfig("c-x", "合成", "custom", "https://example.invalid/v1", "mock", 64000, 2048)
        val role = "r-xturn"
        val fact = "周三傍晚总在南街旧茶馆下棋"
        val scrubbedActivities = mutableListOf<ChatToolActivity>()
        try {
            runBlocking {
                store.addConfigured(Friend(role, "晚星", "温和"), RolePrompts(characterDefinition = "合成角色"))
                vault.save(cfg, "synthetic-only")
                val repo = ProcessingRepository(store)
                repo.saveMemoryRules(MemoryRules(immediateWrite = true, proactiveRecall = false))
                val ledger = ChatLedger(store)

                // Turn A adds an ordinary memory referencing Turn A's userMessageId.
                val turnA = ledger.begin(role, fact, cfg.id)
                val refsA = repo.references(role, fact, turnA.userMessageId)
                val reqA = TextChatRequest(listOf(WireMessage("system", "rules"), WireMessage("user", fact, sourceMessageId = turnA.userMessageId.toString())))
                val toolsA = MemoryTools(repo, turnA, fact, refsA, allowWrite = true) { true }
                var stepA = 0
                val resA = toolsA.run(cfg, "synthetic-only", reqA, object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                        if (stepA++ == 0) TextChatResult.Success("", listOf(
                            ChatToolCall("add-a", "agent_memory_update", """{"op":"add","content":"$fact","quote":"$fact","category":"STATE_FACT","about":"USER"}"""),
                        )) else TextChatResult.Success("记下啦。")
                })
                assertTrue(resA is TextChatResult.Success)
                assertTrue(ledger.finishWithMemory(turnA.id, turnA.attempt, "记下啦。", onCompleted = { toolsA.commit(it) }))
                assertEquals(1, repo.memories(role).count { it.valid && it.text == fact })

                // Turn B retracts that memory via target_text.
                val inputB = "把南街旧茶馆下棋那条删掉"
                val turnB = ledger.begin(role, inputB, cfg.id)
                val refsB = repo.references(role, inputB, turnB.userMessageId)
                val reqB = TextChatRequest(listOf(
                    WireMessage("system", "rules"),
                    WireMessage("system", "核心记忆:\n现状与事实 · 用户：$fact", memoryIds = repo.memories(role).map { it.id }),
                    WireMessage("user", inputB, sourceMessageId = turnB.userMessageId.toString()),
                ))
                val toolsB = MemoryTools(repo, turnB, inputB, refsB, allowWrite = true) { true }
                var stepB = 0
                val resB = toolsB.run(cfg, "synthetic-only", reqB, object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                        if (stepB++ == 0) TextChatResult.Success("", listOf(
                            ChatToolCall("ret-b", "agent_memory_update", """{"op":"retract","target_text":"$fact","quote":""}"""),
                        )) else TextChatResult.Success("好，这条我不记着了。")
                }, onToolActivity = { act -> repo.tx { db -> ChatToolJournal.put(db, turnB.id, act) } })
                assertTrue(resB is TextChatResult.Success)
                assertTrue(ledger.finishWithMemory(turnB.id, turnB.attempt, "好，这条我不记着了。", onCompleted = { toolsB.commit(it) }))
                assertTrue(repo.memories(role).isEmpty())

                val beforeRetract = repo.read { db -> ChatToolJournal.read(db, turnB.id) }.single { it.state == ChatToolActivity.RETRACTED }
                assertEquals(fact, beforeRetract.detail)
                val indexKey = ChatToolJournal.retractedSourceKey(role)
                val indexBefore = store.preference(indexKey, "")
                assertTrue("retracted source index must record Turn A userMessageId", indexBefore.contains(turnA.userMessageId.toString()))

                // Backup must exclude the local source index and scrub RETRACTED detail.
                val backup = BackupRepository(store, vault)
                val exported = backup.export(role).use { e -> e.root.toString() }
                assertFalse("backup must exclude retracted-receipt-sources index", exported.contains(ChatToolJournal.RETRACTED_SOURCE_PREFIX))
                val turnBExport = backup.export(role).use { e ->
                    e.root.getAsJsonArray("roles")[0].asJsonObject.getAsJsonObject("preferences")?.get(ChatToolJournal.key(turnB.id))?.asString.orEmpty()
                }
                assertFalse("backup receipt must not leak deleted memory body", turnBExport.contains(fact))
                assertTrue("backup receipt must keep retracted state", turnBExport.contains(ChatToolActivity.RETRACTED))

                // Delete Turn A: Turn B's RETRACTED detail and local index must be scrubbed atomically.
                val srcChanges = SourceChanges(repo)
                val assistantAId = requireNotNull(ledger.all().single { it.id == turnA.id }.assistantMessageId)
                val delPlan = srcChanges.previewChatDeletion(role, setOf(turnA.userMessageId, assistantAId))
                srcChanges.confirmChatDeletion(delPlan, deleteMemories = false)

                val afterRows = repo.read { db -> ChatToolJournal.read(db, turnB.id) }
                val afterRetract = afterRows.single { it.state == ChatToolActivity.RETRACTED }
                assertEquals("deleting Turn A must scrub Turn B retracted detail", "", afterRetract.detail)
                assertEquals("deleting Turn A must remove drained local index", "", store.preference(indexKey, ""))
                scrubbedActivities.addAll(afterRows)

                // Re-seed an index entry and verify deleteRole wipes it cleanly.
                repo.tx { db ->
                    ChatToolJournal.recordRetractedSources(db, role, turnB.id, turnB.attempt, mapOf("op-keep" to listOf(999L)))
                }
                assertTrue(store.preference(indexKey, "").isNotBlank())
                backup.deleteRole(backup.previewRoleDeletion(role), true)
                assertEquals("deleting role must wipe retracted-receipt-sources key", "", store.preference(indexKey, ""))
            }

            // UI check: scrubbed Turn B receipt still opens and shows "已删除记忆" + "这条不记了" without original text.
            ui.setContent {
                LianxuTheme {
                    val receipt = rememberReplyReceipt(scrubbedActivities, null, emptyList())
                    assertTrue(receipt.hasDetails)
                    ReplyReceiptSheet(receipt, { emptyList() }, { null }, { MemoryPillDetails.Unavailable }) {}
                }
            }
            ui.onNodeWithText("已删除记忆").assertIsDisplayed()
            ui.onNodeWithText("这条不记了").assertIsDisplayed()
            ui.onNodeWithText(fact, substring = true).assertDoesNotExist()
        } finally {
            runCatching { vault.list().forEach { vault.delete(it.id) } }
            store.close()
            context.deleteDatabase(dbName)
            File(context.noBackupFilesDir, vaultName).deleteRecursively()
        }
    }
}
