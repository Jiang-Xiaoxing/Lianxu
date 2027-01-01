package app.lianxu.independent

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class V252AndroidTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-252").apply { mkdirs() }
    private val role = "seed-lin"
    private val originalClock = AppServices.companionClock
    private val zone = ZoneId.systemDefault()
    private val fixedToday = LocalDate.of(2026, 5, 12)

    @get:Rule(order = 0) val fixture = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    @Before fun setup() {
        AppServices.companionClock = { fixedToday.atTime(19, 30).atZone(zone).toInstant().toEpochMilli() }
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20_000L) { vm.ready }
    }

    @After fun teardown() {
        AppServices.companionClock = originalClock
        setNightMode(false)
    }

    private fun setNightMode(dark: Boolean) {
        runCatching {
            inst.uiAutomation.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}").close()
        }
        SystemClock.sleep(500)
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(450)
        inst.uiAutomation.waitForIdle(300, 3000)
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, name).outputStream().use {
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 10_000L, useUnmergedTree: Boolean = false) {
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun selectBirthday(year: Int?, month: Int, day: Int) {
        if (year != null) {
            ui.onNodeWithTag("birthday-mode-full").performClick()
            ui.onNodeWithTag("birthday-picker-year").performScrollToIndex((year - ProfileBirthday.MIN_YEAR).coerceAtLeast(0))
            waitTag("birthday-year-$year")
            ui.onNodeWithTag("birthday-year-$year").performClick()
        } else {
            ui.onNodeWithTag("birthday-mode-md").performClick()
        }
        ui.onNodeWithTag("birthday-picker-month").performScrollToIndex(month - 1)
        waitTag("birthday-month-$month")
        ui.onNodeWithTag("birthday-month-$month").performClick()
        ui.onNodeWithTag("birthday-picker-day").performScrollToIndex(day - 1)
        waitTag("birthday-day-$day")
        ui.onNodeWithTag("birthday-day-$day").performClick()
    }

    @Test fun item1_ghostFailedTurnAndLegacySupersededDisappearAfterNewMessageWhileLatestStoppedKept() = runBlocking {
        val store = vm.processing.store
        val ledger = ChatLedger(store)

        // 1) Pre-existing historical SUPERSEDED turn with old receipt must NOT render once a newer turn exists.
        val tLegacy = ledger.begin(role, "历史残影测试", "fixture")
        ChatToolJournal.put(
            store.writableDatabase, tLegacy.id,
            ChatToolActivity("leg-w", 1, "没记住", "failed", detail = "格式不对", kind = ChatToolActivity.WRITE, tool = "agent_memory_update"),
        )
        store.writableDatabase.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?", arrayOf(tLegacy.id))

        // 2) Failed turn with failed receipt visible while it is the latest turn.
        val tFail = ledger.begin(role, "失败轮次测试", "fixture")
        ChatToolJournal.put(
            store.writableDatabase, tFail.id,
            ChatToolActivity("fail-w", 1, "没记住", "failed", detail = "网络失败", kind = ChatToolActivity.WRITE, tool = "agent_memory_update"),
        )
        assertTrue(ledger.fail(tFail.id, tFail.attempt, ChatFailure.NETWORK))

        vm.refreshChat()
        ui.runOnIdle { vm.open("chat", role) }
        waitTag("turn-receipt-${tFail.id}", 15_000L)
        ui.onAllNodesWithTag("turn-receipt-${tLegacy.id}").assertCountEquals(0)

        // 3) Send a new message -> failed turn becomes SUPERSEDED, journal is deleted, ghost receipt disappears.
        val tNew = ledger.begin(role, "发一条新消息", "fixture")
        assertTrue(ledger.finish(tNew.id, tNew.attempt, "收到啦。"))
        val journalLeft = store.readableDatabase.rawQuery(
            "SELECT value FROM preferences WHERE key=?", arrayOf(ChatToolJournal.key(tFail.id)),
        ).use { it.moveToFirst() }
        assertFalse("failed turn journal must be deleted on new user message", journalLeft)
        vm.refreshChat()
        ui.waitUntil(10_000L) {
            ui.onAllNodesWithTag("turn-receipt-${tFail.id}").fetchSemanticsNodes().isEmpty()
        }
        ui.onAllNodesWithTag("turn-receipt-${tLegacy.id}").assertCountEquals(0)

        // 4) Just-stopped latest SUPERSEDED turn STILL keeps its receipt.
        val tStopped = ledger.begin(role, "刚停止的轮次", "fixture")
        ChatToolJournal.put(
            store.writableDatabase, tStopped.id,
            ChatToolActivity("stop-p", 1, "已查阅技能", "success", detail = "水彩指南", kind = ChatToolActivity.READ, tool = PluginHopDispatcher.READ_SKILL_TOOL),
        )
        store.writableDatabase.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?", arrayOf(tStopped.id))
        vm.refreshChat()
        waitTag("turn-receipt-${tStopped.id}", 10_000L)
        Unit
    }

    @Test fun item3_profileBirthdayAutoSaveRotateMonthDayClearAndScreenshots() = runBlocking {
        val store = vm.processing.store
        ui.runOnIdle { vm.tab = 3 }
        waitTag("persona-birthday")
        ui.onNodeWithText("未设置").assertIsDisplayed()

        // Open centered birthday dialog, choose 2006-05-12, capture 03/04 dialog screenshots.
        ui.onNodeWithTag("persona-birthday").performClick()
        waitTag("birthday-dialog")
        selectBirthday(2006, 5, 12)
        ui.waitUntil(5_000L) {
            ui.onAllNodesWithTag("birthday-dialog-age").fetchSemanticsNodes().isNotEmpty()
        }
        setNightMode(false)
        shot("03-birthday-dialog-light.png")
        setNightMode(true)
        if (ui.onAllNodesWithTag("birthday-dialog").fetchSemanticsNodes().isEmpty()) {
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15_000L) { vm.ready }
            ui.runOnIdle { vm.tab = 3 }
            waitTag("persona-birthday")
            ui.onNodeWithTag("persona-birthday").performClick()
            waitTag("birthday-dialog")
            selectBirthday(2006, 5, 12)
        }
        waitTag("birthday-dialog")
        shot("04-birthday-dialog-dark.png")
        setNightMode(false)
        if (ui.onAllNodesWithTag("birthday-dialog").fetchSemanticsNodes().isEmpty()) {
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15_000L) { vm.ready }
            ui.runOnIdle { vm.tab = 3 }
            waitTag("persona-birthday")
            ui.onNodeWithTag("persona-birthday").performClick()
            waitTag("birthday-dialog")
            selectBirthday(2006, 5, 12)
        }
        waitTag("birthday-dialog-confirm")
        ui.onNodeWithTag("birthday-dialog-confirm").performClick()
        ui.waitUntil(5_000L) { ui.onAllNodesWithTag("birthday-dialog").fetchSemanticsNodes().isEmpty() }

        // Wait for 450ms autosave and verify light/dark profile screenshots 01/02.
        ui.waitUntil(8_000L) {
            runBlocking { UserPersona.decode(store.preference(UserPersona.KEY, "")).birthday == "2006-05-12" }
        }
        waitTag("persona-birthday-age", useUnmergedTree = true)
        shot("01-profile-birthday-light.png")
        setNightMode(true)
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000L) { vm.ready }
        ui.runOnIdle { vm.tab = 3 }
        waitTag("persona-birthday")
        shot("02-profile-birthday-dark.png")
        setNightMode(false)

        // Activity recreate preserves saved birthday.
        ui.activityRule.scenario.recreate()
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000L) { vm.ready }
        ui.runOnIdle { vm.tab = 3 }
        waitTag("persona-birthday")
        ui.onNodeWithText("2006 年 5 月 12 日").assertIsDisplayed()
        waitTag("persona-birthday-age", useUnmergedTree = true)

        // Switch to month-day only (02-29), confirm no age pill and saved.
        ui.onNodeWithTag("persona-birthday").performClick()
        waitTag("birthday-dialog")
        selectBirthday(null, 2, 29)
        ui.onAllNodesWithTag("birthday-dialog-age").assertCountEquals(0)
        ui.onNodeWithTag("birthday-dialog-confirm").performClick()
        ui.waitUntil(8_000L) {
            runBlocking { UserPersona.decode(store.preference(UserPersona.KEY, "")).birthday == "02-29" }
        }
        ui.onAllNodesWithTag("persona-birthday-age", useUnmergedTree = true).assertCountEquals(0)
        ui.onNodeWithText("2 月 29 日").assertIsDisplayed()

        // Clear birthday and confirm empty persisted.
        ui.onNodeWithTag("persona-birthday").performClick()
        waitTag("birthday-dialog-clear")
        ui.onNodeWithTag("birthday-dialog-clear").performClick()
        ui.waitUntil(8_000L) {
            runBlocking { UserPersona.decode(store.preference(UserPersona.KEY, "")).birthday == "" }
        }
        ui.onNodeWithText("未设置").assertIsDisplayed()
        Unit
    }

    @Test fun item3_roleBirthdaySaveColdRestartBackupRoundTripAndScreenshots() = runBlocking {
        val store = vm.processing.store
        ui.runOnIdle { vm.open("role-prompts", role) }
        waitTag("role-birthday")

        ui.onNodeWithTag("role-birthday").performClick()
        waitTag("birthday-dialog")
        selectBirthday(2001, 5, 12)
        ui.onNodeWithTag("birthday-dialog-confirm").performClick()
        ui.waitUntil(5_000L) { ui.onAllNodesWithTag("birthday-dialog").fetchSemanticsNodes().isEmpty() }
        waitTag("role-birthday-age", useUnmergedTree = true)
        setNightMode(false)
        shot("05-role-birthday-light.png")
        setNightMode(true)
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000L) { vm.ready }
        if (ui.onAllNodesWithTag("role-birthday").fetchSemanticsNodes().isEmpty()) {
            ui.runOnIdle { vm.open("role-prompts", role) }
            waitTag("role-birthday")
            ui.onNodeWithTag("role-birthday").performClick()
            waitTag("birthday-dialog")
            selectBirthday(2001, 5, 12)
            ui.onNodeWithTag("birthday-dialog-confirm").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("birthday-dialog").fetchSemanticsNodes().isEmpty() }
        }
        waitTag("role-birthday-age", useUnmergedTree = true)
        shot("06-role-birthday-dark.png")
        setNightMode(false)

        // Save role prompts.
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000L) { vm.ready }
        waitTag("role-birthday")
        ui.onNodeWithText("保存").performClick()
        ui.waitUntil(10_000L) { runBlocking { vm.rolePrompts(role).birthday == "2001-05-12" } }

        // Cold restart check.
        ui.activityRule.scenario.recreate()
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000L) { vm.ready }
        assertEquals("2001-05-12", vm.rolePrompts(role).birthday)

        // Whole-backup and single-role archive roundtrip preserve birthday cleanly.
        val ns = "v252-bday-${System.nanoTime()}"
        val backup = BackupRepository(store, ModelVault(context, ns))
        val wholeBytes = backup.export().use { exported ->
            ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
        }
        val restoreDb = "v252-restore-${System.nanoTime()}.db"
        try {
            Store(context, restoreDb).use { target ->
                val importer = BackupRepository(target, ModelVault(context, "$ns-r"))
                BackupArchive.read(wholeBytes.inputStream()).use { pack ->
                    val added = importer.commit(importer.preview(pack, "ADD"))
                    val found = added.map { id ->
                        RolePromptStore.decode(target.preference(RolePromptStore.key(id), "")).birthday
                    }
                    assertTrue("restored backup must contain 2001-05-12: $found", "2001-05-12" in found)
                }
            }
            val roleArchive = RoleArchiveRepository(store).export(role, records = false)
            assertEquals("2001-05-12", roleArchive["prompts"].asJsonObject["birthday"].asString)
        } finally {
            context.deleteDatabase(restoreDb)
        }
        Unit
    }

    @Test fun item3_profileBirthdayAndIntroFlushOnExitAndRestore() = runBlocking {
        val store = vm.processing.store
        val introText = "刚选完生日就立刻离开页面"
        ui.runOnIdle { vm.tab = 3 }
        waitTag("persona-birthday")

        ui.onNodeWithTag("persona-birthday").performClick()
        waitTag("birthday-dialog")
        selectBirthday(2006, 5, 12)
        ui.onNodeWithTag("birthday-dialog-confirm").performClick()
        ui.waitUntil(5_000L) { ui.onAllNodesWithTag("birthday-dialog").fetchSemanticsNodes().isEmpty() }

        // Immediately edit intro and switch away before the 450ms debounce fires to trigger DisposableEffect flush.
        ui.onNodeWithTag("persona-introduction").performTextReplacement(introText)
        ui.runOnIdle { vm.tab = 0 }
        ui.waitUntil(8_000L) {
            runBlocking {
                val saved = UserPersona.decode(store.preference(UserPersona.KEY, ""))
                saved.birthday == "2006-05-12" && saved.introduction == introText
            }
        }

        // Recreate activity and confirm both birthday and intro survive.
        ui.activityRule.scenario.recreate()
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000L) { vm.ready }
        ui.runOnIdle { vm.tab = 3 }
        waitTag("persona-birthday")
        ui.onNodeWithText("2006 年 5 月 12 日").assertIsDisplayed()
        ui.onNodeWithText(introText).assertIsDisplayed()
        waitTag("persona-birthday-age", useUnmergedTree = true)
        Unit
    }
}
