package app.lianxu.independent

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class ToolboxBentoAndSamplesAndroidTest {
    @get:Rule(order = 0) val fixture = MockChatFixture({
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                TextChatResult.Success("ok")
        }
    })
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    @Before fun setup() {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000) { vm.ready }
    }

    @After fun restoreNightMode() {
        setNightMode(false)
    }

    private fun setNightMode(dark: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation()
        runCatching {
            inst.uiAutomation.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}").close()
        }
        Thread.sleep(700)
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        Thread.sleep(350)
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.getExternalFilesDir(null), "research-260-beta3").apply { mkdirs() }
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bmp.recycle()
        }
    }

    private fun findWebView(root: View?): WebView? {
        if (root == null) return null
        if (root is WebView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun evalJs(wv: WebView, js: String): String {
        val latch = CountDownLatch(1)
        var out = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            wv.evaluateJavascript(js) { res -> out = res.orEmpty(); latch.countDown() }
        }
        latch.await(4, TimeUnit.SECONDS)
        return out
    }

    private fun waitWebViewText(marker: String): WebView {
        var found: WebView? = null
        ui.waitUntil(12_000) {
            val wvs = mutableListOf<WebView>()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                for (v in WindowInspector.getGlobalWindowViews()) {
                    findWebView(v)?.let { wvs += it }
                }
            }
            found = wvs.firstOrNull { wv -> marker in evalJs(wv, "document.body ? document.body.innerText : ''") }
            found != null
        }
        return requireNotNull(found)
    }

    private fun installOfficial(
        installer: PluginInstaller,
        assetPath: String,
        displayName: String,
        sha256: String,
        riskAccepted: Boolean,
    ): InstalledPlugin {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        return ctx.assets.open(assetPath).use {
            val prev = installer.stageVerifiedAsset(it, displayName, sha256)
            installer.commitInstall(prev.stagingId, prev.digestSha256, riskAccepted = riskAccepted)
        }
    }

    @Test fun bentoToolboxAddSheetQuoteBookAnniversaryAndScreenshots() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = PluginStore.rootDir(ctx)
        val vault = PluginVault(ctx, vm.processing.store.databaseName)
        val reg = PluginRegistry(ProcessingRepository(vm.processing.store), root, vault)
        val installer = PluginInstaller(root, reg, vault)

        // 1. Install only daily-diary first so Add Sheet showcases both "已安装" and "安装".
        val diary = installOfficial(
            installer,
            OfficialPlugins.DAILY_DIARY_ASSET,
            OfficialPlugins.DAILY_DIARY_DISPLAY_NAME,
            OfficialPlugins.DAILY_DIARY_SHA256,
            riskAccepted = true,
        )
        runBlocking {
            reg.setRolePluginEnabled("seed-lin", diary.id, true)
            vm.processing.store.writableDatabase.let { db ->
                val updates = mapOf(
                    "diary_summary" to "\"共 3 篇 · 最近 01-01\"",
                )
                PluginStore.writeBatch(root, diary.id, "seed-lin", updates, 0L, { true }, summaryKey = "diary_summary")
                assertTrue(db.isOpen)
            }
        }
        ui.runOnIdle { vm.bumpPluginRevision(); vm.tab = 2; vm.open("home") }
        ui.onNodeWithTag("settings-toolbox").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("toolbox-add-button").fetchSemanticsNodes().isNotEmpty() }

        // Open Add Sheet with 1 installed + 2 uninstalled (light & dark).
        ui.onNodeWithTag("toolbox-add-button").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("toolbox-add-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("import-open-plugin").assertExists()
        ui.onNodeWithTag("add-external-tool").assertExists()
        ui.onNodeWithTag("open-plugin-dev-guide").assertExists()
        ui.onNodeWithTag("install-official-daily-diary").assertTextContains("已安装", substring = true)
        ui.onNodeWithTag("install-official-quote-book").assertTextContains("安装", substring = true)
        ui.onNodeWithTag("install-official-anniversary").assertTextContains("安装", substring = true)
        shot("03-toolbox-add-sheet-light.png")

        setNightMode(true)
        if (ui.onAllNodesWithTag("toolbox-add-sheet").fetchSemanticsNodes().isEmpty()) {
            ui.waitUntil(10_000) { runCatching { ui.onAllNodesWithTag("toolbox-add-button").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
            ui.onNodeWithTag("toolbox-add-button").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("toolbox-add-sheet").fetchSemanticsNodes().isNotEmpty() }
        }
        shot("04-toolbox-add-sheet-dark.png")
        setNightMode(false)
        if (ui.onAllNodesWithTag("toolbox-add-sheet").fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithText("关闭").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("toolbox-add-sheet").fetchSemanticsNodes().isEmpty() }
        }

        // 2. Install Quote Book + Anniversary Countdown (zero risk consent!), bind to seed-lin, capture Bento home.
        val quoteBook = installOfficial(
            installer,
            OfficialPlugins.QUOTE_BOOK_ASSET,
            OfficialPlugins.QUOTE_BOOK_DISPLAY_NAME,
            OfficialPlugins.QUOTE_BOOK_SHA256,
            riskAccepted = true,
        )
        val anniversary = installOfficial(
            installer,
            OfficialPlugins.ANNIVERSARY_ASSET,
            OfficialPlugins.ANNIVERSARY_DISPLAY_NAME,
            OfficialPlugins.ANNIVERSARY_SHA256,
            riskAccepted = false,
        )
        val seedMsgId: Long
        runBlocking {
            reg.setRolePluginEnabled("seed-lin", quoteBook.id, true)
            reg.setRolePluginEnabled("seed-lin", anniversary.id, true)
            val ledger = ChatLedger(vm.processing.store)
            val turn = ledger.begin("seed-lin", "今晚的风很温柔", "fixture")
            assertTrue(ledger.finish(turn.id, 1, "风温柔的时候，我就特别想坐在你旁边听你说废话。"))
            seedMsgId = turn.assistantMessageId ?: turn.userMessageId
            // Seed 1 existing quote & 2 anniversaries (including pinned 相识 & Feb 29 annual).
            val qUpdates = mapOf(
                "quotes_list" to """[{"id":"q1","text":"慢一点也没关系，我会一直在这里等你。","note":"睡前说的话","speaker":"林间","messageId":null,"created":1767268800000}]""",
                "quote_summary" to "\"共 1 句\"",
            )
            assertTrue(PluginStore.writeBatch(root, quoteBook.id, "seed-lin", qUpdates, 0L, { true }, summaryKey = "quote_summary") is PluginStore.WriteResult.Ok)
            val aUpdates = mapOf(
                "anniversary_items" to """[{"id":"a1","title":"相识","date":"2026-08-28","mode":"since","pinned":true,"updatedAt":1767268800000},{"id":"a2","title":"闰日之约","date":"2024-02-29","mode":"annual","pinned":false,"updatedAt":1767268800001}]""",
                "anniversary_summary" to "\"相识 128 天\"",
            )
            assertTrue(PluginStore.writeBatch(root, anniversary.id, "seed-lin", aUpdates, 0L, { true }, summaryKey = "anniversary_summary") is PluginStore.WriteResult.Ok)
        }
        ui.runOnIdle { vm.bumpPluginRevision() }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("open-plugin-card-${anniversary.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("已装扩展").assertExists()
        ui.onNodeWithText("3 项").assertExists()
        ui.onNodeWithText("内置能力").assertExists()
        ui.onNodeWithTag("tool-card-network").assertExists()
        shot("01-toolbox-bento-light.png")

        setNightMode(true)
        ui.waitUntil(10_000) { runCatching { ui.onAllNodesWithTag("open-plugin-card-${anniversary.id}").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
        shot("02-toolbox-bento-dark.png")
        setNightMode(false)

        // 3. Role detail page shows O(1) summaries for all 3 official plugins.
        ui.runOnIdle { vm.open("detail", "seed-lin") }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("role-plugin-slot-${quoteBook.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("role-plugin-slot-${quoteBook.id}").performScrollTo()
        ui.onNodeWithText("金句本").assertExists()
        ui.onNodeWithText("共 1 句").assertExists()
        ui.onNodeWithTag("role-plugin-slot-${anniversary.id}").performScrollTo()
        ui.onNodeWithText("纪念日").assertExists()
        ui.onNodeWithText("相识 128 天").assertExists()

        // 4. Open Quote Book sheet directly from roleDetail with messageId param (simulating messageMenu) -> save quote -> check screenshots.
        ui.runOnIdle { vm.open("toolbox-open-plugin", quoteBook.id) }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-detail-page").fetchSemanticsNodes().isNotEmpty() }
        // Test real messageMenu initialParams inside PluginUiContainer directly on chat screen!
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("风温柔的时候，我就特别想坐在你旁边听你说废话。").performTouchInput { longClick() }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-menu-plugin-${quoteBook.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-menu-plugin-${quoteBook.id}").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isNotEmpty() }
        val qWv = waitWebViewText("收藏这句话")
        shot("05-quote-book-sheet-light.png")
        // Save the captured quote inside Chromium WebView and confirm quote_summary updates to 共 2 句!
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            qWv.evaluateJavascript("document.getElementById('captureNote').value='特别心动'; document.getElementById('btnSaveCapture').click();", null)
        }
        ui.waitUntil(8_000) { "共 2 句" in evalJs(qWv, "document.body ? document.body.innerText : ''") }
        setNightMode(true)
        if (ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isEmpty()) {
            ui.waitUntil(10_000) { runCatching { ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
            ui.onNodeWithText("风温柔的时候，我就特别想坐在你旁边听你说废话。").performTouchInput { longClick() }
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-menu-plugin-${quoteBook.id}").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("chat-menu-plugin-${quoteBook.id}").performScrollTo().performClick()
        }
        waitWebViewText("特别心动")
        shot("06-quote-book-sheet-dark.png")
        setNightMode(false)
        if (ui.onAllNodesWithTag("plugin-chat-sheet-close").fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithTag("plugin-chat-sheet-close").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isEmpty() }
        }
        assertTrue(PluginStore.readSummary(root, quoteBook.id, "seed-lin")?.value?.toString()?.contains("共 2 句") == true)
        assertTrue(seedMsgId > 0L)

        // 5. Open Anniversary Countdown centered dialog from roleDetail -> capture light & dark.
        ui.runOnIdle { vm.bumpPluginRevision(); vm.open("detail", "seed-lin") }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("role-plugin-slot-${anniversary.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("role-plugin-slot-${anniversary.id}").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-ui-dialog").fetchSemanticsNodes().isNotEmpty() }
        waitWebViewText("闰日之约")
        shot("07-anniversary-dialog-light.png")

        setNightMode(true)
        if (ui.onAllNodesWithTag("plugin-ui-dialog").fetchSemanticsNodes().isEmpty()) {
            ui.waitUntil(10_000) { runCatching { ui.onAllNodesWithTag("role-plugin-slot-${anniversary.id}").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
            ui.onNodeWithTag("role-plugin-slot-${anniversary.id}").performScrollTo().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-ui-dialog").fetchSemanticsNodes().isNotEmpty() }
        }
        waitWebViewText("闰日之约")
        shot("08-anniversary-dialog-dark.png")
        setNightMode(false)
    }

    @Test fun anniversaryLeapYearMathInRealWebView() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val zipBytes = ctx.assets.open(OfficialPlugins.ANNIVERSARY_ASSET).use { it.readBytes() }
        var js = ""
        ZipInputStream(zipBytes.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                if (e.name == "scripts/anniversary.js") js = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        val html = """
            <!doctype html><html><body>
            <script>$js</script>
            <script>
              var H = window.__AnniversaryHelpers;
              var leapNonLeap = H.computeStatus({ date: "2024-02-29", mode: "annual" }, "2027-01-02");
              var leapOnDay = H.computeStatus({ date: "2024-02-29", mode: "annual" }, "2027-02-28");
              var leapNext = H.computeStatus({ date: "2024-02-29", mode: "annual" }, "2027-03-01");
              var since128 = H.computeStatus({ date: "2026-08-28", mode: "since" }, "2027-01-02");
              window.__annRes = JSON.stringify({
                ok: leapNonLeap.nextDate === "2027-02-28" && leapNonLeap.days === 57 &&
                    leapOnDay.days === 0 && leapOnDay.label === "就是今天" &&
                    leapNext.nextDate === "2028-02-29" && leapNext.days === 365 &&
                    since128.label === "第 128 天",
                leapNonLeap: leapNonLeap, leapOnDay: leapOnDay, leapNext: leapNext, since128: since128
              });
            </script>
            </body></html>
        """.trimIndent()
        var wv: WebView? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                wv = WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    loadDataWithBaseURL("https://example.invalid/", html, "text/html", "UTF-8", null)
                }
            }
            val webView = requireNotNull(wv)
            ui.waitUntil(8_000) {
                val r = evalJs(webView, "window.__annRes || ''")
                r.isNotEmpty() && r != "null" && r != "\"\""
            }
            val decoded = JsonParser.parseString(evalJs(webView, "window.__annRes")).asString
            val obj = JsonParser.parseString(decoded).asJsonObject
            assertTrue("Leap-year math failed: $decoded", obj["ok"].asBoolean)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                wv?.destroy()
                wv = null
            }
        }
    }
}
