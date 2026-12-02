package app.lianxu.independent

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class StickerWallUiTest {
    @Volatile private var rejectImages=false
    @Volatile private var rejectRetry=false
    @get:Rule(order=0) val fixture=MockChatFixture({object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            if(rejectImages && request.messages.any{it.images.isNotEmpty()})return TextChatResult.Failure(ChatFailure.IMAGE_LIMIT)
            if(rejectRetry)return TextChatResult.Failure(ChatFailure.TIMEOUT)
            return syntheticCompanionStage(request)?:TextChatResult.Success("【Mock API 测试】"+request.latestUserText())
        }
    }})
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private val inst=InstrumentationRegistry.getInstrumentation()
    private fun shot(part:String){
        ui.waitForIdle();inst.uiAutomation.waitForIdle(180,2500)
        val night=inst.targetContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK==Configuration.UI_MODE_NIGHT_YES
        val file=File(inst.targetContext.getExternalFilesDir("sticker-p1"),part+"-"+(if(night)"dark"else"light")+".png")
        val image=inst.uiAutomation.takeScreenshot()
        file.outputStream().use{assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it))};image.recycle()
    }
    @Test fun panelSendsWithoutCaptionAndRoundCompletes(){
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(20000){vm.ready}
        val store=vm.processing.store
        assertTrue(Stickers.add(store,StickerFixtures.gif.inputStream()))
        val entry=Stickers.list(store.readableDatabase).first()
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.onNodeWithTag("chat-stickers").performClick()
        ui.onNodeWithTag("sticker-"+entry.id).performClick()
        ui.waitUntil(30000){vm.turns.any{it.friendId=="seed-lin" && it.state in setOf(TurnState.COMPLETED,TurnState.FAILED)}}
        val turn=vm.turns.last{it.friendId=="seed-lin"}
        assertEquals(turn.failure.toString()+" "+turn.failureDetail,TurnState.COMPLETED,turn.state)
        ui.onNodeWithTag("sticker-message-"+turn.userMessageId,useUnmergedTree=true).assertExists()
        assertEquals(entry.hash,Stickers.snapshot(store.readableDatabase,turn.userMessageId)?.hash)
    }

    @Test fun imageLimitKeepsCaptionAndLabelRetryUsesSameUserMessage(){
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(20000){vm.ready}
        val store=vm.processing.store
        assertTrue(Stickers.add(store,StickerFixtures.gif.inputStream()))
        val entry=Stickers.list(store.readableDatabase).single()
        assertTrue(Stickers.update(store.writableDatabase,entry,"移动圆点"))
        rejectImages=true
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.onNodeWithTag("message-input").performTextReplacement("保留这句附文")
        ui.onNodeWithTag("chat-stickers").performClick()
        ui.onNodeWithTag("sticker-"+entry.id).performClick()
        ui.waitUntil(30000){vm.turns.any{it.state==TurnState.FAILED}}
        val failed=vm.turns.last{it.friendId=="seed-lin"}
        assertEquals(ChatFailure.IMAGE_LIMIT,failed.failure)
        ui.onNodeWithTag("message-input").assertTextContains("保留这句附文")
        ui.onNodeWithText("改用标签发送").performClick()
        ui.waitUntil(30000){vm.turns.any{it.id==failed.id && it.state==TurnState.COMPLETED}}
        ui.onNodeWithTag("message-input").assertTextContains("",substring=false)
        val snapshot=Stickers.snapshot(store.readableDatabase,failed.userMessageId)
        assertEquals("移动圆点",snapshot?.label);assertTrue(snapshot?.textOnly==true)
    }

    @Test fun failedLabelRetryUpdatesTheOpenPageWithoutAddingAMessage(){
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(20000){vm.ready}
        val store=vm.processing.store
        assertTrue(Stickers.add(store,StickerFixtures.gif.inputStream()))
        val entry=Stickers.list(store.readableDatabase).single()
        assertTrue(Stickers.update(store.writableDatabase,entry,"移动圆点"))
        rejectImages=true
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.onNodeWithTag("chat-stickers").performClick()
        ui.onNodeWithTag("sticker-"+entry.id).performClick()
        ui.waitUntil(30000){vm.turns.any{it.friendId=="seed-lin" && it.state==TurnState.FAILED}}
        val failed=vm.turns.last{it.friendId=="seed-lin"}
        val ids=vm.messages.map{it.id}
        val before=kotlinx.coroutines.runBlocking{store.messageFingerprints().getValue("seed-lin")}
        rejectRetry=true
        ui.onNodeWithText("改用标签发送").performClick()
        ui.waitUntil(30000){vm.turns.any{it.id==failed.id && it.attempt>failed.attempt && it.state==TurnState.FAILED}}
        val fresh=kotlinx.coroutines.runBlocking{store.message(failed.userMessageId)}
        assertEquals(true,fresh?.sticker?.textOnly)
        assertNotEquals(before,kotlinx.coroutines.runBlocking{store.messageFingerprints().getValue("seed-lin")})
        assertEquals(ids,vm.messages.map{it.id})
        assertEquals(fresh?.sticker,vm.messages.single{it.id==failed.userMessageId}.sticker)
        ui.onNodeWithText("改用标签发送").assertDoesNotExist()
    }

    @Test fun blankStickerInTextModeOffersManualLabelAndNoModelDisablesFill(){
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(20000){vm.ready}
        val store=vm.processing.store
        ChatImages.setEnabled(store.writableDatabase,true)
        assertTrue(Stickers.add(store,StickerFixtures.gif.inputStream()))
        val entry=Stickers.list(store.readableDatabase).single()
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.onNodeWithTag("chat-stickers").performClick()
        ui.onNodeWithTag("sticker-"+entry.id).performClick()
        ui.onNodeWithText("补标签").assertIsDisplayed().performClick()
        ui.onNodeWithTag("sticker-label").assertIsDisplayed()
        inst.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        ui.waitUntil(30000){vm.turns.any{it.state==TurnState.COMPLETED}}
        val vault=ModelVault(inst.targetContext,fixture.namespace,store)
        vault.list().forEach{vault.delete(it.id)}
        ui.runOnIdle{vm.open("toolbox-stickers")}
        ui.onNodeWithText("一键补全").performClick()
        ui.onNodeWithText("请先配置可看图的聊天模型或辅助视觉模型").assertIsDisplayed()
        ui.onNodeWithText("开始补全").assertIsNotEnabled()
    }

    @Test fun visibleGifActuallyAnimatesInPanelAndInChatBubble(){
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(20000){vm.ready}
        val store=vm.processing.store
        assertTrue(Stickers.add(store,StickerFixtures.gif.inputStream()))
        val entry=Stickers.list(store.readableDatabase).single()
        fun changes(tag:String){
            val node=ui.onNodeWithTag(tag,useUnmergedTree=true)
            node.assertIsDisplayed()
            val rect=node.fetchSemanticsNode().boundsInWindow
            val samples=mutableSetOf<Int>()
            for(i in 0..9){
                val b=inst.uiAutomation.takeScreenshot()
                try{
                    var hash=1
                    var dots=0
                    val pad=10
                    for(y in rect.top.toInt()+pad until rect.bottom.toInt()-pad step 4){
                        for(x in rect.left.toInt()+pad until rect.right.toInt()-pad step 4){
                            // Track the GIF's moving brown dot. Ignore placeholders and changes outside the artwork.
                            if((b.getPixel(x,y) and 0x00ffffff)==0x544432){hash=31*hash+x+193*y;dots++}
                        }
                    }
                    if(dots>2)samples+=hash
                }finally{b.recycle()}
                if(samples.size>=2)return
                Thread.sleep(81)
            }
            fail("可见 GIF 在十次实屏采样中未改变")
        }
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.onNodeWithTag("chat-stickers").performClick()
        changes("sticker-"+entry.id)
        ui.onNodeWithTag("sticker-"+entry.id).performClick()
        ui.waitUntil(30000){vm.turns.any{it.state==TurnState.COMPLETED}}
        val turn=vm.turns.last{it.friendId=="seed-lin"}
        changes("sticker-message-"+turn.userMessageId)
    }

    @Test fun trayWallOrganizeEditAndFill(){
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(20000){vm.ready}
        val store=vm.processing.store
        val icons=listOf("🐱","🐻","🐼","🐰","🐶","🦊","🐧","🐥","🦦","🐸","🐯")
        val words=listOf("收到","晚安","摸鱼","等等我","好耶","偷笑","抱抱","早呀","发呆","点头","加油")
        val colors=listOf(0xffffe5cf,0xffede4f2,0xffe4ebdc,0xfff6e0e7,0xffe2edf3)
        icons.forEachIndexed{i,icon->
            val bytes=StickerFixtures.png(icon,words[i],colors[i%colors.size].toInt())
            assertTrue(Stickers.add(store,bytes.inputStream()))
            if(i%3!=0)Stickers.update(store.writableDatabase,Stickers.list(store.readableDatabase).first(),words[i])
        }
        assertTrue(Stickers.add(store,StickerFixtures.gif.inputStream()))
        ui.runOnIdle{vm.open("chat","seed-lin")}
        ui.onNodeWithTag("chat-stickers").performClick()
        ui.onNodeWithTag("sticker-manage").assertIsDisplayed();shot("chat-panel")
        ui.onNodeWithTag("sticker-manage").performClick()
        ui.onNodeWithTag("sticker-import").assertIsDisplayed();ui.onNodeWithText("一键补全").assertIsDisplayed()
        shot("library")
        val item=Stickers.list(store.readableDatabase)[1]
        ui.onNodeWithText("整理").performClick();ui.onNodeWithTag("sticker-"+item.id).performClick()
        ui.onNodeWithText("移到最前").assertIsEnabled();shot("organize")
        ui.onNodeWithText("移到最前").performClick()
        ui.onNodeWithTag("sticker-"+item.id).performClick()
        ui.onNodeWithTag("sticker-label").assertIsDisplayed();shot("editor")
        ui.onNodeWithTag("sticker-label").performTextReplacement("新标签");ui.onNodeWithText("保存").performClick()
        ui.onNodeWithText("一键补全").performClick();ui.onNodeWithText("开始补全").assertIsEnabled();shot("fill-confirm")
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithTag("back").performClick()
        ui.onNodeWithTag("message-input").assertIsDisplayed()
    }
}
