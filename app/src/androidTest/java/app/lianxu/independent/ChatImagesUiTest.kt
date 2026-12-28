package app.lianxu.independent

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.*
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class ChatImagesUiTest {
    private val calls=AtomicInteger()
    private val saves=AtomicInteger()
    private val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls.incrementAndGet();return TextChatResult.Success("这张合成图片已经收到了。")}}
    @get:Rule(order=0)val fixture=MockChatFixture({client},wrapFinalReply=false)
    @get:Rule(order=1)val ui=createAndroidComposeRule<MainActivity>()
    private lateinit var vm:AppState;private var uri:Uri?=null;private var launches=0
    private val instrument get()=InstrumentationRegistry.getInstrumentation()
    private var permissionRequests = 0
    private fun show(simulateLegacyPermission: Boolean = false,dark:Boolean=false){
        ui.runOnUiThread{vm=ViewModelProvider(ui.activity,ViewModelProvider.AndroidViewModelFactory.getInstance(ui.activity.application))[AppState::class.java]}
        ui.waitUntil(30000){vm.ready};ui.runOnIdle{vm.open("chat","seed-lin")}
        val owner=object:ActivityResultRegistryOwner{override val activityResultRegistry=object:ActivityResultRegistry(){
            override fun <I,O> onLaunch(requestCode:Int,contract:ActivityResultContract<I,O>,input:I,options:ActivityOptionsCompat?){
                if (contract is ActivityResultContracts.RequestPermission) {
                    assertTrue(simulateLegacyPermission)
                    assertEquals(android.Manifest.permission.WRITE_EXTERNAL_STORAGE, input)
                    val grant = ++permissionRequests == 2
                    Handler(Looper.getMainLooper()).post { dispatchResult(requestCode, grant) }
                    return
                }
                assertTrue(contract is ActivityResultContracts.PickVisualMedia);launches++;val selected=uri
                Handler(Looper.getMainLooper()).post{dispatchResult(requestCode,if(selected==null)Activity.RESULT_CANCELED else Activity.RESULT_OK,Intent().setData(selected))}
            }
        }}
        ui.runOnUiThread{ui.activity.setContent{CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner,
            LocalChatMediaPermissionCheck provides { !simulateLegacyPermission }, LocalChatMediaSaver provides { _, ref, source ->
            assertTrue(ref.mime.startsWith("image/")); source.input().use { assertTrue(it.read()>=0) }; saves.incrementAndGet(); Unit
        }){LianxuTheme(dark){Lianxu(vm)}}}}
    }
    private fun source():Uri{
        val b=Bitmap.createBitmap(320,260,Bitmap.Config.ARGB_8888);b.eraseColor(Color.rgb(199,218,173));val c=android.graphics.Canvas(b);val p=android.graphics.Paint().apply{color=Color.YELLOW;isAntiAlias=true};c.drawCircle(150f,130f,65f,p);p.color=Color.rgb(110,80,40);c.drawCircle(150f,130f,26f,p)
        val bytes=ByteArrayOutputStream().also{b.compress(Bitmap.CompressFormat.PNG,100,it);b.recycle()}.toByteArray()
        return Uri.parse("content://${archiveFixtureAuthority()}/saved/capture-${System.nanoTime()}").also{instrument.context.contentResolver.openOutputStream(it)!!.use{out->out.write(bytes)}}
    }
    private fun pick(){uri=source();ui.onNodeWithTag("chat-attach").performClick();ui.waitUntil(10000){vm.chatDrafts["seed-lin"]?.image?.value!=null};ui.waitForIdle()}
    private fun shot(name:String){ui.waitForIdle();val bitmap=instrument.uiAutomation.takeScreenshot();val dir=File(instrument.targetContext.getExternalFilesDir(null),"chat-image-evidence").apply{mkdirs()};File(dir,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}
    @Test fun savingPictureRequestsPermissionAndOnlySavesAfterGrant() {
        show(simulateLegacyPermission = true)
        pick()
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000) { vm.messages.any { it.mine && it.image != null } && !vm.chatSending }
        val id = vm.messages.single { it.mine && it.image != null }.id
        fun save() {
            ui.onNodeWithTag("message-image-$id", true).performTouchInput { longClick() }
            ui.onNodeWithTag("chat-menu-save").performClick()
        }
        save()
        ui.onNodeWithTag("chat-action-toast").assertTextEquals("未授予存储权限，无法保存到相册")
        assertEquals(1, permissionRequests)
        assertEquals(0, saves.get())
        save()
        ui.waitUntil(5000) { saves.get() == 1 }
        ui.onNodeWithTag("chat-action-toast").assertTextEquals("已保存到相册")
        assertEquals(2, permissionRequests)
    }

    @Test fun approvedPendingCardRemoveImageOnlyCaptionSendAndReview(){
        show();pick();assertEquals(0,calls.get());ui.onNodeWithTag("pending-picture-collapsed").assertIsDisplayed();shot("01-collapsed")
        ui.onNodeWithTag("message-input").performClick();ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed()
        ui.runOnUiThread{ui.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java).showSoftInput(ui.activity.window.decorView,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)}
        ui.waitUntil(5000){androidx.core.view.ViewCompat.getRootWindowInsets(ui.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true};android.os.SystemClock.sleep(700);shot("02-expanded-keyboard")
        ui.onNodeWithTag("pending-picture").performClick();ui.onNodeWithTag("image-viewer").assertIsDisplayed();shot("03-preview")
        ui.onNodeWithTag("image-viewer").performTouchInput{click(center)};ui.waitUntil(5000){ui.onAllNodesWithTag("image-viewer").fetchSemanticsNodes().isEmpty()};ui.onNodeWithTag("message-input").performClick();ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed();ui.onNodeWithTag("remove-picture").performClick();ui.onNodeWithTag("pending-picture").assertDoesNotExist();assertEquals(0,calls.get())
        pick();ui.onNodeWithTag("send-message").performClick();ui.waitUntil(15000){vm.messages.any{it.friendId=="seed-lin"&&it.mine&&it.text.isEmpty()&&it.image!=null}&&!vm.chatSending}
        assertEquals(TurnState.COMPLETED,vm.turns.last{it.friendId=="seed-lin"}.state)
        val sent=vm.messages.single{it.friendId=="seed-lin"&&it.mine&&it.text.isEmpty()&&it.image!=null}
        ui.onNodeWithTag("pending-picture").assertDoesNotExist();ui.onNodeWithTag("message-image-${sent.id}",true).performClick();ui.onNodeWithTag("image-viewer").assertIsDisplayed();ui.onNodeWithTag("image-viewer").performTouchInput{click(center)};ui.waitUntil(5000){ui.onAllNodesWithTag("image-viewer").fetchSemanticsNodes().isEmpty()}
        ui.onNodeWithTag("message-image-${sent.id}",true).performTouchInput{longClick()}
        ui.onNodeWithTag("chat-menu-save").assertIsDisplayed()
        ui.onNodeWithTag("chat-menu-quote").assertIsDisplayed()
        ui.onNodeWithTag("chat-menu-copy").assertDoesNotExist()
        ui.onNodeWithTag("chat-menu-save").performClick()
        ui.waitUntil(5000) { saves.get()==1 }
        ui.onNodeWithText("已保存到相册").assertIsDisplayed()
        pick();ui.onNodeWithTag("message-input").performTextInput("今天看到的花")
        ui.onNodeWithTag("send-message").performClick();ui.waitUntil(15000){vm.messages.any{it.text=="今天看到的花"&&it.image!=null}&&!vm.chatSending}
        assertEquals(TurnState.COMPLETED,vm.turns.last{it.friendId=="seed-lin"}.state)
        ui.waitUntil(15000){ui.onAllNodesWithTag("send-message").fetchSemanticsNodes().isEmpty()}
        ui.onNodeWithTag("pending-picture").assertDoesNotExist()
        ui.onNodeWithTag("chat-attach").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithTag("chat-stickers").assertIsDisplayed().assertIsEnabled()
        ui.activityRule.scenario.onActivity{it.getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(it.window.decorView.windowToken,0)}
        shot("04-message-history");assertTrue(calls.get()>=2)
        ui.runOnIdle{vm.back();vm.open("chat","seed-lin")};ui.onNodeWithTag("message-image-${sent.id}",true).assertExists()
    }
    @Test fun cancelOrBadImageKeepsDraftAndDoesNotCallModel(){
        show();ui.onNodeWithTag("message-input").performTextInput("保留附文");uri=null;ui.onNodeWithTag("chat-attach").performClick();ui.onNodeWithTag("message-input").assertTextEquals("保留附文");assertEquals(0,calls.get())
        pick();val chosen=vm.chatDrafts.getValue("seed-lin").image.value
        uri=null;ui.onNodeWithTag("chat-attach").performClick();ui.waitForIdle();assertSame(chosen,vm.chatDrafts.getValue("seed-lin").image.value)
        uri=Uri.parse("content://${archiveFixtureAuthority()}/saved/capture-${System.nanoTime()}").also{instrument.context.contentResolver.openOutputStream(it)!!.use{out->out.write(byteArrayOf(1,2,3))}}
        ui.onNodeWithTag("chat-attach").performClick();ui.waitUntil(10000){vm.chatDrafts.getValue("seed-lin").importing.value.not()};ui.waitForIdle()
        assertSame(chosen,vm.chatDrafts.getValue("seed-lin").image.value);ui.onNodeWithTag("message-input").assertTextEquals("保留附文")
        assertEquals(0,calls.get());assertTrue(launches>=3)
    }
    @Test fun auxiliarySwitchIsExplicitAndPersistsWithoutNetwork(){
        show();ui.runOnIdle{vm.back();vm.open("toolbox-image")}
        val tag = "auxiliary-vision-switch"
        val toggle = ui.onNodeWithTag(tag)
        fun awaitSaved(enabled: Boolean) {
            // The database write precedes the editor snapshot reload. Wait for both before the next tap.
            val settled = hasTestTag(tag) and isEnabled() and (if (enabled) isOn() else isOff())
            ui.waitUntil(10000) {
                ui.onAllNodes(settled).fetchSemanticsNodes().size == 1 &&
                    runBlocking { vm.processing.read { ChatImages.enabled(it) } } == enabled
            }
            toggle.assertIsEnabled()
            if (enabled) toggle.assertIsOn() else toggle.assertIsOff()
            assertEquals(0, calls.get())
        }
        toggle.performScrollTo().assertIsOff().assertIsEnabled().performClick()
        awaitSaved(true)
        shot("05-auxiliary-setting")
        toggle.performClick()
        awaitSaved(false)
    }

    private fun shot130(name:String){ui.waitForIdle();val bitmap=instrument.uiAutomation.takeScreenshot();val dir=File(instrument.targetContext.getExternalFilesDir(null),"research-130").apply{mkdirs()};File(dir,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)};bitmap.recycle()}

    @Test fun pendingImageOriginalToggleShotsAndResetOnNewPicture(){
        show()
        pick()
        ui.onNodeWithTag("pending-picture-collapsed").assertIsDisplayed()
        ui.onNodeWithText("高清压缩").assertIsDisplayed()
        ui.onNodeWithTag("message-input").performClick()
        ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed()
        ui.onNodeWithTag("pending-image-original-toggle").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("默认高清轻压缩发送（约 1–2 MB），本机留原图").assertIsDisplayed()
        instrument.uiAutomation.waitForIdle(250,2000)
        shot130("pending-image-hd-light")
        ui.onNodeWithTag("pending-image-original-toggle").performClick()
        ui.onNodeWithText("本次将发送原字节（含原图信息），上传较慢且较耗流量").assertIsDisplayed()
        assertTrue(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        instrument.uiAutomation.waitForIdle(250,2000)
        shot130("pending-image-orig-light")
        // 换图自动复位：移除后重新选图，开关回到默认未勾选态。
        ui.onNodeWithTag("remove-picture").performClick()
        pick()
        ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed()
        assertFalse(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        ui.onNodeWithText("默认高清轻压缩发送（约 1–2 MB），本机留原图").assertIsDisplayed()
    }

    @Test fun pendingImageOriginalDarkShot(){
        show(dark=true)
        pick()
        ui.onNodeWithTag("message-input").performClick()
        ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed()
        ui.onNodeWithTag("pending-image-original-toggle").performClick()
        assertTrue(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        instrument.uiAutomation.waitForIdle(250,2000)
        shot130("pending-image-orig-dark")
    }

    @Test fun oversizedPictureDisablesOriginalToggle(){
        show()
        val b=Bitmap.createBitmap(320,260,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.rgb(199,218,173))}
        val jpeg=ByteArrayOutputStream().also{b.compress(Bitmap.CompressFormat.JPEG,90,it);b.recycle()}.toByteArray()
        val big=OriginalImageFixtures.padJpeg(jpeg,20_000_001)
        uri=Uri.parse("content://${archiveFixtureAuthority()}/saved/capture-${System.nanoTime()}").also{instrument.context.contentResolver.openOutputStream(it)!!.use{out->out.write(big)}}
        ui.onNodeWithTag("chat-attach").performClick()
        ui.waitUntil(15000){vm.chatDrafts["seed-lin"]?.image?.value!=null};ui.waitForIdle()
        ui.onNodeWithTag("message-input").performClick()
        ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed()
        ui.onNodeWithText("原图超 20 MB 不可直发").assertIsDisplayed()
        ui.onNodeWithTag("pending-image-original-toggle").assertIsNotEnabled()
        ui.onNodeWithText("将自动高清轻压缩发送，本机完整保留原图").assertIsDisplayed()
        assertEquals(0,calls.get())
    }

    private fun storedMine(friendId:String):List<String> = runBlocking {
        val store=Store(InstrumentationRegistry.getInstrumentation().targetContext,fixture.database)
        try{store.messages().filter{it.friendId==friendId&&it.mine}.map{it.text}}finally{store.close()}
    }
    @Test fun sendingOriginalImageConsumesAttachmentImmediatelySoContinuedTypingDoesNotResendIt(){
        show()
        runBlocking{vm.processing.store.setPreference(ReplyDelay.KEY,"0")}
        // 合成带 APP15 填充的原图并勾选「发原图」。
        val b=Bitmap.createBitmap(320,260,Bitmap.Config.ARGB_8888).apply{eraseColor(Color.rgb(199,218,173))}
        val jpeg=ByteArrayOutputStream().also{b.compress(Bitmap.CompressFormat.JPEG,90,it);b.recycle()}.toByteArray()
        uri=Uri.parse("content://${archiveFixtureAuthority()}/saved/capture-${System.nanoTime()}").also{instrument.context.contentResolver.openOutputStream(it)!!.use{out->out.write(OriginalImageFixtures.padJpeg(jpeg,300_000))}}
        ui.onNodeWithTag("chat-attach").performClick()
        ui.waitUntil(10000){vm.chatDrafts["seed-lin"]?.image?.value!=null};ui.waitForIdle()
        ui.onNodeWithTag("message-input").performClick()
        ui.onNodeWithTag("pending-picture-expanded").assertIsDisplayed()
        ui.onNodeWithTag("pending-image-original-toggle").performClick()
        assertTrue(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        // 让入队队列等待一个未完成的 Deferred：模拟「队列已接收、落库尚未完成」窗口，主线程仍可继续输入。
        val blocked=CompletableDeferred<Any?>()
        ui.runOnIdle{
            val runner=AppState::class.java.getDeclaredMethod("getRunner").apply{isAccessible=true}.invoke(vm)
            val queue=ConversationRunner::class.java.getDeclaredField("inputs").apply{isAccessible=true}.get(runner)
            @Suppress("UNCHECKED_CAST")
            val tails=ChatInputQueue::class.java.getDeclaredField("tails").apply{isAccessible=true}.get(queue) as MutableMap<String,Any>
            tails["seed-lin"]=blocked
        }
        try{
            ui.onNodeWithTag("send-message").performClick()
            // 队列已接收即消费本次附件/原图勾选：立即清空/复位，不等待落库。
            ui.runOnIdle{
                assertNull("入队后选图已立即消费",vm.chatDrafts.getValue("seed-lin").image.value)
                assertFalse("入队后原图勾选已立即复位",vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
            }
            ui.onNodeWithTag("pending-picture").assertDoesNotExist()
            assertTrue("落库确实尚未完成",storedMine("seed-lin").isEmpty())
            // 落库尚未完成时继续输入新文字：草稿版本递增，清除旧附件不能误清这段新输入。
            ui.onNodeWithTag("message-input").performTextInput("接着说下一句")
            ui.onNodeWithTag("message-input").assertTextContains("接着说下一句")
            assertEquals("接着说下一句",vm.chatDrafts.getValue("seed-lin").text.value)
            assertFalse(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        }finally{blocked.complete(null)}
        ui.waitUntil(20000){vm.messages.any{it.friendId=="seed-lin"&&it.mine&&it.image!=null}&&!vm.chatSending}
        val first=vm.turns.filter{it.friendId=="seed-lin"}.maxByOrNull{it.userMessageId}!!
        assertEquals(TurnState.COMPLETED,first.state)
        ui.waitForIdle()
        assertEquals("接着说下一句",vm.chatDrafts.getValue("seed-lin").text.value)
        ui.onNodeWithTag("message-input").assertTextContains("接着说下一句")
        assertTrue("第一轮确实按发原图落库",ChatImageOriginals.isSet(vm.processing.store.readableDatabase,first.id))
        // 再发第二句纯文字：不得再次附带原图，也不得给第二轮写原图授权。
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(20000){vm.turns.count{it.friendId=="seed-lin"&&it.state==TurnState.COMPLETED}>=2&&!vm.chatSending}
        val second=vm.turns.filter{it.friendId=="seed-lin"}.maxByOrNull{it.userMessageId}!!
        assertNotEquals(first.id,second.id)
        val secondMsg=vm.messages.single{it.id==second.userMessageId}
        assertEquals("接着说下一句",secondMsg.text);assertNull("第二句不得再附带原图",secondMsg.image)
        assertFalse("第二句不得写入原图授权",ChatImageOriginals.isSet(vm.processing.store.readableDatabase,second.id))
        val keys=vm.processing.store.readableDatabase.rawQuery("SELECT key FROM preferences WHERE key LIKE ?",arrayOf(ChatImageOriginals.PREFIX+"%")).use{c->buildList{while(c.moveToNext())add(c.getString(0))}}
        assertEquals(listOf(ChatImageOriginals.PREFIX+first.id),keys)
    }
}
