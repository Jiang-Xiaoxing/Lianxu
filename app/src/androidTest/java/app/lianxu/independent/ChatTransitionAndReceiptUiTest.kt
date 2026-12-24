package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Real chat UI: multiple tool-transition prose bubbles get their own avatar rows and strict 12dp spacing. */
class ChatTransitionAndReceiptUiTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val calls=AtomicInteger()
    private val client=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            return when(calls.getAndIncrement()){
                0->TextChatResult.Success("我先翻一下以前的记录。",listOf(ChatToolCall("recall-one","agent_recall_search","""{"query":"界面"}""")),
                    displayReasoning="先想想从哪里找。")
                1->TextChatResult.Success("再查另一条线索。",listOf(ChatToolCall("recall-two","agent_recall_search","""{"query":"偏好"}""")),
                    displayReasoning="再换一条线索。")
                else->TextChatResult.Success("翻过了，暂时没找到更多记录。",displayReasoning="最后收尾。")
            }
        }
    }
    @get:Rule(order=0) val mock=MockChatFixture({client},"https://example.invalid/v1",wrapFinalReply=false)
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()

    private fun waitFor(tag:String,timeout:Long=15000){ui.waitUntil(timeout){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}}
    private fun hideIme(){
        ui.activityRule.scenario.onActivity{a->(a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(a.window.decorView.windowToken,0);a.window.decorView.clearFocus()}
        ui.waitForIdle()
    }
    private fun shot219(name:String){
        hideIme();SystemClock.sleep(450)
        val bitmap=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try{
            val dir=File(context.getExternalFilesDir(null),"research-219/screens").apply{mkdirs()}
            File(dir,"$name.png").outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}
        }finally{bitmap.recycle()}
    }
    private fun openChat(){
        ui.waitUntil(20000){ui.onAllNodesWithTag("tab-0").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("tab-0").performClick()
        ui.waitUntil(20000){ui.onAllNodesWithText("林间").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("林间").performClick()
        waitFor("message-input")
    }
    private fun completedTurn()=runBlocking{
        val store=Store(context,mock.database)
        try{ChatLedger(store).all().singleOrNull()?.takeIf{it.state==TurnState.COMPLETED}}finally{store.close()}
    }

    @Test fun hiddenThinkingKeepsMultipleBeforeBubblesWithAvatarsAndTwelveDpSpacing(){
        runBlocking{val store=Store(context,mock.database);try{
            ProcessingRepository(store).saveMemoryRules(MemoryRules(immediateWrite=true))
            store.setPreference(ThinkingDisplay.KEY,ThinkingDisplay.HIDDEN.key)
        }finally{store.close()}}
        openChat()
        ui.onNodeWithTag("message-input").performTextInput("那你记一下，我喜欢简洁的界面")
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(25000){completedTurn()!=null}
        val turn=requireNotNull(completedTurn())
        val assistantId=requireNotNull(turn.assistantMessageId)
        ui.waitUntil(20000){ui.onAllNodesWithText("翻过了，暂时没找到更多记录。").fetchSemanticsNodes().isNotEmpty()}
        val tools=turn.toolActivities.filter{it.before.isNotBlank()}
        assertEquals("two tool calls should preserve two transition prose bubbles: ${turn.toolActivities.map { "${it.tool}:${it.state}:before=${it.before}" }}",2,tools.size)
        val first=tools[0];val second=tools[1]
        waitFor("tool-before-${first.id}");waitFor("tool-before-${second.id}")
        ui.onNodeWithTag("tool-before-${first.id}").assertTextEquals(first.before)
        ui.onNodeWithTag("tool-before-${second.id}").assertTextEquals(second.before)
        val avatar1=ui.onNodeWithTag("tool-avatar-message-$assistantId-${first.id}",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val avatar2=ui.onNodeWithTag("tool-avatar-message-$assistantId-${second.id}",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val bubble1=ui.onNodeWithTag("tool-before-bubble-${first.id}",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val bubble2=ui.onNodeWithTag("tool-before-bubble-${second.id}",useUnmergedTree=true).getUnclippedBoundsInRoot()
        assertEquals(40f,(bubble1.left-avatar1.left).value,0.5f)
        assertEquals(40f,(bubble2.left-avatar2.left).value,0.5f)
        assertTrue(kotlin.math.abs((avatar1.right-avatar1.left).value-32f)<=1f)
        assertEquals(12f,(bubble2.top-bubble1.bottom).value,0.75f)
        assertFalse("HIDDEN must hide thinking text cards",ui.onAllNodesWithTag("thinking-card-message-$assistantId").fetchSemanticsNodes().isNotEmpty())
        assertFalse("HIDDEN must hide thinking stream",ui.onAllNodesWithTag("thinking-stream-message-$assistantId").fetchSemanticsNodes().isNotEmpty())
        ui.onNodeWithTag("reply-receipt-$assistantId").assertExists()
    }

    @Test fun visibleThinkingStaysAboveBeforeBubblesAndKeepsTwelveDpGapToReply(){
        runBlocking{val store=Store(context,mock.database);try{
            ProcessingRepository(store).saveMemoryRules(MemoryRules(immediateWrite=true))
            store.setPreference(ThinkingDisplay.KEY,ThinkingDisplay.EXPAND.key)
        }finally{store.close()}}
        openChat()
        ui.onNodeWithTag("message-input").performTextInput("帮我翻翻以前关于界面和偏好的记录")
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(25000){completedTurn()!=null}
        val turn=requireNotNull(completedTurn())
        val assistantId=requireNotNull(turn.assistantMessageId)
        ui.waitUntil(20000){ui.onAllNodesWithText("翻过了，暂时没找到更多记录。").fetchSemanticsNodes().isNotEmpty()}
        val tools=turn.toolActivities.filter{it.before.isNotBlank()}
        assertEquals("two tool calls should preserve two transition prose bubbles",2,tools.size)
        val first=tools[0];val second=tools[1]
        waitFor("tool-before-${first.id}");waitFor("tool-before-${second.id}")
        waitFor("thinking-toggle-message-$assistantId")
        val thinkingTop=ui.onNodeWithTag("thinking-toggle-message-$assistantId",useUnmergedTree=true).getUnclippedBoundsInRoot().top
        val bubble1=ui.onNodeWithTag("tool-before-bubble-${first.id}",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val bubble2=ui.onNodeWithTag("tool-before-bubble-${second.id}",useUnmergedTree=true).getUnclippedBoundsInRoot()
        val reply=ui.onNodeWithTag("bubble-$assistantId-0",useUnmergedTree=true).getUnclippedBoundsInRoot()
        assertTrue("thinking header top $thinkingTop must stay above first transition bubble ${bubble1.top}",thinkingTop < bubble1.top)
        val betweenTransitions=(bubble2.top-bubble1.bottom).value
        val toReply=(reply.top-bubble2.bottom).value
        assertEquals(12f,betweenTransitions,0.75f)
        assertEquals("last transition bubble to first formal reply must match 12dp spacing ($betweenTransitions vs $toReply)",betweenTransitions,toReply,1.0f)
        ui.onNodeWithTag("reply-receipt-$assistantId").assertExists()
        shot219("chat-before-bubbles-fixed")
    }
}
