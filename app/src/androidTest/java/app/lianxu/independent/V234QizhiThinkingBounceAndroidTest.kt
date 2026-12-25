package app.lianxu.independent

import android.app.UiModeManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Android 15 verification and screenshots for Qizhi streaming thinking + multi-bubble bounce. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class V234QizhiThinkingBounceAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-234-shots").apply { mkdirs() }
    private val responder = AtomicReference<suspend (TextChatRequest, suspend (TextStreamEvent) -> Unit) -> TextChatResult> { _, _ ->
        TextChatResult.Success("收到。")
    }
    private val requestCount = AtomicInteger(0)

    @get:Rule(order = 0) val fixture = MockChatFixture(
        clientFactory = {
            object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    responder.get().invoke(request) {}

                override suspend fun streamEvents(
                    config: ModelConfig,
                    key: String,
                    request: TextChatRequest,
                    onEvent: suspend (TextStreamEvent) -> Unit,
                ): TextChatResult = responder.get().invoke(request, onEvent)
            }
        },
        wrapFinalReply = false,
    )
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        QizhiPreferences(context).saveStyle(QizhiStyle.GENTLE)
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun openQizhi() {
        ui.runOnIdle { vm.home(); vm.tab = 2 }
        waitTag("settings-home", 10000)
        ui.onNodeWithTag("settings-qizhi-steward").performScrollTo().assertIsDisplayed().performClick()
        ui.waitUntil(15000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready", 15000)
    }

    private fun waitTag(tag: String, timeout: Long = 15000) =
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    private fun waitGone(tag: String, timeout: Long = 15000) =
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(1000)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun a_liveThinkingExpandsThenCollapsesWithMultiBubbleBounceAndDarkScreenshots() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        var finishGate: CompletableDeferred<Unit>? = null
        var started = false
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            started = true
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }
            runBlocking { ThinkingDisplay.save(vm.processing.store, ThinkingDisplay.EXPAND) }
            openQizhi()

            val hop1Gate = CompletableDeferred<Unit>()
            finishGate = hop1Gate
            requestCount.set(0)
            responder.set { _, onEvent ->
                if (requestCount.incrementAndGet() == 1) {
                    onEvent(TextStreamEvent.Reasoning("我先帮你查看本机状态自检，确认聊天模型、通知权限和电池白名单情况。"))
                    hop1Gate.await()
                    TextChatResult.Success(
                        "先看一眼本机状态。",
                        toolCalls = listOf(ChatToolCall("h-1", "read_health_report", "{}")),
                        displayReasoning = "我先帮你查看本机状态自检，确认聊天模型、通知权限和电池白名单情况。",
                    )
                } else {
                    onEvent(TextStreamEvent.Reasoning("状态已经拿到了，没有报错，整理成三段轻松的小气泡告诉你。"))
                    TextChatResult.Success(
                        "帮你查好啦，整体状态都挺稳的。\n\n通知权限和聊天模型都已经正常连上了，不用担心。\n\n如果晚点消息提醒变慢，再把电池白名单打开就行。",
                        displayReasoning = "",
                    )
                }
            }

            ui.onNodeWithTag("qizhi-input").performTextInput("帮我看看现在的配置稳不稳")
            ui.onNodeWithTag("qizhi-send").performClick()

            val liveOwner = "qizhi-live-${vm.qizhiSession.sessionGeneration}-${vm.qizhiSession.requestGeneration}"
            waitTag("thinking-text-$liveOwner")
            ui.onNodeWithTag("thinking-text-$liveOwner", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithTag("qizhi-typing-bubble").assertIsDisplayed()
            shot("qizhi-thinking-live-light")

            hop1Gate.complete(Unit)
            waitTag("qizhi-assistant-bubble-2", 15000)
            waitTag("qizhi-assistant-bubble-2-1", 10000)
            waitTag("qizhi-assistant-bubble-2-2", 10000)
            waitTag("qizhi-receipt-2", 10000)
            waitGone("qizhi-live-capsule", 8000)

            val msgOwner = "qizhi-msg-${vm.qizhiSession.sessionGeneration}-2"
            waitTag("thinking-toggle-$msgOwner")
            val collapsedState = ui.onNodeWithTag("thinking-toggle-$msgOwner", useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertEquals("已收起", collapsedState)
            assertTrue(ui.onAllNodesWithTag("thinking-text-$msgOwner", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            shot("qizhi-multi-bubble-light")

            // Expand saved reasoning and verify merged multi-hop content without duplication.
            ui.onNodeWithTag("thinking-toggle-$msgOwner", useUnmergedTree = true).performClick()
            waitTag("thinking-text-$msgOwner")
            val savedReasoning = (vm.qizhiSession.messages.last() as QizhiChatMessage.Assistant).reasoning
            assertEquals(1, Regex("我先帮你查看本机状态自检").findAll(savedReasoning).count())
            assertTrue(savedReasoning.contains("状态已经拿到了，没有报错"))
            shot("qizhi-thinking-expanded-light")

            // Collapse again for dark mode multi-bubble screenshot.
            ui.onNodeWithTag("thinking-toggle-$msgOwner", useUnmergedTree = true).performClick()
            waitGone("thinking-text-$msgOwner", 5000)

            // Leave Qizhi and come back -> already played bubble must not re-claim entrance.
            ui.onNodeWithTag("qizhi-back").performClick()
            waitTag("settings-home", 10000)
            ui.onNodeWithTag("settings-qizhi-steward").performScrollTo().performClick()
            waitTag("qizhi-assistant-bubble-2", 10000)
            assertFalse(vm.qizhiSession.claimAssistantBubbleEntrance(2L, 0))
            assertFalse(vm.qizhiSession.claimAssistantBubbleEntrance(2L, 1))
            assertFalse(vm.qizhiSession.claimAssistantBubbleEntrance(2L, 2))

            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
            ui.waitUntil(20000) { context.resources.configuration.isNightModeActive }
            ui.waitUntil(15000) { vm.ready && vm.page == "qizhi-steward" }
            waitTag("qizhi-assistant-bubble-2", 15000)
            waitTag("qizhi-assistant-bubble-2-2", 10000)
            waitTag("qizhi-receipt-2", 10000)
            shot("qizhi-multi-bubble-dark")
        } finally {
            runCatching { finishGate?.complete(Unit) }
            if (started) runCatching { ui.waitUntil(10000) { !vm.qizhiSession.busy } }
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
            if (started) runCatching {
                ui.waitUntil(20000) { context.resources.configuration.isNightModeActive == initialNight }
            }
        }
    }

    @Test fun b_collapsedAndHiddenThinkingDisplayModesControlLiveAndSavedPanels() {
        app()
        runBlocking { ThinkingDisplay.save(vm.processing.store, ThinkingDisplay.COLLAPSED) }
        openQizhi()
        val gate = CompletableDeferred<Unit>()
        responder.set { _, onEvent ->
            onEvent(TextStreamEvent.Reasoning("折叠模式下的实时思考"))
            gate.await()
            TextChatResult.Success("收起模式回复。", displayReasoning = "折叠模式下的实时思考")
        }
        try {
            ui.onNodeWithTag("qizhi-input").performTextInput("测试收起模式")
            ui.onNodeWithTag("qizhi-send").performClick()
            val liveCollapsedOwner = "qizhi-live-${vm.qizhiSession.sessionGeneration}-${vm.qizhiSession.requestGeneration}"
            waitTag("thinking-toggle-$liveCollapsedOwner")
            val stateDesc = ui.onNodeWithTag("thinking-toggle-$liveCollapsedOwner", useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            assertEquals("已收起", stateDesc)
            assertTrue(ui.onAllNodesWithTag("thinking-text-$liveCollapsedOwner", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            gate.complete(Unit)
            waitTag("qizhi-assistant-bubble-2", 10000)

            // Switch to HIDDEN: both live and saved thinking panels vanish while typing bubble stays visible.
            runBlocking { ThinkingDisplay.save(vm.processing.store, ThinkingDisplay.HIDDEN) }
            val hiddenGate = CompletableDeferred<Unit>()
            responder.set { _, onEvent ->
                onEvent(TextStreamEvent.Reasoning("隐藏模式不应出现"))
                hiddenGate.await()
                TextChatResult.Success("隐藏模式回复。", displayReasoning = "隐藏模式不应出现")
            }
            ui.onNodeWithTag("qizhi-input").performTextInput("测试隐藏模式")
            ui.onNodeWithTag("qizhi-send").performClick()
            waitTag("qizhi-typing-bubble")
            ui.waitUntil(5000) { vm.qizhiSession.liveReasoning.isNotEmpty() }
            val liveHiddenOwner = "qizhi-live-${vm.qizhiSession.sessionGeneration}-${vm.qizhiSession.requestGeneration}"
            assertTrue(ui.onAllNodesWithTag("thinking-toggle-$liveHiddenOwner", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("thinking-toggle-qizhi-msg-${vm.qizhiSession.sessionGeneration}-2", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            hiddenGate.complete(Unit)
            waitTag("qizhi-assistant-bubble-4", 10000)
            assertTrue(ui.onAllNodesWithTag("thinking-toggle-qizhi-msg-${vm.qizhiSession.sessionGeneration}-4", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            ui.onNodeWithText("隐藏模式回复。", substring = true).assertIsDisplayed()
        } finally {
            gate.complete(Unit)
        }
    }
}
