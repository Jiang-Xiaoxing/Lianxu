package app.lianxu.independent

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TestName
import org.junit.runners.MethodSorters
import java.io.File

/**
 * Device acceptance for the one-time two-step Qizhi spotlight:
 * new (0-role) and returning (>=1 role) users, both navigation paths, skip/back/early-entry permanence,
 * update-notice ordering, touch interception and real screenshots.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class QizhiSpotlightAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-217-shots").apply { mkdirs() }
    private val prefs get() = context.getSharedPreferences(QizhiPreferences.PREFS_NAME, Context.MODE_PRIVATE)

    @get:Rule(order = 0) val method = TestName()
    @get:Rule(order = 1) val fixture = MockChatFixture(spotlightSeen = false, seedLegacyRoles = false)
    @get:Rule(order = 2) val prepare = object : ExternalResource() {
        override fun before() {
            prefs.edit().putBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false).commit()
            val name = method.methodName
            runBlocking {
                Store(context, fixture.database).use { store ->
                    if ("oldUser" in name || "updateNotice" in name) {
                        store.add(listOf(Friend("spot-role", "合成角色", "只用于聚光灯验收的合成设定")), false)
                    }
                    if ("updateNotice" in name) store.savePreference(LocalUpdateReceipt.KEY, "")
                }
            }
        }
    }
    @get:Rule(order = 3) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun waitTag(tag: String, timeout: Long = 15000) =
        ui.waitUntil(timeout) { runCatching { ui.onNodeWithTag(tag).assertExists(); true }.getOrDefault(false) }

    private fun waitGone(tag: String, timeout: Long = 15000) =
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(3600)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun a_newUserSeesFourStepSpotlightThroughAddApiOnce() {
        app()
        val vault = ModelVault(context, fixture.namespace)
        vault.list().forEach { vault.delete(it.id) }
        assertTrue(vm.friends.isEmpty())
        assertEquals("home", vm.page)
        waitTag("qizhi-spotlight-hole-step1")
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("1 / 4")
        ui.onNodeWithText("嗨，我是栖枝").assertIsDisplayed()
        ui.onNodeWithText("先点右下角「设置」，我带你一步步配好模型就能开始聊啦。").assertExists()
        ui.onNodeWithText("去设置 ›").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-spotlight-skip").assertIsDisplayed()
        assertFalse(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        shot("spotlight-step1-home")

        // Touches outside the lit Settings hole are swallowed and change nothing.
        ui.onNodeWithTag("qizhi-spotlight-scrim").performTouchInput { click(Offset(width / 2f, height * .12f)) }
        ui.waitForIdle()
        assertEquals(0, vm.tab)
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("1 / 4")
        ui.onNodeWithTag("qizhi-spotlight-hole-step1").assertIsDisplayed()

        // Step 2: Settings row
        ui.onNodeWithTag("qizhi-spotlight-hole-step1").performClick()
        ui.waitUntil(10000) { vm.tab == 2 }
        waitTag("qizhi-spotlight-hole-step2")
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("2 / 4")
        ui.onNodeWithText("我平时住在这儿").assertIsDisplayed()
        ui.onNodeWithText("知道了").assertIsDisplayed()
        ui.onNodeWithText("打开栖枝 ›").assertIsDisplayed()
        ui.onNodeWithTag("settings-qizhi-steward").assertIsDisplayed()
        shot("spotlight-step2-settings")

        // Step 3: Qizhi page (no API) lights qizhi-primary-action
        ui.onNodeWithTag("qizhi-spotlight-ask").performClick()
        ui.waitUntil(12000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-guide-no-api")
        waitTag("qizhi-spotlight-hole-step3")
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("3 / 4")
        ui.onNodeWithText("先添第一个 API").assertIsDisplayed()
        assertFalse(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))

        // Step 4: Models page lights Add API button
        ui.onNodeWithTag("qizhi-spotlight-next").performClick()
        ui.waitUntil(12000) { vm.page == "models" }
        waitTag("qizhi-spotlight-hole-step4")
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("4 / 4")
        ui.onNodeWithText("最后一步：填 API").assertIsDisplayed()
        shot("qizhi-spotlight-step4")

        // Tapping primary opens provider picker and permanently marks spotlight seen
        ui.onNodeWithTag("qizhi-spotlight-next").performClick()
        waitGone("qizhi-spotlight", 5000)
        waitTag("provider-search", 10000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))

        ui.runOnIdle { vm.home(); vm.tab = 0 }
        waitTag("roles-empty-chat")
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
        ui.activityRule.scenario.recreate()
        ui.waitUntil(15000) { runCatching { ViewModelProvider(ui.activity)[AppState::class.java].ready }.getOrDefault(false) }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
    }

    @Test fun b_oldUserWithReadyModelEndsAtStepThreeLightingBareDots() {
        app()
        ui.waitUntil(15000) { vm.friends.any { it.id == "spot-role" } }
        waitTag("qizhi-spotlight-hole-step1")
        ui.onNodeWithTag("friend-row-spot-role").assertExists()
        ui.onNodeWithText("去设置 ›").performClick()
        ui.waitUntil(10000) { vm.tab == 2 }
        waitTag("qizhi-spotlight-hole-step2")
        ui.onNodeWithTag("settings-qizhi-steward").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-spotlight-hole-step2").performClick()
        ui.waitUntil(12000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready")
        waitTag("qizhi-spotlight-hole-step3")
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("3 / 3")
        ui.onNodeWithText("栖枝也有自己的设置页").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-spotlight-done").performClick()
        waitGone("qizhi-spotlight", 5000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        ui.runOnIdle { vm.home(); vm.tab = 0 }
        waitTag("friend-row-spot-role")
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
    }

    @Test fun c_skipMarksSeenPermanentlyWithoutNavigation() {
        app()
        waitTag("qizhi-spotlight-hole-step1")
        ui.onNodeWithTag("qizhi-spotlight-skip").performClick()
        waitGone("qizhi-spotlight", 5000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        assertEquals("home", vm.page)
        assertEquals(0, vm.tab)
        ui.activityRule.scenario.recreate()
        ui.waitUntil(15000) { runCatching { ViewModelProvider(ui.activity)[AppState::class.java].ready }.getOrDefault(false) }
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
    }

    @Test fun d_systemBackClosesSpotlightAndMarksSeen() {
        app()
        waitTag("qizhi-spotlight-hole-step1")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitGone("qizhi-spotlight", 5000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        assertEquals("home", vm.page)
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
    }

    @Test fun e_doneButtonAndEarlyQizhiEntryBothPersistSeen() {
        app()
        waitTag("qizhi-spotlight-hole-step1")
        // Direct entry to Qizhi during step 1 advances to step 3 (3 / 3 when ready), and leaving/dismissing persists seen.
        ui.runOnIdle { vm.open("qizhi-steward") }
        ui.waitUntil(12000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready")
        waitTag("qizhi-spotlight-hole-step3", 5000)
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("3 / 3")
        ui.runOnIdle { vm.home(); vm.tab = 0 }
        waitTag("roles-empty-chat")
        waitGone("qizhi-spotlight", 5000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
    }

    @Test fun g_doneButtonClosesStepTwoAndPersistsSeen() {
        app()
        waitTag("qizhi-spotlight-hole-step1")
        ui.onNodeWithTag("qizhi-spotlight-next").performClick()
        ui.waitUntil(10000) { vm.tab == 2 }
        waitTag("qizhi-spotlight-hole-step2")
        ui.onNodeWithTag("qizhi-spotlight-done").performClick()
        waitGone("qizhi-spotlight", 5000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        assertEquals("home", vm.page)
        assertEquals(2, vm.tab)
        ui.runOnIdle { vm.tab = 0 }
        waitTag("roles-empty-chat")
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
    }

    @Test fun f_updateNoticeComesFirstThenSpotlightAppearsAfterDismiss() {
        app()
        waitTag("update-notice")
        ui.waitForIdle()
        assertTrue("spotlight must not overlap the update notice", ui.onAllNodesWithTag("qizhi-spotlight").fetchSemanticsNodes().isEmpty())
        assertFalse(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        ui.onNodeWithTag("update-acknowledge").performClick()
        waitGone("update-notice", 10000)
        waitTag("qizhi-spotlight-hole-step1")
        ui.onNodeWithTag("qizhi-spotlight-step").assertTextEquals("1 / 4")
        assertFalse(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
        ui.onNodeWithTag("qizhi-spotlight-skip").performClick()
        waitGone("qizhi-spotlight", 5000)
        assertTrue(prefs.getBoolean(QizhiPreferences.KEY_SPOTLIGHT_SEEN, false))
    }
}
