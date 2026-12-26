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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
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

    @Test fun cardImportAndRoleEditorStyleDiffFlowAndScreenshots() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }

            val sysPrompt = "你在扮演同人角色卡中的{{char}}。平时用轻松自然的短句说话，偶尔用括号补一句小吐槽，情绪跟着话题起伏走。"
            val mesExample = "<START>\n{{user}}: 今天起风了，有点冷。\n{{char}}: 快把外套拉上，别嘴硬说不冷了（顺手把桌上的热茶推过去）\n你要是再忘带围巾，下次见面我就先收你一杯热牛奶。"
            val postHistory = "保持{{char}}的口吻：短句、口语、有小脾气，不要写成客服腔或大道理。"
            val book = WorldBook(
                id = "v237-wb",
                name = "北街花店档案",
                entries = listOf(
                    WorldBookEntry("e1", "花店位置", keys = listOf("花店", "北街"), content = "{{char}}在北街转角的小花店兼职。", constant = true, order = 0),
                    WorldBookEntry("e2", "雨天茶单", keys = listOf("茶", "乌龙"), content = "雨天常泡桂花乌龙配橘皮。", order = 1),
                ),
            )

            val syntheticCard = ParsedCharacterCard(
                name = "明前奶绿",
                characterDefinition = "{{char}}是在北街小花店打工的 19 岁店员，喜欢的花是百合，闲着爱在藤椅上晒太阳。",
                initialRelationship = "常来买花的熟客，偶尔会留一杯热茶。",
                opening = "刚开门你就来了？先坐一会儿，水快烧好了。",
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

            // 1. Default mode: 原卡风格 (cardSystemPrompt is non-blank)
            ui.onNodeWithTag("card-style-card").assertIsSelected()
            ui.onNodeWithTag("card-style-daily").assertIsNotSelected()
            val cardTopSys = ui.onNodeWithTag("card-diff-row-system").fetchSemanticsNode().boundsInRoot.top
            val cardTopEx = ui.onNodeWithTag("card-diff-row-example").fetchSemanticsNode().boundsInRoot.top
            val cardTopPost = ui.onNodeWithTag("card-diff-row-post").fetchSemanticsNode().boundsInRoot.top
            val cardTopDaily = ui.onNodeWithTag("card-diff-row-daily").fetchSemanticsNode().boundsInRoot.top
            assertTrue("原卡风格行序错误: $cardTopSys < $cardTopEx < $cardTopPost < $cardTopDaily",
                cardTopSys < cardTopEx && cardTopEx < cardTopPost && cardTopPost < cardTopDaily)
            ui.waitUntil(5000) { ui.onAllNodesWithText(sysPrompt, substring = false).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithText(CompanionPrompt.DEFAULT_EXPRESSION, substring = false).fetchSemanticsNodes().isEmpty())
            assertNoBannedLabels()
            shot("card-import-deck-0-light")

            // 2. Switch to 恋叙日常风
            ui.onNodeWithTag("card-style-daily").performClick()
            ui.waitUntil(5000) {
                ui.onAllNodesWithText(CompanionPrompt.DEFAULT_EXPRESSION, substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            ui.onNodeWithTag("card-style-card").assertIsNotSelected()
            val dailyTopFirst = ui.onNodeWithTag("card-diff-row-daily").fetchSemanticsNode().boundsInRoot.top
            val dailyTopSys = ui.onNodeWithTag("card-diff-row-system").fetchSemanticsNode().boundsInRoot.top
            val dailyTopEx = ui.onNodeWithTag("card-diff-row-example").fetchSemanticsNode().boundsInRoot.top
            val dailyTopPost = ui.onNodeWithTag("card-diff-row-post").fetchSemanticsNode().boundsInRoot.top
            assertTrue("日常风行序错误: $dailyTopFirst < $dailyTopSys < $dailyTopEx < $dailyTopPost",
                dailyTopFirst < dailyTopSys && dailyTopSys < dailyTopEx && dailyTopEx < dailyTopPost)
            assertNoBannedLabels()

            // 3. Toggle expanding a muted card row still works
            ui.onNodeWithTag("card-diff-row-post").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText(postHistory, substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-diff-row-post").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText(postHistory, substring = false).fetchSemanticsNodes().isEmpty() }

            // 3b. Navigate horizontal deck cards via dot: Card 0 -> Card 1 -> Card 2
            ui.onNodeWithTag("card-import-dot-1").performClick()
            ui.waitUntil(5000) {
                ui.onAllNodesWithTag("card-import-def").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("2 / 3 · 设定与开场", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("card-import-def").assertIsDisplayed()
            ui.onNodeWithTag("card-import-opening").assertIsDisplayed()
            shot("card-import-deck-1-light")

            ui.onNodeWithTag("card-import-dot-2").performClick()
            ui.waitUntil(5000) {
                ui.onAllNodesWithTag("card-import-entry-e2").fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithText("3 / 3 · 附带世界书", substring = false).fetchSemanticsNodes().isNotEmpty()
            }
            ui.waitUntil(5000) { ui.onAllNodesWithText("已选 2 / 2", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-entry-e2").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("已选 1 / 2", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-entry-e2").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("已选 2 / 2", substring = false).fetchSemanticsNodes().isNotEmpty() }

            // 4. Import role directly from sticky bottom button (even while standing on card 2)
            ui.onNodeWithTag("card-import-confirm").performClick()
            ui.waitUntil(15000) { vm.page == "detail" && vm.friends.any { it.name == "明前奶绿" } }
            val imported = vm.friends.single { it.name == "明前奶绿" }

            // 5. Open RolePromptsScreen tab 1 for imported role
            ui.runOnIdle { vm.open("role-prompts", imported.id) }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-diff").assertIsDisplayed()
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            ui.onNodeWithTag("card-diff-row-system").assertExists()
            ui.onNodeWithTag("card-diff-row-example").assertExists()
            ui.onNodeWithTag("card-diff-row-post").assertExists()
            assertNoBannedLabels()
            shot("role-edit-style-light")

            // Switch to card mode, save, verify persisted
            ui.onNodeWithTag("card-style-card").performClick()
            ui.onNodeWithTag("card-style-card").assertIsSelected()
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000) { !vm.busy && vm.page == "detail" }
            val afterCard = runBlocking { vm.rolePrompts(imported.id) }
            assertEquals("card", afterCard.cardStyleMode)
            assertEquals(sysPrompt, afterCard.cardSystemPrompt)
            assertEquals(mesExample, afterCard.cardMesExample)
            assertEquals(postHistory, afterCard.cardPostHistory)

            // Reopen, switch back to daily, save, verify cardStyleMode omitted ("") and all 3 card prompts kept
            ui.runOnIdle { vm.open("role-prompts", imported.id) }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-card").assertIsSelected()
            ui.onNodeWithTag("card-style-daily").performClick()
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000) { !vm.busy && vm.page == "detail" }
            val afterDaily = runBlocking { vm.rolePrompts(imported.id) }
            assertEquals("", afterDaily.cardStyleMode)
            assertEquals(sysPrompt, afterDaily.cardSystemPrompt)
            assertEquals(mesExample, afterDaily.cardMesExample)
            assertEquals(postHistory, afterDaily.cardPostHistory)

            // 6. Plain hand-built role must NOT show CardStyleDiffCard
            ui.runOnIdle { vm.open("role-prompts", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-expression").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isEmpty())

            // 7. Re-open card import, pick daily, switch to dark mode: verify rememberSaveable keeps selection
            ui.runOnIdle {
                vm.pendingCardImport = syntheticCard
                vm.open("card-import")
            }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-daily").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-daily").performClick()
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
            ui.waitUntil(20000) { context.resources.configuration.isNightModeActive }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            shot("card-import-deck-0-dark")
        } finally {
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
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
