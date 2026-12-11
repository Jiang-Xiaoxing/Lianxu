package app.lianxu.independent

import android.app.UiModeManager
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class ProfileLayoutAndroidTest {
    @get:Rule(order=0) val fixture=MockChatFixture()
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()

    private fun shot(label:String, verify:(Bitmap)->Unit = {}) {
        ui.waitForIdle()
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val bitmap=instrumentation.uiAutomation.takeScreenshot()
        val output=File(instrumentation.targetContext.getExternalFilesDir(null),"profile-$label.png")
        try {
            verify(bitmap)
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun profileTitleAndBodyShareChromeInBothThemes() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        val manager=ui.activity.getSystemService(UiModeManager::class.java)
        try {
            for (dark in listOf(false,true)) {
                manager.setApplicationNightMode(if(dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
                ui.waitUntil(15000) {
                    ui.activity.resources.configuration.isNightModeActive==dark &&
                        ui.onAllNodesWithTag("tab-3").fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithTag("tab-3").performClick()
                val title=ui.onNodeWithTag("home-title").assertTextEquals("我的").fetchSemanticsNode().boundsInWindow
                val avatar=ui.onNodeWithTag("profile-avatar").fetchSemanticsNode().boundsInWindow
                val expected=if(dark) 0xff1f1d1b.toInt() else 0xfff6f2ee.toInt()
                shot(if(dark) "header-dark" else "header-light") { screenshot ->
                    val pixels=screenshot.copy(Bitmap.Config.ARGB_8888,false)
                    try {
                        // The right margin stays clear of both the title and profile controls.
                        val x=pixels.width-16
                        for (y in title.center.y.toInt()..avatar.center.y.toInt()) {
                            assertEquals("Profile background at ($x, $y), dark=$dark",expected,pixels.getPixel(x,y))
                        }
                    } finally {
                        pixels.recycle()
                    }
                }
            }
        } finally {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
        }
    }

    @Test fun realKeyboardRotationAndSaveKeepTheEditedProfile() {
        lateinit var vm:AppState
        ui.activityRule.scenario.onActivity { vm=ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15000){vm.ready}
        ui.onNodeWithTag("tab-3").performClick()
        ui.onNodeWithText("点击更换头像").assertDoesNotExist()
        ui.onNodeWithText("资料保存在本机 · 无需注册").assertDoesNotExist()
        val avatar=ui.onNodeWithTag("profile-avatar").fetchSemanticsNode().boundsInRoot
        val section=ui.onNodeWithText("聊天中的你").fetchSemanticsNode().boundsInRoot
        assertTrue(avatar.bottom < section.top)
        ui.onNodeWithText("保存资料").assertExists()
        shot("portrait")
        ui.onNodeWithTag("nickname").performTextReplacement("合成名字")
        ui.onNodeWithTag("persona-address").performTextReplacement("合成称呼")
        val intro=ui.onNodeWithTag("persona-introduction")
        intro.performScrollTo().performClick()
        ui.waitUntil(6000){ViewCompat.getRootWindowInsets(ui.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime())==true}
        intro.performTextReplacement("合成介绍")
        ui.onNodeWithText("4 / 4000").assertExists()
        shot("keyboard")
        ui.activityRule.scenario.onActivity { it.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        try {
            ui.waitUntil(10000){ui.activity.resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE}
            intro.assertTextContains("合成介绍")
            ui.onNodeWithText("保存资料").performScrollTo().assertIsDisplayed().performClick()
            val expected=UserPersona("合成名字","合成称呼","合成介绍")
            ui.waitUntil(15000){vm.persona==expected}
            Store(ui.activity,fixture.database).use { store -> assertEquals(expected,runBlocking{store.persona()}) }
            shot("landscape")
        } finally {
            ui.activityRule.scenario.onActivity { it.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
        }
    }
}
