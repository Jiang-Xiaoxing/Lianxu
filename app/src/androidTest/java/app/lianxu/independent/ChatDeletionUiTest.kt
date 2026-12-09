package app.lianxu.independent

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatDeletionUiTest {
    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState
    private val role = "seed-lin"
    private val captureMode = InstrumentationRegistry.getArguments().getString("chatDeleteShots")

    private fun open(seed: suspend (ChatLedger, ProcessingRepository) -> List<ChatTurn>): List<ChatTurn> {
        ui.runOnUiThread { vm = ViewModelProvider(ui.activity)[AppState::class.java] }
        ui.waitUntil(15000) { vm.ready }
        val turns = runBlocking {
            Store(ui.activity, fixture.database).use { store -> seed(ChatLedger(store), ProcessingRepository(store)) }
        }
        runBlocking { withContext(Dispatchers.Main) { vm.refreshChat() } }
        ui.runOnUiThread {
            vm.open("chat", role)
            ui.activity.setContent { LianxuTheme(captureMode == "dark") { Lianxu(vm) } }
        }
        ui.onNodeWithTag("chat-history").assertIsDisplayed()
        return turns
    }

    private suspend fun ChatLedger.spoken(input: String, reply: String, quote: ChatReplyQuote? = null): ChatTurn {
        val t = begin(role, input, "fixture", quote = quote)
        check(finish(t.id, 1, reply))
        return all().single { it.id == t.id }
    }

    private fun hold(id: Long, segment: Int = 0) {
        ui.onNodeWithTag("bubble-$id-$segment", true).performScrollTo().performTouchInput { longClick() }
    }

    private fun tag(name: String) = ui.onNodeWithTag(name)

    private fun shot(name: String) {
        val mode = captureMode ?: return
        ui.waitForIdle()
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            File(ui.activity.filesDir, "$name-$mode.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    @Test fun menuSelectionAndBothConfirmations() {
        val (first, second, last) = open { ledger, repo ->
            val first = ledger.spoken("昨晚回家看见了晚霞。", "给心情留一个好一点的落脚处。")
            val second = ledger.spoken("周六我们去海边走一走吧。", "好呀，带上你喜欢的桂花拿铁。\n\n我们慢慢走。")
            val last = ledger.spoken("我先把窗边的小灯打开。", "好，一会儿再聊。")
            val source = repo.sources(role).single { it.source.turnId == second.userMessageId }
            val auto = StoredMemory("shore", role, MemoryCategory.STATE_FACT, "周六一起去海边散步。", about = MemoryAbout.USER,
                evidence = listOf(MemoryEvidence(source.source, "user", source.user.text, source.user.text, source.user.created, source.zone)))
            repo.tx { db ->
                repo.saveMemory(db, auto)
                repo.saveMemory(db, auto.copy(id = "coffee", text = "你喜欢少糖的桂花拿铁。", manual = true, locked = true))
            }
            listOf(first, second, last)
        }
        val replyId = requireNotNull(second.assistantMessageId)
        hold(replyId, segment = 1)
        for (action in listOf("copy", "quote", "speak", "select", "delete")) tag("chat-menu-$action").assertIsDisplayed()
        shot("menu")

        tag("chat-menu-select").performClick()
        tag("chat-selection-count").assertTextEquals("已选 1 条")
        ui.onAllNodesWithTag("chat-select-$replyId").assertCountEquals(1)
        tag("chat-input-bar").assertDoesNotExist()
        tag("chat-select-$replyId").assertIsOn().performClick().assertIsOff()
        tag("chat-delete-selected").assertIsNotEnabled()
        tag("chat-select-$replyId").performClick()
        tag("chat-select-${second.userMessageId}").assertIsOff().performTouchInput { click(center) }
        tag("chat-select-${second.userMessageId}").assertIsOn()
        tag("chat-select-${last.userMessageId}").performClick()
        tag("chat-selection-count").assertTextEquals("已选 3 条")
        shot("selection")
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 3 条消息？").assertIsDisplayed()
        ui.onNodeWithText("周六一起去海边散步。").assertIsDisplayed()
        ui.onNodeWithText("人工锁定 · 保留").assertIsDisplayed()
        tag("chat-delete-memory-option").assertIsOn()
        if (captureMode == "dark") shot("confirm-memory")
        tag("chat-delete-memory-option").performClick().assertIsOff()
        tag("chat-delete-cancel").performClick()
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        tag("chat-selection-count").assertDoesNotExist()
        tag("chat-input-bar").assertIsDisplayed()

        hold(first.userMessageId)
        tag("chat-menu-delete").performClick()
        ui.onNodeWithText("删除这条消息？").assertIsDisplayed()
        ui.onNodeWithText("删除后无法恢复。").assertIsDisplayed()
        tag("chat-delete-memory-option").assertDoesNotExist()
        if (captureMode == "light") shot("confirm-plain")
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == first.userMessageId && it.deleted } }
        ui.onNodeWithText("昨晚回家看见了晚霞。").assertDoesNotExist()
        ui.onNodeWithText("给心情留一个好一点的落脚处。").assertIsDisplayed()
        ui.onNodeWithText("【已撤回】").assertDoesNotExist()

        hold(replyId)
        tag("chat-menu-select").performClick()
        tag("chat-select-${second.userMessageId}").performClick()
        tag("chat-delete-selected").performClick()
        tag("chat-delete-memory-option").performClick().assertIsOff()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.count { it.deleted } == 3 }
        tag("chat-selection-count").assertDoesNotExist()
        tag("chat-input-bar").assertIsDisplayed()
        val memory = runBlocking { vm.processing.memories(role).single { it.id == "shore" } }
        assertEquals(MemoryLife.ACTIVE, memory.life)
        assertTrue(!memory.valid)
    }

    @Test fun removingQuotedLatestMessageClearsDraftAndHomeFallsBack() {
        val (first, latest) = open { ledger, _ ->
            val first = ledger.spoken("要引用的原话", "第一条回复")
            val latest = ledger.spoken("首页保留这条", "被删的最新回复", ChatReplyQuote(first.userMessageId, true, "要引用的原话"))
            listOf(first, latest)
        }
        val latestReply = requireNotNull(latest.assistantMessageId)
        hold(first.userMessageId)
        tag("chat-menu-quote").performClick()
        tag("chat-composer-quote").assertIsDisplayed()
        hold(first.userMessageId)
        tag("chat-menu-delete").performClick()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == first.userMessageId && it.deleted } }
        tag("chat-composer-quote").assertDoesNotExist()
        ui.onNodeWithText("原消息已删除", substring = true).assertIsDisplayed()
        tag("message-quote-${latest.userMessageId}").performClick()
        tag("chat-action-toast").assertTextEquals("原消息已删除")
        hold(latestReply)
        tag("chat-menu-delete").performClick()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == latestReply && it.deleted } }
        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("首页保留这条", substring = true).assertIsDisplayed()
        ui.onNodeWithText("被删的最新回复").assertDoesNotExist()
        ui.onNodeWithText("【已撤回】").assertDoesNotExist()
    }
}
