package app.lianxu.independent

import android.app.UiModeManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class V236FailedReceiptAndRecallStopAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-236-shots").apply { mkdirs() }

    @get:Rule(order = 0) val fixture = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(1000)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun recallContextFullStopsGracefullyAndLetsModelFinishWithoutFailedReceipt() = runBlocking {
        val dbName = "v236-recall-${System.nanoTime()}.db"
        val store = Store(context, dbName)
        val repo = ProcessingRepository(store)
        try {
            val role = "r236"
            store.add(listOf(Friend(role, "林澄", "测试角色")), false)
            repo.saveMemoryRules(MemoryRules(proactiveRecall = true, adaptiveContext = true))
            val ledger = ChatLedger(store)
            // Compute tight context window: step 0 fits with tools offered, while a 1605-char read overflows.
            val longSource = "旧约书签：" + "记".repeat(1600)
            val srcTurn = ledger.begin(role, longSource, "cfg")
            assertTrue(ledger.finish(srcTurn.id, srcTurn.attempt, "收到了。"))
            val srcId = srcTurn.userMessageId.toString()

            val currentTurn = ledger.begin(role, "帮我翻翻旧约书签", "cfg")
            val refs = repo.references(role, "帮我翻翻旧约书签", currentTurn.userMessageId)
                .copy(valid = emptyList(), pending = emptyList())
            val tools = MemoryTools(repo, currentTurn, "帮我翻翻旧约书签", refs, active = { true })
            val baseRequest = TextChatRequest(
                messages = listOf(WireMessage("system", "设定"), WireMessage("user", "帮我翻翻旧约书签")),
                outputLimit = 256,
            )
            val probeConfig = ModelConfig("cfg", "Synthetic", "custom", "https://example.invalid/v1", "mock", 64000, 256)
            var lo = 1
            var hi = 64000
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (tools.initialCapacityFailure(probeConfig.copy(contextTokens = mid), baseRequest) == null) {
                    hi = mid
                } else {
                    lo = mid + 1
                }
            }
            // Leave only 25 tokens spare: step 0 fits with tools offered, while any recall read envelope overflows.
            val tightConfig = probeConfig.copy(contextTokens = lo + 25)

            val recorded = mutableListOf<ChatToolActivity>()
            var step = 0
            val result = tools.run(
                tightConfig,
                "synthetic-only",
                baseRequest,
                object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        return when (step++) {
                            0 -> {
                                assertTrue("step 0 should offer recall tools", request.tools.any { toolNameOf(it) == "agent_history_read" })
                                TextChatResult.Success(
                                    "",
                                    listOf(
                                        ChatToolCall(
                                            "read-big", "agent_history_read",
                                            JSONObject().put("message_id", srcId).put("before", 0).put("after", 0).toString(),
                                        ),
                                        ChatToolCall(
                                            "search-second", "agent_history_search",
                                            JSONObject().put("query", "旧约书签").toString(),
                                        ),
                                    ),
                                )
                            }
                            1 -> {
                                val toolOutputs = request.messages.filter { it.role == "tool" }.map { JSONObject(it.content) }
                                assertEquals("outputs=$toolOutputs", 2, toolOutputs.size)
                                assertTrue("output0=${toolOutputs[0]}", toolOutputs[0].optBoolean("recall_stopped"))
                                assertEquals("output0=${toolOutputs[0]}", "context_full", toolOutputs[0].optString("reason"))
                                assertEquals("output0=${toolOutputs[0]}", "stopped", toolOutputs[0].optString("status"))
                                assertTrue("output1=${toolOutputs[1]}", toolOutputs[1].optBoolean("recall_stopped"))
                                assertEquals("output1=${toolOutputs[1]}", "context_full", toolOutputs[1].optString("reason"))
                                assertTrue(
                                    "step 1 must drop all recall tools after graceful stop",
                                    request.tools.none { toolNameOf(it) in CompanionRecallBudget.readNames },
                                )
                                TextChatResult.Success("我想起来啦，就不继续翻了。")
                            }
                            else -> error("unexpected step $step")
                        }
                    }
                },
                onToolActivity = { recorded += it },
            )
            assertTrue("expected graceful Success instead of $result", result is TextChatResult.Success)
            assertEquals("我想起来啦，就不继续翻了。", (result as TextChatResult.Success).text)
            assertEquals(2, step)
            assertTrue("no recall activity should be marked failed: $recorded", recorded.none { it.state == "failed" })
            assertTrue(recorded.any { it.tool == "agent_history_read" && it.state == ChatToolActivity.STOPPED })
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test fun failedTurnMergesNineRecallsFiltersUnknownAndCapturesLightAndDarkScreenshots() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }

            val roleId = "seed-lin"
            val store = vm.processing.store
            val repo = vm.processing
            val mergedTurn = runBlocking {
                val memories = (1..9).map { idx ->
                    repo.manualSave(
                        roleId, null,
                        "一起在晚风里聊过的第 $idx 件小事，记得桂花茶和靠窗的座位。",
                        MemoryCategory.STATE_FACT, false, false, MemoryAbout.USER,
                    )
                }
                val ledger = ChatLedger(store)
                val first = ledger.begin(roleId, "帮我回忆一下之前聊过的那些小事", "fixture")
                val activities = memories.mapIndexed { idx, m ->
                    val plain = RecallContentSources.plain(m, "full")
                    val stub = RecallContentRef(
                        kind = "memory", id = m.id, version = m.version, mode = "full",
                        digest = "0".repeat(64), start = 0, length = plain.length,
                    )
                    val ref = stub.copy(digest = stub.digestFor(plain))
                    ChatToolActivity(
                        id = "ok-${idx + 1}", attempt = first.attempt, title = "回想", state = "success",
                        tool = "agent_memory_read", recallRefs = listOf(ref),
                    )
                } + ChatToolActivity(
                    id = "unk-10", attempt = first.attempt, title = "翻找", state = "unknown",
                    tool = "agent_history_search",
                )
                repo.tx { db ->
                    activities.forEach { ChatToolJournal.put(db, first.id, it) }
                }
                assertTrue(ledger.fail(first.id, first.attempt, ChatFailure.CONTEXT_CAPACITY, partialReasoning = "我先翻了前几段回忆，准备整理给你。"))
                first
            }

            runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.refreshChat() }
            ui.runOnIdle {
                vm.open("chat", roleId)
            }
            ui.waitUntil(15000) {
                ui.onAllNodesWithTag("turn-receipt-${mergedTurn.id}").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, ui.onAllNodesWithTag("turn-receipt-${mergedTurn.id}").fetchSemanticsNodes().size)
            ui.onNodeWithTag("turn-receipt-${mergedTurn.id}").assertIsDisplayed()
            assertTrue(ui.onAllNodesWithText("想起了 9 段回忆", substring = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue(ui.onAllNodesWithText("结果未确认", substring = true).fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithText("思考内容", substring = true).fetchSemanticsNodes().isEmpty())
            shot("failed-merged-light")

            ui.onNodeWithTag("turn-receipt-${mergedTurn.id}").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("receipt-sheet").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("receipt-sheet").assertIsDisplayed()
            assertTrue(ui.onAllNodesWithText("结果未确认", substring = true).fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithText("第 1 件小事", substring = true).fetchSemanticsNodes().isNotEmpty())
            shot("failed-sheet-light")

            ui.onNodeWithTag("receipt-close").performClick()
            ui.waitUntil(8000) { ui.onAllNodesWithTag("receipt-sheet").fetchSemanticsNodes().isEmpty() }

            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
            ui.waitUntil(20000) { context.resources.configuration.isNightModeActive }
            ui.waitUntil(15000) { vm.ready && vm.page == "chat" }
            ui.waitUntil(15000) { ui.onAllNodesWithTag("turn-receipt-${mergedTurn.id}").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, ui.onAllNodesWithTag("turn-receipt-${mergedTurn.id}").fetchSemanticsNodes().size)
            assertTrue(ui.onAllNodesWithText("结果未确认", substring = true).fetchSemanticsNodes().isEmpty())
            shot("failed-merged-dark")

            // Verify a failed turn containing only an unknown read-only recall renders no receipt pill and no 结果未确认.
            val unknownOnlyTurn = runBlocking {
                val ledger = ChatLedger(store)
                val second = ledger.begin(roleId, "再帮我翻一次", "fixture")
                repo.tx { db ->
                    ChatToolJournal.put(
                        db, second.id,
                        ChatToolActivity(
                            id = "only-unk", attempt = second.attempt, title = "翻找", state = "unknown",
                            tool = "agent_history_search",
                        ),
                    )
                }
                assertTrue(ledger.fail(second.id, second.attempt, ChatFailure.TIMEOUT))
                second
            }
            runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.refreshChat() }
            ui.waitUntil(10000) {
                vm.turns.firstOrNull { it.id == unknownOnlyTurn.id }?.state == TurnState.FAILED &&
                    ui.onAllNodesWithText("再帮我翻一次", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(ui.onAllNodesWithTag("turn-receipt-${unknownOnlyTurn.id}").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithText("结果未确认", substring = true).fetchSemanticsNodes().isEmpty())
        } finally {
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
        }
    }
}
