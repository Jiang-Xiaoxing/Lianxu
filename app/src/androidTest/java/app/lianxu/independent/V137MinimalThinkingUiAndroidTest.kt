package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** v137：ChatGPT 风纯字极简思考行，入口与首条回复气泡左沿齐平。 */
class V137MinimalThinkingUiAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get()=File(context.getExternalFilesDir(null),"research-137-shots").apply{mkdirs()}
    private val role="seed-lin"

    @get:Rule(order=0) val fixture=MockChatFixture({object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            return TextChatResult.Success("收到啦")
        }
    }})
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private lateinit var vm:AppState

    private fun makePng(color:Int,accent:Int,glyph:String):ByteArray{
        val bmp=Bitmap.createBitmap(160,160,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(bmp)
        val p=Paint(Paint.ANTI_ALIAS_FLAG)
        p.color=color
        canvas.drawRoundRect(10f,10f,150f,150f,36f,36f,p)
        p.color=accent
        canvas.drawCircle(54f,62f,9f,p);canvas.drawCircle(106f,62f,9f,p)
        p.textSize=40f;p.textAlign=Paint.Align.CENTER
        canvas.drawText(glyph,80f,122f,p)
        val out=ByteArrayOutputStream();bmp.compress(Bitmap.CompressFormat.PNG,100,out);bmp.recycle()
        return out.toByteArray()
    }
    private fun addSticker(store:Store,label:String):StickerEntry{
        assertTrue(Stickers.add(store,ByteArrayInputStream(makePng(0xFFFCE6D8.toInt(),0xFF8A6653.toInt(),"抱"))))
        val latest=Stickers.list(store.readableDatabase).first()
        assertTrue(Stickers.update(store.writableDatabase,latest,label))
        return Stickers.list(store.readableDatabase).single{it.id==latest.id}
    }
    private fun shot(name:String){
        ui.waitForIdle();SystemClock.sleep(250)
        val inst=InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300,3000)
        val bitmap=inst.uiAutomation.takeScreenshot()
        try{File(shots,"$name.png").outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}
        finally{bitmap.recycle()}
    }
    private fun readyVm(){
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
    }
    private fun refresh()=runBlocking{withContext(Dispatchers.Main){vm.refreshChat()}}

    private fun exerciseTextReply(dark:Boolean,prefix:String){
        readyVm()
        val reasoning="先回应放松的问题，分两条自然地说，别写得太长。"
        val reply=runBlocking{
            val store=Store(context,fixture.database)
            try{
                val ledger=ChatLedger(store)
                val turn=ledger.begin(role,"请用两步说说今天怎么放松。","fixture")
                assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,"先深呼吸三次。\n\n然后去窗边晒一会儿太阳。",
                    onCompleted={},displayReasoning=reasoning))
                requireNotNull(ledger.all().single{it.id==turn.id}.assistantMessageId)
            }finally{store.close()}
        }
        refresh()
        ui.activityRule.scenario.onActivity{it.setContent{LianxuTheme(dark){Lianxu(vm)}}}
        ui.runOnIdle{vm.open("chat",role)}
        ui.waitUntil(15000){ui.onAllNodesWithTag("thinking-toggle-message-$reply").fetchSemanticsNodes().isNotEmpty()&&
            ui.onAllNodesWithTag("bubble-$reply-0",useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
        val owner="message-$reply"
        ui.onNodeWithTag("chat-history").performScrollToKey("group-$reply")
        ui.waitForIdle()
        ui.onNodeWithTag("timeline-node-thinking-$owner").assertExists()
        ui.onNodeWithTag("thinking-card-$owner").assertIsDisplayed()
        ui.onNodeWithTag("thinking-toggle-$owner").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,"已收起"))
        ui.onNodeWithTag("thinking-toggle-$owner").assertContentDescriptionEquals("展开思考过程")
        assertTrue(ui.onAllNodesWithTag("thinking-text-$owner").fetchSemanticsNodes().isEmpty())
        val density=ui.density.density
        val toggle=ui.onNodeWithTag("thinking-toggle-$owner").fetchSemanticsNode().boundsInRoot
        val firstBubble=ui.onNodeWithTag("bubble-$reply-0",useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
        val collapsedHeight=toggle.height/density
        assertTrue("折叠态思考行高度应 <=32dp，实际 ${collapsedHeight}dp",collapsedHeight<=32f)
        assertTrue("思考入口左沿应与首条回复气泡左沿齐平",kotlin.math.abs(toggle.left-firstBubble.left)<2f*density)
        shot("thinking-collapsed-$prefix")

        ui.onNodeWithTag("thinking-toggle-$owner").performClick()
        ui.waitUntil(10000){ui.onAllNodesWithTag("thinking-text-$owner").fetchSemanticsNodes().isNotEmpty()}
        ui.waitUntil(5000){runCatching{ui.onNodeWithTag("thinking-toggle-$owner").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,"已展开"))}.isSuccess}
        ui.onNodeWithTag("thinking-toggle-$owner").assertContentDescriptionEquals("收起思考过程")
        ui.onNodeWithTag("thinking-text-$owner").assertIsDisplayed().assertTextEquals(reasoning)
        ui.onNodeWithTag("thinking-scroll-$owner").assertExists()
        ui.onNodeWithTag("thinking-toggle-$owner").assertExists()
        val expandedToggle=ui.onNodeWithTag("thinking-toggle-$owner").fetchSemanticsNode().boundsInRoot
        assertTrue("展开后思考入口应原地保留",kotlin.math.abs(expandedToggle.top-toggle.top)<1f)
        shot("thinking-expanded-$prefix")

        ui.onNodeWithTag("thinking-toggle-$owner").performClick()
        ui.waitUntil(5000){ui.onAllNodesWithTag("thinking-text-$owner").fetchSemanticsNodes().isEmpty()}
        ui.onNodeWithTag("thinking-toggle-$owner").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,"已收起"))
        val collapsedToggle=ui.onNodeWithTag("thinking-toggle-$owner").fetchSemanticsNode().boundsInRoot
        assertTrue("收起后思考入口位置稳定",kotlin.math.abs(collapsedToggle.top-toggle.top)<1f)
    }

    @Test fun lightTextReplyUsesPureMinimalThinkingLine(){
        exerciseTextReply(false,"light")
    }

    @Test fun darkTextReplyUsesPureMinimalThinkingLine(){
        exerciseTextReply(true,"dark")
    }

    @Test fun mediaFirstRepliesKeepThinkingEntryIndependent(){
        readyVm()
        val stickerReason="先抱抱她，再轻轻说一句安慰的话。"
        val voiceReason="先用语音打个招呼，再补一句文字。"
        val created=runBlocking{
            val store=Store(context,fixture.database)
            try{
                val entry=addSticker(store,"抱抱求安慰")
                val ledger=ChatLedger(store)
                val partsSticker=listOf(ReplyPart("",false,true),ReplyPart("抱抱你，今天辛苦了。",false))
                val bodySticker=OrderedChatReply.body(partsSticker)
                val layoutSticker=OrderedChatReply.encode(partsSticker)
                val ts=ledger.begin(role,"先发个表情抱抱我","fixture")
                assertTrue(ledger.finishWithMemory(ts.id,ts.attempt,bodySticker,
                    onCompleted={db->OrderedChatReply.save(db,ts.id,layoutSticker)},
                    displayReasoning=stickerReason,
                    sticker=StickerSnapshot(entry.hash,entry.label,entry.origin),layout=layoutSticker))
                val stickerReply=requireNotNull(ledger.all().single{it.id==ts.id}.assistantMessageId)

                val partsVoice=listOf(ReplyPart("语音第一句。",true),ReplyPart("再来一句文字。",false))
                val bodyVoice=OrderedChatReply.body(partsVoice)
                val layoutVoice=OrderedChatReply.encode(partsVoice)
                val tv=ledger.begin(role,"再发条语音给我","fixture")
                assertTrue(ledger.finishWithMemory(tv.id,tv.attempt,bodyVoice,
                    onCompleted={db->OrderedChatReply.save(db,tv.id,layoutVoice)},
                    displayReasoning=voiceReason,layout=layoutVoice))
                val voiceSaved=ledger.all().single{it.id==tv.id}
                val voiceReply=requireNotNull(voiceSaved.assistantMessageId)
                val voiceId=OrderedChatReply.audioKey(voiceSaved,bodyVoice,0,partsVoice[0])
                val target=ChatVoiceDelivery.file(context,voiceId).apply{parentFile?.mkdirs()}
                val wav=testVoiceWav(context.cacheDir,"v137-voice-${System.nanoTime()}")
                wav.copyTo(target,overwrite=true)
                wav.delete()
                ChatVoiceDelivery.pending.value=emptySet()
                ChatVoiceDelivery.pendingByRole.value=emptyMap()
                ChatVoiceDelivery.revision.value++
                Triple(stickerReply,voiceReply,target)
            }finally{store.close()}
        }
        val stickerReply=created.first;val voiceReply=created.second;val voiceFile=created.third
        refresh()
        ui.activityRule.scenario.onActivity{it.setContent{LianxuTheme(false){Lianxu(vm)}}}
        ui.runOnIdle{vm.open("chat",role)}
        ui.waitUntil(15000){ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty()}
        val density=ui.density.density
        fun verify(owner:String,mediaTag:String,reasoning:String){
            val messageId=owner.removePrefix("message-")
            ui.onNodeWithTag("chat-history").performScrollToKey("group-$messageId")
            ui.waitUntil(10000){ui.onAllNodesWithTag("thinking-toggle-$owner").fetchSemanticsNodes().isNotEmpty()&&
                ui.onAllNodesWithTag(mediaTag,useUnmergedTree=true).fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag("thinking-toggle-$owner").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,"已收起"))
            assertTrue(ui.onAllNodesWithTag("thinking-text-$owner").fetchSemanticsNodes().isEmpty())
            val toggle=ui.onNodeWithTag("thinking-toggle-$owner").fetchSemanticsNode().boundsInRoot
            val media=ui.onNodeWithTag(mediaTag,useUnmergedTree=true).fetchSemanticsNode().boundsInRoot
            assertTrue("媒体首条气泡上方应独立显示思考入口",toggle.bottom<=media.top+1f)
            assertTrue("思考入口左沿应贴近媒体首条气泡左沿",kotlin.math.abs(toggle.left-media.left)<2f*density)
            ui.onNodeWithTag("thinking-toggle-$owner").performClick()
            ui.waitUntil(10000){ui.onAllNodesWithTag("thinking-text-$owner").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag("thinking-text-$owner").assertIsDisplayed().assertTextEquals(reasoning)
            ui.onNodeWithTag(mediaTag,useUnmergedTree=true).assertExists()
            ui.onNodeWithTag("thinking-toggle-$owner").performClick()
            ui.waitUntil(5000){ui.onAllNodesWithTag("thinking-text-$owner").fetchSemanticsNodes().isEmpty()}
            ui.onNodeWithTag("thinking-toggle-$owner").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,"已收起"))
        }
        verify("message-$stickerReply","sticker-message-$stickerReply",stickerReason)
        verify("message-$voiceReply","chat-voice-bubble",voiceReason)
        runCatching{voiceFile.delete()}
        ChatVoiceDelivery.revision.value++
    }
}
