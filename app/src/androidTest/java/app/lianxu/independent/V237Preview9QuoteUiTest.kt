package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Full-screen 1080x2400 light & dark UI screenshots + click-to-jump highlight for assistant proactive quotes. */
class V237Preview9QuoteUiTest {
    private val firstText = "周六一起去海边看日落吧"
    private val secondText = "别忘了带相机哦"
    private val firstEntered = CompletableDeferred<Unit>()
    private val calls = AtomicInteger()
    private var forcePureQuote = false

    private val client = object : TextChatClient {
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
            syntheticCompanionStage(request)?.let { return it }
            if (calls.incrementAndGet() == 1) {
                firstEntered.complete(Unit)
                awaitCancellation()
            }
            val hasStickerTool = !forcePureQuote && request.tools.any { toolNameOf(it) == SendSticker.NAME }
            val segments = JSONArray()
                .put(JSONObject().put("text", "好呀，五点半在海边等你！").put("quote", "去海边看日落"))
                .put(JSONObject().put("text", "已经装好胶片机了，放心～").put("quote", "带相机"))
                .put(JSONObject().put("text", "晚上起风，记得穿件薄外套。"))
            if (hasStickerTool) {
                val merged = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "好呀，五点半在海边等你！").put("quote", "去海边看日落"))
                    .put(JSONObject().put("type", "text").put("text", "已经装好胶片机了，放心～").put("quote", "带相机"))
                    .put(JSONObject().put("type", "text").put("text", "晚上起风，记得穿件薄外套。"))
                    .put(JSONObject().put("type", "sticker").put("label", "开心").put("quote", "看日落"))
                return TextChatResult.Success(
                    "",
                    listOf(ChatToolCall("st-quote-1", SendSticker.NAME, JSONObject().put("segments", merged).toString())),
                )
            }
            return TextChatResult.Success(
                "",
                listOf(ChatToolCall("q-1", AssistantReplyQuotes.TOOL_NAME, JSONObject().put("segments", segments).toString())),
            )
        }

        override suspend fun streamEvents(
            config: ModelConfig,
            key: String,
            request: TextChatRequest,
            onEvent: suspend (TextStreamEvent) -> Unit,
        ): TextChatResult = complete(config, key, request)
    }

    @get:Rule(order = 0) val fixture = MockChatFixture({ client }, wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var vm: AppState

    private fun seedSticker() {
        val bitmap = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(248, 224, 198))
            for (y in 20..60) for (x in 20..60) {
                if ((x - 40) * (x - 40) + (y - 40) * (y - 40) <= 400) setPixel(x, y, Color.rgb(222, 134, 96))
            }
        }
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
        assertTrue(Stickers.add(vm.processing.store, bytes.inputStream()))
        val db = vm.processing.store.writableDatabase
        val entry = Stickers.list(db).first { it.label.isEmpty() }
        assertTrue(Stickers.update(db, entry, "开心"))
    }

    private fun show(dark: Boolean) {
        ui.runOnUiThread {
            vm = ViewModelProvider(
                ui.activity,
                ViewModelProvider.AndroidViewModelFactory.getInstance(ui.activity.application),
            )[AppState::class.java]
        }
        ui.waitUntil(30000) { vm.ready }
        if (!forcePureQuote) seedSticker()
        ui.setContent { LianxuTheme(dark) { Lianxu(vm) } }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun hideKeyboard() {
        ui.runOnIdle {
            ui.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(ui.activity.window.decorView.windowToken, 0)
        }
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        hideKeyboard()
        instrument.uiAutomation.waitForIdle(450, 3000)
        ui.waitForIdle()
        val bitmap = instrument.uiAutomation.takeScreenshot()
        try {
            val dir = File(instrument.targetContext.getExternalFilesDir(null), "research-237").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun runScenario(dark: Boolean, shotName: String) {
        show(dark)
        runBlocking { vm.processing.store.setPreference(ReplyDelay.KEY, "0") }
        ui.onNodeWithTag("message-input").performTextInput(firstText)
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000) { firstEntered.isCompleted }
        ui.waitUntil(10000) { vm.messages.any { it.friendId == "seed-lin" && it.mine && it.text == firstText } }
        ui.onNodeWithTag("message-input").performTextInput(secondText)
        ui.onNodeWithTag("message-input").performImeAction()
        ui.waitUntil(25000) {
            vm.messages.count { it.friendId == "seed-lin" && it.mine } >= 2 &&
                vm.turns.any { it.friendId == "seed-lin" && it.state == TurnState.COMPLETED } && !vm.chatSending
        }
        val mines = vm.messages.filter { it.friendId == "seed-lin" && it.mine }.sortedBy { it.id }
        assertEquals(2, mines.size)
        val reply = vm.messages.last { it.friendId == "seed-lin" && !it.mine }
        val turn = vm.turns.first { it.assistantMessageId == reply.id }
        assertEquals(mines[0].id, turn.assistantQuotes[0])
        assertEquals(mines[1].id, turn.assistantQuotes[1])
        assertTrue(turn.assistantQuotes[2] == null)
        assertEquals(mines[0].id, turn.assistantQuotes[3])
        ui.waitUntil(15000) {
            ui.onAllNodesWithTag("assistant-quote-${reply.id}-0", true).fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithTag("assistant-quote-${reply.id}-1", true).fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithTag("assistant-quote-${reply.id}-3", true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("assistant-quote-${reply.id}-0", true).assertIsDisplayed()
        ui.onNodeWithTag("assistant-quote-${reply.id}-1", true).assertIsDisplayed()
        ui.onNodeWithTag("assistant-quote-${reply.id}-3", true).assertIsDisplayed()
        shot(shotName)
        // Click first quote strip and verify original user message receives highlight tag.
        ui.onNodeWithTag("assistant-quote-${reply.id}-0", true).performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-turn-highlight", true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun assistantQuoteLightShotAndJumpHighlight() = runScenario(false, "v237p9-assistant-quote-light")
    @Test fun assistantQuoteDarkShotAndJumpHighlight() = runScenario(true, "v237p9-assistant-quote-dark")

    @Test fun pureTextReplyWithQuoteStreamsAndCompletesInForeground() {
        forcePureQuote = true
        show(false)
        assertTrue("fixture model must stream replies", runBlocking { vm.modelVault.list().single().streamReplies })
        runBlocking { vm.processing.store.setPreference(ReplyDelay.KEY, "0") }
        ui.onNodeWithTag("message-input").performTextInput(firstText)
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000) { firstEntered.isCompleted }
        ui.waitUntil(10000) { vm.messages.any { it.friendId == "seed-lin" && it.mine && it.text == firstText } }
        ui.onNodeWithTag("message-input").performTextInput(secondText)
        ui.onNodeWithTag("message-input").performImeAction()
        // Wait for foreground streaming acknowledgements to finish all 3 bubbles and commit COMPLETED.
        ui.waitUntil(25000) {
            vm.turns.any { it.friendId == "seed-lin" && it.state == TurnState.COMPLETED && it.assistantMessageId != null } &&
                !vm.chatSending
        }
        val mines = vm.messages.filter { it.friendId == "seed-lin" && it.mine }.sortedBy { it.id }
        assertEquals(2, mines.size)
        val reply = vm.messages.last { it.friendId == "seed-lin" && !it.mine }
        val turn = vm.turns.first { it.assistantMessageId == reply.id }
        assertEquals(TurnState.COMPLETED, turn.state)
        assertEquals(null, reply.sticker)
        assertEquals(mines[0].id, turn.assistantQuotes[0])
        assertEquals(mines[1].id, turn.assistantQuotes[1])
        assertTrue(turn.assistantQuotes[2] == null)
        ui.waitUntil(15000) {
            ui.onAllNodesWithTag("assistant-quote-${reply.id}-0", true).fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithTag("assistant-quote-${reply.id}-1", true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("assistant-quote-${reply.id}-0", true).assertIsDisplayed()
        ui.onNodeWithTag("assistant-quote-${reply.id}-1", true).assertIsDisplayed()
        ui.onNodeWithTag("assistant-quote-${reply.id}-0", true).performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-turn-highlight", true).fetchSemanticsNodes().isNotEmpty() }
    }
}
