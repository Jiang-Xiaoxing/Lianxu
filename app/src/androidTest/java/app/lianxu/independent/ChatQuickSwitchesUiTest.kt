package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** 顶栏两个入口、工具面板的加减与持久化、输入区按钮取舍，都在真实的聊天页上跑一遍。 */
class ChatQuickSwitchesUiTest {
    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var vm: AppState

    private fun waitTag(tag: String, timeout: Long = 10_000) =
        ui.waitUntil(timeout) { runCatching { ui.onNodeWithTag(tag).assertExists() }.isSuccess }

    private fun openChat(theater: Boolean = false): AppState {
        ui.runOnIdle { vm = ViewModelProvider(ui.activity)[AppState::class.java] }
        ui.waitUntil(20_000) { vm.ready }
        runBlocking { vm.processing.store.savePreference(ToolboxPreferences.THEATER_KEY, if (theater) "1" else "0") }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        waitTag("chat-title", 20_000)
        return vm
    }

    private fun shot(name: String, group: String = "day") {
        ui.waitForIdle()
        SystemClock.sleep(500)
        ui.waitForIdle()
        val folder = File(inst.targetContext.getExternalFilesDir(null), "chat-quick-switches-shots/$group")
        check(folder.mkdirs() || folder.isDirectory)
        val bitmap = if (name.startsWith("role-") || name == "panel-dark")
            ui.onRoot().captureToImage().asAndroidBitmap() else inst.uiAutomation.takeScreenshot()
        try {
            File(folder, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun headerShowsOnlyToolsWhenTheaterIsOff() {
        openChat(theater = false)
        ui.onNodeWithTag("chat-title").assertTextEquals("林间")
        ui.onNodeWithTag("chat-tools").assertIsDisplayed()
        ui.onNodeWithTag("chat-theater-entry").assertDoesNotExist()
        val title = ui.onNodeWithTag("chat-title").getUnclippedBoundsInRoot()
        val actions = ui.onNodeWithTag("chat-header-actions").getUnclippedBoundsInRoot()
        assertTrue("名字不该压到右侧按钮组", title.right.value <= actions.left.value)
        shot("header-tools-only")
    }

    @Test fun headerKeepsTheaterAndToolsSideBySideAndTheNameOpensTheRole() {
        openChat(theater = true)
        waitTag("chat-theater-entry")
        ui.onNodeWithTag("chat-theater-entry").assertIsDisplayed()
        ui.onNodeWithTag("chat-tools").assertIsDisplayed()
        val theater = ui.onNodeWithTag("chat-theater-entry").getUnclippedBoundsInRoot()
        val tools = ui.onNodeWithTag("chat-tools").getUnclippedBoundsInRoot()
        val actions = ui.onNodeWithTag("chat-header-actions").getUnclippedBoundsInRoot()
        assertTrue(theater.left.value < tools.left.value)
        assertTrue(theater.top.value >= actions.top.value - 1f && theater.bottom.value <= actions.bottom.value + 1f)
        shot("header-both")
        ui.onNodeWithTag("chat-role-detail").performClick()
        ui.waitUntil(8_000) { vm.page == "detail" }
        assertEquals("detail", vm.page)
    }

    @Test fun missingKeyDoesNotEnableSearchAndOffersSetup() {
        val store = openChat().processing.store
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-search")
        ui.onNodeWithTag("quick-switch-search").performClick()
        waitTag("quick-setup-search")
        ui.onNodeWithTag("quick-setup-search").performScrollTo().assertIsDisplayed().assertHasClickAction()
        assertFalse(runBlocking { ToolRegistry(store).snapshot().search })
    }

    @Test fun panelAddsRemovesAndRemembersTheLayout() {
        val host = openChat()
        val store = host.processing.store
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("chat-tools-panel")
        ui.onNodeWithText("当前角色").assertExists()
        ui.onNodeWithText("所有角色").assertExists()
        ui.onNodeWithTag("quick-role-voice").assertExists()
        ui.onNodeWithTag("quick-role-contact").assertExists()
        listOf("search", "read", "browser", "theater", "vision").forEach { ui.onNodeWithTag("quick-switch-$it").assertExists() }
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().assertIsDisplayed()
        shot("tools-panel-vision")
        // 初始只常驻五项共用工具，后两项在「更多开关」里。
        ui.onNodeWithTag("quick-switch-recall").assertDoesNotExist()
        ui.onNodeWithTag("quick-switch-record").assertDoesNotExist()
        shot("panel-default")

        ui.onNodeWithTag("quick-edit").performClick()
        waitTag("quick-remove-read")
        val removeNode = ui.onNodeWithTag("quick-remove-read").fetchSemanticsNode()
        assertFalse(removeNode.config.contains(SemanticsProperties.StateDescription))
        assertFalse(ui.onNodeWithTag("quick-running-read").let { runCatching { it.assertExists() }.isSuccess })
        shot("panel-edit")
        ui.onNodeWithTag("quick-remove-read").performClick()
        waitTag("quick-add-read")
        ui.onNodeWithTag("quick-edit-done").performClick()
        waitTag("quick-more")
        ui.onNodeWithTag("quick-switch-read").assertDoesNotExist()
        assertFalse(runBlocking { ChatQuickSwitches.load(store) }.contains("read"))

        ui.onNodeWithTag("quick-more").performScrollTo().performClick()
        waitTag("quick-more-read")
        ui.onNodeWithTag("quick-more-read").performScrollTo().performClick()
        ui.waitUntil(8_000) { runBlocking { ToolRegistry(store).snapshot().read } }
        // 移出常驻不影响功能，也不影响已保存的快捷布局。
        assertFalse(runBlocking { ChatQuickSwitches.load(store) }.contains("read"))

        ui.onNodeWithTag("chat-tools-outside").performTouchInput { click(Offset(width / 2f, height * .92f)) }
        ui.waitUntil(5_000) { runCatching { ui.onNodeWithTag("chat-tools-panel").assertDoesNotExist() }.isSuccess }
        // 换角色回来仍是这份布局。
        ui.runOnIdle { vm.open("chat", "seed-an") }
        waitTag("chat-title")
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("chat-tools-panel")
        ui.onNodeWithTag("quick-switch-read").assertDoesNotExist()
        // 返回键也能收起。
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.waitUntil(5_000) { runCatching { ui.onNodeWithTag("chat-tools-panel").assertDoesNotExist() }.isSuccess }
        shot("panel-closed")
    }

    @Test fun visionWithoutModelOpensImageSetupDirectlyAndBackNeverEnables() {
        val host = openChat()
        val store = host.processing.store
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        // 未配看图模型时不再停在缺失提示行，而是收起面板直接进入图片理解页。
        ui.waitUntil(8_000) { vm.page == "toolbox-image" }
        waitTag("toolbox-image-page")
        assertEquals("seed-lin", vm.activeId)
        ui.waitUntil(5_000) { runCatching { ui.onNodeWithTag("chat-tools-panel").assertDoesNotExist() }.isSuccess }
        ui.onNodeWithTag("quick-missing-vision").assertDoesNotExist()
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
        shot("vision-setup-direct")
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "chat" }
        assertEquals("seed-lin", vm.activeId)
        waitTag("chat-role-detail")
        ui.waitForIdle()
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })

        // 系统返回键同样回到原聊天且未选模型不会自动开启。
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        ui.waitUntil(8_000) { vm.page == "toolbox-image" }
        waitTag("toolbox-image-page")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        ui.waitUntil(8_000) { vm.page == "chat" }
        assertEquals("seed-lin", vm.activeId)
        waitTag("chat-role-detail")
        ui.waitForIdle()
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
    }

