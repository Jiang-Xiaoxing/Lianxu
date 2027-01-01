package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** 聊天「工具」下次联系卡片、角色资料页「主动联系」行与 role-companion 原路返回栈。 */
class NextContactSummaryUiTest {
    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)
    private val fixedNow = today.atTime(19, 24).atZone(zone).toInstant().toEpochMilli()
    private val originalClock = AppServices.companionClock
    private val role = "seed-lin"
    private lateinit var vm: AppState

    private fun at(daysOffset: Long, hour: Int, minute: Int): Long =
        today.plusDays(daysOffset).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun waitTag(tag: String, timeout: Long = 10_000) =
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun waitGone(tag: String, timeout: Long = 10_000) =
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(450)
        inst.uiAutomation.waitForIdle(250, 4000)
        val folder = File(inst.targetContext.getExternalFilesDir(null), "next-contact-shots")
        check(folder.mkdirs() || folder.isDirectory)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(folder, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun clearSchedules() {
        runBlocking {
            vm.processing.tx { db ->
                db.execSQL("DELETE FROM companion_opportunities WHERE role=?", arrayOf(role))
                db.execSQL("UPDATE companion_state SET next_due=0 WHERE role=?", arrayOf(role))
            }
        }
    }

    @Before fun setup() {
        AppServices.companionClock = { fixedNow }
        ui.runOnIdle { vm = ViewModelProvider(ui.activity)[AppState::class.java] }
        ui.waitUntil(20_000) { vm.ready }
    }

    @After fun restore() {
        AppServices.companionClock = originalClock
        runBlocking { vm.companion.setPolicy(role, false, "test") }
    }

    @Test fun chatToolsNextContactCardStatesAndReturnToChat() {
        runBlocking { vm.companion.setPolicy(role, false, "test") }
        ui.runOnIdle { vm.open("chat", role) }
        waitTag("chat-tools", 20_000)
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("chat-tools-panel")
        ui.onNodeWithTag("quick-role-contact").assertExists()
        ui.onNodeWithTag("chat-tools-next-contact").assertDoesNotExist()

        // 开启主动联系后立即出现空态卡片（等待下一次聊天）
        ui.onNodeWithTag("quick-role-contact").performClick()
        waitTag("chat-tools-next-contact")
        ui.onNodeWithText("下次联系").assertIsDisplayed()
        ui.onNodeWithText("等待下一次聊天").assertIsDisplayed()
        ui.onNodeWithText("聊完后会自动安排唤醒，或聊天里直接约时间").assertIsDisplayed()
        assertTrue(ui.onAllNodesWithText("共 ", substring = true).fetchSemanticsNodes().isEmpty())

        // 状态 B：仅沉默自动唤醒
        clearSchedules()
        runBlocking {
            vm.processing.tx { db ->
                db.execSQL("UPDATE companion_state SET next_due=? WHERE role=?", arrayOf<Any>(at(0, 22, 40), role))
            }
            vm.refreshProcessing()
        }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("约 今天 22:40").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("自动唤醒").assertIsDisplayed()
        ui.onNodeWithText("聊完沉默 2～4 小时后自然想起你").assertIsDisplayed()

        // 状态 A：有具体预约（2 条，展示更早的必发定约，不加「」括号）
        runBlocking {
            vm.processing.tx { db ->
                ContactSchedule.add(
                    db, role, "say", at(0, 21, 30),
                    "晚上九点半叫你，提醒别写代码写忘了",
                    ContactSchedule.allocate(db, role),
                )
                ContactSchedule.add(
                    db, role, "followup", at(1, 9, 0),
                    "问问昨晚任务收尾顺不顺利",
                )
            }
            vm.refreshProcessing()
        }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("今天 21:30").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("必发").assertIsDisplayed()
        ui.onNodeWithText("共 2 条").assertIsDisplayed()
        ui.onNodeWithText("晚上九点半叫你，提醒别写代码写忘了").assertIsDisplayed()
        assertTrue(ui.onAllNodesWithText("「晚上九点半叫你", substring = true).fetchSemanticsNodes().isEmpty())
        shot("chat-tools-next-contact")

        // 点击卡片收起面板并直达 role-companion，顶部返回回到原聊天
        ui.onNodeWithTag("chat-tools-next-contact").performClick()
        ui.waitUntil(8_000) { vm.page == "role-companion" && vm.activeId == role }
        waitGone("chat-tools-panel")
        waitTag("companion-page")
        ui.runOnIdle { vm.open("role-companion", role) }
        ui.waitForIdle()
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "chat" && vm.activeId == role }
        waitTag("chat-tools")

        // 再从卡片进入，系统返回键也原路回到原聊天
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("chat-tools-next-contact")
        ui.onNodeWithTag("chat-tools-next-contact").performClick()
        ui.waitUntil(8_000) { vm.page == "role-companion" && vm.activeId == role }
        waitTag("companion-page")
        inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitUntil(8_000) { vm.page == "chat" && vm.activeId == role }
        waitTag("chat-tools")

        // 切回关闭后卡片立即隐藏
        ui.onNodeWithTag("chat-tools").performClick()
        waitTag("chat-tools-next-contact")
        ui.onNodeWithTag("quick-role-contact").performClick()
        waitGone("chat-tools-next-contact")
    }

    @Test fun roleDetailContactRowAndReturnStackPreserveDetailReturn() {
        // 1) 从首页进资料页 -> 未开启态 -> 主动联系 -> 返回资料页 -> 返回首页
        runBlocking { vm.companion.setPolicy(role, false, "test") }
        ui.runOnIdle { vm.home(); vm.open("detail", role) }
        waitTag("role-companion-open")
        ui.onNodeWithTag("role-companion-open").performScrollTo()
        ui.onNodeWithText("主动联系").assertIsDisplayed()
        ui.onAllNodesWithText("她想你时会自己找你").assertCountEquals(0)
        ui.onNodeWithText("未开启").assertIsDisplayed()
        ui.onNodeWithTag("role-companion-open").performClick()
        ui.waitUntil(8_000) { vm.page == "role-companion" && vm.activeId == role }
        waitTag("companion-page")
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "detail" && vm.activeId == role }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "home" }

        // 2) 从聊天进资料页 -> 已开启含 2 条预约 -> 截 1080x2400 实屏 -> 主动联系（含同页重入）-> 返回资料页 -> 返回聊天
        runBlocking {
            vm.companion.setPolicy(role, true, "test")
            vm.processing.tx { db ->
                db.execSQL("DELETE FROM companion_opportunities WHERE role=?", arrayOf(role))
                db.execSQL("UPDATE companion_state SET next_due=? WHERE role=?", arrayOf<Any>(at(0, 22, 40), role))
                ContactSchedule.add(
                    db, role, "say", at(0, 21, 30),
                    "晚上九点半叫你，提醒别写代码写忘了",
                    ContactSchedule.allocate(db, role),
                )
                ContactSchedule.add(
                    db, role, "followup", at(1, 9, 0),
                    "问问昨晚任务收尾顺不顺利",
                )
            }
            vm.refreshProcessing()
        }
        ui.runOnIdle { vm.open("chat", role) }
        waitTag("chat-role-detail", 20_000)
        ui.onNodeWithTag("chat-role-detail").performClick()
        ui.waitUntil(8_000) { vm.page == "detail" && vm.activeId == role }
        waitTag("role-companion-open")
        ui.onNodeWithTag("role-companion-open").performScrollTo()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("今天 21:30").fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithText("必发预约，共 2 条待发").assertCountEquals(0)
        ui.onNodeWithText("今天 21:30").assertIsDisplayed()
        shot("role-detail-contact-row")

        ui.onNodeWithTag("role-companion-open").performClick()
        ui.waitUntil(8_000) { vm.page == "role-companion" && vm.activeId == role }
        waitTag("companion-page")
        ui.runOnIdle { vm.open("role-companion", role) }
        ui.waitForIdle()
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "detail" && vm.activeId == role }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "chat" && vm.activeId == role }

        // 3) 从扩展包主动联系列表进 role-companion -> 返回仍回扩展包列表
        ui.runOnIdle { vm.open("toolbox-contact") }
        waitTag("toolbox-contact-$role")
        ui.onNodeWithTag("toolbox-contact-$role").performScrollTo().performClick()
        ui.waitUntil(8_000) { vm.page == "role-companion" && vm.activeId == role }
        waitTag("companion-page")
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000) { vm.page == "toolbox-contact" }
    }
}
