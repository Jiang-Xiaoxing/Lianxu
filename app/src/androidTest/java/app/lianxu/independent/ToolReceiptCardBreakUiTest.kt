package app.lianxu.independent

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 两次真实工具调用必须各留一颗回执，回执不丢、不串序。
 *
 * 生成中回执仍按断点插进思考流；提交结算后按现行成品排版合并为正文下方的统一回执胶囊
 * （0a91af9 起，见 ChatScreen 的 belowReply 过滤与 ChatReceiptStrip），思考收成一张卡、
 * 库里累积的三段原文完整保留。方法名沿用旧排版时期的测试 id（外部按类名派发，不改测试 id），
 * 断言按现行成品次序重写：胶囊在正文下面，两条记忆按调用顺序在抽屉里各就各位。
 */
class ToolReceiptCardBreakUiTest {
    private fun call(id: String, content: String) = ChatToolCall(id, "agent_memory_update",
        """{"op":"add","target":"","category":"PREFERENCE_BOUNDARY","about":"USER","content":"$content","evidence":["S1"]}""")
    private val client = object : TextChatClient {
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
            syntheticCompanionStage(request)?.let { return it }
            return when (request.messages.count { it.role == "tool" }) {
                0 -> TextChatResult.Success("", listOf(call("c1", "我叫小周")), displayReasoning = "第一段思考。")
                1 -> TextChatResult.Success("", listOf(call("c2", "我喜欢吃意大利面")), displayReasoning = "第二段思考。")
                else -> TextChatResult.Success("两件事都记下了。", displayReasoning = "第三段思考。")
            }
        }
    }
    @get:Rule(order = 0) val mock = MockChatFixture({ client }, "https://example.invalid/v1", wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun waitFor(tag: String, timeout: Long = 30000) {
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun openChat() {
        ui.waitUntil(30000) { ui.onAllNodesWithTag("tab-0").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("tab-0").performClick()
        ui.waitUntil(30000) { ui.onAllNodesWithText("林间").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("林间").performClick()
        waitFor("message-input")
    }
    private fun completedTurn() = runBlocking {
        val store = Store(context, mock.database)
        try { ChatLedger(store).all().singleOrNull()?.takeIf { it.state == TurnState.COMPLETED } } finally { store.close() }
    }

    @Test fun twoCallsSitBetweenThreeIndependentThinkingCards() {
        val store = Store(context, mock.database)
        try { runBlocking { ProcessingRepository(store).saveMemoryRules(MemoryRules(immediateWrite = true)) } } finally { store.close() }
        openChat()
        ui.onNodeWithTag("message-input").performTextInput("记住两件事：我叫小周，喜欢吃意大利面。")
        ui.onNodeWithTag("send-message").performClick()
        // 持久条件：以数据库里的 COMPLETED 为准，不赌短暂的“停止回复”按钮会出现。
        ui.waitUntil(30000) { completedTurn() != null }
        ui.waitForIdle()
        val turn = requireNotNull(completedTurn())
        assertEquals("两次合成调用必须各有一颗回执", 2, turn.toolActivities.count { it.tool == "agent_memory_update" })
        val id = requireNotNull(turn.assistantMessageId)
        val writes = turn.toolActivities.filter { it.tool == "agent_memory_update" }
        // DB commit 先于 AppState 刷新与 Compose 发布；等成品回执胶囊和思考卡真正出现再读界面。
        waitFor("reply-receipt-$id")
        waitFor("thinking-card-message-$id")
        // 两颗回执都必须真的结算成已保存，并各自指向按调用顺序写入的那条记忆。
        assertEquals("两颗回执都要结算成已保存", listOf("success", "success"), writes.map { it.state })
        val memories = runBlocking {
            val db = Store(context, mock.database)
            try { ProcessingRepository(db).memories(turn.friendId) } finally { db.close() }
        }
        assertEquals("两条记忆都要真实落库", 2, memories.size)
        assertEquals("记忆内容必须按调用顺序对应回执", listOf("我叫小周", "我喜欢吃意大利面"),
            writes.map { write -> memories.firstOrNull { it.id == write.memoryId }?.text })
        // 现行成品：思考一张卡在正文上面，回执胶囊在正文下面，胶囊不能落进思考卡里。
        val card = ui.onNodeWithTag("thinking-card-message-$id").getUnclippedBoundsInRoot()
        val body = ui.onNodeWithTag("message-$id").getUnclippedBoundsInRoot()
        val chip = ui.onNodeWithTag("reply-receipt-$id").getUnclippedBoundsInRoot()
        assertTrue("思考卡必须在正文上面：${card.bottom} / ${body.top}", card.bottom <= body.top)
        assertTrue("回执胶囊必须在正文下面：${body.bottom} / ${chip.top}", body.bottom <= chip.top)
        assertTrue("回执胶囊被思考卡包住了", !(chip.top >= card.top && chip.bottom <= card.bottom))
        // 成品不再把「我记住了」胶囊插进思考流：两颗回执只在下方胶囊与抽屉里出现。
        assertTrue("成品不应再出现夹在思考流里的「我记住了」胶囊",
            ui.onAllNodesWithText("我记住了").fetchSemanticsNodes().isEmpty())
        ui.waitUntil(5000) { ui.onAllNodesWithText("记下了 2 件事").fetchSemanticsNodes().isNotEmpty() }
        // 点开胶囊：抽屉按调用顺序列出两条真正存进库里的记忆，点开不改库。
        ui.onNodeWithTag("reply-receipt-$id").performClick()
        ui.waitUntil(20000) { ui.onAllNodesWithText("刚记下的事（2）").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(20000) {
            ui.onAllNodesWithText("我叫小周").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("我喜欢吃意大利面").fetchSemanticsNodes().isNotEmpty()
        }
        val firstSaved = ui.onNodeWithText("我叫小周").getUnclippedBoundsInRoot()
        val secondSaved = ui.onNodeWithText("我喜欢吃意大利面").getUnclippedBoundsInRoot()
        assertTrue("抽屉里两条记忆必须按调用顺序排列：${firstSaved.top} / ${secondSaved.top}", firstSaved.top < secondSaved.top)
        ui.onNodeWithTag("receipt-close").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("receipt-sheet").fetchSemanticsNodes().isEmpty() }
        // 思考卡点开后三段完整，没有被回执吃掉任何一段。
        ui.onNodeWithTag("thinking-toggle-message-$id").performClick()
        ui.waitUntil(5000) {
            ui.onAllNodesWithText("第一段思考。第二段思考。第三段思考。").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
