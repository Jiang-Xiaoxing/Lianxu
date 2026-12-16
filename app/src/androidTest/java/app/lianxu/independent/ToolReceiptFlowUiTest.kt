package app.lianxu.independent

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.assertTrue
import org.junit.Rule

/**
 * 真实聊天界面：生成中思考A → 工具胶囊 → 思考B；提交后按现行成品排版（0a91af9 起）
 * 回收执到正文下方的统一回执胶囊，思考收成一张卡且两段原文完整，记忆在抽屉里按真实行显示。
 * 退出重进与 Activity 重建后顺序和状态不变，不再出现「候选已暂存」。
 */
class ToolReceiptFlowUiTest {
    private val toolFirst=java.util.concurrent.atomic.AtomicInteger()
    private val finishReply=kotlinx.coroutines.CompletableDeferred<Unit>()
    private val client=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            val tookTool=request.messages.any{it.role=="tool"}
            if(!tookTool&&toolFirst.getAndIncrement()==0){
                return TextChatResult.Success("",listOf(ChatToolCall("stage","agent_memory_update",
                    """{"op":"add","target":"","category":"PREFERENCE_BOUNDARY","about":"USER","content":"喜欢吃意大利面","evidence":["S1"]}""")),
                    displayReasoning="先想一想。")
            }
            finishReply.await()
            return TextChatResult.Success("记下了，意面我也爱吃。",displayReasoning="然后再说。")
        }
    }
    @get:Rule(order=0) val mock=MockChatFixture({client}, "https://example.invalid/v1")
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    @After fun release(){finishReply.cancel()}

    private fun waitFor(tag:String,timeout:Long=15000){ui.waitUntil(timeout){ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()}}
    private fun hideIme(){
        ui.activityRule.scenario.onActivity{a->(a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(a.window.decorView.windowToken,0);a.window.decorView.clearFocus()}
        ui.waitForIdle()
    }
    private fun shot(name:String){
        hideIme();android.os.SystemClock.sleep(400)
        val dir=java.io.File(context.getExternalFilesDir(null),"evidence-tool-receipt").apply{mkdirs()}
        val b=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(dir,"$name.png").outputStream().use{b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)};b.recycle()
    }
    private fun openChat(){
        ui.waitUntil(20000){ui.onAllNodesWithTag("tab-0").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("tab-0").performClick()
        ui.waitUntil(20000){ui.onAllNodesWithText("林间").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithText("林间").performClick()
        waitFor("message-input")
    }
    /** Scrolling can move every node between separate test API calls. Read one UI-frame snapshot. */
    private fun topsOfTags(vararg tags:String):List<Float>{
        val nodes=tags.map{ui.onNodeWithTag(it).fetchSemanticsNode()}
        return ui.runOnIdle{nodes.map{it.positionInRoot.y}}
    }
    private fun completedTurn()=runBlocking{
        val store=Store(context,mock.database)
        try{ChatLedger(store).all().singleOrNull()?.takeIf{it.state==TurnState.COMPLETED}}finally{store.close()}
    }
    private fun assertOrderAndState(){
        ui.waitUntil(20000){ui.onAllNodesWithText("记下了，意面我也爱吃。").fetchSemanticsNodes().isNotEmpty()}
        // 提交结算后才会有 assistantMessageId：先等库里的 COMPLETED，再按成品排版读界面。
        ui.waitUntil(20000){completedTurn()!=null}
        val id=requireNotNull(completedTurn()?.assistantMessageId)
        // 回执先按「暂存」出现，提交结算后同一页自动并入正文下方的回执胶囊——不用手动刷新。
        ui.waitUntil(20000){ui.onAllNodesWithTag("reply-receipt-$id").fetchSemanticsNodes().isNotEmpty()}
        ui.waitUntil(20000){ui.onAllNodesWithText("候选已暂存，尚未正式保存").fetchSemanticsNodes().isEmpty()}
        val staged=ui.onAllNodesWithText("候选已暂存，尚未正式保存").fetchSemanticsNodes()
        assertTrue("提交后不能再显示暂存文案",staged.isEmpty())
        val unsaved=ui.onAllNodesWithText("回话没完成，这条没存下").fetchSemanticsNodes()
        assertTrue("提交成功后不能显示未保存",unsaved.isEmpty())
        // 现行成品排版：思考收成一张卡，两段原文按库里累积的全文一起显示；回执只在下方胶囊里。
        ui.waitUntil(20000){ui.onAllNodesWithTag("thinking-card-message-$id").fetchSemanticsNodes().isNotEmpty()}
        assertTrue("成品不应再出现夹在思考流里的「我记住了」胶囊",ui.onAllNodesWithText("我记住了").fetchSemanticsNodes().isEmpty())
        val thinkingTitles = ui.onAllNodesWithText("思考内容")
        thinkingTitles.assertCountEquals(1)
        if (ui.onAllNodesWithText("先想一想。然后再说。").fetchSemanticsNodes().isEmpty()) thinkingTitles[0].performClick()
        ui.waitUntil(20000){ui.onAllNodesWithText("先想一想。然后再说。").fetchSemanticsNodes().isNotEmpty()}
        val (first,body,capsule)=topsOfTags("thinking-text-message-$id","message-$id","reply-receipt-$id")
        assertTrue("思考要在正文上面：$first / $body",first<body)
        assertTrue("回执胶囊要在正文下面：$body / $capsule",body<capsule)
    }

    @Test fun thinkingReceiptAndReplyKeepTheirOrderThroughReentryAndRecreation(){
        runBlocking{val store=Store(context,mock.database);try{ProcessingRepository(store).saveMemoryRules(MemoryRules(immediateWrite=true))}finally{store.close()}}
        openChat()
        ui.onNodeWithTag("message-input").performTextInput("那你记一下，我喜欢吃意大利面")
        ui.onNodeWithTag("send-message").performClick()
        // 生成中（还没提交）就要按断点排：思考A 在胶囊上面，暂存文案如实出现。
        ui.waitUntil(20000){ui.onAllNodesWithText("候选已暂存，尚未正式保存").fetchSemanticsNodes().isNotEmpty()}
        val pending=runBlocking{
            val store=Store(context,mock.database)
            try{ChatLedger(store).all().single().also{Assert.assertEquals(TurnState.PENDING,it.state)}}finally{store.close()}
        }
        val receipt=pending.toolActivities.single{it.tool=="agent_memory_update"}
        Assert.assertEquals("staged",receipt.state)
        ui.onNodeWithText("我记住了").assertDoesNotExist()
        val liveLabel=ui.onNode(hasText("正在记住") and hasAnyAncestor(hasTestTag("tool-result-${receipt.id}")))
        liveLabel.assertIsDisplayed()
        val liveNodes=listOf(ui.onNodeWithText("先想一想。").fetchSemanticsNode(),liveLabel.fetchSemanticsNode())
        val (liveThinking,liveCapsule)=ui.runOnIdle{liveNodes.map{it.positionInRoot.y}}
        assertTrue("生成中也是思考A在胶囊上面：$liveThinking / $liveCapsule",liveThinking<liveCapsule)
        ui.mainClock.autoAdvance=false
        try{
            // Production motion uses nanoTime; advancing Compose frames alone does not pass its hold.
            android.os.SystemClock.sleep(2000)
            ui.mainClock.advanceTimeBy(2500)
            liveLabel.assertIsDisplayed()
            ui.onNodeWithText("我记住了").assertDoesNotExist()
            runBlocking{val store=Store(context,mock.database);try{Assert.assertEquals(TurnState.PENDING,ChatLedger(store).all().single().state)}finally{store.close()}}
        }finally{ui.mainClock.autoAdvance=true}
        ui.activityRule.scenario.recreate()
        waitFor("message-input")
        liveLabel.assertIsDisplayed()
        ui.onNodeWithText("我记住了").assertDoesNotExist()
        runBlocking{val store=Store(context,mock.database);try{Assert.assertEquals(TurnState.PENDING,ChatLedger(store).all().single().state)}finally{store.close()}}
        shot("00-pending-after-recreation")
        finishReply.complete(Unit)
        assertOrderAndState()
        shot("01-completed");android.os.SystemClock.sleep(4000)
        // 退出再进来
        ui.onNodeWithTag("back").performClick()
        openChat()
        assertOrderAndState()
        shot("02-reentered")
        // Activity 重建（相当于切到后台被回收后回来）
        ui.activityRule.scenario.recreate()
        val reopened=runCatching{waitFor("message-input",8000);true}.getOrDefault(false)
        if(!reopened)openChat()
        assertOrderAndState()
        shot("03-recreated")
        // 数据库里也只有一颗成功回执
        runBlocking{
            val store=Store(context,mock.database)
            try{
                val turn=ChatLedger(store).all().single()
                val receipt=turn.toolActivities.single{it.tool=="agent_memory_update"}
                Assert.assertEquals("success",receipt.state)
                Assert.assertTrue(receipt.detail.isBlank())
                Assert.assertEquals("先想一想。".length,receipt.reasoningAt)
                Assert.assertEquals(1,ProcessingRepository(store).memories(turn.friendId).size)
            }finally{store.close()}
        }
    }
}
