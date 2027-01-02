package app.lianxu.independent

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

class PluginExportAndroidTest {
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
        Thread.sleep(500)
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        Thread.sleep(300)
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.getExternalFilesDir(null), "research-260-beta2").apply { mkdirs() }
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bmp.recycle()
        }
    }

    @Test fun exportOverflowMenuSheetShareUriIsolationAndScreenshots() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = PluginStore.rootDir(ctx)
        val vault = PluginVault(ctx, vm.processing.store.databaseName)
        val reg = PluginRegistry(ProcessingRepository(vm.processing.store), root, vault)
        val installer = PluginInstaller(root, reg, vault)

        val diary = ctx.assets.open(OfficialPlugins.DAILY_DIARY_ASSET).use {
            val preview = installer.stageVerifiedAsset(it, OfficialPlugins.DAILY_DIARY_DISPLAY_NAME, OfficialPlugins.DAILY_DIARY_SHA256)
            installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = true)
        }
        val secretDiary = "ANDROID_DIARY_SECRET_55aa99"
        runBlocking {
            reg.setRolePluginEnabled("seed-lin", diary.id, true)
            val w = PluginStore.write(root, diary.id, "seed-lin", "diary:2027-01", "\"$secretDiary\"", 0L) { true }
            assertTrue(w is PluginStore.WriteResult.Ok)
        }

        // Verify FileProvider share file, intent flags, privacy isolation & re-import round-trip.
        val exported = PluginExporter.exportBytes(diary, root)
        assertEquals("每日日记-v1.0.0.lxplugin.zip", exported.fileName)
        assertEquals("application/zip", exported.mimeType)
        val shareFile = PluginExporter.writeShareFile(ctx, exported)
        assertTrue(shareFile.exists() && shareFile.length() == exported.sizeBytes)
        val intent = PluginExporter.buildShareIntent(ctx, exported, shareFile)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("application/zip", intent.type)
        assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
        assertEquals(exported.fileName, intent.getStringExtra(Intent.EXTRA_TITLE))
        assertNotNull(intent.clipData)
        @Suppress("DEPRECATION")
        val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertNotNull(uri)
        val readBack = ctx.contentResolver.openInputStream(uri!!)!!.use { it.readBytes() }
        assertArrayEquals(exported.bytes, readBack)
        val rawDump = buildString {
            java.util.zip.ZipInputStream(readBack.inputStream()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    append(e.name).append('\n')
                    append(zis.readBytes().toString(Charsets.UTF_8)).append('\n')
                    zis.closeEntry()
                }
            }
        }
        assertFalse("Share stream must not contain private diary text", secretDiary in rawDump)
        assertFalse("Share stream must not contain role binding id", "seed-lin" in rawDump)
        assertFalse("Share stream must not contain data/ dir", "data/" in rawDump)
        val restaged = installer.stageZip(readBack.inputStream(), exported.fileName)
        assertEquals(diary.id, restaged.manifest.id)
        // Clean up temporary share file & verify Markdown skill export works on device too.
        File(ctx.cacheDir, PluginExporter.SHARE_CACHE_SUBDIR).deleteRecursively()
        val mdSkill = installer.stageMarkdown(
            "# 导出测试技能\n\n这里是纯净测试正文。\n".byteInputStream(Charsets.UTF_8),
            "export-test.md",
        ).let { installer.commitInstall(it.stagingId, it.digestSha256) }
        val mdExp = PluginExporter.exportBytes(mdSkill, root)
        assertEquals("text/markdown", mdExp.mimeType)
        assertTrue(mdExp.fileName.endsWith(".md"))
        val mdRestaged = installer.stageMarkdown(mdExp.bytes.inputStream(), mdExp.fileName)
        assertEquals(mdSkill.id, mdRestaged.manifest.id)

        // Light mode: open detail -> overflow menu -> capture 01 -> export sheet -> capture 02.
        ui.runOnIdle { vm.bumpPluginRevision(); vm.open("toolbox-open-plugin", diary.id) }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-more-btn").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-more-btn").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("plugin-detail-export").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("导出扩展包").assertExists()
        shot("01-export-menu-light.png")

        ui.onNodeWithTag("plugin-detail-export").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-export-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-export-size", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-export-filename", useUnmergedTree = true).assertTextEquals("每日日记-v1.0.0.lxplugin.zip")
        ui.onNodeWithTag("plugin-export-share").assertIsEnabled()
        ui.onNodeWithTag("plugin-export-save").assertIsEnabled()
        shot("02-export-sheet-light.png")

        ui.onNodeWithText("关闭").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("plugin-export-sheet").fetchSemanticsNodes().isEmpty() }

        // Dark mode: re-open overflow menu -> capture 03 -> export sheet -> capture 04.
        setNightMode(true)
        Thread.sleep(600)
        ui.waitUntil(10_000) { runCatching { ui.onAllNodesWithTag("plugin-more-btn").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
        ui.onNodeWithTag("plugin-more-btn").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("plugin-detail-export").fetchSemanticsNodes().isNotEmpty() }
        shot("03-export-menu-dark.png")

        ui.onNodeWithTag("plugin-detail-export").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-export-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-export-size", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-export-share").assertIsEnabled()
        ui.onNodeWithTag("plugin-export-save").assertIsEnabled()
        shot("04-export-sheet-dark.png")
    }
}
