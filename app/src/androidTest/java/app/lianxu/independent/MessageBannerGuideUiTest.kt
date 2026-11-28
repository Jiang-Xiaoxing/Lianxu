package app.lianxu.independent

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import java.io.File

class MessageBannerGuideUiTest {
    @get:Rule(order=0) val mock=MockChatFixture()
    @get:Rule(order=1) val ui=createAndroidComposeRule<MainActivity>()
    private val inst=InstrumentationRegistry.getInstrumentation()
    private val context=inst.targetContext
    private val manager=context.getSystemService(NotificationManager::class.java)

    private fun toolbox(dark:Boolean) {
        ui.activityRule.scenario.onActivity { activity ->
            val vm=ViewModelProvider(activity)[AppState::class.java]
            vm.open("toolbox-contact")
            activity.setContent { LianxuTheme(dark) { Lianxu(vm) } }
        }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("toolbox-banner-settings").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("toolbox-banner-settings").performScrollTo()
    }

    private fun shot(name:String) {
        ui.waitForIdle()
        inst.uiAutomation.waitForIdle(250,4000)
        val image=if(name=="toolbox-contact-light") ui.onRoot().captureToImage().asAndroidBitmap() else inst.uiAutomation.takeScreenshot()
        val file=File(context.getExternalFilesDir("v75-screenshots"),"$name.png")
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
        image.recycle()
    }

    private fun openSheet() {
        ui.onNodeWithTag("toolbox-banner-settings").performClick()
        ui.onNodeWithTag("banner-guide-primary").assertIsDisplayed()
    }

    @Test fun lightEntriesAndLiveNotification() {
        toolbox(false)
        openSheet()
        shot("banner-guide-light")
        try {
            ui.onNodeWithTag("banner-guide-test").assertIsEnabled().performClick()
            ui.waitUntil(5000) { manager.activeNotifications.any { it.tag==MessageNotifications.TEST_TAG && it.id==MessageNotifications.TEST_ID } }
            val n=manager.activeNotifications.single { it.tag==MessageNotifications.TEST_TAG }.notification
            assertEquals(CompanionNotifications.CHANNEL,n.channelId)
            assertEquals(NotificationManager.IMPORTANCE_HIGH,manager.getNotificationChannel(n.channelId).importance)
            assertEquals(MessageNotifications.TEST_TITLE,n.extras.getCharSequence(Notification.EXTRA_TITLE))
            assertEquals(MessageNotifications.TEST_BODY,n.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertEquals(Notification.CATEGORY_MESSAGE,n.category)
            assertEquals(Notification.VISIBILITY_PUBLIC,n.visibility)
            assertNotNull(n.getLargeIcon())
            ui.onNodeWithText("已发出测试横幅",substring=true).assertIsDisplayed()
        } finally { manager.cancel(MessageNotifications.TEST_TAG,MessageNotifications.TEST_ID) }
        ui.onNodeWithTag("banner-guide-close").performClick()
        ui.onNodeWithTag("toolbox-banner-settings").assertIsDisplayed()
        shot("toolbox-contact-light")
        ui.onNodeWithTag("toolbox-contact-seed-lin").performScrollTo().performClick()
        ui.onNodeWithTag("companion-notification").assertDoesNotExist()
        ui.onNodeWithTag("contact-banner-settings").performScrollTo().performClick()
        ui.onNodeWithTag("banner-guide-sheet").assertIsDisplayed()
        ui.onNodeWithTag("banner-guide-close").performClick()
        ui.onNodeWithTag("contact-battery-settings").performScrollTo().performClick()
        ui.onNodeWithTag("companion-background-hint").assertIsDisplayed()
        shot("battery-guide-light")
        ui.onNodeWithTag("companion-background-close").performClick()
        ui.onNodeWithTag("companion-background-hint").assertDoesNotExist()
    }

    @Test fun darkGuideAndSettingsDestinations() {
        toolbox(true)
        openSheet()
        shot("banner-guide-dark")
        for ((tag,action) in listOf("banner-guide-primary" to android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
            "banner-guide-app-settings" to android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)) {
            ui.onNodeWithTag(tag).performClick()
            ui.waitUntil(10000) { shell("dumpsys activity activities").contains("act=$action") && inst.uiAutomation.rootInActiveWindow?.packageName=="com.android.settings" }
            if(tag=="banner-guide-primary") ui.waitUntil(5000) {
                inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("角色新消息")?.isNotEmpty()==true
            }
            shell("input keyevent KEYCODE_BACK")
            ui.waitUntil(10000) { inst.uiAutomation.rootInActiveWindow?.packageName==context.packageName }
        }
        ui.onNodeWithTag("banner-guide-close").performClick()
    }

    private fun shell(cmd:String)=android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(cmd))
        .bufferedReader().use { it.readText() }

    @Test fun firstPermissionGrantOpensGuide() {
        assertFalse(manager.areNotificationsEnabled())
        val prefs=context.getSharedPreferences("notification-permissions",android.content.Context.MODE_PRIVATE)
        val asked=prefs.getBoolean("asked",false)
        try {
            prefs.edit().remove("asked").commit()
            toolbox(false)
            ui.onNodeWithTag("companion-notification").performScrollTo().performClick()
            val allowId="com.android.permissioncontroller:id/permission_allow_button"
            ui.waitUntil(10000) { inst.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId(allowId)?.isNotEmpty()==true }
            val allow=inst.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId(allowId).first()
            assertTrue(allow.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            ui.waitUntil(10000) { ui.onAllNodesWithTag("banner-guide-close").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("banner-guide-test").assertIsEnabled()
            ui.onNodeWithTag("banner-guide-close").performClick()
        } finally { prefs.edit().putBoolean("asked",asked).commit() }
    }

    // Run this case with POST_NOTIFICATIONS revoked before starting instrumentation.
    @Test fun enablingFromSystemSettingsOpensOnce() {
        assertFalse(manager.areNotificationsEnabled())
        val prefs=context.getSharedPreferences("notification-permissions",android.content.Context.MODE_PRIVATE)
        val asked=prefs.getBoolean("asked",false)
        try {
            prefs.edit().putBoolean("asked",true).commit()
            toolbox(false)
            openSheet()
            ui.onNodeWithTag("banner-guide-test").assertIsNotEnabled()
            ui.onNodeWithTag("banner-guide-close").performClick()
            ui.onNodeWithTag("companion-notification").performScrollTo().performClick()
            ui.waitUntil(10000) { inst.uiAutomation.rootInActiveWindow?.packageName=="com.android.settings" }
            shell("pm grant ${context.packageName} android.permission.POST_NOTIFICATIONS")
            shell("input keyevent KEYCODE_BACK")
            ui.waitUntil(10000) { ui.onAllNodesWithTag("banner-guide-close").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("banner-guide-test").assertIsEnabled()
            ui.onNodeWithTag("banner-guide-close").performClick()
            ui.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            ui.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            ui.onNodeWithTag("banner-guide-sheet").assertDoesNotExist()
        } finally { prefs.edit().putBoolean("asked",asked).commit() }
    }
}
