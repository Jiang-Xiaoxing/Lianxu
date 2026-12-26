package app.lianxu.independent

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** v131: failed/interrupted turns that already wrote a visible reply show controls below that reply. */
class V131PartialReplyUiTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule(order=0) val fixture=MockChatFixture()
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private fun vm()=ViewModelProvider(ui.activity)[AppState::class.java]

    @Test fun partialReplyFailureShowsContinueBelowReplyAndForbidsLabelRetry() {
        ui.waitUntil(15_000){vm().ready}
        val store=vm().processing.store
        lateinit var failed:ChatTurn
        var replyId=0L
        runBlocking {
            val ledger=ChatLedger(store)
            assertTrue(Stickers.add(store,StickerFixtures.stillGif.inputStream()))
            val entry=Stickers.list(store.readableDatabase).single()
            assertTrue(Stickers.update(store.writableDatabase,entry,"圆点"))
            val turn=ledger.begin("seed-lin","","fixture",sticker=StickerSnapshot(entry.hash,"圆点","manual"))
            assertTrue(ledger.recordSpoken(turn.id,turn.attempt,"已经显示的半段",AppMutationGate.dataEpoch()))
            assertTrue(ledger.fail(turn.id,turn.attempt,ChatFailure.NETWORK))
            failed=ledger.all().single{it.id==turn.id}
            replyId=requireNotNull(failed.assistantMessageId)
            assertNull(ledger.retry(failed.id,failed.configId,labelOnlyAttempt=failed.attempt))
            vm().refreshChat()
        }
        ui.runOnIdle{vm().open("chat","seed-lin")}
        ui.waitUntil(15_000){ui.onAllNodesWithTag("message-$replyId").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("message-$replyId").assertTextContains("已经显示的半段",substring=true)
        assertEquals(1,ui.onAllNodesWithTag("turn-state-${failed.id}").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("turn-failure-bubble-${failed.id}").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("turn-failure-${failed.id}").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithText("回复中断了").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithText("查看详情").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("retry-turn-${failed.id}").fetchSemanticsNodes().size)
        ui.onNodeWithTag("retry-turn-${failed.id}").assertIsDisplayed().assertTextEquals("续答")
        val replyBounds=ui.onNodeWithTag("message-$replyId").getUnclippedBoundsInRoot()
        val controlsBounds=ui.onNodeWithTag("turn-state-${failed.id}").getUnclippedBoundsInRoot()
        assertTrue("controls must sit below the displayed reply",controlsBounds.top.value>=replyBounds.bottom.value-1f)
        assertEquals(0,ui.onAllNodesWithTag("retry-sticker-label-${failed.id}").fetchSemanticsNodes().size)
        assertEquals(0,ui.onAllNodesWithText("改用标签发送").fetchSemanticsNodes().size)
        ui.runOnIdle{
            val runner=AppState::class.java.getDeclaredMethod("getRunner").apply{isAccessible=true}.invoke(vm()) as ConversationRunner
            assertFalse("runner must refuse label retry for a partial reply",runner.retry(failed,useStickerLabel=true))
            vm().retryStickerLabel(failed)
            assertFalse(vm().chatSending)
        }
        runBlocking {
            val ledger=ChatLedger(store)
            assertEquals(TurnState.FAILED,ledger.all().single{it.id==failed.id}.state)
            assertNull(Stickers.snapshot(store.readableDatabase,failed.userMessageId)?.textOnly?.takeIf{it})
        }

        // No-reply failures keep the old wording/button and still offer label retry for a sticker message.
        lateinit var noReply:ChatTurn
        runBlocking {
            val ledger=ChatLedger(store)
            val entry=Stickers.list(store.readableDatabase).single()
            val turn=ledger.begin("seed-an","","fixture",sticker=StickerSnapshot(entry.hash,"圆点","manual"))
            assertTrue(ledger.fail(turn.id,turn.attempt,ChatFailure.NETWORK))
            noReply=ledger.all().single{it.id==turn.id}
            vm().refreshChat()
        }
        ui.runOnIdle{vm().open("chat","seed-an")}
        ui.waitUntil(15_000){ui.onAllNodesWithTag("turn-state-${noReply.id}").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("turn-state-${noReply.id}").assertExists()
        ui.onNodeWithTag("turn-failure-bubble-${noReply.id}").assertIsDisplayed()
        ui.onAllNodesWithText("未能收到回复").fetchSemanticsNodes().let{assertTrue(it.isNotEmpty())}
        ui.onNodeWithTag("turn-failure-${noReply.id}").assertIsDisplayed().assertTextEquals("查看详情")
        ui.onNodeWithTag("retry-turn-${noReply.id}").assertIsDisplayed().assertTextEquals("重试")
        ui.onNodeWithTag("retry-sticker-label-${noReply.id}").assertIsDisplayed().assertTextEquals("改用标签发送")
    }

    @Test fun partialInterruptedReplyShowsSingleContinueControlBelowTheReply() {
        ui.waitUntil(15_000){vm().ready}
        val store=vm().processing.store
        lateinit var interrupted:ChatTurn
        var replyId=0L
        runBlocking {
            val ledger=ChatLedger(store)
            val turn=ledger.begin("seed-lin","合成中断测试","fixture")
            assertTrue(ledger.recordSpoken(turn.id,turn.attempt,"已经显示的一半",AppMutationGate.dataEpoch()))
            assertTrue(ledger.fail(turn.id,turn.attempt,ChatFailure.INTERRUPTED))
            store.writableDatabase.execSQL("UPDATE chat_turns SET state=?, error_code=? WHERE id=?",
                arrayOf(TurnState.INTERRUPTED.name,ChatFailure.INTERRUPTED.name,turn.id))
            interrupted=ledger.all().single{it.id==turn.id}
            replyId=requireNotNull(interrupted.assistantMessageId)
            vm().refreshChat()
        }
        ui.runOnIdle{vm().open("chat","seed-lin")}
        ui.waitUntil(15_000){ui.onAllNodesWithTag("message-$replyId").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("message-$replyId").assertTextContains("已经显示的一半",substring=true)
        assertEquals(1,ui.onAllNodesWithTag("turn-state-${interrupted.id}").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("turn-failure-bubble-${interrupted.id}").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("turn-failure-${interrupted.id}").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithText("回复中断了").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithText("查看详情").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithTag("retry-turn-${interrupted.id}").fetchSemanticsNodes().size)
        ui.onNodeWithTag("retry-turn-${interrupted.id}").assertIsDisplayed().assertTextEquals("续答")
        assertEquals(0,ui.onAllNodesWithTag("retry-sticker-label-${interrupted.id}").fetchSemanticsNodes().size)
        assertEquals(0,ui.onAllNodesWithText("改用标签发送").fetchSemanticsNodes().size)
        val replyBounds=ui.onNodeWithTag("message-$replyId").getUnclippedBoundsInRoot()
        val controlsBounds=ui.onNodeWithTag("turn-state-${interrupted.id}").getUnclippedBoundsInRoot()
        assertTrue("controls must sit below the displayed reply",controlsBounds.top.value>=replyBounds.bottom.value-1f)
    }
}
