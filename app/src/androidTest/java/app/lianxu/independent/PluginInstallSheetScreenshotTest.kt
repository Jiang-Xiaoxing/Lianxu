package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Rule
import org.junit.Test
import java.io.File

class PluginInstallSheetScreenshotTest {
    @get:Rule val ui = createComposeRule()
    private val tempDirs = mutableListOf<File>()

    @After fun clean() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        Thread.sleep(250)
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.getExternalFilesDir(null), "research-250-m3").apply { mkdirs() }
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bmp.recycle()
        }
    }

    @Test fun renderInstallSheetLightAndDark() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir, "install-shot-${System.nanoTime()}").apply { mkdirs() }.also { tempDirs += it }
        val prefs = object : PluginPrefsBackend {
            val map = linkedMapOf<String, String>()
            override fun <T> read(block: ((String) -> String?, (String) -> List<String>) -> T): T =
                block({ map[it] }, { p -> map.keys.filter { it.startsWith(p) } })
            override fun <T> tx(block: ((String) -> String?, (String, String) -> Unit, (String) -> Unit, (String) -> List<String>) -> T): T =
                block({ map[it] }, { k, v -> map[k] = v }, { map.remove(it) }, { p -> map.keys.filter { it.startsWith(p) } })
        }
        val reg = PluginRegistry(prefs, root)
        val installer = PluginInstaller(root, reg)
        val preview = installer.stageZip(PluginEndToEndAndroidTest.buildSharedNotesZip().inputStream(), "shared-notes.lxplugin.zip")
        val dark = mutableStateOf(false)
        ui.setContent {
            LianxuTheme(dark = dark.value) {
                Box(Modifier.fillMaxSize().background(Chrome)) {
                    PluginInstallSheet(preview = preview, installer = installer, onDismiss = {}, onInstalled = {})
                }
            }
        }
        ui.onNodeWithTag("plugin-install-sheet").assertExists()
        shot("03-install-light.png")
        ui.runOnIdle { dark.value = true }
        ui.onNodeWithTag("plugin-install-sheet").assertExists()
        shot("04-install-dark.png")
    }
}
