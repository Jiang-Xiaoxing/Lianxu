package app.lianxu.independent

import android.content.ActivityNotFoundException
import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TestName
import java.io.File
import java.io.IOException

/** The emulator exercises the installed UI with an injected release source. */
class UpdateCheckUiTest {
    @get:Rule(order = 0) val testName = TestName()
    @get:Rule(order = 1) val fixture = MockChatFixture()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val dark = InstrumentationRegistry.getArguments().getString("updateTheme") == "dark"
    private val theme get() = if (dark) "dark" else "light"
    private val installed get() = InstalledBuild.read(context)
    private val directDownloadUrl = "https://lianxu.jiangxiaoxing.win/Lianxu-99.0.0.apk"
    private val release get() = ReleaseManifest(
        installed.versionCode + 2, "1.0.9",
        listOf(
            "聊天支持自定义表情包，也可以调节回复前的等待时间。",
            "长按消息可以朗读原话，聊天界面会提示新消息和未读数量。",
            "完整本地备份支持流式读写，聊天记录与记忆可以一起迁移。"
        ),
        "https://github.com/Jiang-Xiaoxing/Lianxu/releases/latest"
    )
    @Volatile private var online = true
    private lateinit var app: AppState
    private val prefs get() = context.getSharedPreferences("release-check-" + fixture.database, Context.MODE_PRIVATE)

    @get:Rule(order = 2) val feed = object : ExternalResource() {
        private lateinit var previous: suspend () -> ReleaseManifest

        override fun before() {
            val method = testName.methodName
            online = method != "offlineRowRetriesAndRecovers"
            if (method == "localNoticeTakesPriority") {
                Store(context, fixture.database).use { store ->
                    runBlocking { store.savePreference(LocalUpdateReceipt.KEY, "") }
                }
            }
            previous = AppServices.releaseFeed
            AppServices.releaseFeed = {
                if (!online) throw IOException("合成更新源不可达")
                when (method) {
                    "upToDateRowIsReportedWithoutADialog" -> release.copy(code = installed.versionCode)
                    "officialDirectDownloadOpensAndDismissesDialog" -> release.copy(version = "99.0.0", url = directDownloadUrl)
                    "illegalReleaseUrlDoesNotOpenOrDismissDialog" ->
                        release.copy(url = "https://lianxu.jiangxiaoxing.win/Lianxu-99.0.0.apk")
                    else -> release
                }
            }
        }

        override fun after() {
            AppServices.releaseFeed = previous
            context.deleteSharedPreferences("release-check-" + fixture.database)
        }
    }
    @get:Rule(order = 3) val ui = createAndroidComposeRule<MainActivity>()

    @Before fun open() = useTheme()

    private fun useTheme(handler: UriHandler? = null) {
        ui.activityRule.scenario.onActivity { activity ->
            app = ViewModelProvider(activity)[AppState::class.java]
            activity.setContent {
                LianxuTheme(dark) {
                    CompositionLocalProvider(LocalUriHandler provides (handler ?: LocalUriHandler.current)) {
                        Lianxu(app)
                    }
                }
            }
        }
        ui.waitUntil(15_000) { app.ready }
    }

    private fun restartState() {
        ui.activityRule.scenario.onActivity { it.viewModelStore.clear() }
        ui.activityRule.scenario.recreate()
        useTheme()
    }

    private fun settings() {
        ui.onNodeWithTag("tab-2").performClick()
        ui.onNodeWithTag("settings-home").assertIsDisplayed()
        ui.onNodeWithTag("settings-info").performScrollTo()
        ui.onNodeWithTag("settings-updates").assertIsDisplayed()
    }

    private fun row() = ui.onNodeWithTag("settings-check-release").performScrollTo()
    private fun awaitStatus(status: ReleaseStatus) = ui.waitUntil(15_000) { app.releaseCheck.status == status }
    private fun awaitDialog() = ui.waitUntil(15_000) { app.releaseCheck.dialog != null }
    private fun noDialog() = ui.onNodeWithTag("new-release-dialog").assertDoesNotExist()

    @Test fun newBuildAnnouncesHighlightsAndLaterWaitsADay() {
        awaitDialog()
        ui.onNodeWithText("有新版本 v1.0.9 可以更新").assertIsDisplayed()
        release.highlights.forEach { ui.onNodeWithText(it).assertIsDisplayed() }
        ui.onNodeWithTag("release-download").assertHeightIsAtLeast(48.dp).assertTextContains("下载新版")
        ui.onNodeWithTag("release-later").assertTextContains("稍后再说")
        ui.onNodeWithTag("release-skip").assertTextContains("跳过此版本")
        shot("available")

        val before = System.currentTimeMillis()
        ui.onNodeWithTag("release-later").performClick()
        noDialog()
        val until = prefs.getLong("laterUntil", 0)
        assertTrue(until in before + 86_400_000L..System.currentTimeMillis() + 86_400_000L)
        assertEquals(0L, prefs.getLong("skippedVersionCode", 0))
        restartState()
        awaitStatus(ReleaseStatus.Available)
        noDialog()
        settings()
        row().assertTextContains("新版本 v1.0.9")
        shot("row")
        row().performClick()
        awaitDialog()
        ui.onNodeWithTag("new-release-dialog").assertIsDisplayed()
    }

