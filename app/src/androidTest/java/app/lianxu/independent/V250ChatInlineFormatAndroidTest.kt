package app.lianxu.independent

import android.app.Application
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class V250ChatInlineFormatAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as Application
    private val shots get() = File(context.getExternalFilesDir(null), "research-250").apply { mkdirs() }

    @get:Rule(order = 0) val isolated = MockChatFixture(wrapFinalReply = false, seedLegacyRoles = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private fun waitUntil(timeoutMs: Long = 15_000L, predicate: () -> Boolean) {
        ui.waitUntil(timeoutMs) { predicate() }
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(600)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun chatBubblesRenderBoldAndStrikeWhileKeepingRawStorageAndSingleDelimiters() {
        val userRaw = "等我 **10~15 分钟**，~~刚才忘说了~~马上到呀~"
        val roleRaw = "**今天**有阵雨，~~不用跑~~，慢点走。\n\n~~**划重点**~~：2*3=6 (*^_^*)"
        val store = Store(context, isolated.database)
        try {
            runBlocking {
                store.addConfigured(
                    Friend("wanxing", "晚星", "陪聊伙伴"),
                    RolePrompts(characterDefinition = "温柔细致的晚星"),
                )
            }
        } finally {
            store.close()
        }
        val prevClient = AppServices.createTextClient
        AppServices.createTextClient = {
            object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    syntheticCompanionStage(request)?.let { return it }
                    return TextChatResult.Success(roleRaw)
                }
            }
        }
        val vmStore = ViewModelStore()
        val vm = AppState(app).also { vmStore.put("inline-test", it) }
        try {
            waitUntil { vm.ready }
            val darkState = mutableStateOf(false)
            ui.setContent {
                LianxuTheme(dark = darkState.value) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        Lianxu(vm)
                    }
                }
            }
            ui.runOnIdle { vm.open("chat", "wanxing") }
            waitUntil { vm.page == "chat" && vm.activeId == "wanxing" }
            ui.runOnIdle { assertTrue(vm.send(userRaw)) }
            waitUntil(20_000L) { vm.messages.any { !it.mine && it.text.contains("划重点") } }
            val userMsg = vm.messages.first { it.mine }
            val roleMsg = vm.messages.first { !it.mine }
            // Raw stored text & searchText stay completely unmodified.
            assertTrue(userMsg.text == userRaw)
            assertTrue(userMsg.searchText == userRaw)
            assertTrue(roleMsg.text == roleRaw)
            assertTrue(roleMsg.searchText == roleRaw)
            ui.onNodeWithTag("message-${userMsg.id}").assertIsDisplayed()
            ui.onNodeWithTag("message-${roleMsg.id}").assertIsDisplayed()
            shot("v250p1-inline-format-light")

            ui.runOnIdle { darkState.value = true }
            ui.onNodeWithTag("message-${roleMsg.id}").assertIsDisplayed()
            shot("v250p1-inline-format-dark")
        } finally {
            vmStore.clear()
            AppServices.createTextClient = prevClient
        }
    }
}
