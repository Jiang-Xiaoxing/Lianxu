package app.lianxu.independent

import android.content.ContentValues
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.MotionEvent
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.ExternalResource
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Real production composables in an isolated database. Theme/width/font overrides are test-only. */
class WarmNeutralUiTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val database="warm-neutral-${System.nanoTime()}.db"
    private val namespace="warm-neutral-${System.nanoTime()}"
    private val calls=AtomicInteger()
    private lateinit var previousDatabase:String
    private lateinit var previousNamespace:String
    private lateinit var previousClient:()->TextChatClient
    private lateinit var app:AppState
    private lateinit var palette:ColorScheme
    private var spotlightSnapshot:SpotlightPrefsSnapshot?=null
    private var dark by mutableStateOf(false)
    private var width by mutableStateOf(411)
    private var fontScale by mutableStateOf(1f)
    private val evidence get()=File(context.getExternalFilesDir(null),"evidence-warm-neutral").apply{mkdirs()}

    @get:Rule(order=0) val fixture=object:ExternalResource(){
        override fun before(){
            previousDatabase=AppServices.databaseName;previousNamespace=AppServices.vaultNamespace;previousClient=AppServices.createTextClient
            AppServices.databaseName=database;AppServices.vaultNamespace=namespace
            AppServices.createTextClient={object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                    calls.incrementAndGet();error("No network in visual tests")
                }
            }}
            runBlocking{val store=Store(context,database);try{LocalUpdateRepository(store).acknowledge(InstalledBuild.read(context).versionCode)}finally{store.close()}}
            spotlightSnapshot=suppressSpotlightForTest(context)
        }
        override fun after(){
            spotlightSnapshot?.let{restoreSpotlightForTest(context,it)}
            AppServices.databaseName=previousDatabase;AppServices.vaultNamespace=previousNamespace;AppServices.createTextClient=previousClient
            context.deleteDatabase(database)
            assertEquals(0,calls.get())
        }
    }
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()

    @Before fun show(){
        ui.runOnIdle{app=ViewModelProvider(ui.activity)[AppState::class.java]}
        ui.waitUntil(15000){app.ready}
        ui.activityRule.scenario.onActivity{activity->activity.setContent{
            LianxuTheme(dark){
                val density=LocalDensity.current
                val scheme=MaterialTheme.colorScheme
                SideEffect{palette=scheme}
                CompositionLocalProvider(LocalDensity provides Density(density.density,fontScale)){
                    Box(Modifier.fillMaxSize()){
                        Box(Modifier.width(width.dp).fillMaxHeight().testTag("warm-viewport")){Lianxu(app)}
                    }
                }
            }
        }}
        ui.waitForIdle()
    }
    private fun variants(check:()->Unit){
        listOf(false,true).forEach{night->listOf(320,360,411).forEach{dp->
            ui.runOnIdle{dark=night;width=dp;fontScale=if(dp==320)1.3f else 1f;app.back();app.tab=0}
            ui.onNodeWithTag("warm-viewport").assertWidthIsEqualTo(dp.dp)
            checkContrast()
            check()
        }}
    }
    private fun shot(surface:String){
        val name="$surface-${if(dark)"dark" else "light"}-$width-font$fontScale"
        val bitmap=ui.onNodeWithTag("warm-viewport").captureToImage().asAndroidBitmap()
        File(evidence,"$name.png").outputStream().use{bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}
    }
    private fun checkContrast(){
        val c=palette
        val pairs=listOf(
            Triple("正文",c.onSurface,c.surface),Triple("辅助文字",c.onSurfaceVariant,c.surface),
            Triple("目录说明与底栏",c.onSurfaceVariant,c.surfaceContainerLow),Triple("强调文字",c.primary,c.surface),
            Triple("圆角按钮",c.onSecondaryContainer,c.secondaryContainer),Triple("已选导航",c.primary,c.secondaryContainer),
            Triple("用户气泡",c.onPrimaryContainer,c.primaryContainer),Triple("角色气泡与输入",c.onSurface,c.surface),
            Triple("发送按钮",c.primary,c.primary.copy(alpha=.18f).compositeOver(c.surfaceContainerLow))
        )
        val results=pairs.map{(label,fg,bg)->
            val a=fg.luminance();val b=bg.luminance();val contrast=(maxOf(a,b)+.05f)/(minOf(a,b)+.05f)
            assertTrue("$label dark=$dark contrast=$contrast",contrast>=4.5f)
            "$label=$contrast"
        }
        File(evidence,"contrast-${if(dark)"dark" else "light"}.txt").writeText(results.joinToString("\n"))
    }
    private fun checkPlus(){
        val plus=ui.onNodeWithTag("add-menu").assertContentDescriptionEquals("添加角色").assertHasClickAction()
        plus.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
        val image = plus.captureToImage()
        val pixels = image.toPixelMap()
        fun checkPixel(x: Int, y: Int, expected: Color) {
            val actual = pixels[image.width*x/48, image.height*y/48]
            assertTrue("按钮内 ($x, $y) 应为 $expected，实为 $actual",
                abs(actual.red-expected.red)<.01f && abs(actual.green-expected.green)<.01f &&
                    abs(actual.blue-expected.blue)<.01f)
        }
        // Borderless fine-line plus: outer margin and corners stay clean surfaceContainerLow with no circular disk.
        checkPixel(5, 24, palette.surfaceContainerLow)
        checkPixel(7, 24, palette.surfaceContainerLow)
        checkPixel(41, 24, palette.surfaceContainerLow)
        checkPixel(43, 24, palette.surfaceContainerLow)
        checkPixel(8, 8, palette.surfaceContainerLow)
    }
    private fun enterEmptyHome() {
        ui.waitUntil(10000){ui.onAllNodesWithTag("roles-empty-chat").fetchSemanticsNodes().isNotEmpty()}
    }
    @Test fun menuFitsLargeTextAndDismissesWithoutNavigation() {
        // A native popup obtains its density from the Android view context.
        ui.activityRule.scenario.onActivity { activity ->
            val context=ContextThemeWrapper(activity,0).apply {
                applyOverrideConfiguration(Configuration().apply { fontScale=2f })
            }
            val view=ComposeView(context)
            activity.setContentView(view)
            view.setContent { LianxuTheme { Box(Modifier.width(320.dp)) { Lianxu(app) } } }
        }
        enterEmptyHome()
        val plus=ui.onNodeWithTag("add-menu")
        val instrument=InstrumentationRegistry.getInstrumentation()
        plus.performClick()
        for (label in listOf("寻找角色","创建角色","导入角色卡")) {
            val text=ui.onNode(hasText(label) and hasAnyAncestor(hasTestTag("add-role-sheet")),useUnmergedTree=true)
            val layouts=mutableListOf<TextLayoutResult>()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { check(it(layouts)) }
            val layout = layouts.single()
            assertEquals(1,layout.lineCount)
            assertEquals(label.length,layout.getLineEnd(0,visibleEnd=true))
            assertTrue("文字右缘超出可见宽度",layout.getLineRight(0)<=layout.size.width+.5f)
            assertTrue("文字底缘超出可见高度",layout.getLineBottom(0)<=layout.size.height+.5f)
            assertEquals(2f,layout.layoutInput.density.fontScale,0f)
        }
        val plusNode=plus.fetchSemanticsNode()
        val sheetNode=ui.onNodeWithTag("add-role-sheet").fetchSemanticsNode()
        val rootNode=ui.onAllNodes(isRoot()).fetchSemanticsNodes().maxBy{it.size.height}
        val plusBottom=plusNode.positionOnScreen.y+plusNode.size.height
        val sheetTop=sheetNode.positionOnScreen.y
        val rootCenterY=rootNode.positionOnScreen.y+rootNode.size.height/2f
        assertTrue("气泡应紧贴加号下方：sheetTop=$sheetTop plusBottom=$plusBottom",sheetTop>=plusBottom-4f)
        assertTrue("气泡应位于屏幕上半区：sheetTop=$sheetTop rootCenterY=$rootCenterY",sheetTop<rootCenterY)
        for (key in listOf(KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_BACK)) {
            ui.onNode(hasTestTag("add-role-sheet")).assertExists()
            ui.waitUntil(5000) { !ui.activity.hasWindowFocus() }
            instrument.sendKeyDownUpSync(key)
            ui.waitUntil(5000){ui.onAllNodesWithTag("add-role-sheet").fetchSemanticsNodes().isEmpty()}
            ui.waitUntil(5000) { ui.activity.hasWindowFocus() }
            plus.assertIsDisplayed().performClick()
        }
        ui.waitUntil(5000) { !ui.activity.hasWindowFocus() }
        val outside=ui.onNodeWithTag("home-title").fetchSemanticsNode().boundsInWindow.center
        val down=SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,outside.x,outside.y,0)
            try { instrument.sendPointerSync(event) } finally { event.recycle() }
        }
        ui.waitUntil(5000){ui.onAllNodesWithTag("add-role-sheet").fetchSemanticsNodes().isEmpty()}
        plus.assertIsDisplayed()
    }
    @Test fun emptyHomeAndSettingsAcrossThemesWidthsAndLargeText(){
        enterEmptyHome()
        variants{
            ui.onNodeWithTag("roles-empty-chat").assertIsDisplayed()
            checkPlus();shot("empty-home")
            ui.onNodeWithText("创建角色").assertHasClickAction().assertHeightIsAtLeast(48.dp).performClick()
            ui.onNodeWithTag("friend-name").assertIsDisplayed()
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.onNodeWithTag("roles-empty-chat").assertIsDisplayed()
            ui.onNodeWithTag("add-menu").performClick()
            ui.onNodeWithText("寻找角色").assertIsDisplayed().assertHasClickAction()
            ui.onNode(hasText("创建角色") and hasAnyAncestor(hasTestTag("add-role-sheet"))).assertIsDisplayed().assertHasClickAction().performClick()
            ui.onNodeWithTag("friend-name").assertIsDisplayed()
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.onNodeWithTag("tab-2").performClick()
            ui.onNodeWithTag("settings-home").assertIsDisplayed()
            ui.onNodeWithTag("settings-models").assertIsDisplayed()
            ui.onNodeWithTag("settings-display").assertDoesNotExist()
            shot("settings")
            ui.onNodeWithTag("settings-info").performScrollTo().performClick()
            ui.onNodeWithTag("settings-info-page").assertIsDisplayed()
            ui.onNodeWithTag("settings-back").performClick()
            ui.onNodeWithTag("tab-0").performClick()
        }
    }
    @Test fun populatedHomeAndChatAcrossThemesWidthsAndLargeText(){
        val store=Store(context,database)
        var userMessage=0L
        try{
            runBlocking{store.add(listOf(Friend("warm-role","合成同伴","只供界面验证的合成角色")),false)}
            listOf(true,false).forEachIndexed{i,mine->val id=store.writableDatabase.insertOrThrow("messages",null,ContentValues().apply{
                put("friend_id","warm-role");put("body",if(mine)"这是合成消息，用来检查气泡和文字。" else "你好，今天过得怎么样？")
                put("mine",if(mine)1 else 0);put("created",System.currentTimeMillis()+i)
            });if(mine)userMessage=id}
        }finally{store.close()}
        ui.runOnIdle{app.foreground()};ui.waitUntil(15000){app.friends.size==1&&app.messages.size==2}
        variants{
            ui.onNodeWithText("合成同伴").assertIsDisplayed()
            checkPlus();shot("populated-home")
            ui.onNodeWithText("合成同伴").performClick()
            ui.onNodeWithTag("chat-title").assertTextEquals("合成同伴")
            ui.onNodeWithTag("message-input").assertIsDisplayed()
            ui.onNodeWithTag("send-message").assertDoesNotExist()
            ui.onNodeWithTag("chat-attach").assertHeightIsAtLeast(48.dp)
            ui.onNodeWithTag("chat-stickers").assertHeightIsAtLeast(48.dp)
            ui.onNodeWithTag("bubble-$userMessage-0",useUnmergedTree=true).assertIsDisplayed()
            shot("chat")
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.onNodeWithTag("chat-list").assertIsDisplayed()
        }
    }
    @Test fun captureHomeAddPopoverLightAndDark(){
        val store=Store(context,database)
        try{
            runBlocking{store.add(listOf(Friend("warm-role","晚星","今晚风有点凉")),false)}
            store.writableDatabase.insertOrThrow("messages",null,ContentValues().apply{
                put("friend_id","warm-role");put("body","今晚风有点凉，早点回家。")
                put("mine",0);put("created",System.currentTimeMillis())
            })
        }finally{store.close()}
        ui.runOnIdle{app.foreground()}
        ui.waitUntil(15000){app.friends.size==1&&app.messages.isNotEmpty()}
        val shotsDir=File(context.getExternalFilesDir(null),"research-237-shots").apply{mkdirs()}
        val inst=InstrumentationRegistry.getInstrumentation()
        for((isDark,fileName) in listOf(false to "v237p8-home-add-popover-light.png",true to "v237p8-home-add-popover-dark.png")){
            ui.activityRule.scenario.onActivity{activity->activity.setContent{
                LianxuTheme(isDark){
                    Box(Modifier.fillMaxSize()){Lianxu(app)}
                }
            }}
            ui.waitUntil(10000){ui.onAllNodesWithTag("add-menu").fetchSemanticsNodes().isNotEmpty()}
            ui.onNodeWithTag("add-menu").performClick()
            ui.waitUntil(10000){ui.onAllNodesWithTag("add-role-sheet").fetchSemanticsNodes().isNotEmpty()}
            ui.waitForIdle()
            SystemClock.sleep(800)
            inst.uiAutomation.waitForIdle(300,3000)
            val bitmap=inst.uiAutomation.takeScreenshot()
            try{
                File(shotsDir,fileName).outputStream().use{assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it))}
            }finally{
                bitmap.recycle()
            }
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.waitUntil(5000){ui.onAllNodesWithTag("add-role-sheet").fetchSemanticsNodes().isEmpty()}
        }
    }
}