    @Test fun skippedBuildStaysHiddenUntilManualCheck() {
        awaitDialog()
        ui.onNodeWithTag("release-skip").performClick()
        noDialog()
        assertEquals(release.code, prefs.getLong("skippedVersionCode", 0))
        restartState()
        awaitStatus(ReleaseStatus.Available)
        noDialog()
        settings()
        row().assertTextContains("新版本 v1.0.9").performClick()
        awaitDialog()
        ui.onNodeWithTag("new-release-dialog").assertIsDisplayed()
    }

    @Test fun upToDateRowIsReportedWithoutADialog() {
        settings()
        row().assertTextContains("v" + installed.versionName)
        noDialog()
        shot("idle")
        row().performClick()
        awaitStatus(ReleaseStatus.Latest)
        row().assertTextContains("已是最新")
        noDialog()
        shot("latest")
    }

    @Test fun offlineRowRetriesAndRecovers() {
        settings()
        row().assertTextContains("v" + installed.versionName).performClick()
        awaitStatus(ReleaseStatus.Offline)
        row().assertTextContains("暂连不上")
        noDialog()
        shot("offline")
        online = true
        row().performClick()
        awaitDialog()
        ui.onNodeWithTag("new-release-dialog").assertIsDisplayed()
    }

    @Test fun localNoticeTakesPriority() {
        awaitStatus(ReleaseStatus.Available)
        ui.onNodeWithTag("update-notice").assertIsDisplayed()
        noDialog()
        ui.onNodeWithTag("update-acknowledge").performClick()
        ui.waitUntil(15_000) { ui.onAllNodesWithTag("update-notice").fetchSemanticsNodes().isEmpty() }
        noDialog()
        settings()
        row().performClick()
        ui.onNodeWithTag("new-release-dialog").assertIsDisplayed()
        ui.onNodeWithTag("update-notice").assertDoesNotExist()
    }

    @Test fun downloadButtonOpensTheApprovedReleasePage() {
        val opened = mutableListOf<String>()
        useTheme(object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        })
        awaitDialog()
        ui.onNodeWithTag("release-download").assertTextContains("下载新版").performClick()
        noDialog()
        ui.runOnIdle { assertEquals(listOf(release.url), opened) }
    }

    @Test fun officialDirectDownloadOpensAndDismissesDialog() {
        val opened = mutableListOf<String>()
        useTheme(object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        })
        awaitDialog()
        ui.onNodeWithText("有新版本 v99.0.0 可以更新").assertIsDisplayed()
        ui.onNodeWithTag("release-download").assertTextContains("下载新版").performClick()
        noDialog()
        ui.runOnIdle { assertEquals(listOf(directDownloadUrl), opened) }
    }

    @Test fun illegalReleaseUrlDoesNotOpenOrDismissDialog() {
        val opened = mutableListOf<String>()
        useTheme(object : UriHandler {
            override fun openUri(uri: String) { opened += uri }
        })
        awaitDialog()
        ui.onNodeWithTag("release-download").performClick()
        ui.onNodeWithTag("new-release-dialog").assertIsDisplayed()
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    @Test fun missingBrowserShowsTheFallbackLine() {
        useTheme(object : UriHandler {
            override fun openUri(uri: String) { throw ActivityNotFoundException("合成浏览器缺失") }
        })
        awaitDialog()
        ui.onNodeWithTag("release-download").performClick()
        ui.onNodeWithText("暂时无法打开浏览器。").assertIsDisplayed()
        ui.onNodeWithTag("new-release-dialog").assertIsDisplayed()
    }

    @Test fun manifestRejectsExternalDownloadPages() {
        val document = """{"versionCode":87,"versionName":"1.0.9","highlights":["合成说明"],"releaseUrl":"%s"}"""
        assertEquals(release.url, ReleaseManifest.parse(document.format(release.url).toByteArray()).url)
        val external = release.url.replace("github.com", "github.com.invalid")
        assertThrows(IllegalArgumentException::class.java) {
            ReleaseManifest.parse(document.format(external).toByteArray())
        }
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        // Compose's test clock does not wait for Android's dialog window transition.
        android.os.SystemClock.sleep(300)
        val dir = File(context.getExternalFilesDir(null), "evidence-update-check").apply { mkdirs() }
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(dir, "$name-$theme.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }
}
