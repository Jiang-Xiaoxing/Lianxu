package app.lianxu.independent

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** v136：微信风居中时间分割 + 引用消息后从表情面板/打字联想条直接发表情包。 */
class V136TimeDividerAndQuoteStickerAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get()=File(context.getExternalFilesDir(null),"research-136-shots").apply{mkdirs()}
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
    private fun addSticker(store:Store,label:String,color:Int,accent:Int,glyph:String):StickerEntry{
        assertTrue(Stickers.add(store,ByteArrayInputStream(makePng(color,accent,glyph))))
        val latest=Stickers.list(store.readableDatabase).first()
        assertTrue(Stickers.update(store.writableDatabase,latest,label))
        return Stickers.list(store.readableDatabase).single{it.id==latest.id}
    }
    private fun hideKeyboard(){
        ui.runOnIdle{ui.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .hideSoftInputFromWindow(ui.activity.window.decorView.windowToken,0)}
        ui.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300,3000)
    }
    private fun shot(name:String){
        hideKeyboard();SystemClock.sleep(250)
        val bitmap=InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try{File(shots,"$name.png").outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}}
        finally{bitmap.recycle()}
    }
    private fun longPressRoleBubble(id:Long){
        ui.onNodeWithTag("bubble-$id-0",useUnmergedTree=true).performScrollTo().performTouchInput{longClick()}
        ui.waitUntil(5000){ui.onAllNodesWithTag("chat-menu-quote").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("chat-menu-quote").performClick()
        ui.waitUntil(5000){ui.onAllNodesWithTag("chat-composer-quote").fetchSemanticsNodes().isNotEmpty()}
    }

    @Test fun timeDividersAndQuotedStickerFromPanelAndSuggestions(){
        ui.activityRule.scenario.onActivity{vm=ViewModelProvider(it)[AppState::class.java]}
        ui.waitUntil(15000){vm.ready}
        val zone=ZoneId.systemDefault()
        val today=LocalDate.now(zone)
        fun at(hour:Int,minute:Int)=today.atTime(hour,minute).atZone(zone).toInstant().toEpochMilli()
        val t1=at(8,10);val t2=at(8,11);val t3=at(9,0);val t4=at(9,2)
        val hug:StickerEntry;val angry:StickerEntry;val ids:List<Long>
        runBlocking{
            val store=Store(context,fixture.database)
            try{
                store.writableDatabase.delete("messages","friend_id=?",arrayOf(role))
                hug=addSticker(store,"抱抱求安慰",0xFFFCE6D8.toInt(),0xFF8A6653.toInt(),"抱")
                angry=addSticker(store,"气鼓鼓小青蛙",0xFF8CC67D.toInt(),0xFF3E5E36.toInt(),"哼")
                val db=store.writableDatabase
                fun insert(body:String,mine:Boolean,created:Long):Long{
                    val values=ContentValues().apply{put("friend_id",role);put("body",body);put("mine",if(mine)1 else 0);put("created",created)}
                    return db.insertOrThrow("messages",null,values)
                }
                ids=listOf(
                    insert("早上好，今天也要慢慢来。",false,t1),
                    insert("早上好呀。",true,t2),
                    insert("长按引用这条消息。",false,t3),
                    insert("上午的事情顺利吗？",true,t4),
                )
            }finally{store.close()}
        }
        val firstId=ids[0];val secondMinuteId=ids[1];val gapId=ids[2];val recentId=ids[3]
        runBlocking{kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main){vm.refreshChat()}}
        ui.activityRule.scenario.onActivity{activity->activity.setContent{LianxuTheme(false){Lianxu(vm)}}}
        ui.runOnIdle{vm.open("chat",role)}
        ui.waitUntil(15000){ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty()}

        // 场景 A：首条与间隔 50 分钟的两批各有一条居中时间；2 分钟内不插；底角不再重复渲染小时间。
        val history=ui.onNodeWithTag("chat-history")
        history.performScrollToKey("group-$firstId")
        ui.waitForIdle()
        assertEquals(1,ui.onAllNodesWithTag("chat-time-$firstId").fetchSemanticsNodes().size)
        ui.onNodeWithTag("chat-time-$firstId").assertTextEquals("08:10")
        assertEquals(0,ui.onAllNodesWithTag("chat-time-$secondMinuteId").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithText("08:10").fetchSemanticsNodes().size)
        assertEquals(0,ui.onAllNodesWithText("08:11").fetchSemanticsNodes().size)
        val rootBounds=ui.onRoot().getUnclippedBoundsInRoot()
        val dividerBounds=ui.onNodeWithTag("chat-time-$firstId").getUnclippedBoundsInRoot()
        val rootCenter=(rootBounds.left.value+rootBounds.right.value)/2f
        val dividerCenter=(dividerBounds.left.value+dividerBounds.right.value)/2f
        assertTrue("time divider must be centered",kotlin.math.abs(dividerCenter-rootCenter)<2f)

        history.performScrollToKey("group-$gapId")
        ui.waitForIdle()
        assertEquals(1,ui.onAllNodesWithTag("chat-time-$gapId").fetchSemanticsNodes().size)
        ui.onNodeWithTag("chat-time-$gapId").assertTextEquals("09:00")
        assertEquals(0,ui.onAllNodesWithTag("chat-time-$recentId").fetchSemanticsNodes().size)
        assertEquals(1,ui.onAllNodesWithText("09:00").fetchSemanticsNodes().size)
        assertEquals(0,ui.onAllNodesWithText("09:02").fetchSemanticsNodes().size)

        // 场景 B1：引用角色消息后，从表情面板直接发表情包。
        longPressRoleBubble(gapId)
        ui.onNodeWithTag("chat-stickers").performClick()
        ui.waitUntil(10000){ui.onAllNodesWithTag("sticker-${hug.id}").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("sticker-${hug.id}").performClick()
        ui.waitUntil(15000){vm.messages.any{it.mine&&it.sticker?.hash==hug.hash}}
        ui.waitUntil(5000){ui.onAllNodesWithTag("chat-composer-quote").fetchSemanticsNodes().isEmpty()}
        val firstSticker=vm.messages.last{it.mine&&it.sticker?.hash==hug.hash}
        assertNull(vm.chatDrafts[role]?.quote?.value)
        val storedFirst=runBlocking{ChatLedger(vm.processing.store).all().single{it.userMessageId==firstSticker.id}}
        assertNotNull(firstSticker.sticker)
        assertEquals(gapId,storedFirst.replyQuote?.messageId)
        assertEquals(false,storedFirst.replyQuote?.mine)
        ui.onNodeWithTag("message-quote-${firstSticker.id}").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("sticker-message-${firstSticker.id}",useUnmergedTree=true).assertExists()

        // 场景 B2：再次引用，从打字联想条点选表情包发出。
        longPressRoleBubble(gapId)
        ui.onNodeWithTag("message-input").performTextInput("气")
        ui.waitUntil(10000){ui.onAllNodesWithTag("sticker-suggest-${angry.id}").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("sticker-suggest-${angry.id}").performClick()
        ui.waitUntil(15000){vm.messages.any{it.mine&&it.sticker?.hash==angry.hash}}
        ui.waitUntil(5000){ui.onAllNodesWithTag("chat-composer-quote").fetchSemanticsNodes().isEmpty()&&
            ui.onAllNodesWithTag("sticker-suggestion-bar").fetchSemanticsNodes().isEmpty()}
        val secondSticker=vm.messages.last{it.mine&&it.sticker?.hash==angry.hash}
        assertNull(vm.chatDrafts[role]?.quote?.value)
        assertEquals("",vm.chatDrafts[role]?.text?.value.orEmpty())
        val storedSecond=runBlocking{ChatLedger(vm.processing.store).all().single{it.userMessageId==secondSticker.id}}
        assertNotNull(secondSticker.sticker)
        assertEquals(gapId,storedSecond.replyQuote?.messageId)
        assertEquals(false,storedSecond.replyQuote?.mine)
        ui.onNodeWithTag("message-quote-${secondSticker.id}").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("sticker-message-${secondSticker.id}",useUnmergedTree=true).assertExists()

        // 浅色 / 深色实屏截图：定位到引用表情包前的居中时间分割，同屏可见引用表情气泡。
        val dividerKey=if(firstSticker.created-t4>=CHAT_TIME_DIVIDER_GAP_MS)
            "date-${today.toEpochDay()}-${firstSticker.id}" else "group-$gapId"
        ui.onNodeWithTag("chat-history").performScrollToKey(dividerKey)
        shot("time-divider-quoted-sticker-light")

        ui.activityRule.scenario.onActivity{activity->activity.setContent{LianxuTheme(true){Lianxu(vm)}}}
        ui.waitUntil(15000){ui.onAllNodesWithTag("message-quote-${secondSticker.id}").fetchSemanticsNodes().isNotEmpty()}
        ui.onNodeWithTag("chat-history").performScrollToKey(dividerKey)
        shot("time-divider-quoted-sticker-dark")
    }
}
