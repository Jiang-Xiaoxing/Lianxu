package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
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
}
