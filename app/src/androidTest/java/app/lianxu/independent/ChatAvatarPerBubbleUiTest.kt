package app.lianxu.independent

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** v131 微信风气泡头像：双方每条气泡独立头像；预览慢放多气泡也带头像。合成数据。 */
class ChatAvatarPerBubbleUiTest {
    private val firstText="第一条：今天有点累"
    private val secondText="第二条：想早点休息"
    private val replyText="先别急，慢慢说。\n\n我在这儿听着呢。\n\n今天辛苦了。"
    private var mode="history"
    private val firstEntered=CompletableDeferred<Unit>()
    private val previewGate=CompletableDeferred<Unit>()
    private val calls=AtomicInteger()
    private val previewBody="第一段预览。\n\n第二段预览。\n\n第三段预览。"
    private val client=object:TextChatClient {
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            syntheticCompanionStage(request)?.let{return it}
            if(calls.incrementAndGet()==1){firstEntered.complete(Unit);awaitCancellation()}
            return TextChatResult.Success(replyText)
        }
        override suspend fun streamEvents(config:ModelConfig,key:String,request:TextChatRequest,onEvent:suspend(TextStreamEvent)->Unit):TextChatResult {
            syntheticCompanionStage(request)?.let{return it}
            if(mode!="preview"){
                val result=complete(config,key,request)
                if(result is TextChatResult.Success){
                    if(result.displayReasoning.isNotEmpty())onEvent(TextStreamEvent.Reasoning(result.displayReasoning))
                    if(result.text.isNotEmpty())onEvent(TextStreamEvent.Content(result.text))
                }
                return result
            }
            onEvent(TextStreamEvent.Content("第一段预览。\n\n"))
            onEvent(TextStreamEvent.Content("第二段预览。\n\n"))
            previewGate.await()
            onEvent(TextStreamEvent.Content("第三段预览。"))
            return TextChatResult.Success(previewBody)
        }
    }
    @get:Rule(order=0) val fixture=MockChatFixture({client},wrapFinalReply=false)
    @get:Rule(order=1) val ui=createAndroidComposeRule<ComponentActivity>()
    private val instrument get()=InstrumentationRegistry.getInstrumentation()
    private lateinit var vm:AppState

    private fun show(dark:Boolean){
        ui.runOnUiThread{vm=ViewModelProvider(ui.activity,ViewModelProvider.AndroidViewModelFactory.getInstance(ui.activity.application))[AppState::class.java]}
        ui.waitUntil(30000){vm.ready}
        ui.setContent{LianxuTheme(dark){Lianxu(vm)}}
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.waitUntil(15000){ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty()}
    }
    private fun hideKeyboard(){
        ui.runOnIdle{ui.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(ui.activity.window.decorView.windowToken,0)}
        ui.waitForIdle()
    }
    private fun shot(name:String){
        hideKeyboard()
        instrument.uiAutomation.waitForIdle(350,3000)
        ui.waitForIdle()
        val bitmap=instrument.uiAutomation.takeScreenshot()
        try{
            val dir=File(instrument.targetContext.getExternalFilesDir(null),"research-131").apply{mkdirs()}
            File(dir,"$name.png").outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}
        }finally{bitmap.recycle()}
    }
    private fun bounds(tag:String)=ui.onNodeWithTag(tag,true).assertIsDisplayed().fetchSemanticsNode().boundsInWindow

    private fun historyScenario(dark:Boolean,shotName:String){
        show(dark)
        runBlocking{vm.processing.store.setPreference(ReplyDelay.KEY,"0")}
        ui.onNodeWithTag("message-input").performTextInput(firstText)
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000){firstEntered.isCompleted}
        ui.waitUntil(10000){vm.messages.any{it.friendId=="seed-lin"&&it.mine&&it.text==firstText}}
        // 第一条尚未回复时立刻发第二条纯文字：两条用户消息同一分钟分组，逐条带右侧头像。
        ui.onNodeWithTag("message-input").performTextInput(secondText)
        ui.onNodeWithTag("message-input").performImeAction()
        ui.waitUntil(20000){
            vm.messages.count{it.friendId=="seed-lin"&&it.mine}>=2 &&
                vm.turns.any{it.friendId=="seed-lin"&&it.state==TurnState.COMPLETED} && !vm.chatSending
        }
        val reply=vm.messages.last{it.friendId=="seed-lin"&&!it.mine}
        assertEquals(replyText,reply.text)
        ui.waitUntil(10000){ui.onAllNodesWithTag("bubble-${reply.id}-2",true).fetchSemanticsNodes().isNotEmpty()}
        val mines=vm.messages.filter{it.friendId=="seed-lin"&&it.mine}.sortedBy{it.id}
        assertEquals(2,mines.size)
        assertEquals(listOf(firstText,secondText),mines.map{it.text})
        val dp=ui.activity.resources.displayMetrics.density
        // 角色多段气泡各自带左侧头像，顶对齐、8dp 间距。
        listOf("reply-avatar-${reply.id}","reply-avatar-${reply.id}-1","reply-avatar-${reply.id}-2").forEachIndexed{index,tag->
            val avatar=bounds(tag)
            val bubble=bounds("bubble-${reply.id}-$index")
            assertEquals("角色气泡 $index 头像应与气泡顶对齐",bubble.top,avatar.top,1.5f)
            assertEquals("角色气泡 $index 头像应在气泡左侧 8dp",8f,(bubble.left-avatar.right)/dp,1.5f)
        }
        // 连续两条用户消息每条右侧各有一个头像，互不复用。
        mines.forEach{m->
            val avatar=bounds("self-avatar-${m.id}")
            val bubble=bounds("bubble-${m.id}-0")
            assertEquals("用户消息 ${m.id} 头像应与气泡顶对齐",bubble.top,avatar.top,1.5f)
            assertEquals("用户消息 ${m.id} 头像应在气泡右侧 8dp",8f,(avatar.left-bubble.right)/dp,1.5f)
        }
        shot(shotName)
    }

    @Test fun perBubbleAvatarsLayoutAndLightShot()=historyScenario(false,"chat-bubble-avatars-light")
    @Test fun perBubbleAvatarsDarkShot()=historyScenario(true,"chat-bubble-avatars-dark")

    @Test fun streamingPacedPreviewShowsAvatarBesideEveryBubble(){
        mode="preview"
        show(false)
        runBlocking{vm.processing.store.setPreference(ReplyDelay.KEY,"0")}
        ui.onNodeWithTag("message-input").performTextInput("合成会话，慢放预览气泡")
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000){vm.turns.singleOrNull()?.friendId=="seed-lin"}
        val turn=vm.turns.single{it.friendId=="seed-lin"}
        val owner="${turn.id}-${turn.attempt}"
        try{
            // 流式输出前两段后暂停：未完成但已冒出多条预览气泡，每条都必须有自己的左侧头像。
            ui.waitUntil(20000){ui.onAllNodesWithTag("bubble-draft-$owner-1",true).fetchSemanticsNodes().isNotEmpty()}
            val dp=ui.activity.resources.displayMetrics.density
            listOf("reply-avatar-draft-$owner","reply-avatar-draft-$owner-1").forEachIndexed{index,tag->
                val avatar=bounds(tag)
                val bubble=bounds("bubble-draft-$owner-$index")
                assertEquals("预览气泡 $index 头像应与气泡顶对齐",bubble.top,avatar.top,1.5f)
                assertEquals("预览气泡 $index 头像应在气泡左侧 8dp",8f,(bubble.left-avatar.right)/dp,1.5f)
            }
            assertTrue(vm.turns.single().state==TurnState.PENDING)
        }finally{
            previewGate.complete(Unit)
        }
        ui.waitUntil(20000){!vm.isReplying("seed-lin")}
    }
}
