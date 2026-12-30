package app.lianxu.independent

import android.app.UiModeManager
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant

@SdkSuppress(minSdkVersion = 31)
class KeepsakeThoughtsScreenshotTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val role = "seed-lin"
    private val pinnedNow = Instant.parse("2026-12-30T14:00:00Z").toEpochMilli() // 2026-12-30 22:00 CST

    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun capture(filename: String) {
        ui.waitForIdle()
        android.os.SystemClock.sleep(450)
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            assertEquals(1080, bmp.width)
            assertEquals(2400, bmp.height)
            val dir = File(inst.targetContext.getExternalFilesDir(null), "research-250-beta3").apply { mkdirs() }
            File(dir, filename).outputStream().use { assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun seedData(vm: AppState) {
        val day = InnerEvents.DAY
        val store = vm.processing.store
        val ledger = ChatLedger(store)
        suspend fun seedTurn(text: String, reply: String, at: Long): InnerEvidence {
            val turn = ledger.begin(role, text, "fake")
            check(ledger.finish(turn.id, 1, reply))
            store.writableDatabase.execSQL("UPDATE messages SET created=? WHERE id=?", arrayOf<Any>(at, turn.userMessageId))
            return InnerEvidence(SourceRef(role, turn.userMessageId, 1), RelationshipBackup.hash(text))
        }
        val eRain1 = seedTurn("今晚下雨开车看路有点吃力", "慢点开，到家告诉我", pinnedNow - 3 * 3600_000L)
        val eRain2 = seedTurn("雨更大了，等红灯呢", "别急，平安到家报一声", pinnedNow - 2 * 3600_000L)
        val eHotpot = seedTurn("周末去吃新开的火锅吧", "好呀，算我一个", pinnedNow - day - 3600_000L)
        val eKey = seedTurn("最近有点想换个新键盘", "想挑什么轴体", pinnedNow - 4 * 3600_000L)
        val eFever1 = seedTurn("明天醒来量完体温报给你", "嗯，记得喝温水", pinnedNow - 24 * 3600_000L - 3600_000L)
        val eFever2 = seedTurn("烧退了，36.5 度", "太好了，放心了", pinnedNow - 2 * 3600_000L)
        val eMom = seedTurn("聊到半夜还在互相斗嘴", "就爱逗你", pinnedNow - 2 * day)
        val eFade = seedTurn("这周连续加班太累了", "午休记得趴一会儿", pinnedNow - 16 * day)
        val eNov = seedTurn("搞定了，帧率稳得很", "折腾得值", pinnedNow - 36 * day)
        val eOct = seedTurn("认真聊起平时作息和偏好", "我记下啦", pinnedNow - 62 * day)

        vm.processing.tx { db ->
            InnerEvents.insert(db, role, InnerEvent("atmo-1", "sa", 0, "atmosphere", null, "set", null, null, "model", "CALM", "看他忙完还惦记着陪我聊会儿，心里又软又踏实，想顺着他的节奏慢慢陪着。", pinnedNow - 20 * 60_000L, pinnedNow, listOf(eRain2)))
            InnerEvents.insert(db, role, InnerEvent("rain-1", "sr1", 1, "thought", "care", "create", null, null, "model", null, "今晚下雨他开车回家看路吃力，等他平安到家报一声", pinnedNow - 3 * 3600_000L, pinnedNow, listOf(eRain1)))
            InnerEvents.insert(db, role, InnerEvent("rain-2", "sr2", 1, "thought", "care", "update", "rain-1", "rain-1", "model", null, "今晚下雨他开车回家看路吃力，等他平安到家报一声", pinnedNow - 2 * 3600_000L, pinnedNow, listOf(eRain2)))
            InnerEvents.insert(db, role, InnerEvent("hotpot-1", "sh", 1, "thought", "promise", "create", null, null, "model", null, "约好了周末一起去吃那家新开的火锅", pinnedNow - day - 3600_000L, pinnedNow, listOf(eHotpot)))
            InnerEvents.insert(db, role, InnerEvent("key-1", "sk", 1, "thought", "spark", "create", null, null, "model", null, "他今天提到最近有点想换个新键盘", pinnedNow - 4 * 3600_000L, pinnedNow, listOf(eKey)))

            InnerEvents.insert(db, role, InnerEvent("fev-1", "sf1", 1, "thought", "care", "create", null, null, "model", null, "一直惦记他这几天发烧有没有退干净，早上醒来记不记得量体温", pinnedNow - 25 * 3600_000L, pinnedNow, listOf(eFever1)))
            InnerEvents.insert(db, role, InnerEvent("fev-2", "sf2", 1, "thought", "care", "settle", "fev-1", "fev-1", "model", null, "一直惦记他这几天发烧有没有退干净，早上醒来记不记得量体温", pinnedNow - 2 * 3600_000L, pinnedNow, listOf(eFever2)))
            InnerEvents.insert(db, role, InnerEvent("mom-1", "sm", 3, "moment", null, "set", null, null, "model", null, "聊到半夜还在互相斗嘴，隔着屏幕都觉得心里暖烘烘的", pinnedNow - 2 * day, pinnedNow, listOf(eMom)))
            InnerEvents.insert(db, role, InnerEvent("fade-1", "sfd", 1, "thought", "care", "create", null, null, "model", null, "担心他那周连续加班太累，想提醒他午休趴一会儿", pinnedNow - 16 * day, pinnedNow, listOf(eFade)))

            InnerEvents.insert(db, role, InnerEvent("nov-1", "sn", 3, "moment", null, "set", null, null, "model", null, "第一次听他认真分享折腾软件的想法，觉得他眼里有光", pinnedNow - 36 * day, pinnedNow, listOf(eNov)))
            InnerEvents.insert(db, role, InnerEvent("oct-1", "so", 3, "moment", null, "set", null, null, "model", null, "刚认识不久，他认真跟我讲起自己平时作息和偏好的样子", pinnedNow - 62 * day, pinnedNow, listOf(eOct)))
        }
        vm.refreshProcessing()
    }

    @Test fun lightMoodAndKeepsakeThoughtsAndInteractions() = runWithTheme(dark = false, verifyInteractions = true)

    @Test fun darkMoodAndKeepsakeThoughts() = runWithTheme(dark = true, verifyInteractions = false)

    private fun runWithTheme(dark: Boolean, verifyInteractions: Boolean) {
        val originalClock = AppServices.companionClock
        val mode = ui.activity.getSystemService(UiModeManager::class.java)
        val originalNight = ui.activity.resources.configuration.isNightModeActive
        AppServices.companionClock = { pinnedNow }
        try {
            mode.setApplicationNightMode(if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
            ui.waitUntil(10000) { ui.activity.resources.configuration.isNightModeActive == dark }
            lateinit var vm: AppState
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15000) { vm.ready }
            runBlocking { seedData(vm) }

            val suffix = if (dark) "dark" else "light"
            val moodFile = if (dark) "02-mood-dark.png" else "01-mood-light.png"
            val keepsakeFile = if (dark) "04-keepsake-thoughts-dark.png" else "03-keepsake-thoughts-light.png"
            val scrolledFile = if (dark) "06-keepsake-thoughts-scrolled-dark.png" else "05-keepsake-thoughts-scrolled-light.png"

            ui.runOnIdle { vm.open("role-relationship", role) }
            ui.waitUntil(10000) { ui.onAllNodesWithText("反复惦记", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("此刻").assertIsDisplayed()
            ui.onNodeWithText("3 件").assertIsDisplayed()
            ui.onNodeWithText("留痕").assertDoesNotExist()
            ui.onNodeWithText("这些感受来自相处中的点滴，只供她参考").assertDoesNotExist()
            capture(moodFile)

            ui.runOnIdle { vm.open("role-keepsake", role) }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("keepsake-tab-thoughts").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("keepsake-tab-thoughts").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithText("2026年 12月").fetchSemanticsNodes().isNotEmpty() }
            capture(keepsakeFile)

            ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-month-2026-10"))
            capture(scrolledFile)

            if (verifyInteractions) {
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-filter-faded"))
                ui.onNodeWithTag("keepsake-filter-faded").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithTag("keepsake-thought-fade-1").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag("keepsake-thought-mom-1").assertDoesNotExist()
                ui.onNodeWithTag("keepsake-filter-all").performClick()
                ui.waitForIdle()
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thought-mom-1"))
                ui.onNodeWithTag("keepsake-thought-mom-1").assertIsDisplayed()

                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thoughts-search"))
                ui.onNodeWithTag("keepsake-thoughts-search").performClick()
                ui.onNodeWithTag("keepsake-thoughts-search-input").performTextInput("作息")
                ui.waitUntil(5000) {
                    runCatching { ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thought-oct-1")); true }.getOrDefault(false)
                }
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thoughts-search"))
                ui.onNodeWithTag("keepsake-thoughts-search").performClick()

                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thoughts-search"))
                ui.onNodeWithTag("keepsake-thoughts-search").performClick()
                ui.onNodeWithTag("keepsake-thoughts-search-input").performTextInput("不存在的词")
                ui.waitUntil(5000) {
                    runCatching { ui.onNode(hasScrollAction()).performScrollToNode(hasText("没有找到匹配的心事")); true }.getOrDefault(false)
                }
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-tab-timeline"))
                ui.onNodeWithTag("keepsake-tab-timeline").performClick()
                ui.waitForIdle()
                ui.onNodeWithTag("keepsake-tab-thoughts").performClick()
                ui.waitForIdle()
                ui.onNodeWithTag("keepsake-thoughts-search-input").assertDoesNotExist()
                ui.onNodeWithText("没有找到匹配的心事").assertDoesNotExist()
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thought-mom-1"))
                ui.onNodeWithTag("keepsake-thought-mom-1").assertIsDisplayed()

                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thought-fade-1"))
                ui.onNodeWithTag("keepsake-thought-fade-1").performClick()
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thought-correct-fade-1"))
                ui.onNodeWithTag("keepsake-thought-correct-fade-1").performClick()
                ui.waitUntil(5000) { runBlocking { vm.companion.diary(role).traces.none { it.event.id == "fade-1" } } }

                ui.onNodeWithTag("keepsake-thought-nov-1").assertDoesNotExist()
                ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-month-2026-11"))
                ui.onNodeWithTag("keepsake-month-2026-11").performClick()
                ui.waitUntil(5000) {
                    runCatching { ui.onNode(hasScrollAction()).performScrollToNode(hasTestTag("keepsake-thought-nov-1")); true }.getOrDefault(false)
                }

                ui.onNodeWithContentDescription("返回").performClick()
                ui.waitUntil(5000) { vm.page == "detail" }
            }
            check(suffix.isNotEmpty())
        } finally {
            AppServices.companionClock = originalClock
            mode.setApplicationNightMode(if (originalNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
        }
    }
}
