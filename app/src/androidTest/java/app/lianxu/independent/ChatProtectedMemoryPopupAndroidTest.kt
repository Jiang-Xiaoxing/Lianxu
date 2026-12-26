package app.lianxu.independent

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class ChatProtectedMemoryPopupAndroidTest {
    @get:Rule(order = 0) val mock = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun app(): AppState {
        lateinit var v: AppState
        ui.activityRule.scenario.onActivity { v = ViewModelProvider(it)[AppState::class.java] }
        return v
    }

    private fun waitTag(tag: String, timeout: Long = 10_000) = ui.waitUntil(timeout) {
        ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun shot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val out = File(inst.targetContext.getExternalFilesDir(null), "research-230").apply { mkdirs() }
        ui.waitForIdle()
        inst.uiAutomation.waitForIdle(400, 4000)
        android.os.SystemClock.sleep(1000)
        val image = inst.uiAutomation.takeScreenshot()
        try {
            File(out, "$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun lockedAndCoreStagePendingWhilePlainManualWritesDirectly() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "protected-mem-${System.nanoTime()}.db"
        val store = Store(ctx, dbName)
        val repo = ProcessingRepository(store)
        try {
            val role = "r-prot"
            store.add(listOf(Friend(role, "晚星", "测试")), demoGreeting = false)
            repo.saveMemoryRules(MemoryRules(immediateWrite = true))
            val ledger = ChatLedger(store)
            val prev = ledger.begin(role, "我以前爱喝冰美式，后来改喝温水", "cfg")
            assertTrue(ledger.finish(prev.id, prev.attempt, "记下啦。"))
            val ref = SourceRef(role, prev.userMessageId, 1L)
            val ev = MemoryEvidence(ref, "user", "我以前爱喝冰美式，后来改喝温水", "我以前爱喝冰美式，后来改喝温水", System.currentTimeMillis(), "UTC")

            val input = "帮我删掉冰美式和温水两条，把旧偏好改成温乌龙茶，手写笔记改成晚上早点睡"
            val turn = ledger.begin(role, input, "cfg")
            val mLocked = StoredMemory("m-locked", role, MemoryCategory.PREFERENCE_BOUNDARY, "只喝冰美式", core = false, locked = true, manual = false, about = MemoryAbout.USER, evidence = listOf(ev))
            val mCoreDel = StoredMemory("m-core-del", role, MemoryCategory.PREFERENCE_BOUNDARY, "晨起喝温水", core = true, locked = false, manual = false, about = MemoryAbout.USER, evidence = listOf(ev))
            val mCoreUpd = StoredMemory("m-core-upd", role, MemoryCategory.PREFERENCE_BOUNDARY, "午后爱喝红茶", core = true, locked = false, manual = false, about = MemoryAbout.USER, evidence = listOf(ev))
            val mManualDel = StoredMemory("m-man-del", role, MemoryCategory.STATE_FACT, "旧手写便签可删", core = false, locked = false, manual = true, about = MemoryAbout.USER, evidence = listOf(ev))
            val mManualUpd = StoredMemory("m-man-upd", role, MemoryCategory.STATE_FACT, "晚上十二点睡", core = false, locked = false, manual = true, about = MemoryAbout.USER, evidence = listOf(ev))
            repo.tx { db -> listOf(mLocked, mCoreDel, mCoreUpd, mManualDel, mManualUpd).forEach { repo.saveMemory(db, it) } }

            val initial = repo.references(role, input, turn.userMessageId)
            val step = intArrayOf(0)
            val cfg = ModelConfig("c", "测试", "custom", "https://example.invalid/v1", "fixture", 64000, 2048)
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    if (step[0]++ == 0) {
                        val wireText = request.messages.joinToString("\n") { it.content }
                        assertFalse(wireText.contains("[已有记忆编号]"))
                        return TextChatResult.Success(
                            "",
                            toolCalls = listOf(
                                ChatToolCall("c1", "agent_memory_update", """{"op":"retract","target_text":"只喝冰美式","quote":""}"""),
                                ChatToolCall("c2", "agent_memory_update", """{"op":"retract","target_text":"晨起喝温水","quote":""}"""),
                                ChatToolCall("c3", "agent_memory_update", """{"op":"update","target_text":"午后爱喝红茶","content":"午后改喝温乌龙茶","category":"PREFERENCE_BOUNDARY","about":"USER","quote":"温乌龙茶"}"""),
                                ChatToolCall("c4", "agent_memory_update", """{"op":"retract","target_text":"旧手写便签可删","quote":""}"""),
                                ChatToolCall("c5", "agent_memory_update", """{"op":"update","target_text":"晚上十二点睡","content":"晚上早点睡","category":"STATE_FACT","about":"USER","quote":"晚上早点睡"}"""),
                            ),
                        )
                    }
                    return TextChatResult.Success("好呀，已经按你说的整理好了。")
                }
            }
            val tools = MemoryTools(repo, turn, input, initial, allowWrite = true, active = { true })
            val req = CompanionPrompt.build(Friend(role, "晚星", "测试"), RolePrompts(), emptyList(), input, initial.valid) as PromptBuild.Ready
            val res = tools.run(cfg, "synthetic-only", req.request, client)
            assertTrue(res is TextChatResult.Success)
            assertTrue(ledger.finish(turn.id, turn.attempt, (res as TextChatResult.Success).text))
            repo.tx { db -> tools.commit(db) }

            val rows = repo.memories(role).associateBy { it.id }
            assertNotNull("锁定记忆必须保留待确认", rows["m-locked"])
            assertNotNull("核心记忆删除必须保留待确认", rows["m-core-del"])
            assertEquals("核心记忆修改必须保留原值待确认", "午后爱喝红茶", rows["m-core-upd"]?.text)
            assertNull("普通手写记忆应直接删除", rows["m-man-del"])
            assertEquals("普通手写记忆应直接更新", "晚上早点睡", rows["m-man-upd"]?.text)

            val cands = repo.candidates(role)
            assertEquals(3, cands.size)
            assertTrue(cands.all { it.reason.startsWith("锁定或核心记忆受保护") })
            assertEquals(setOf("m-locked", "m-core-del", "m-core-upd"), cands.mapNotNull { it.targetId }.toSet())
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun chatTopProtectedMemoryCardKeepDeleteModifyAndFiltersOutUnprotected() {
        ui.waitUntil(15_000) { app().ready }
        val vm = app()
        val friend = vm.friends.first()
        val role = friend.id
        runBlocking {
            val ledger = ChatLedger(vm.processing.store)
            val turn = ledger.begin(role, "最近喝红茶有点睡不着，桂花拿铁以后先少喝啦", "cfg")
            assertTrue(ledger.finish(turn.id, turn.attempt, "好呀，记着你最近睡得浅，晚上不催你喝茶。"))
            val ref = SourceRef(role, turn.userMessageId, 1L)
            val ev = MemoryEvidence(ref, "user", "最近喝红茶有点睡不着，桂花拿铁以后先少喝啦", "最近喝红茶有点睡不着，桂花拿铁以后先少喝啦", System.currentTimeMillis(), "UTC")

            val lockedCore = StoredMemory(
                id = "pop-locked-core",
                friendId = role,
                category = MemoryCategory.PREFERENCE_BOUNDARY,
                text = "睡前喜欢喝热桂花拿铁，加一点点蜂蜜和肉桂。",
                core = true,
                locked = true,
                manual = true,
                about = MemoryAbout.USER,
                evidence = listOf(ev),
            )
            val coreModify = StoredMemory(
                id = "pop-core-modify",
                friendId = role,
                category = MemoryCategory.PREFERENCE_BOUNDARY,
                text = "周末下午喜欢泡一壶红茶配小蛋糕。",
                core = true,
                locked = false,
                manual = false,
                about = MemoryAbout.USER,
                evidence = listOf(ev),
            )
            val plainManual = StoredMemory(
                id = "pop-plain-manual",
                friendId = role,
                category = MemoryCategory.STATE_FACT,
                text = "普通手写便签",
                core = false,
                locked = false,
                manual = true,
                about = MemoryAbout.USER,
                evidence = listOf(ev),
            )
            val now = System.currentTimeMillis()
            vm.processing.tx { db ->
                listOf(lockedCore, coreModify, plainManual).forEach { vm.processing.saveMemory(db, it) }
                // 1) Locked+core delete candidate (should show first)
                vm.processing.candidate(db, role, lockedCore.id, lockedCore.copy(life = MemoryLife.RETRACTED), "锁定或核心记忆受保护", "cand-1")
                // 2) Core modify candidate (should show second)
                vm.processing.candidate(db, role, coreModify.id, coreModify.copy(text = "周末下午改喝温桂花乌龙配小蛋糕。"), "锁定或核心记忆受保护", "cand-2")
                // 3) Doubt candidate on plain manual memory (must NOT show popup)
                vm.processing.candidate(db, role, plainManual.id, plainManual.copy(text = "可能改了"), "日期没听清", "cand-3")
                // 4) Targetless candidate (must NOT show popup)
                vm.processing.candidate(db, role, null, StoredMemory("cand-new", role, MemoryCategory.STATE_FACT, "无目标提案", about = MemoryAbout.USER, evidence = listOf(ev)), "拿不准", "cand-4")
                // Ensure deterministic order: cand-1 < cand-2 < cand-3 < cand-4
                db.execSQL("UPDATE memory_candidates SET created=? WHERE id='cand-1'", arrayOf(now - 4000))
                db.execSQL("UPDATE memory_candidates SET created=? WHERE id='cand-2'", arrayOf(now - 3000))
                db.execSQL("UPDATE memory_candidates SET created=? WHERE id='cand-3'", arrayOf(now - 2000))
                db.execSQL("UPDATE memory_candidates SET created=? WHERE id='cand-4'", arrayOf(now - 1000))
            }
            vm.refreshChat()
            vm.refreshProcessing()
        }

        ui.runOnIdle { vm.open("chat", role) }
        waitTag("chat-protected-memory-card")
        ui.onNodeWithTag("protected-memory-title").assertTextEquals("${friend.name}想删除这条已锁定核心记忆")
        ui.onNodeWithTag("protected-memory-counter").assertTextEquals("1 / 2")
        ui.onNodeWithTag("protected-memory-original").assertTextEquals("睡前喜欢喝热桂花拿铁，加一点点蜂蜜和肉桂。")
        ui.onNodeWithText("移出记忆，原聊天仍保留", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("protected-memory-keep").assertTextEquals("保留")
        ui.onNodeWithTag("protected-memory-accept").assertTextEquals("删除")
        shot("chat-protected-memory-card")

        // Click Keep -> original preserved, advances to core modify card (no counter left).
        ui.onNodeWithTag("protected-memory-keep").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("${friend.name}想修改这条核心记忆").fetchSemanticsNodes().isNotEmpty()
        }
        assertNotNull(runBlocking { vm.processing.memories(role).firstOrNull { it.id == "pop-locked-core" } })
        ui.onNodeWithTag("protected-memory-counter").assertDoesNotExist()
        ui.onNodeWithTag("protected-memory-accept").assertTextEquals("同意修改")

        // Click Accept -> target updated, card disappears completely (doubt & targetless never pop up).
        ui.onNodeWithTag("protected-memory-accept").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithTag("chat-protected-memory-card").fetchSemanticsNodes().isEmpty()
        }
        val updated = runBlocking { vm.processing.memories(role).firstOrNull { it.id == "pop-core-modify" } }
        assertEquals("周末下午改喝温桂花乌龙配小蛋糕。", updated?.text)

        // Verify Delete acceptance removes a locked memory and hides the card again.
        runBlocking {
            val delTarget = StoredMemory("pop-locked-del", role, MemoryCategory.STATE_FACT, "临时的锁定约定", core = false, locked = true, about = MemoryAbout.USER)
            vm.processing.tx { db ->
                vm.processing.saveMemory(db, delTarget)
                vm.processing.candidate(db, role, delTarget.id, delTarget.copy(life = MemoryLife.RETRACTED), "锁定或核心记忆受保护", "cand-del")
            }
            vm.refreshProcessing()
        }
        waitTag("chat-protected-memory-card")
        ui.onNodeWithTag("protected-memory-title").assertTextEquals("${friend.name}想删除这条已锁定记忆")
        ui.onNodeWithTag("protected-memory-accept").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithTag("chat-protected-memory-card").fetchSemanticsNodes().isEmpty()
        }
        assertNull(runBlocking { vm.processing.memories(role).firstOrNull { it.id == "pop-locked-del" } })
    }

    @Test fun protectedCandidateReceiptsSyncAcrossAcceptRetractKeepBackupAndArchive() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val stamp = System.nanoTime()
        val srcDb = "prot-sync-src-$stamp.db"
        val dstDb = "prot-sync-dst-$stamp.db"
        val archiveDstDb = "prot-sync-arch-$stamp.db"
        val tmpDir = File(ctx.cacheDir, "prot-sync-$stamp").apply { mkdirs() }
        val srcStore = Store(ctx, srcDb)
        val dstStore = Store(ctx, dstDb)
        val archStore = Store(ctx, archiveDstDb)
        val srcVault = ModelVault(ctx, "prot-src-v-$stamp", srcStore)
        val dstVault = ModelVault(ctx, "prot-dst-v-$stamp", dstStore)
        val repo = ProcessingRepository(srcStore)
        try {
            val role = "r-sync"
            srcStore.add(listOf(Friend(role, "晚星", "测试")), demoGreeting = false)
            repo.saveMemoryRules(MemoryRules(immediateWrite = true))
            val ledger = ChatLedger(srcStore)

            val srcTurn = ledger.begin(role, "我喜欢喝红茶，而且早晨不喜欢喝冰水", "cfg")
            assertTrue(ledger.finish(srcTurn.id, srcTurn.attempt, "记住啦。"))
            val srcSource = repo.read { db -> repo.sources(db, role).single { it.user.id == srcTurn.userMessageId } }
            val ev = MemoryEvidence(
                srcSource.source,
                "user",
                srcSource.user.text,
                srcSource.user.text,
                srcSource.user.created,
                srcSource.zone,
            )
            val mUpd = StoredMemory("m-upd", role, MemoryCategory.PREFERENCE_BOUNDARY, "晚上爱喝红茶", core = true, about = MemoryAbout.USER, evidence = listOf(ev))
            val mKeep = StoredMemory("m-keep", role, MemoryCategory.PREFERENCE_BOUNDARY, "晨起不喝冰水", locked = true, about = MemoryAbout.USER, evidence = listOf(ev))
            val mDel = StoredMemory("m-del", role, MemoryCategory.PREFERENCE_BOUNDARY, "旧的锁定偏好：" + "长".repeat(500), locked = true, about = MemoryAbout.USER, evidence = listOf(ev))
            repo.tx { db -> listOf(mUpd, mKeep, mDel).forEach { repo.saveMemory(db, it) } }

            // 1. Same turn with two protected candidates (modify accepted + modify kept) -> zero cross-talk.
            val t1 = ledger.begin(role, "晚上改喝热乌龙，晨起改成温水", "cfg")
            assertTrue(ledger.finish(t1.id, t1.attempt, "好，我先跟你确认这两条。"))
            val opUpd = "op-upd-1"
            val opKeep = "op-keep-1"
            val candUpdId = "tool-candidate-" + stableDigest(t1.id + opUpd).take(40)
            val candKeepId = "tool-candidate-" + stableDigest(t1.id + opKeep).take(40)
            repo.tx { db ->
                ChatToolJournal.put(db, t1.id, ChatToolActivity("a-upd", t1.attempt, "正在更新记忆", "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opUpd))
                ChatToolJournal.put(db, t1.id, ChatToolActivity("a-keep", t1.attempt, "正在更新记忆", "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opKeep))
                repo.candidate(db, role, mUpd.id, mUpd.copy(text = "晚上改喝热乌龙"), "锁定或核心记忆受保护", candUpdId, JSONObject().put("user_message_id", t1.userMessageId).put("attempt", t1.attempt).put("operation", opUpd))
                repo.candidate(db, role, mKeep.id, mKeep.copy(text = "晨起喝温水"), "锁定或核心记忆受保护", candKeepId, JSONObject().put("user_message_id", t1.userMessageId).put("attempt", t1.attempt).put("operation", opKeep))
            }

            // Export backup BEFORE resolving candUpd so we can verify REPLACE & ADD restore receipt sync later.
            val backupBytes = ByteArrayOutputStream().also { out ->
                BackupRepository(srcStore, srcVault).export().use { exported ->
                    BackupArchive.write(exported.root, exported.files, out)
                }
            }.toByteArray()

            // Export RoleArchive (must strip dangling receipt on import).
            val roleArchiveRoot = RoleArchiveRepository(srcStore).export(role, records = true)
            val roleArchivePkg = RoleArchive.validateRoot(roleArchiveRoot)
            val archRepo = RoleArchiveRepository(archStore)
            val importedArchRoleId = archRepo.commit(archRepo.preview(roleArchivePkg, null))
            val importedArchJson = archStore.readableDatabase.rawQuery(
                "SELECT json FROM memory_candidates WHERE friend_id=?",
                arrayOf(importedArchRoleId),
            ).use { c -> buildList { while (c.moveToNext()) add(JSONObject(c.getString(0))) } }
            assertTrue(importedArchJson.isNotEmpty())
            assertTrue("RoleArchive import must strip dangling receipt", importedArchJson.none { it.has("receipt") })

            // Stale version conflict leaves both memory and receipt untouched.
            val staleFail = runCatching { repo.resolveCandidate(role, candUpdId, accept = true, expectedTargetVersion = mUpd.version + 9) }
            assertTrue(staleFail.isFailure)
            assertEquals("晚上爱喝红茶", repo.read { db -> repo.memory(db, role, mUpd.id)?.text })
            assertEquals(ChatToolActivity.PENDING_CONFIRM_DETAIL, repo.read { db -> ChatToolJournal.read(db, t1.id).single { it.id == "a-upd" }.detail })

            // Accept mUpd + Keep mKeep.
            repo.resolveCandidate(role, candUpdId, accept = true, expectedTargetVersion = mUpd.version)
            repo.resolveCandidate(role, candKeepId, accept = false)
            val t1Rows = repo.read { db -> ChatToolJournal.read(db, t1.id).associateBy { it.id } }
            assertEquals("success", t1Rows.getValue("a-upd").state)
            assertEquals("", t1Rows.getValue("a-upd").detail)
            assertEquals(mUpd.id, t1Rows.getValue("a-upd").memoryId)
            assertTrue(t1Rows.getValue("a-upd").isMemoryUpdate)
            assertTrue(t1Rows.getValue("a-upd").canOpenMemory)
            assertTrue(mUpd.id in repo.read { db -> MemoryReferenceHistory.retainCategorized(db, role, setOf(t1.userMessageId)).writtenIds })
            assertEquals("failed", t1Rows.getValue("a-keep").state)
            assertEquals(ChatToolActivity.KEPT_MODIFY_DETAIL, t1Rows.getValue("a-keep").detail)

            // 2. Accept retract updates receipt (RETRACTED + 460-char snapshot), strips recallRefs, marks sibling pending target deleted, and scrubs on source delete.
            val t2 = ledger.begin(role, "帮我删掉旧的锁定偏好", "cfg")
            assertTrue(ledger.finish(t2.id, t2.attempt, "删前先跟你确认一下。"))
            val opDel = "op-del-1"
            val opDelKeep = "op-del-keep"
            val opSibling = "op-sibling-1"
            val candDelId = "tool-candidate-" + stableDigest(t2.id + opDel).take(40)
            val candDelKeepId = "tool-candidate-" + stableDigest(t2.id + opDelKeep).take(40)
            val candSiblingId = "tool-candidate-" + stableDigest(t2.id + opSibling).take(40)
            val recallRef = RecallContentRef("memory", mDel.id, 1, "full", "a".repeat(64), 0, 10)
            repo.tx { db ->
                ChatToolJournal.put(db, t2.id, ChatToolActivity("r-del", t2.attempt, "让我想一想", "success", kind = ChatToolActivity.READ, tool = "agent_recall_search", recallRefs = listOf(recallRef)))
                ChatToolJournal.put(db, t2.id, ChatToolActivity("a-del", t2.attempt, ChatToolActivity.RETRACTING, "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opDel, retracts = true))
                ChatToolJournal.put(db, t2.id, ChatToolActivity("a-del-sib", t2.attempt, "正在更新记忆", "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opSibling))
                ChatToolJournal.put(db, t2.id, ChatToolActivity("a-del-keep", t2.attempt, ChatToolActivity.RETRACTING, "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opDelKeep, retracts = true))
                repo.candidate(db, role, mDel.id, mDel.copy(life = MemoryLife.RETRACTED), "锁定或核心记忆受保护", candDelId, JSONObject().put("user_message_id", t2.userMessageId).put("attempt", t2.attempt).put("operation", opDel))
                repo.candidate(db, role, mDel.id, mDel.copy(text = "另一条改动"), "锁定或核心记忆受保护", candSiblingId, JSONObject().put("user_message_id", t2.userMessageId).put("attempt", t2.attempt).put("operation", opSibling))
                repo.candidate(db, role, mKeep.id, mKeep.copy(life = MemoryLife.RETRACTED), "锁定或核心记忆受保护", candDelKeepId, JSONObject().put("user_message_id", t2.userMessageId).put("attempt", t2.attempt).put("operation", opDelKeep))
            }
            repo.resolveCandidate(role, candDelKeepId, accept = false)
            assertEquals(ChatToolActivity.KEPT_DELETE_DETAIL, repo.read { db -> ChatToolJournal.read(db, t2.id).single { it.id == "a-del-keep" }.detail })

            repo.resolveCandidate(role, candDelId, accept = true, expectedTargetVersion = mDel.version)
            val t2Rows = repo.read { db -> ChatToolJournal.read(db, t2.id).associateBy { it.id } }
            assertEquals(ChatToolActivity.RETRACTED, t2Rows.getValue("a-del").state)
            assertNull(t2Rows.getValue("a-del").memoryId)
            assertEquals(460, t2Rows.getValue("a-del").detail.length)
            assertNull(t2Rows.getValue("r-del").recallRefs)
            assertEquals(ChatToolActivity.RETRACTED_ONLY_RECALL, t2Rows.getValue("r-del").operation)
            assertEquals("failed", t2Rows.getValue("a-del-sib").state)
            assertEquals(ChatToolActivity.TARGET_DELETED_DETAIL, t2Rows.getValue("a-del-sib").detail)

            // Deleting original source message scrubs the retracted receipt snapshot.
            repo.tx { db -> ChatToolJournal.scrubRetractedBySources(db, role, listOf(srcTurn.userMessageId)) }
            assertEquals("", repo.read { db -> ChatToolJournal.read(db, t2.id).single { it.id == "a-del" }.detail })

            // 3. Legacy candidate without receipt matches by tool-candidate- hash on manual delete; unknown UUID skips safely.
            val t3 = ledger.begin(role, "旧版待确认测试", "cfg")
            assertTrue(ledger.finish(t3.id, t3.attempt, "待确认"))
            val legacyOp = "legacy-op-1"
            val legacyCandId = "tool-candidate-" + stableDigest(t3.id + legacyOp).take(40)
            repo.tx { db ->
                ChatToolJournal.put(db, t3.id, ChatToolActivity("a-legacy", t3.attempt, "正在更新记忆", "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = legacyOp))
                repo.candidate(db, role, mKeep.id, mKeep.copy(text = "旧版改写"), "锁定记忆受保护", legacyCandId, receipt = null)
                repo.candidate(db, role, mKeep.id, mKeep.copy(text = "未知编号提案"), "锁定记忆受保护", "random-uuid-no-receipt", receipt = null)
            }
            repo.deleteMemory(role, mKeep.id)
            assertEquals(ChatToolActivity.TARGET_DELETED_DETAIL, repo.read { db -> ChatToolJournal.read(db, t3.id).single { it.id == "a-legacy" }.detail })

            // 4. Backup REPLACE and ADD restore keep receipt link working!
            for (mode in listOf("REPLACE", "ADD")) {
                val pack = BackupArchive.read(ByteArrayInputStream(backupBytes), File(tmpDir, mode).apply { mkdirs() })
                try {
                    val dstBackup = BackupRepository(dstStore, dstVault)
                    val plan = dstBackup.preview(pack, mode)
                    val restoredIds = dstBackup.commit(plan, confirmed = true)
                    val restoredRole = restoredIds.single()
                    val dstRepo = ProcessingRepository(dstStore)
                    val cand = dstRepo.candidates(restoredRole).first { it.proposed.text == "晚上改喝热乌龙" }
                    dstRepo.resolveCandidate(restoredRole, cand.id, accept = true, expectedTargetVersion = cand.targetVersion)
                    val restoredTurnId = dstRepo.read { db ->
                        db.rawQuery("SELECT id FROM chat_turns WHERE friend_id=? ORDER BY user_message_id DESC LIMIT 1", arrayOf(restoredRole))
                            .use { it.moveToFirst(); it.getString(0) }
                    }
                    val restoredRow = dstRepo.read { db -> ChatToolJournal.read(db, restoredTurnId).single { it.id == "a-upd" } }
                    assertEquals("mode=$mode should update receipt to success", "success", restoredRow.state)
                    assertEquals("", restoredRow.detail)
                    assertEquals(cand.targetId, restoredRow.memoryId)
                    assertTrue(restoredRow.isMemoryUpdate)
                } finally {
                    pack.close()
                }
            }
        } finally {
            srcStore.close()
            dstStore.close()
            archStore.close()
            ctx.deleteDatabase(srcDb)
            ctx.deleteDatabase(dstDb)
            ctx.deleteDatabase(archiveDstDb)
            tmpDir.deleteRecursively()
        }
    }

    @Test fun longProtectedMemoryCardExpandsScrollsHighlightsAndUpdatesReceiptInPlace() {
        val shotsDir = File(context.getExternalFilesDir(null), "research-237-shots").apply { mkdirs() }
        fun shot237(name: String) {
            val inst = InstrumentationRegistry.getInstrumentation()
            ui.waitForIdle()
            android.os.SystemClock.sleep(800)
            inst.uiAutomation.waitForIdle(300, 3000)
            val bmp = inst.uiAutomation.takeScreenshot()
            try {
                File(shotsDir, "$name.png").outputStream().use { assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally {
                bmp.recycle()
            }
        }
        val vm = app()
        ui.waitUntil(15_000) { vm.ready }
        var darkMode by mutableStateOf(false)
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                LianxuTheme(darkMode) {
                    Box(Modifier.fillMaxSize()) { Lianxu(vm) }
                }
            }
        }
        val friend = vm.friends.first()
        val role = friend.id
        val sharedPrefix = "周末傍晚喜欢沿河边慢慢散步，顺便带一本旧书去街角小店坐一会儿，"
        val longTail = "最近决定改喝温桂花乌龙茶，并且把睡前看手机的时间提前半小时。" +
            "天气转凉的时候会多带一条米色围巾，顺路买两颗糖炒栗子回来看窗外的灯影。" +
            "如果下雨就留在家里煮一小壶姜茶，慢慢听雨声敲在阳台玻璃上，等夜深了再安心睡觉。" +
            "这句是长文最末尾的唯一标志文字。"
        val origText = sharedPrefix + "以前总是点冰美式咖啡，坐在靠窗的位置发呆很久。" +
            "回家之前常常绕道花店买一支小雏菊放在书桌右上角，第二天早上阳光照进来会觉得很开心。" +
            "遇到烦心事也会在便签上写几句话，等心情平复以后再翻出来看。"
        val propText = sharedPrefix + longTail
        val now = System.currentTimeMillis()
        runBlocking {
            val ledger = ChatLedger(vm.processing.store)
            val turn = ledger.begin(role, "以后我都改喝温桂花乌龙茶啦", "cfg")
            assertTrue(ledger.finish(turn.id, turn.attempt, "好呀，修改前先请你确认。"))
            val ev = MemoryEvidence(SourceRef(role, turn.userMessageId, 1L), "user", "以后我都改喝温桂花乌龙茶啦", "以后我都改喝温桂花乌龙茶啦", now, "UTC")
            val m1 = StoredMemory("long-m1", role, MemoryCategory.PREFERENCE_BOUNDARY, origText, core = true, locked = true, manual = true, about = MemoryAbout.USER, evidence = listOf(ev))
            val m2 = StoredMemory("long-m2", role, MemoryCategory.STATE_FACT, "第二条较长的已锁定记忆，用于验证切换下一条时展开态自动收起。" + "重复细节。".repeat(25), core = false, locked = true, manual = true, about = MemoryAbout.USER, evidence = listOf(ev))
            val op1 = "op-long-1"
            val c1Id = "tool-candidate-" + stableDigest(turn.id + op1).take(40)
            vm.processing.tx { db ->
                vm.processing.saveMemory(db, m1)
                vm.processing.saveMemory(db, m2)
                ChatToolJournal.put(db, turn.id, ChatToolActivity("act-long-1", turn.attempt, "正在更新记忆", "failed", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = op1))
                vm.processing.candidate(db, role, m1.id, m1.copy(text = propText), "锁定或核心记忆受保护", c1Id, JSONObject().put("user_message_id", turn.userMessageId).put("attempt", turn.attempt).put("operation", op1))
                vm.processing.candidate(db, role, m2.id, m2.copy(text = "第二条改写后的长正文。" + "补充细节。".repeat(25)), "锁定或核心记忆受保护", "cand-long-2")
                db.execSQL("UPDATE memory_candidates SET created=? WHERE id=?", arrayOf<Any>(now - 2000, c1Id))
                db.execSQL("UPDATE memory_candidates SET created=? WHERE id='cand-long-2'", arrayOf(now - 1000))
            }
            vm.refreshChat()
            vm.refreshProcessing()
        }

        ui.runOnIdle { vm.open("chat", role) }
        waitTag("chat-protected-memory-card")
        ui.onNodeWithTag("protected-memory-expand").assertIsDisplayed().assertTextEquals("展开全文 ∨")
        ui.onNodeWithTag("protected-memory-expand").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("收起 ∧").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("protected-memory-body-scroll").assertIsDisplayed()
        ui.onNodeWithTag("protected-memory-keep").assertIsDisplayed()
        ui.onNodeWithTag("protected-memory-accept").assertIsDisplayed()
        shot237("v237p8-protected-card-expanded-light")

        // Dark mode screenshot of the same expanded state without recreating Activity.
        ui.runOnIdle { darkMode = true }
        ui.waitForIdle()
        shot237("v237p8-protected-card-expanded-dark")

        // Scroll to tail inside expanded body so unique tail text is confirmed accessible.
        ui.onNodeWithTag("protected-memory-body-scroll").performTouchInput { swipeUp() }
        ui.onNodeWithText("这句是长文最末尾的唯一标志文字。", substring = true).assertExists()

        // Accept candidate 1 -> receipt updates in place to "更新了 1 条记忆" and candidate 2 resets to collapsed.
        ui.onNodeWithTag("protected-memory-accept").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithText("展开全文 ∨").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("更新了 1 条记忆", substring = false).assertIsDisplayed()
    }

    @Test fun duplicateSameOperationPendingRowsAllSyncKeepBeforeAndDisplayOnce() {
        val vm = app()
        ui.waitUntil(15_000) { vm.ready }
        val role = vm.friends.first().id
        val otherRole = vm.friends[1].id
        val now = System.currentTimeMillis()
        lateinit var acceptTurnId: String
        lateinit var keepTurnId: String
        runBlocking {
            val ledger = ChatLedger(vm.processing.store)
            val tAccept = ledger.begin(role, "帮我把喝咖啡改成喝热茶", "cfg")
            assertTrue(ledger.finish(tAccept.id, tAccept.attempt, "好呀，确认后我再更新。"))
            acceptTurnId = tAccept.id
            val evA = MemoryEvidence(SourceRef(role, tAccept.userMessageId, 1L), "user", "帮我把喝咖啡改成喝热茶", "帮我把喝咖啡改成喝热茶", now, "UTC")
            val mA = StoredMemory("dup-mem-a", role, MemoryCategory.PREFERENCE_BOUNDARY, "平时爱喝冰咖啡", core = true, locked = true, manual = true, about = MemoryAbout.USER, evidence = listOf(evA))
            val opA = "op-dup-accept"
            val cA = "tool-candidate-" + stableDigest(tAccept.id + opA).take(40)

            val tKeep = ledger.begin(otherRole, "帮我把喜欢早起改成喜欢晚睡", "cfg")
            assertTrue(ledger.finish(tKeep.id, tKeep.attempt, "这条锁定了，我先留给你确认。"))
            keepTurnId = tKeep.id
            val evK = MemoryEvidence(SourceRef(otherRole, tKeep.userMessageId, 1L), "user", "帮我把喜欢早起改成喜欢晚睡", "帮我把喜欢早起改成喜欢晚睡", now, "UTC")
            val mK = StoredMemory("dup-mem-k", otherRole, MemoryCategory.STATE_FACT, "平时喜欢早起", core = false, locked = true, manual = true, about = MemoryAbout.USER, evidence = listOf(evK))
            val opK = "op-dup-keep"
            val cK = "tool-candidate-" + stableDigest(tKeep.id + opK).take(40)

            vm.processing.tx { db ->
                vm.processing.saveMemory(db, mA)
                ChatToolJournal.put(db, tAccept.id, ChatToolActivity("dup-a1", tAccept.attempt, "正在更新记忆", "failed", before = "第一句过渡话", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opA))
                ChatToolJournal.put(db, tAccept.id, ChatToolActivity("dup-a2", tAccept.attempt, "正在更新记忆", "failed", before = "第二句过渡话", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opA))
                vm.processing.candidate(db, role, mA.id, mA.copy(text = "平时爱喝热茶"), "锁定或核心记忆受保护", cA, JSONObject().put("user_message_id", tAccept.userMessageId).put("attempt", tAccept.attempt).put("operation", opA))

                vm.processing.saveMemory(db, mK)
                ChatToolJournal.put(db, tKeep.id, ChatToolActivity("dup-k1", tKeep.attempt, "正在更新记忆", "failed", before = "保留前一句", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opK))
                ChatToolJournal.put(db, tKeep.id, ChatToolActivity("dup-k2", tKeep.attempt, "正在更新记忆", "failed", before = "保留后一句", detail = ChatToolActivity.PENDING_CONFIRM_DETAIL, kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = opK))
                vm.processing.candidate(db, otherRole, mK.id, mK.copy(text = "平时喜欢晚睡"), "锁定或核心记忆受保护", cK, JSONObject().put("user_message_id", tKeep.userMessageId).put("attempt", tKeep.attempt).put("operation", opK))
            }
            vm.refreshChat()
            vm.refreshProcessing()
        }

        // 1) Accept modify: both duplicate rows update, keep their before text, receipt chip & drawer show 1 entry.
        ui.runOnIdle { vm.open("chat", role) }
        waitTag("chat-protected-memory-card")
        ui.onNodeWithTag("protected-memory-accept").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-protected-memory-card").fetchSemanticsNodes().isEmpty() }
        val acceptRows = runBlocking { vm.processing.read { db -> ChatToolJournal.read(db, acceptTurnId) } }
        assertEquals(2, acceptRows.size)
        assertTrue(acceptRows.all { it.state == "success" && it.memoryId == "dup-mem-a" && it.detail == "" && it.title == ChatToolActivity.UPDATING_MEMORY })
        assertTrue(acceptRows.none { it.detail == ChatToolActivity.PENDING_CONFIRM_DETAIL })
        assertEquals(listOf("第一句过渡话", "第二句过渡话"), acceptRows.map { it.before })
        ui.waitUntil(10_000) { ui.onAllNodesWithText("更新了 1 条记忆", substring = false).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("更新了 1 条记忆", substring = false).performClick()
        waitTag("receipt-total-count")
        ui.onNodeWithTag("receipt-total-count").assertTextEquals("共 1 条")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("receipt-total-count").fetchSemanticsNodes().isEmpty() }

        // 2) Keep original: both duplicate rows update to KEPT_MODIFY_DETAIL, keep before text, drawer shows 1 entry.
        ui.runOnIdle { vm.open("chat", otherRole) }
        waitTag("chat-protected-memory-card")
        ui.onNodeWithTag("protected-memory-keep").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-protected-memory-card").fetchSemanticsNodes().isEmpty() }
        val keepRows = runBlocking { vm.processing.read { db -> ChatToolJournal.read(db, keepTurnId) } }
        assertEquals(2, keepRows.size)
        assertTrue(keepRows.all { it.state == "failed" && it.detail == ChatToolActivity.KEPT_MODIFY_DETAIL })
        assertTrue(keepRows.none { it.detail == ChatToolActivity.PENDING_CONFIRM_DETAIL })
        assertEquals(listOf("保留前一句", "保留后一句"), keepRows.map { it.before })
        ui.waitUntil(10_000) { ui.onAllNodesWithText("没更新", substring = false).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("没更新", substring = false).performClick()
        waitTag("receipt-sheet")
        assertTrue(ui.onAllNodesWithTag("receipt-total-count").fetchSemanticsNodes().isEmpty())
        assertEquals(1, ui.onAllNodesWithText(ChatToolActivity.KEPT_MODIFY_DETAIL, substring = false).fetchSemanticsNodes().size)
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
}
