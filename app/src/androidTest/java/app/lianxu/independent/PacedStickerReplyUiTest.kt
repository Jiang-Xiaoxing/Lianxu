package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class PacedStickerReplyUiTest {
    private val role="seed-lin"
    private val answer=CompletableDeferred<TextChatResult>()
    private val sticker=ReplyPart("",false,true)
    private val first=ReplyPart("先发第一句。",false)
    private val second=ReplyPart("这是第二句。",false)
    private val tail=ReplyPart("这一段之后才会出现在屏幕上。".repeat(4),false)
    private lateinit var vm:AppState

    @get:Rule(order=0) val fixture=MockChatFixture({object:TextChatClient {
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=
            syntheticCompanionStage(request) ?: answer.await()
    }})
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()

    private fun start(parts:List<ReplyPart>) {
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        runBlocking {
            val store=vm.processing.store
            Stickers.add(store,StickerFixtures.gif.inputStream())
            Stickers.update(store.writableDatabase,Stickers.list(store.readableDatabase).single(),"挥手")
        }
        ui.runOnIdle{vm.open("chat",role);assertTrue(vm.send("合成会话，发一张挥手表情"))}
        val segments=JSONArray(parts.map { part ->
            if(part.sticker)JSONObject().put("type","sticker").put("label","挥手")
            else JSONObject().put("type","text").put("text",part.text)
        })
        answer.complete(TextChatResult.Success("",listOf(ChatToolCall("choose",SendSticker.NAME,
            JSONObject().put("segments",segments).toString())),displayReasoning="我先回一句，再发一个挥手表情。"))
    }

    private fun awaitVisible(count:Int) {
        ui.waitUntil(15000){vm.chatPreview?.let{it.sticker!=null&&it.visible==count}==true}
        assertEquals(TurnState.PENDING,vm.turns.single().state)
    }

    private fun verifySaved(state:TurnState,parts:List<ReplyPart>) {
        ui.waitUntil(15000){vm.turns.singleOrNull()?.state==state && !vm.isReplying(role)}
        val turn=vm.turns.single()
        val stored=runBlocking{vm.processing.store.message(requireNotNull(turn.assistantMessageId))}
        assertEquals(OrderedChatReply.body(parts),stored?.text)
        val position=parts.indexOf(sticker)
        if(position<0)assertNull(stored?.sticker)
        else {
            assertEquals("挥手",stored?.sticker?.label)
            assertEquals(position,stored?.stickerPosition)
            assertEquals(parts,OrderedChatReply.decode(stored!!.text,turn.replyLayout))
        }
    }

    @Test fun endingStickerFollowsBothTextBubblesAndKeepsTheSameOrderInStorage(){
        val parts=listOf(first,tail,sticker)
        start(parts)
        awaitVisible(1)
        val turn=vm.turns.single()
        ui.onNodeWithTag("bubble-draft-${turn.id}-${turn.attempt}-2",useUnmergedTree=true).assertDoesNotExist()
        awaitVisible(2)
        verifySaved(TurnState.COMPLETED,parts)
    }

    @Test fun stoppingBeforeTheStickerLeavesNoStickerOrTextTail(){
        // The receiving page acknowledges the first short bubble. The next text deliberately has a longer gap.
        start(listOf(first,tail,sticker))
        awaitVisible(1)
        ui.runOnIdle{vm.stopReply(role)}
        verifySaved(TurnState.SUPERSEDED,listOf(first))
    }

    @Test fun stoppingAfterTheMiddleStickerPreservesItAndDropsTheUnshownTail(){
        val prefix=listOf(first,sticker,second)
        start(prefix+tail)
        awaitVisible(1)
        awaitVisible(2)
        awaitVisible(3)
        val inst=InstrumentationRegistry.getInstrumentation()
        val bitmap=inst.uiAutomation.takeScreenshot()
        File(inst.targetContext.filesDir,"paced-sticker-draft.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
        bitmap.recycle()
        ui.runOnIdle{vm.stopReply(role)}
        verifySaved(TurnState.SUPERSEDED,prefix)
    }

    @Test fun bracketFallbackStickerPacesInPlaceAndSavesOrderedLayout(){
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        runBlocking {
            val store=vm.processing.store
            Stickers.add(store,StickerFixtures.gif.inputStream())
            Stickers.update(store.writableDatabase,Stickers.list(store.readableDatabase).single(),"挥手")
        }
        ui.runOnIdle{vm.open("chat",role);assertTrue(vm.send("合成会话，方括号兜底挥手"))}
        answer.complete(TextChatResult.Success("${first.text}\n\n[挥手]\n\n${second.text}",
            displayReasoning="先说一句，中间插个挥手再接着聊。"))
        awaitVisible(1)
        awaitVisible(2)
        verifySaved(TurnState.COMPLETED,listOf(first,sticker,second))
    }

    @Test fun fourSegmentZeroQuoteReplyStillPacesBubblesOneByOne(){
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        ui.runOnIdle{vm.open("chat",role);assertTrue(vm.send("合成会话，四段零引用回复"))}
        val parts=listOf(
            ReplyPart("第一句。",false),
            ReplyPart("第二句稍微长一点点。",false),
            ReplyPart("第三句接着说完这一段。".repeat(3),false),
            ReplyPart("第四句收尾。",false),
        )
        val segments=JSONArray(parts.map{JSONObject().put("text",it.text)})
        answer.complete(TextChatResult.Success("",listOf(ChatToolCall("q1",AssistantReplyQuotes.TOOL_NAME,
            JSONObject().put("segments",segments).toString())),displayReasoning="普通四段接话。"))
        ui.waitUntil(15000){vm.chatPreview?.let{it.sticker==null&&it.visible==1}==true}
        val turn=vm.turns.single()
        ui.onNodeWithTag("bubble-draft-${turn.id}-${turn.attempt}-1",useUnmergedTree=true).assertDoesNotExist()
        ui.waitUntil(15000){vm.chatPreview?.let{it.sticker==null&&it.visible==2}==true}
        ui.onNodeWithTag("bubble-draft-${turn.id}-${turn.attempt}-2",useUnmergedTree=true).assertDoesNotExist()
        ui.waitUntil(15000){vm.chatPreview?.let{it.sticker==null&&it.visible==3}==true}
        verifySaved(TurnState.COMPLETED,parts)
        assertTrue(vm.turns.single().assistantQuotes.isEmpty())
    }
}
