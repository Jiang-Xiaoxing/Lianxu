package app.lianxu.independent

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

/**
 * Chat entry anchor, unread settlement and the back-to-bottom control, all against the real
 * Activity, ViewModel and SQLite database. Only synthetic roles, messages and a stub client.
 */
class ChatScrollAndJumpBottomAndroidTest {
    private val role="seed-lin"
    private val reply=("今天下午风有点大，我把窗关小了一点，屋里安静下来以后反而更容易想起你说过的话。").repeat(6)
    private lateinit var vm:AppState
    private val clientOverride=AtomicReference<TextChatClient?>(null)
    private val switchingClient=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            clientOverride.get()?.let{return it.complete(config,key,request)}
            val result=syntheticCompanionStage(request)?:TextChatResult.Success(reply)
            return syntheticFinalReply(request,result)
        }
        override suspend fun streamEvents(config:ModelConfig,key:String,request:TextChatRequest,onEvent:suspend(TextStreamEvent)->Unit):TextChatResult {
            clientOverride.get()?.let{return it.streamEvents(config,key,request,onEvent)}
            currentCoroutineContext().ensureActive()
            val result=complete(config,key,request)
            currentCoroutineContext().ensureActive()
            if(result is TextChatResult.Success){
                if(result.displayReasoning.isNotEmpty())onEvent(TextStreamEvent.Reasoning(result.displayReasoning))
                currentCoroutineContext().ensureActive()
                if(result.text.isNotEmpty())onEvent(TextStreamEvent.Content(result.text))
            }
            currentCoroutineContext().ensureActive()
            return result
        }
    }
    @After fun clearOverride(){clientOverride.set(null)}

    @get:Rule(order=0) val fixture=MockChatFixture({switchingClient},wrapFinalReply=false)
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()

    private fun store()=vm.processing.store
    private fun friend()=vm.friends.first{it.id==role}

    private fun seedHistory(pairs:Int){
        val f=friend()
        runBlocking{ repeat(pairs){ store().exchange(f,"第 $it 句旧话","第 $it 句旧回复") } }
    }

    private fun openChat(scrollable:Boolean=true){
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        if(scrollable)seedHistory(10)
        runBlocking{withContextMain{vm.refreshChat()}}
        ui.runOnIdle{vm.open("chat",role)}
        ui.waitUntil(20000){ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty()}
        ui.waitForIdle()
    }

    private suspend fun withContextMain(block:suspend ()->Unit){
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate){block()}
    }

    private fun jumpBottomExists()=ui.onAllNodesWithTag("chat-jump-bottom").fetchSemanticsNodes().isNotEmpty()

    /** 1080x2400 proof shots land in the app's external files dir and are pulled by the harness. */
    private fun shot(name:String){
        val bitmap=ui.onRoot().captureToImage().asAndroidBitmap()
        val dir=InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)?:return
        java.io.File(dir,"$name.png").outputStream().use{bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)}
    }

    private fun scrollUp(){
        ui.onNodeWithTag("chat-history").performTouchInput{
            swipeDown(startY=centerY-300f,endY=centerY+700f,durationMillis=320)
        }
        ui.waitUntil(10000){jumpBottomExists()}
    }

    private fun readAt(id:Long):Long?=store().readableDatabase
        .rawQuery("SELECT read_at FROM companion_receipts WHERE message_id=?",arrayOf(id.toString()))
        .use{if(it.moveToFirst())if(it.isNull(0))null else it.getLong(0) else -1L}

    /** Replying closes an unread proactive receipt that is far above the viewport, without any scroll. */
    @Test fun replyingMarksAnOffscreenUnreadProactiveMessageReadWithoutScrolling(){
        openChat()
        runBlocking{store().exchange(friend(),"你很久以前问我的事","我很久以前回你的话")}
        val oldId=runBlocking{store().messagesFor(role).last{!it.mine}.id}
        // Push that receipt far above the viewport with later history.
        runBlocking{ repeat(12){ i->store().exchange(friend(),"随后第 $i 句","随后第 $i 句回复") } }
        runBlocking{
            store().writableDatabase.execSQL("INSERT OR REPLACE INTO companion_receipts(message_id,role,delivery) VALUES(?,?,'chat')",
                arrayOf<Any>(oldId,role))
        }
        runBlocking{withContextMain{vm.refreshChat()}}
        ui.waitUntil(10000){vm.companionReceipts.any{it.messageId==oldId&&it.readAt==null}}

        // The dwell-based visibility path must not fire for a row this far above the fold.
        Thread.sleep(1200)
        assertNull("屏外未读不应因为可见性被动标已读",runBlocking{readAt(oldId)})

        ui.runOnIdle{assertTrue(vm.send("我回来啦，刚才在忙"))}
        ui.waitUntil(20000){vm.companionReceipts.any{it.messageId==oldId&&it.readAt!=null}}
        assertNotNull("用户回话后，屏外的旧未读也应在同一事务里落库为已读",runBlocking{readAt(oldId)})
    }

    /** A blank conversation must never show the control before the first frame is measured. */
    @Test fun emptyConversationNeverShowsTheJumpBottomControl(){
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        // demoGreeting=false keeps this role genuinely message-free.
        runBlocking{store().add(listOf(Friend("empty-role","空白","合成空会话")),false)}
        runBlocking{withContextMain{vm.refreshChat()}}
        ui.runOnIdle{vm.open("chat","empty-role")}
        ui.waitUntil(20000){ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty()}
        ui.waitForIdle()
        assertTrue(vm.messages.none{it.friendId=="empty-role"})
        assertFalse("空会话不应出现回到底部按钮",jumpBottomExists())
    }

    /** The page lands on the newest bubble, and the control only shows once the list really left it. */
    @Test fun longReplyOpensPinnedToTheBottomAndTheControlReturnsToIt(){
        openChat()
        ui.runOnIdle{assertTrue(vm.send("给我说一段长一点的话吧"))}
        ui.waitUntil(40000){vm.turns.lastOrNull{it.friendId==role}?.state==TurnState.COMPLETED&&!vm.isReplying(role)}
        ui.waitForIdle()
        ui.waitUntil(10000){ui.onAllNodesWithText(reply).fetchSemanticsNodes().isNotEmpty()}
        // A control that is not there proves the newest bubble is flush with the bottom edge.
        assertFalse("首次打开应贴死最底端，不应出现回到底部按钮",jumpBottomExists())

        scrollUp()
        ui.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()
        ui.onNodeWithTag("chat-jump-bottom").performClick()
        ui.waitUntil(15000){!jumpBottomExists()}
        ui.onNodeWithText(reply).assertIsDisplayed()
    }

    /** A reply that arrives while the user is reading history widens the circle into a capsule. */
    @Test fun newReplyWhileReadingHistoryTurnsTheCircleIntoTheNewMessageCapsule(){
        openChat()
        scrollUp()
        ui.waitUntil(10000){jumpBottomExists()}
        shot("jump-bottom-circle")

        runBlocking{
            store().writableDatabase.execSQL("INSERT INTO messages(friend_id,body,mine,created) VALUES(?,?,0,?)",
                arrayOf<Any>(role,"刚想起你，回来说一句。",System.currentTimeMillis()))
        }
        runBlocking{withContextMain{vm.refreshChat()}}

        ui.waitUntil(10000){ui.onAllNodesWithText("新消息").fetchSemanticsNodes().isNotEmpty()}
        shot("jump-bottom-newmsg")
        ui.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()
        ui.onNodeWithTag("chat-jump-bottom").performClick()
        ui.waitUntil(15000){!jumpBottomExists()}
    }

    /** A reply the user watched arrive at the bottom must not be re-labelled as new after scrolling up. */
    @Test fun replySeenAtTheBottomStaysOutOfTheNewMessageCapsule(){
        openChat()
        runBlocking{
            store().writableDatabase.execSQL("INSERT INTO messages(friend_id,body,mine,created) VALUES(?,?,0,?)",
                arrayOf<Any>(role,"就在底端看到的回复。",System.currentTimeMillis()))
        }
        runBlocking{withContextMain{vm.refreshChat()}}
        ui.waitUntil(10000){ui.onAllNodesWithText("就在底端看到的回复。").fetchSemanticsNodes().isNotEmpty()}
        ui.waitForIdle()

        scrollUp()
        ui.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()
        assertTrue("已在底端看过的回复不应计入新消息",
            ui.onAllNodesWithText("新消息").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("chat-jump-bottom").assertContentDescriptionEquals("回到底部")
        ui.onNodeWithTag("chat-jump-bottom").performClick()
        ui.waitUntil(15000){!jumpBottomExists()}
    }

    @Test fun longThinkingScrolledAwayShowsNoBadgeUntilBubbleThenFinishesWithoutRebound(){
        openChat()
        val thinkingStarted=CompletableDeferred<Unit>()
        val contentGate=CompletableDeferred<Unit>()
        val finishGate=CompletableDeferred<Unit>()
        val thinking=(1..80).joinToString("\n"){"很长的合成思考第 $it 行，只用于验证滚动查看时不被拉回底部。"}
        clientOverride.set(object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=
                syntheticCompanionStage(request)?:TextChatResult.Success("最终回复")
            override suspend fun streamEvents(config:ModelConfig,key:String,request:TextChatRequest,onEvent:suspend(TextStreamEvent)->Unit):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                onEvent(TextStreamEvent.Reasoning(thinking));thinkingStarted.complete(Unit)
                contentGate.await()
                onEvent(TextStreamEvent.Content("第一段\n\n"))
                finishGate.await()
                onEvent(TextStreamEvent.Content("第二段"))
                return TextChatResult.Success("第一段\n\n第二段",displayReasoning=thinking)
            }
        })
        ui.runOnIdle{assertTrue(vm.send("请慢慢说"))}
        ui.waitUntil(20000){thinkingStarted.isCompleted&&vm.chatPreview?.reasoning==thinking}
        ui.waitForIdle()
        // Zero bubbles while thinking: scrolling up shows the circle but never a new-message capsule.
        scrollUp()
        ui.waitUntil(10000){jumpBottomExists()}
        assertTrue("思考期没有气泡，不应出现新消息徽标",ui.onAllNodesWithText("新消息").fetchSemanticsNodes().isEmpty())
        assertTrue("思考增长不应把列表拉回底部",jumpBottomExists())

        contentGate.complete(Unit)
        ui.waitUntil(15000){ui.onAllNodesWithText("新消息").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("chat-jump-bottom").assertIsDisplayed()

        finishGate.complete(Unit)
        ui.waitUntil(10000){vm.chatPreview?.bubbles?.size==2}
        ui.onNodeWithTag("chat-jump-bottom").performClick()
        ui.waitUntil(25000){vm.turns.lastOrNull{it.friendId==role}?.state==TurnState.COMPLETED&&!vm.isReplying(role)}
        ui.waitForIdle()

        scrollUp()
        ui.waitUntil(10000){jumpBottomExists()}
        assertTrue("完整看过的回复落库后不应反弹成新消息",
            ui.onAllNodesWithText("新消息").fetchSemanticsNodes().isEmpty())
    }
}