    @Test fun visionSetupSelectingModelThenReturningAutoEnablesOnce() {
        val host = openChat()
        val store = host.processing.store
        val vault = ModelVault(ui.activity, fixture.namespace)
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        ui.waitUntil(8_000) { vm.page == "toolbox-image" }
        waitTag("toolbox-image-page")
        waitTag("purpose-select-aux-vision")
        ui.onNodeWithTag("purpose-select-aux-vision").performScrollTo().performClick()
        waitTag("purpose-sheet")
        waitTag("purpose-option-aux-vision-fixture")
        ui.onNodeWithTag("purpose-option-aux-vision-fixture").performScrollTo().performClick()
        ui.waitUntil(8_000) { runBlocking { vault.purposeId(ModelPurpose.AUX_VISION) == "fixture" } }
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithTag("purpose-sheet").assertDoesNotExist() }.isSuccess }
        // 等异步落库与状态刷新完成，再返回原聊天。
        ui.waitUntil(8_000) { runBlocking { store.preference(ModelPurpose.AUX_VISION.key, "") == "fixture" } || runCatching { ui.onNodeWithText("用途选择已保存", substring = true).assertExists() }.isSuccess }
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "chat" && vm.activeId == "seed-lin" }
        ui.waitUntil(8_000) { runBlocking { ChatImages.enabled(store.readableDatabase) } }
        waitTag("chat-role-detail")
        assertTrue(runBlocking { ChatImages.enabled(store.readableDatabase) })
    }

    @Test fun visionSetupManualOffOrSwitchAwayInvalidatesThePendingAutoEnable() {
        val host = openChat()
        val store = host.processing.store
        val vault = ModelVault(ui.activity, fixture.namespace)
        // 1) 选模型后手动把辅助看图关掉，返回不自动开启。
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        ui.waitUntil(8_000) { vm.page == "toolbox-image" }
        waitTag("purpose-select-aux-vision")
        ui.onNodeWithTag("purpose-select-aux-vision").performScrollTo().performClick()
        waitTag("purpose-sheet")
        waitTag("purpose-option-aux-vision-fixture")
        ui.onNodeWithTag("purpose-option-aux-vision-fixture").performScrollTo().performClick()
        ui.waitUntil(8_000) { runBlocking { vault.purposeId(ModelPurpose.AUX_VISION) == "fixture" } }
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithTag("purpose-sheet").assertDoesNotExist() }.isSuccess }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("用途选择已保存", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
        waitTag("auxiliary-vision-switch")
        ui.onNodeWithTag("auxiliary-vision-switch").performClick()
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithText("先用看图模型理解画面，再交给聊天模型").assertExists() }.isSuccess }
        ui.waitUntil(8_000) { runBlocking { ChatImages.enabled(store.readableDatabase) } }
        ui.onNodeWithTag("auxiliary-vision-switch").performClick()
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithText("直接将图片交给聊天模型").assertExists() }.isSuccess }
        ui.waitUntil(8_000) { runBlocking { !ChatImages.enabled(store.readableDatabase) } }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "chat" }
        ui.waitForIdle()
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
        // 2) 中途切到无关页面，令牌作废（先清掉看图用途，让面板再次直达选模型页）。
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "") }
        runBlocking { vm.refreshProcessing() }
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        ui.waitUntil(8_000) { vm.page == "toolbox-image" }
        waitTag("purpose-select-aux-vision")
        ui.onNodeWithTag("purpose-select-aux-vision").performScrollTo().performClick()
        waitTag("purpose-option-aux-vision-fixture")
        ui.onNodeWithTag("purpose-option-aux-vision-fixture").performScrollTo().performClick()
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithTag("purpose-sheet").assertDoesNotExist() }.isSuccess }
        ui.runOnIdle { vm.open("detail", "seed-lin") }
        ui.waitUntil(8_000) { vm.page == "detail" }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(8_000) { vm.page == "chat" }
        ui.waitForIdle()
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
    }

    @Test fun visionWithKeyedModelTogglesOnAndOffAndPersists() {
        val host = openChat()
        val store = host.processing.store
        val vault = ModelVault(ui.activity, fixture.namespace)
        vault.save(ModelConfig("vision-aux", "合成看图服务", "custom", "https://example.invalid/v1", "synthetic-vision-model"), "synthetic-key-only")
        vault.setPurpose(ModelPurpose.AUX_VISION, "vision-aux")
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        ui.waitUntil(8_000) { runBlocking { ChatImages.enabled(store.readableDatabase) } }
        ui.waitUntil(8_000) {
            runCatching {
                ui.onNodeWithTag("quick-switch-vision").assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已开启"),
                )
            }.isSuccess
        }
        ui.onNodeWithTag("quick-missing-vision").assertDoesNotExist()
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().assertIsDisplayed()
        shot("panel-vision-on")
        ui.onNodeWithTag("quick-switch-vision").performClick()
        ui.waitUntil(8_000) { runBlocking { !ChatImages.enabled(store.readableDatabase) } }
        ui.waitUntil(8_000) {
            runCatching {
                ui.onNodeWithTag("quick-switch-vision").assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已关闭"),
                )
            }.isSuccess
        }
    }

    @Test fun dragDelayInExpandedPanelPersistsAndTapStillOpensTheExactEditor() {
        val store = openChat().processing.store
        val tools = ui.onNodeWithTag("chat-tools")
        val slider = ui.onNodeWithTag("quick-delay")
        fun read() = runBlocking { ReplyDelay.seconds(store) }
        val original = read()
        fun drag(a: Float, b: Float) = slider.performTouchInput {
            swipe(Offset(width * a, center.y), Offset(width * b, center.y), durationMillis = 320)
        }
        try {
            tools.performClick()
            waitTag("quick-more")
            ui.onNodeWithTag("quick-more").performScrollTo().performClick()
            waitTag("quick-more-recall")
            slider.performScrollTo()
            slider.performTouchInput {
                down(Offset(width * .09f, center.y))
                moveTo(Offset(width * .45f, center.y), 100)
            }
            assertEquals(original, read())
            slider.performTouchInput { cancel() }
            slider.performTouchInput { swipe(center, Offset(center.x + 1, -90f), 200) }
            assertEquals(original, read())
            slider.performScrollTo()
            drag(.08f, .8f)
            ui.waitUntil(5000) { read() == 24 }
            slider.assertContentDescriptionEquals("回复延迟")
            shot("delay-24")
            tools.performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("quick-delay").fetchSemanticsNodes().isEmpty() }
            tools.performClick()
            waitTag("quick-delay")
            slider.assertRangeInfoEquals(androidx.compose.ui.semantics.ProgressBarRangeInfo(24f, 0f..30f, 29))
            drag(.8f, .001f)
            ui.waitUntil(5000) { read() == 0 }
            drag(.03f, .999f)
            ui.waitUntil(5000) { read() == 30 }
            slider.performClick()
            waitTag("delay-input")
            ui.onNodeWithTag("delay-input").assertTextContains("30")
        } finally {
            runBlocking { store.savePreference(ReplyDelay.KEY, original.toString()) }
        }
    }

    @Test fun headerPressOnlyMovesOneHalfAndReleasesOnce() {
        var left = 0
        var right = 0
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent { LianxuTheme(false) {
                ChatTopBar("林间", false, true, false, {}, {}, { right++ }, speaking=false) { modifier ->
                    ChatHeaderButton({ left++ }, modifier) { androidx.compose.material3.Text("剧场") }
                }
            } }
        }
        val a = ui.onNodeWithTag("chat-theater-entry")
        val b = ui.onNodeWithTag("chat-tools")
        fun pixels(node: SemanticsNodeInteraction): IntArray {
            val img = node.captureToImage()
            return IntArray(img.width * img.height).also { img.readPixels(it) }
        }
        val idleA = pixels(a)
        val idleB = pixels(b)
        ui.mainClock.autoAdvance = false
        try {
            a.performTouchInput { down(center) }
            ui.mainClock.advanceTimeBy(150)
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                assertFalse(idleA.contentEquals(pixels(a)))
                assertTrue(idleB.contentEquals(pixels(b)))
            }
            assertEquals(0, left)
            a.performTouchInput { up() }
            ui.mainClock.advanceTimeBy(350)
            assertEquals(1, left)
            b.performTouchInput { click() }
            ui.mainClock.advanceTimeBy(80)
            assertEquals(1, right)
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                assertTrue(idleA.contentEquals(pixels(a)))
                assertFalse(idleB.contentEquals(pixels(b)))
            }
            ui.mainClock.advanceTimeBy(400)
            assertTrue(idleB.contentEquals(pixels(b)))
            b.performTouchInput { down(center); cancel() }
            ui.mainClock.advanceTimeBy(350)
            assertEquals(1, right)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun composerHidesSendUntilThereIsSomethingToSend() {
        openChat()
        ui.onNodeWithText("说点什么…").assertIsDisplayed()
        ui.onNodeWithText("她查的时候也能继续聊…").assertDoesNotExist()
        ui.onNodeWithContentDescription("输入消息").assertIsDisplayed()
        ui.onNodeWithTag("chat-attach").assertIsDisplayed()
        ui.onNodeWithTag("chat-stickers").assertIsDisplayed()
        ui.onNodeWithTag("send-message").assertDoesNotExist()

        ui.onNodeWithTag("message-input").performClick()
        ui.onNodeWithTag("message-input").performTextInput("七点见")
        waitTag("send-message")
        ui.onNodeWithTag("send-message").assertIsEnabled()
        ui.onNodeWithTag("chat-send-face", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithTag("send-message").assertTextContains("发送")
        shot("composer-draft")

        ui.onNodeWithTag("message-input").performTextClearance()
        ui.waitUntil(5_000) { runCatching { ui.onNodeWithTag("send-message").assertDoesNotExist() }.isSuccess }
        shot("composer-idle")
    }

    @Test fun detailOpensOnlyTheSelectedBookAndBackRestoresTheSameRole() {
        val host = openChat()
        ui.runOnIdle { host.open("detail", "seed-lin") }
        waitTag("role-keepsake-open")
        ui.onNodeWithText("AI 角色 · 本地创建").assertDoesNotExist()
        ui.onNodeWithText("角色提示词").assertDoesNotExist()
        shot("role-detail")
        ui.onNodeWithTag("role-keepsake-open").performScrollTo().performClick()
        waitTag("keepsake-polaroid")
        ui.onNodeWithTag("keepsake-book-seed-an").assertDoesNotExist()
        ui.onNodeWithText("林间", substring = true).assertExists()
        ui.onNodeWithTag("keepsake-polaroid").assertIsDisplayed()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("role-avatar").fetchSemanticsNodes().isEmpty() }
        ui.mainClock.advanceTimeBy(550)
        shot("role-book")
        ui.onNodeWithTag("back").performClick()
        waitTag("role-prompts-open")
        ui.runOnIdle {
            assertEquals("detail", host.page)
            assertEquals("seed-lin", host.activeId)
        }
        ui.onNodeWithTag("role-prompts-open").performScrollTo().performClick()
        waitTag("role-tab-3")
        ui.onNodeWithTag("role-tab-3").performClick()
        waitTag("role-extra")
        ui.onNodeWithText("自定义提示词").assertExists()
        shot("role-prompts")
    }

    @Test fun darkGlassStillOpensTheSamePanel() {
        val host = openChat(theater = true)
        ui.activityRule.scenario.onActivity { activity -> activity.setContent { LianxuTheme(true) { Lianxu(host) } } }
        waitTag("chat-tools")
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("chat-tools-panel")
        ui.onNodeWithTag("quick-switch-search").assertExists()
        ui.onNodeWithTag("quick-switch-read").performClick()
        ui.waitUntil(5000) { runBlocking { ToolRegistry(host.processing.store).snapshot().read } }
        ui.mainClock.advanceTimeBy(500)
        shot("panel-dark", "night")
    }

    private fun saveVisionModels(): Pair<Store, ModelVault> {
        val store = vm.processing.store
        val vault = ModelVault(ui.activity, fixture.namespace)
        runBlocking {
            ChatImages.setEnabled(store.writableDatabase, false)
            vault.save(ModelConfig("vision-race-a", "合成看图 A", "custom", "https://example.invalid/v1", "vision-model-a"), "synthetic-key-a")
            vault.save(ModelConfig("vision-race-b", "合成看图 B", "custom", "https://example.invalid/v1", "vision-model-b"), "synthetic-key-b")
            vault.setPurpose(ModelPurpose.AUX_VISION, "")
        }
        return store to vault
    }

    @Test fun lateOldVisionChoiceCallbackCannotEnableANewSetupPage() {
        val host = openChat()
        val (store, vault) = saveVisionModels()
        var token1: AppState.VisionAutoToken? = null
        var choice1: VisionChoice? = null
        ui.runOnIdle {
            host.beginVisionAutoEnable("seed-lin")
            host.open("toolbox-image", "seed-lin")
            token1 = host.visionPageToken("seed-lin")
            choice1 = host.visionChoiceStarted(requireNotNull(token1), "vision-race-a")
        }
        waitTag("toolbox-image-page")
        // The old page's slow save lands after we already left it.
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "vision-race-a") }
        ui.runOnIdle { host.back() }
        ui.waitUntil(8_000) { host.page == "chat" }
        ui.waitForIdle()
        var token2: AppState.VisionAutoToken? = null
        ui.runOnIdle {
            host.beginVisionAutoEnable("seed-lin")
            host.open("toolbox-image", "seed-lin")
            token2 = host.visionPageToken("seed-lin")
        }
        waitTag("toolbox-image-page")
        ui.runOnIdle {
            host.visionChoiceSaved(choice1, "vision-race-a")
            assertFalse("迟到旧回调不得替新页面标记完成", requireNotNull(token2).choiceDone)
            assertFalse("迟到旧回调不得完成新页面的 deferred", requireNotNull(token2).resolved.isCompleted)
        }
        ui.runOnIdle { host.back() }
        ui.waitUntil(8_000) { host.page == "chat" }
        repeat(12) { SystemClock.sleep(50); ui.waitForIdle() }
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })
    }

    @Test fun visionChoiceChangesResetCompletionAndNeverReuseEarlierSuccess() {
        val host = openChat()
        val (store, vault) = saveVisionModels()
        var token: AppState.VisionAutoToken? = null
        ui.runOnIdle {
            host.beginVisionAutoEnable("seed-lin")
            host.open("toolbox-image", "seed-lin")
            token = host.visionPageToken("seed-lin")
        }
        waitTag("toolbox-image-page")
        // 1) A succeeds, then clear is picked: completion must reset and immediate return must not reuse A.
        var choiceA: VisionChoice? = null
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "vision-race-a") }
        ui.runOnIdle {
            val t = requireNotNull(token)
            choiceA = host.visionChoiceStarted(t, "vision-race-a")
            host.visionChoiceSaved(choiceA, "vision-race-a")
            assertTrue(t.choiceDone)
        }
        var choiceClear: VisionChoice? = null
        ui.runOnIdle {
            val t = requireNotNull(token)
            choiceClear = host.visionChoiceStarted(t, "")
            assertFalse("新选择必须重置 choiceDone", t.choiceDone)
            assertEquals(null, t.selectedId)
        }
        ui.runOnIdle { host.back() }
        ui.waitUntil(8_000) { host.page == "chat" }
        repeat(8) { SystemClock.sleep(50); ui.waitForIdle() }
        assertFalse("清空未落库即返回不得误开", runBlocking { ChatImages.enabled(store.readableDatabase) })
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "") }
        ui.runOnIdle { host.visionChoiceSaved(choiceClear, "") }
        repeat(8) { SystemClock.sleep(50); ui.waitForIdle() }
        assertFalse(runBlocking { ChatImages.enabled(store.readableDatabase) })

        // 2) A succeeds, then slow B is picked: returning must wait for B, not reuse A.
        ui.runOnIdle {
            host.beginVisionAutoEnable("seed-lin")
            host.open("toolbox-image", "seed-lin")
            token = host.visionPageToken("seed-lin")
        }
        waitTag("toolbox-image-page")
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "vision-race-a") }
        var choiceB: VisionChoice? = null
        ui.runOnIdle {
            val t = requireNotNull(token)
            val a = host.visionChoiceStarted(t, "vision-race-a")
            host.visionChoiceSaved(a, "vision-race-a")
            assertTrue(t.choiceDone)
            choiceB = host.visionChoiceStarted(t, "vision-race-b")
            assertFalse("改选 B 必须重置 choiceDone", t.choiceDone)
            assertEquals(null, t.selectedId)
        }
        ui.runOnIdle { host.back() }
        ui.waitUntil(8_000) { host.page == "chat" }
        repeat(8) { SystemClock.sleep(50); ui.waitForIdle() }
        assertFalse("改选 B 未落库即返回不得用 A 误开", runBlocking { ChatImages.enabled(store.readableDatabase) })
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "vision-race-b") }
        ui.runOnIdle { host.visionChoiceSaved(choiceB, "vision-race-b") }
        ui.waitUntil(8_000) { runBlocking { ChatImages.enabled(store.readableDatabase) } }
        assertTrue(runBlocking { ChatImages.enabled(store.readableDatabase) })
    }

    @Test fun visionAutoEnableCancelledWhileWaitingForWriteLockStaysOffAndNormalPathStillEnables() {
        val host = openChat()
        val store = host.processing.store
        val vault = ModelVault(ui.activity, fixture.namespace)
        runBlocking { ChatImages.setEnabled(store.writableDatabase, false) }
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("quick-switch-vision")
        ui.onNodeWithTag("quick-switch-vision").performScrollTo().performClick()
        ui.waitUntil(8_000) { host.page == "toolbox-image" }
        waitTag("toolbox-image-page")
        waitTag("purpose-select-aux-vision")
        ui.onNodeWithTag("purpose-select-aux-vision").performScrollTo().performClick()
        waitTag("purpose-sheet")
        waitTag("purpose-option-aux-vision-fixture")
        ui.onNodeWithTag("purpose-option-aux-vision-fixture").performScrollTo().performClick()
        ui.waitUntil(8_000) { runBlocking { vault.purposeId(ModelPurpose.AUX_VISION) == "fixture" } }
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithTag("purpose-sheet").assertDoesNotExist() }.isSuccess }
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithText("用途选择已保存", substring = true).assertExists() }.isSuccess }
        // Another connection holds the SQLite write lock while the return auto-enable tries to write.
        val blocker = android.database.sqlite.SQLiteDatabase.openDatabase(
            ui.activity.getDatabasePath(fixture.database).absolutePath, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        blocker.beginTransactionNonExclusive()
        var reachedLockedWrite = false
        try {
            ui.onNodeWithTag("back").performClick()
            ui.waitUntil(8_000) { host.page == "chat" }
            ui.waitUntil(8_000) {
                Thread.getAllStackTraces().values.any { frames ->
                    frames.any { it.className == ChatImages::class.java.name && it.methodName == "setEnabledIf" }
                }
            }
            reachedLockedWrite = true
            // Switching away while the write lock is held must cancel before the commit is claimed.
            ui.runOnIdle { host.open("detail", "seed-lin") }
        } finally {
            blocker.endTransaction()
            blocker.close()
        }
        assertTrue("auto enable must reach the locked SQLite transaction", reachedLockedWrite)
        repeat(12) { SystemClock.sleep(50); ui.waitForIdle() }
        assertFalse("撤销后放锁不得写入自动开启", runBlocking { ChatImages.enabled(store.readableDatabase) })

        // Normal uncancelled path still enables after returning to the original chat.
        runBlocking { vault.setPurpose(ModelPurpose.AUX_VISION, "fixture") }
        var normalToken: AppState.VisionAutoToken? = null
        ui.runOnIdle {
            host.open("chat", "seed-lin")
            host.beginVisionAutoEnable("seed-lin")
            host.open("toolbox-image", "seed-lin")
            val token = requireNotNull(host.visionPageToken("seed-lin"))
            normalToken = token
            val choice = host.visionChoiceStarted(token, "fixture")
            host.visionChoiceSaved(choice, "fixture")
        }
        waitTag("toolbox-image-page")
        ui.runOnIdle { host.back() }
        ui.waitUntil(8_000) { host.page == "chat" && host.activeId == "seed-lin" }
        ui.waitUntil(8_000) { runBlocking { ChatImages.enabled(store.readableDatabase) } }
        assertTrue(requireNotNull(normalToken).committed)
        assertTrue(runBlocking { ChatImages.enabled(store.readableDatabase) })
    }
}
