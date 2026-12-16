package app.lianxu.independent

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * v135 Android 15 regression: 4,500-message chat open/scroll/typing main-thread responsiveness,
 * background 600ms companion read receipt, and clean UI without read/unread labels.
 */
class V135ChatPerfAndUiAndroidTest {
    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun app() = ViewModelProvider(ui.activity)[AppState::class.java]

    private fun hideKeyboard() {
        ui.runOnIdle {
            ui.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(ui.activity.window.decorView.windowToken, 0)
        }
        ui.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(300, 3000)
    }

    private fun seedLargeHistory(roleId: String): Long {
        val png = ByteArrayOutputStream().apply {
            val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(android.graphics.Color.rgb(180, 210, 195))
            bmp.compress(Bitmap.CompressFormat.PNG, 100, this)
            bmp.recycle()
        }.toByteArray()
        val store = Store(context, fixture.database)
        try {
            assertTrue(Stickers.add(store, png.inputStream()))
            val sticker = Stickers.list(store.readableDatabase).first()
            val db = store.writableDatabase
            val baseTime = System.currentTimeMillis() - 10_000_000L
            var latestAssistantId = -1L
            db.beginTransaction()
            try {
                // Keep exact 4,500 synthetic messages for this role.
                db.execSQL("DELETE FROM messages WHERE friend_id=?", arrayOf(roleId))
                for (i in 1..2250) {
                    val userText = "合成历史提问第 $i 条"
                    val uid = db.insertOrThrow("messages", null, ContentValues().apply {
                        put("friend_id", roleId)
                        put("body", userText)
                        put("mine", 1)
                        put("created", baseTime + i * 2L)
                    })
                    val turnId = "v135-bulk-$i"
                    val isFinal = i == 2250
                    val isOrderedVoice = !isFinal && i % 5 == 0
                    val isOrderedSticker = !isFinal && i % 10 == 3
                    val body = when {
                        isFinal -> "风停了一会儿，刚走到楼下。\n\n晚上记得好好吃顿热饭。"
                        isOrderedVoice -> OrderedChatReply.body(listOf(ReplyPart("第 $i 段语音问候", true), ReplyPart("第 $i 段文字补充", false)))
                        isOrderedSticker -> OrderedChatReply.body(listOf(ReplyPart("第 $i 轮带表情问候", false), ReplyPart("", false, sticker = true)))
                        else -> "合成历史普通回复第 $i 条"
                    }
                    val aid = db.insertOrThrow("messages", null, ContentValues().apply {
                        put("friend_id", roleId)
                        put("body", body)
                        put("mine", 0)
                        put("created", baseTime + i * 2L + 1)
                    })
                    latestAssistantId = aid
                    db.execSQL(
                        "INSERT INTO chat_turns(id,friend_id,user_message_id,assistant_message_id,state,attempt,config_id,owner_session,source_revision,source_zone) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        arrayOf<Any>(turnId, roleId, uid, aid, "COMPLETED", 1, "fixture", "", 1, "UTC"),
                    )
                    if (isOrderedVoice) {
                        val layout = OrderedChatReply.encode(listOf(ReplyPart("第 $i 段语音问候", true), ReplyPart("第 $i 段文字补充", false)))
                        OrderedChatReply.save(db, turnId, layout)
                    } else if (isOrderedSticker) {
                        val parts = listOf(ReplyPart("第 $i 轮带表情问候", false), ReplyPart("", false, sticker = true))
                        OrderedChatReply.save(db, turnId, OrderedChatReply.encode(parts))
                        db.execSQL(
                            "INSERT INTO message_stickers(message_id,position,friend_id,mine,hash,label,origin,text_only) VALUES(?,?,?,?,?,?,?,?)",
                            arrayOf<Any>(aid, 1, roleId, 0, sticker.hash, "微笑", "manual", 0),
                        )
                    }
                }
                db.insertOrThrow("companion_receipts", null, ContentValues().apply {
                    put("message_id", latestAssistantId)
                    put("role", roleId)
                    put("delivery", "chat")
                })
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return latestAssistantId
        } finally {
            store.close()
        }
    }

    private fun readAt(messageId: Long): Long? {
        val store = Store(context, fixture.database)
        return try {
            store.readableDatabase.rawQuery("SELECT read_at FROM companion_receipts WHERE message_id=?", arrayOf(messageId.toString()))
                .use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
        } finally {
            store.close()
        }
    }

    @Test fun largeHistoryChatOpenScrollTypingIsFastAndRendersNoReadLabels() = runBlocking {
        val role = "seed-lin"
        val vm = app()
        ui.waitUntil(15000) { vm.ready }

        val latestAssistantId = withContext(Dispatchers.IO) { seedLargeHistory(role) }
        withContext(Dispatchers.Main.immediate) { vm.refreshChat() }
        ui.waitUntil(20000) {
            vm.messages.count { it.friendId == role } == 4500 &&
                vm.companionReceipts.any { it.messageId == latestAssistantId && it.readAt == null }
        }
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent { LianxuTheme(false) { Lianxu(vm) } }
        }
        ui.waitForIdle()
        // Warm up Compose/ART JIT and EGL shaders on a 1-message role first so the 4,500-message
        // probe measures large-history scaling rather than cold-install APK compilation.
        ui.runOnIdle { vm.open("chat", "seed-an") }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { vm.home() }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("friend-row-seed-lin").fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()

        val allLags = Collections.synchronizedList(mutableListOf<Long>())
        val openLags = Collections.synchronizedList(mutableListOf<Long>())
        val scrollLags = Collections.synchronizedList(mutableListOf<Long>())
        val typingLags = Collections.synchronizedList(mutableListOf<Long>())
        val currentPhase = AtomicReference(openLags)
        val ticking = AtomicBoolean(true)
        val handler = Handler(Looper.getMainLooper())
        fun heartbeat() {
            if (!ticking.get()) return
            val posted = SystemClock.uptimeMillis()
            handler.post {
                val lag = SystemClock.uptimeMillis() - posted
                allLags.add(lag)
                currentPhase.get().add(lag)
                if (ticking.get()) handler.postDelayed({ heartbeat() }, 20)
            }
        }

        withContext(Dispatchers.Main) { heartbeat() }
        try {
            // 1. Open chat with 4,500 historical messages; pump Compose frames per tick during open
            // and wait on background 600ms readAt so waitForIdle() never starves MainLooper.
            val openStart = SystemClock.uptimeMillis()
            ui.mainClock.autoAdvance = false
            ui.runOnUiThread { vm.open("chat", role) }
            var readCommitted = false
            val openDeadline = SystemClock.uptimeMillis() + 15_000L
            while (SystemClock.uptimeMillis() < openDeadline) {
                ui.mainClock.advanceTimeBy(32L)
                kotlinx.coroutines.delay(16L)
                if (withContext(Dispatchers.IO) { readAt(latestAssistantId) } != null) {
                    readCommitted = true
                    break
                }
            }
            ui.mainClock.autoAdvance = true
            val openMs = SystemClock.uptimeMillis() - openStart
            assertTrue("background 600ms read receipt must commit after latest bubble becomes visible", readCommitted)
            ui.onNodeWithTag("bubble-$latestAssistantId-1", useUnmergedTree = true).assertIsDisplayed()
            val readTags = ui.onAllNodes(SemanticsMatcher("read tags") {
                it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { "" }.startsWith("read-")
            }, useUnmergedTree = true)
            readTags.assertCountEquals(0)
            ui.onAllNodesWithText("已读", useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithText("未读", useUnmergedTree = true).assertCountEquals(0)

            // 2. Scroll up away from bottom and return via jump-to-bottom.
            currentPhase.set(scrollLags)
            val scrollStart = SystemClock.uptimeMillis()
            ui.onNodeWithTag("chat-history").performTouchInput {
                swipeDown(startY = centerY - 250f, endY = centerY + 650f, durationMillis = 280)
            }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-jump-bottom").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("chat-jump-bottom").performClick()
            ui.waitUntil(15000) { ui.onAllNodesWithTag("chat-jump-bottom").fetchSemanticsNodes().isEmpty() }
            val scrollMs = SystemClock.uptimeMillis() - scrollStart
            ui.onNodeWithTag("bubble-$latestAssistantId-1", useUnmergedTree = true).assertIsDisplayed()

            // 3. Type into composer input box.
            currentPhase.set(typingLags)
            val typingStart = SystemClock.uptimeMillis()
            ui.onNodeWithTag("message-input").performTextInput("今天天气不错")
            ui.onNodeWithTag("message-input").performTextInput("，刚走完四千条消息")
            ui.waitForIdle()
            val typingMs = SystemClock.uptimeMillis() - typingStart

            ticking.set(false)
            val maxOpenLag = openLags.maxOrNull() ?: 0L
            val maxScrollLag = scrollLags.maxOrNull() ?: 0L
            val maxTypingLag = typingLags.maxOrNull() ?: 0L
            val maxAllLag = allLags.maxOrNull() ?: 0L
            val metrics = buildString {
                appendLine("messages=4500")
                appendLine("samples_total=${allLags.size}")
                appendLine("open_duration_ms=$openMs")
                appendLine("open_max_lag_ms=$maxOpenLag")
                appendLine("scroll_duration_ms=$scrollMs")
                appendLine("scroll_max_lag_ms=$maxScrollLag")
                appendLine("typing_duration_ms=$typingMs")
                appendLine("typing_max_lag_ms=$maxTypingLag")
                appendLine("overall_max_lag_ms=$maxAllLag")
            }
            val shotsDir = File(context.getExternalFilesDir(null), "research-135-shots").apply { mkdirs() }
            File(shotsDir, "perf-metrics.txt").writeText(metrics)

            assertTrue("heartbeat samples must be collected", allLags.isNotEmpty() && openLags.isNotEmpty() && scrollLags.isNotEmpty() && typingLags.isNotEmpty())
            assertTrue("main thread blocked ${maxAllLag}ms across open/scroll/typing; $metrics", maxAllLag < 700L)

            // Clear draft and hide keyboard for clean light-mode screenshot verification.
            ui.onNodeWithTag("message-input").performTextClearance()
            hideKeyboard()
            readTags.assertCountEquals(0)
            ui.onAllNodesWithText("已读", useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithText("未读", useUnmergedTree = true).assertCountEquals(0)
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            try {
                File(shotsDir, "chat-no-read-label-light.png").outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                bitmap.recycle()
            }
        } finally {
            ticking.set(false)
            ui.mainClock.autoAdvance = true
        }
        Unit
    }
}
