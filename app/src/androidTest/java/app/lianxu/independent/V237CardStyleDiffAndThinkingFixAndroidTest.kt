package app.lianxu.independent

import android.app.UiModeManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class V237CardStyleDiffAndThinkingFixAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-237-shots").apply { mkdirs() }

    @get:Rule(order = 0) val fixture = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(800)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertNoBannedLabels() {
        for (banned in listOf("覆盖为", "已屏蔽", "生效", "已关闭")) {
            assertTrue(
                "不应出现文字徽标：$banned",
                ui.onAllNodesWithText(banned, substring = true).fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    @Test fun cardImportFiveCardsMultiOpeningBookTrimHomePlusAndScreenshots() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }

            // Capture home borderless fine-line plus icon
            ui.waitUntil(10000) { ui.onAllNodesWithTag("add-menu").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("add-menu").assertIsDisplayed()
            shot("v237p5-home-plus")

            val sysPrompt = "你在扮演同人角色卡中的{{char}}。平时用轻松自然的短句说话，偶尔用括号补一句小吐槽，情绪跟着话题起伏走。"
            val mesExample = "<START>\n{{user}}: 今天起风了，有点冷。\n{{char}}: 快把外套拉上，别嘴硬说不冷了（顺手把桌上的热茶推过去）\n你要是再忘带围巾，下次见面我就先收你一杯热牛奶。"
            val postHistory = "保持{{char}}的口吻：短句、口语、有小脾气，不要写成客服腔或大道理。"
            val bigEntries = (1..205).map { i ->
                WorldBookEntry(
                    id = "e$i",
                    title = if (i == 1) "花店位置" else "花语记录 $i",
                    keys = listOf("花$i"),
                    content = "北街花店的第 $i 条档案记录。",
                    constant = i == 1,
                    enabled = true,
                    order = i,
                )
            }
            val book = WorldBook(id = "v237-wb", name = "北街花店档案", entries = bigEntries)

            val syntheticCard = ParsedCharacterCard(
                name = "明前奶绿",
                characterDefinition = "{{char}}是在北街小花店打工的 19 岁店员，喜欢的花是百合，闲着爱在藤椅上晒太阳。",
                initialRelationship = "常来买花的熟客，偶尔会留一杯热茶。",
                opening = "刚开门你就来了？先坐一会儿，水快烧好了。",
                alternateGreetings = listOf("雨下这么大，伞先靠门边吧。", "今天的百合刚拆封，要不要带一束？"),
                cardSystemPrompt = sysPrompt,
                cardMesExample = mesExample,
                cardPostHistory = postHistory,
                book = book,
                avatarPngBytes = CharacterCardAvatars.placeholderPng("奶"),
            )

            ui.runOnIdle {
                vm.pendingCardImport = syntheticCard
                vm.open("card-import")
            }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }

            // 1. Card 0 (1 / 5 · 名片与风格): default mode = 原卡风格
            ui.onNodeWithText("1 / 5 · 名片与风格", substring = false).assertIsDisplayed()
            ui.onNodeWithTag("card-style-card").assertIsSelected()
            ui.onNodeWithTag("card-style-daily").assertIsNotSelected()
            val cardTopSys = ui.onNodeWithTag("card-diff-row-system").fetchSemanticsNode().boundsInRoot.top
            val cardTopEx = ui.onNodeWithTag("card-diff-row-example").fetchSemanticsNode().boundsInRoot.top
            val cardTopPost = ui.onNodeWithTag("card-diff-row-post").fetchSemanticsNode().boundsInRoot.top
            val cardTopDaily = ui.onNodeWithTag("card-diff-row-daily").fetchSemanticsNode().boundsInRoot.top
            assertTrue("原卡风格行序错误", cardTopSys < cardTopEx && cardTopEx < cardTopPost && cardTopPost < cardTopDaily)
            assertNoBannedLabels()

            // Switch to 恋叙日常风
            ui.onNodeWithTag("card-style-daily").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText(CompanionPrompt.DEFAULT_EXPRESSION, substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-daily").assertIsSelected()

            // 2. Card 1 (2 / 5 · 角色设定)
            ui.onNodeWithTag("card-import-dot-1").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("2 / 5 · 角色设定", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-def").assertIsDisplayed()

            // 3. Card 2 (3 / 5 · 初始关系)
            ui.onNodeWithTag("card-import-dot-2").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("3 / 5 · 初始关系", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-rel").assertIsDisplayed()

            // 4. Card 3 (4 / 5 · 开场白) with multi-greeting chips + independent edit buffers
            ui.onNodeWithTag("card-import-dot-3").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("4 / 5 · 开场白", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-opening-tab-0").assertIsDisplayed()
            ui.onNodeWithTag("card-import-opening-tab-1").assertIsDisplayed()
            ui.onNodeWithTag("card-import-opening-tab-2").assertIsDisplayed()
            shot("v237p5-import-opening-multi")

            ui.onNodeWithTag("card-import-opening-tab-1").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("雨下这么大，伞先靠门边吧。", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-opening").performTextClearance()
            ui.onNodeWithTag("card-import-opening").performTextInput("改过的备选二开场。")
            ui.onNodeWithTag("card-import-opening-tab-0").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("刚开门你就来了？先坐一会儿，水快烧好了。", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-opening-tab-1").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("改过的备选二开场。", substring = false).fetchSemanticsNodes().isNotEmpty() }

            // 5. Card 4 (5 / 5 · 附带世界书): 205 > 200 triggers amber overflow banner & 一键精简
            ui.onNodeWithTag("card-import-dot-4").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("5 / 5 · 附带世界书", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-wb-overflow").assertIsDisplayed()
            ui.onNodeWithTag("card-import-wb-trim").assertIsDisplayed()
            shot("v237p5-import-worldbook-trim")
            ui.onNodeWithTag("card-import-wb-trim").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("card-import-wb-overflow").fetchSemanticsNodes().isEmpty() }
            ui.waitUntil(5000) { ui.onAllNodesWithText("已选 200 / 205 条", substring = true).fetchSemanticsNodes().isNotEmpty() }

            // Import role directly from sticky bottom button
            ui.onNodeWithTag("card-import-confirm").performClick()
            ui.waitUntil(15000) { vm.page == "detail" && vm.friends.any { it.name == "明前奶绿" } }
            val imported = vm.friends.single { it.name == "明前奶绿" }
            val savedPrompts = runBlocking { vm.rolePrompts(imported.id) }
            assertEquals("改过的备选二开场。", savedPrompts.opening)
            assertEquals("", savedPrompts.cardStyleMode)
            assertEquals(sysPrompt, savedPrompts.cardSystemPrompt)
            val linkedBook = runBlocking { vm.processing.read { db -> WorldBookStore.linkedBooks(db, imported.id).singleOrNull() } }
            assertEquals(200, linkedBook?.entries?.size)

            // 6. Verify RolePromptsScreen tab 1 still shows style diff card and persists card/daily
            ui.runOnIdle { vm.open("role-prompts", imported.id) }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            ui.onNodeWithTag("card-style-card").performClick()
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000) { !vm.busy && vm.page == "detail" }
            assertEquals("card", runBlocking { vm.rolePrompts(imported.id) }.cardStyleMode)

            // 7. Plain hand-built role hides CardStyleDiffCard
            ui.runOnIdle { vm.open("role-prompts", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-expression").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isEmpty())

            // 8. Seed a real updated-memory receipt in chat and screenshot chip + drawer badge
            val role = "seed-lin"
            runBlocking {
                val repo = vm.processing
                val updatedMem = repo.manualSave(role, null, "现在更喜欢热乌龙茶。", MemoryCategory.PREFERENCE_BOUNDARY, false, false, MemoryAbout.USER)
                val ledger = ChatLedger(repo.store)
                val turn = ledger.begin(role, "以后我都喝热乌龙茶啦", "cfg")
                assertTrue(ledger.finish(turn.id, turn.attempt, "好呀，记着你改成喝热乌龙茶了。"))
                val call = ChatToolCall("upd-1", "agent_memory_update", """{"op":"update","target_text":"热乌龙"}""")
                val activity = ChatToolJournal.start(call, turn.attempt, "").copy(
                    state = "success",
                    memoryId = updatedMem.id,
                    operation = "d-upd-1",
                )
                repo.tx { db -> ChatToolJournal.put(db, turn.id, activity) }
                vm.refreshChat()
            }
            ui.runOnIdle { vm.open("chat", role) }
            ui.waitUntil(15000) { ui.onAllNodesWithText("更新了 1 条记忆", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("更新了 1 条记忆", substring = false).performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithText("已更新旧记忆", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("现在更喜欢热乌龙茶。", substring = false).assertIsDisplayed()
            shot("v237p5-memory-update-sheet")
        } finally {
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
        }
    }

    @Test fun linkMemoryCorrectsCandidateAddAndSameFactUpdateTitles() = runBlocking {
        val dbName = "v237p5-link-${System.nanoTime()}.db"
        val store = Store(context, dbName)
        try {
            store.add(listOf(Friend("r", "甲", "合成")), false)
            val db = store.writableDatabase
            val addRow = ChatToolJournal.start(ChatToolCall("c1", "agent_memory_update", """{"op":"add"}"""), 1, "")
                .copy(state = "staged", operation = "d-add")
            val updRow = ChatToolJournal.start(ChatToolCall("c2", "agent_memory_update", """{"op":"update"}"""), 1, "")
                .copy(state = "staged", operation = "d-upd")
            val mergeRow = ChatToolJournal.start(ChatToolCall("c3", "agent_memory_update", """{"op":"add"}"""), 1, "")
                .copy(state = "staged", operation = "d-merge")
            ChatToolJournal.put(db, "t1", addRow)
            ChatToolJournal.put(db, "t1", updRow)
            ChatToolJournal.put(db, "t1", mergeRow)
            // d-add stays added, d-upd stays updated, d-merge (started as add) is corrected to updated because old != null.
            ChatToolJournal.linkMemory(
                db = db,
                turn = "t1",
                attempt = 1,
                written = mapOf("d-add" to "m1", "d-upd" to "m2", "d-merge" to "m3"),
                updatedDigests = setOf("d-upd", "d-merge"),
                addedDigests = setOf("d-add"),
            )
            val after = ChatToolJournal.read(db, "t1").associateBy { it.id }
            assertEquals("正在记住", after.getValue(addRow.id).title)
            assertEquals(ChatToolActivity.UPDATING_MEMORY, after.getValue(updRow.id).title)
            assertEquals(ChatToolActivity.UPDATING_MEMORY, after.getValue(mergeRow.id).title)
            val settled = ChatToolJournal.settleRows(after.values.toList(), 1, true, false, true).associateBy { it.id }
            assertEquals("我记住了", settled.getValue(addRow.id).label())
            assertEquals("已更新记忆", settled.getValue(updRow.id).label())
            assertEquals("已更新记忆", settled.getValue(mergeRow.id).label())
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test fun modelThinkingAndReplyModeToggleCleanly() {
        app()
        val vault = ModelVault(context, fixture.namespace)
        vault.save(
            ModelConfig(
                id = "v237-think",
                name = "合成推理",
                providerId = "opendesign-go",
                baseUrl = ProviderPresets.get("opendesign-go").base,
                modelId = "minimax-m4",
                contextTokens = 128000,
                outputTokens = 8192,
                thinkingMode = "default",
            ),
            "synthetic-key-only",
        )
        lateinit var modelState: ModelConfigState
        ui.activityRule.scenario.onActivity { modelState = ViewModelProvider(it)[ModelConfigState::class.java] }
        ui.runOnIdle {
            modelState.refresh()
            vm.open("models")
        }
        ui.waitUntil(10000) { modelState.configs.any { it.id == "v237-think" } }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("config-overview").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("config-overview").performScrollToNode(hasTestTag("config-edit-v237-think"))
        ui.onNodeWithTag("config-edit-v237-think").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("thinking-default").fetchSemanticsNodes().isNotEmpty() }

        ui.onNodeWithTag("thinking-default").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("thinking-high").performClick()
        ui.onNodeWithTag("thinking-high").assertIsSelected()
        ui.onNodeWithTag("thinking-default").assertIsNotSelected()
        ui.onNodeWithTag("thinking-default").performClick()
        ui.onNodeWithTag("thinking-default").assertIsSelected()

        ui.onNodeWithTag("reply-mode-complete").performScrollTo().performClick()
        ui.onNodeWithTag("reply-mode-complete").assertIsSelected()
        ui.onNodeWithTag("reply-mode-stream").performClick()
        ui.onNodeWithTag("reply-mode-stream").assertIsSelected()
    }
}
