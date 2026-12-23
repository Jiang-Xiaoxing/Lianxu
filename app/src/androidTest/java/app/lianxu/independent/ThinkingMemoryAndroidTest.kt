package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** V2.2.0 device acceptance: thinking display modes keep tool receipts; memory tabs swipe between filters. */
class ThinkingMemoryAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-217-shots").apply { mkdirs() }
    private val role = "seed-lin"

    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun shot(name: String) {
        ui.waitForIdle(); SystemClock.sleep(3600)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try { File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        finally { bitmap.recycle() }
    }

    private fun saveMode(mode: ThinkingDisplay) {
        runBlocking { ThinkingDisplay.save(vm.processing.store, mode) }
    }

    @Test fun hiddenThinkingKeepsToolReceiptAndCollapsedCanExpand() {
        app()
        val store = vm.processing.store
        var messageId = 0L
        var turnId = ""
        runBlocking {
            val ledger = ChatLedger(store)
            val turn = ledger.begin(role, "查一下今天的安排", "fixture")
            turnId = turn.id
            assertTrue(ledger.finishWithMemory(turn.id, turn.attempt, "查好了，今天很轻松。", onCompleted = { db ->
                ChatToolJournal.put(db, turn.id, ChatToolActivity("tool-hidden", turn.attempt, "查一下安排", "success",
                    tool = "synthetic_read", reasoningAt = 6, reasoningKnown = true))
            }, displayReasoning = "思考正文哨兵"))
            messageId = requireNotNull(ledger.all().single { it.id == turn.id }.assistantMessageId)
        }
        saveMode(ThinkingDisplay.HIDDEN)
        runBlocking { vm.refreshChat() }
        ui.runOnIdle { vm.open("chat", role) }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-history").performScrollToNode(hasTestTag("tool-receipt-toggle-tool-hidden"))
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("thinking-toggle-message-$messageId-0").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("tool-receipt-toggle-tool-hidden").assertExists()

        saveMode(ThinkingDisplay.COLLAPSED)
        val toggleTag = "thinking-toggle-message-$messageId-0"
        val textTag = "thinking-text-message-$messageId-0"
        ui.waitUntil(10000) { ui.onAllNodesWithTag(toggleTag).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(toggleTag).assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已收起"))
        assertTrue(ui.onAllNodesWithTag(textTag).fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag(toggleTag).performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithTag(textTag).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag(textTag).assertTextEquals("思考正文哨兵")
        ui.onNodeWithTag("tool-receipt-toggle-tool-hidden").assertExists()

        saveMode(ThinkingDisplay.HIDDEN)
        ui.waitUntil(8000) { ui.onAllNodesWithTag(toggleTag).fetchSemanticsNodes().isEmpty() }
        assertTrue(ui.onAllNodesWithTag(textTag).fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("tool-receipt-toggle-tool-hidden").assertExists()
    }

    @Test fun thinkingRowSitsBetweenReplyDelayAndToolboxAndOpensSheet() {
        app()
        ui.runOnIdle { vm.home(); vm.tab = 2 }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("settings-home").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("settings-thinking-display").performScrollTo()
        val delay = ui.onNodeWithTag("settings-reply-delay").fetchSemanticsNode().boundsInRoot
        val thinking = ui.onNodeWithTag("settings-thinking-display").fetchSemanticsNode().boundsInRoot
        val toolbox = ui.onNodeWithTag("settings-toolbox").fetchSemanticsNode().boundsInRoot
        assertTrue("思考显示应位于回复延迟下方", delay.bottom <= thinking.top + 1f)
        assertTrue("思考显示应位于扩展包上方", thinking.bottom <= toolbox.top + 1f)
        ui.onNodeWithTag("settings-thinking-display").performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithTag("thinking-display-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("thinking-demo-card").assertExists()
        ui.onNodeWithText("不影响模型是否思考", substring = true).assertExists()
    }

    @Test fun memoryTabsSwipeLeftRightUpdatesChipAndScreenshot() {
        app()
        val repo = vm.processing
        runBlocking {
            val ledger = ChatLedger(repo.store)
            val turn = ledger.begin(role, "周六一起去看展，记得带伞", "fixture")
            assertTrue(ledger.finish(turn.id, turn.attempt, "好呀，我会记得。"))
            val source = repo.sources(role).last()
            val evidence = MemoryEvidence(source.source, "user", source.user.text, source.user.text, source.user.created, source.zone)
            val now = System.currentTimeMillis()
            repo.tx { db ->
                repo.saveMemory(db, StoredMemory("swipe-core-1", role, MemoryCategory.STATE_FACT, "清晨去公园散步看花开", core = true, manual = true, about = MemoryAbout.USER, createdAt = now - 4 * 86_400_000L))
                repo.saveMemory(db, StoredMemory("swipe-core-2", role, MemoryCategory.PREFERENCE_BOUNDARY, "喝咖啡一定要加燕麦奶", core = true, manual = true, about = MemoryAbout.USER, createdAt = now - 3 * 86_400_000L))
                repo.saveMemory(db, StoredMemory("swipe-hers-1", role, MemoryCategory.EXPERIENCE_MEMORY, "周末去海边看日落", evidence = listOf(evidence), about = MemoryAbout.BOTH, createdAt = now - 2 * 86_400_000L))
                repo.saveMemory(db, StoredMemory("swipe-mine-1", role, MemoryCategory.STATE_FACT, "我亲手写下的睡前小习惯", manual = true, about = MemoryAbout.USER, createdAt = now - 86_400_000L))
            }
            repo.savePolicy(role, ProcessingPolicy(coreGoal = 1000))
            vm.refreshProcessing()
        }
        ui.runOnIdle { vm.open("processing-role", role) }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("memory-browser").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-tab-all").assertIsSelected()
        ui.onNodeWithTag("tab-panel-0").performTouchInput {
            swipe(Offset(width * .78f, height * .45f), Offset(width * .22f, height * .45f), 400)
        }
        ui.waitUntil(10000) { runCatching { ui.onNodeWithTag("memory-filter-core").assertIsSelected(); true }.getOrDefault(false) }
        ui.waitUntil(8000) { ui.onAllNodesWithTag("memory-swipe-core-1").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-swipe-core-2").assertExists()
        shot("memory-swipe-tabs")
        ui.onNodeWithTag("tab-panel-1").performTouchInput {
            swipe(Offset(width * .22f, height * .45f), Offset(width * .78f, height * .45f), 400)
        }
        ui.waitUntil(10000) { runCatching { ui.onNodeWithTag("memory-tab-all").assertIsSelected(); true }.getOrDefault(false) }
        ui.waitUntil(8000) { ui.onAllNodesWithTag("memory-swipe-mine-1").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("memory-tab-hers").performClick()
        ui.waitUntil(10000) { runCatching { ui.onNodeWithTag("memory-tab-hers").assertIsSelected(); true }.getOrDefault(false) }
        ui.waitUntil(8000) { ui.onAllNodesWithTag("memory-swipe-hers-1").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(ui.onAllNodesWithTag("memory-swipe-core-1").fetchSemanticsNodes().isNotEmpty())
    }
}
