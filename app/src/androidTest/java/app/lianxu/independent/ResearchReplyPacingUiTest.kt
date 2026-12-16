package app.lianxu.independent

import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 查资料回复落进聊天流的节奏：主聊天同轮回复落库后整条立即完整显示，不回退到第 1 条、不重播；
 * 没有所属 ChatTurn 的旧版独立查资料消息仍逐条冒出，来源回执最后淡入。
 * 时钟手动推进，断言的是首帧状态，不依赖真实等待。
 */
class ResearchReplyPacingUiTest {
    @get:Rule(order=0) val fixture = MockChatFixture()
    @get:Rule(order=1) val ui = createAndroidComposeRule<MainActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val reply = "合成第一段：开馆时间已核对。\n\n合成第二段：夜场停止检票在二十点三十分。\n\n合成第三段：地铁四号口最近。"
    private val evidence = ResearchEvidence("合成来源", "https://synthetic.example/source", "合成摘要。")
    private lateinit var vm: AppState

    private fun open(messageId: Long) {
        ui.mainClock.autoAdvance = false
        ui.activityRule.scenario.onActivity { it.setContent { LianxuTheme(false) { Lianxu(vm) } } }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(15000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
    }

    private fun prepare() {
        ui.runOnIdle { vm = ViewModelProvider(ui.activity)[AppState::class.java] }
        ui.waitUntil(15000) { vm.ready }
    }

    private fun landed(id: Long) {
        ui.runOnIdle { vm.foreground() }
        ui.waitUntil(15000) { vm.messages.any { it.id == id } }
    }

    /** 主聊天同轮：ChatTurn 拥有这条回复，查资料战绩与回复在同一事务里挂上，和真实回复路径一致。 */
    @Test fun sameTurnReplyStaysFullyVisibleAfterLanding() {
        prepare()
        val id = runBlocking {
            val store = Store(context, fixture.database)
            try {
                val ledger = ChatLedger(store)
                val turn = ledger.begin("seed-lin", "今天几点开门", "fixture")
                val taskId=requireNotNull(ResearchTasks(store).submitInline(turn,"今天几点开门","search","stamp","test-owner"){true})
                assertTrue(ledger.finishWithMemory(turn.id, 1, reply, onCompleted = { db ->
                    ResearchTasks.linkInline(db, turn.id, 1, taskId, listOf(evidence),
                        ResearchProgress(), 2, "search", "今天几点开门", "stamp")
                }))
                ledger.all().single { it.id == turn.id }.assistantMessageId!!
            } finally {
                store.close()
            }
        }
        landed(id)
        open(id)
        ui.onNodeWithTag("bubble-$id-0").assertExists()
        ui.onNodeWithTag("bubble-$id-1").assertExists()
        ui.onNodeWithTag("bubble-$id-2").assertExists()
        ui.onNodeWithTag("reply-receipt-$id").assertExists()
        ui.mainClock.advanceTimeBy(60_000)
        ui.waitForIdle()
        ui.onNodeWithTag("bubble-$id-2").assertExists()
        ui.onNodeWithTag("reply-receipt-$id").assertExists()
        ui.mainClock.autoAdvance = true
    }

    /** 旧版独立查资料消息：没有任何 ChatTurn 拥有它，仍然第一条先出、后面逐条冒出，来源最后淡入。 */
    @Test fun legacyResearchReplyStillPacesOneBubbleAtATime() {
        prepare()
        val id = runBlocking {
            val store = Store(context, fixture.database)
            try {
                val ledger = ChatLedger(store)
                val turn = ledger.begin("seed-lin", "今天几点开门", "fixture")
                ledger.finish(turn.id, 1, "我去查一下。")
                val repo = ProcessingRepository(store)
                repo.tx { db ->
                    db.execSQL("INSERT INTO messages(friend_id,body,mine,created) VALUES(?,?,0,?)",
                        arrayOf<Any>("seed-lin", reply, System.currentTimeMillis()))
                    val legacyId = db.rawQuery("SELECT last_insert_rowid()", null).use { it.moveToFirst(); it.getLong(0) }
                    db.execSQL("""INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,
                        stamp,state,steps,followed,evidence,answer,message_id,updated,owner,notified)
                        SELECT ?,friend_id,id,user_message_id,source_revision,attempt,'search',?,'stamp','done',1,0,?,?,?,?,'',1
                        FROM chat_turns WHERE id=?""",
                        arrayOf<Any>("task-legacy", "今天几点开门", JSONArray(listOf(evidence.json())).toString(),
                            reply, legacyId, System.currentTimeMillis(), turn.id))
                    legacyId
                }
            } finally {
                store.close()
            }
        }
        landed(id)
        open(id)
        ui.onNodeWithTag("bubble-$id-0").assertExists()
        ui.onNodeWithTag("bubble-$id-1").assertDoesNotExist()
        ui.onNodeWithTag("reply-receipt-$id").assertDoesNotExist()
        ui.mainClock.advanceTimeBy(60_000)
        ui.waitForIdle()
        ui.onNodeWithTag("bubble-$id-1").assertExists()
        ui.onNodeWithTag("bubble-$id-2").assertExists()
        ui.onNodeWithTag("reply-receipt-$id").assertExists()
        ui.mainClock.autoAdvance = true
    }
}
