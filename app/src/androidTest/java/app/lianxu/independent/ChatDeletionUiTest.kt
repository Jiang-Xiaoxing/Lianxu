package app.lianxu.independent

import android.content.ContentValues
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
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

    private fun seedMergedGroup(repo: ProcessingRepository, count: Int = 24): List<Long> {
        val db = repo.store.writableDatabase
        val base = (System.currentTimeMillis() / 60_000L) * 60_000L + 1_000L
        return (1..count).map { i ->
            db.insertOrThrow("messages", null, ContentValues().apply {
                put("friend_id", role)
                put("body", "合并气泡${i}上段。\n\n合并气泡${i}下段。")
                put("mine", 0)
                put("created", base + i * 100L)
            })
        }
    }

    private fun hold(id: Long, segment: Int = 0) {
        ui.onNodeWithTag("bubble-$id-$segment", true).performScrollTo().performTouchInput { longClick() }
    }

    private fun tag(name: String) = ui.onNodeWithTag(name)
    private fun waitTag(name: String, timeout: Long = 10_000) =
        ui.waitUntil(timeout) { runCatching { ui.onNodeWithTag(name).assertExists() }.isSuccess }

    private fun shot(name: String, suffix: String? = captureMode) {
        val mode = captureMode ?: return
        ui.waitForIdle()
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        try {
            assertEquals(1080, bitmap.width)
            assertEquals(2400, bitmap.height)
            val filename = if (suffix.isNullOrEmpty()) "$name.png" else "$name-$suffix.png"
            File(ui.activity.filesDir, filename).outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    @Test fun singleDeleteKeepsTheOtherBubblesAndLastBubbleUsesWholeMessageConfirmation() {
        val reply = open { ledger, _ ->
            listOf(ledger.spoken("今天终于可以慢慢走回家。", "这一句先删掉。\n\n风从街角吹过来。\n\n记得看看今晚的月亮。"))
        }.single()
        val id = requireNotNull(reply.assistantMessageId)
        hold(id)
        tag("chat-menu-delete").performClick()
        ui.onNodeWithText("删除这条气泡？").assertIsDisplayed()
        ui.onNodeWithText("删除后无法恢复。").assertIsDisplayed()
        tag("chat-delete-memory-option").assertDoesNotExist()
        shot("bubble-confirm")
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == id && it.text == "风从街角吹过来。\n\n记得看看今晚的月亮。" } }
        ui.onNodeWithText("这一句先删掉。", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("bubble-$id-0", true).assertIsDisplayed()
        ui.onNodeWithTag("bubble-$id-1", true).assertIsDisplayed()
        ui.onNodeWithTag("bubble-$id-2", true).assertDoesNotExist()
        shot("bubble-retained")

        ui.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithText("这一句先删掉。", substring = true).assertDoesNotExist()
        ui.onNodeWithText("风从街角吹过来。", substring = true).assertIsDisplayed()
        ui.runOnUiThread { vm.open("chat", role) }
        hold(id, 1)
        tag("chat-menu-delete").performClick()
        ui.onNodeWithText("删除这条气泡？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == id && it.text == "风从街角吹过来。" } }

        hold(id)
        tag("chat-menu-delete").performClick()
        ui.onNodeWithText("删除这条消息？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == id && it.deleted } }
        ui.onNodeWithText("风从街角吹过来。").assertDoesNotExist()
    }

    @Test fun deletingThePlayingVoiceKeepsTextAndTheOtherCachedVoice() {
        val parts = listOf(ReplyPart("开头保留", false), ReplyPart("要删的语音", true), ReplyPart("保留的语音", true))
        val body = OrderedChatReply.body(parts)
        val layout = OrderedChatReply.encode(parts)
        val wav = testVoiceWav(ui.activity.cacheDir, "delete-voice")
        val files = mutableListOf<File>()
        try {
            val turn = open { ledger, _ ->
                val pending = ledger.begin(role, "请你说两句。", "fixture")
                check(ledger.finishWithMemory(pending.id, 1, body, onCompleted = { OrderedChatReply.save(it, pending.id, layout) }))
                for (i in listOf(1, 2)) {
                    val file = ChatVoiceDelivery.file(ui.activity, OrderedChatReply.audioKey(pending, body, i))
                    files += file
                    wav.copyTo(file, overwrite = true)
                }
                listOf(ledger.all().single { it.id == pending.id })
            }.single()
            val id = requireNotNull(turn.assistantMessageId)
            val voices = ui.onAllNodesWithTag("chat-voice-bubble")
            ui.waitUntil(7000) { voices.fetchSemanticsNodes().size == 2 }
            voices[0].performClick()
            ui.waitUntil(7000) { ui.onAllNodes(hasStateDescription("正在播放")).fetchSemanticsNodes().isNotEmpty() }
            voices[0].performTouchInput { longClick() }
            tag("chat-menu-delete").performClick()
            ui.onNodeWithText("删除这条气泡？").assertIsDisplayed()
            tag("chat-delete-confirm").performClick()
            ui.waitUntil(7000) { vm.messages.any { it.id == id && it.text == "开头保留\n\n保留的语音" } &&
                voices.fetchSemanticsNodes().size == 1 }
            voices[0].assert(hasStateDescription("待播放"))
            ui.onAllNodes(hasStateDescription("正在播放")).assertCountEquals(0)
            tag("reply-part-0").assertIsDisplayed()
        } finally {
            wav.delete()
            files.forEach { it.delete() }
        }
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
        // The bar is a single full-width pill now; the old trailing hint is gone.
        tag("chat-delete-selected").assertIsDisplayed()
        ui.onAllNodesWithText("点任意气泡可继续增减").assertCountEquals(0)
        tag("chat-select-$replyId-text-1").assertIsOn()
        tag("chat-select-$replyId-text-0").assertIsOff()
        tag("chat-input-bar").assertDoesNotExist()
        tag("chat-select-$replyId-text-1").performClick().assertIsOff()
        tag("chat-delete-selected").assertIsNotEnabled()
        tag("chat-select-$replyId-text-1").performClick().assertIsOn()
        tag("chat-select-${second.userMessageId}").assertIsOff().performTouchInput { click(center) }
        tag("chat-select-${second.userMessageId}").assertIsOn()
        tag("chat-select-${last.userMessageId}").performClick()
        tag("chat-selection-count").assertTextEquals("已选 3 条")
        shot("selection")
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 3 条内容？").assertIsDisplayed()
        tag("chat-delete-cancel").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        tag("chat-delete-confirm").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        ui.onNodeWithText("周六一起去海边散步。").assertIsDisplayed()
        ui.onNodeWithText("人工锁定 · 保留").assertIsDisplayed()
        tag("chat-delete-memory-option").assertIsOn()
        // Captured in the same light run as the other evidence shots.
        shot("confirm-memory")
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
        tag("chat-delete-cancel").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        tag("chat-delete-confirm").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        if (captureMode == "light") shot("confirm-plain")
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == first.userMessageId && it.deleted } }
        ui.onNodeWithText("昨晚回家看见了晚霞。").assertDoesNotExist()
        ui.onNodeWithText("给心情留一个好一点的落脚处。").assertIsDisplayed()
        ui.onNodeWithText("【已撤回】").assertDoesNotExist()

        hold(replyId, segment = 0)
        tag("chat-menu-select").performClick()
        tag("chat-select-$replyId-text-0").assertIsOn()
        tag("chat-select-$replyId-text-1").performClick().assertIsOn()
        tag("chat-select-${second.userMessageId}").performClick()
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 3 条消息？").assertIsDisplayed()
        tag("chat-delete-memory-option").performClick().assertIsOff()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.count { it.deleted } == 3 }
        tag("chat-selection-count").assertDoesNotExist()
        tag("chat-input-bar").assertIsDisplayed()
        val memory = runBlocking { vm.processing.memories(role).single { it.id == "shore" } }
        assertEquals(MemoryLife.ACTIVE, memory.life)
        assertTrue(!memory.valid)
    }

    @Test fun spacingIsUnified12dpAndPerBubbleMultiSelectDeletesOnlySelectedBubbles() {
        val (plainTurn, stickerTurn) = open { ledger, repo ->
            val store = repo.store
            assertTrue(Stickers.add(store, StickerFixtures.png("🐱", "抱着", 0xfff6debd.toInt()).inputStream()))
            val entry = Stickers.list(store.readableDatabase).single()
            assertTrue(Stickers.update(store.writableDatabase, entry, "抱着"))
            val snap = StickerSnapshot(entry.hash, "抱着", entry.origin)

            val t1 = ledger.spoken(
                "洗完啦，过来看看你",
                "哟，洗完啦\n\n还湿着头发就跑来看我了吧\n\n擦干没有，不许滴着水玩手机"
            )
            val t2Pending = ledger.begin(role, "擦干啦，快发个表情看看", "fixture")
            val parts = listOf(ReplyPart("行吧算你乖", false), ReplyPart("", false, true), ReplyPart("那奖励你一个抱抱", false))
            val layout = OrderedChatReply.encode(parts)
            check(
                ledger.finishWithMemory(
                    t2Pending.id, 1, OrderedChatReply.body(parts),
                    onCompleted = { OrderedChatReply.save(it, t2Pending.id, layout) },
                    displayReasoning = "", sticker = snap, layout = layout
                )
            )
            listOf(t1, ledger.all().single { it.id == t2Pending.id })
        }
        val plainId = requireNotNull(plainTurn.assistantMessageId)
        val stickerId = requireNotNull(stickerTurn.assistantMessageId)

        val b0 = ui.onNodeWithTag("bubble-$plainId-0", true).getUnclippedBoundsInRoot()
        val b1 = ui.onNodeWithTag("bubble-$plainId-1", true).getUnclippedBoundsInRoot()
        val b2 = ui.onNodeWithTag("bubble-$plainId-2", true).getUnclippedBoundsInRoot()
        val gap01 = b1.top - b0.bottom
        val gap12 = b2.top - b1.bottom
        assertTrue("plain gap 0-1 should be ~12dp, was $gap01", gap01.value in 10.5f..13.5f)
        assertTrue("plain gap 1-2 should be ~12dp, was $gap12", gap12.value in 10.5f..13.5f)
        if (captureMode == "spacing") shot("chat-spacing-12dp", suffix = "")

        hold(plainId, segment = 1)
        tag("chat-menu-select").performClick()
        tag("chat-selection-count").assertTextEquals("已选 1 条")
        tag("chat-delete-selected").assertIsDisplayed()
        ui.onAllNodesWithText("点任意气泡可继续增减").assertCountEquals(0)
        tag("chat-select-$plainId-text-0").assertIsOff()
        tag("chat-select-$plainId-text-1").assertIsOn()
        tag("chat-select-$plainId-text-2").assertIsOff()

        tag("chat-select-$stickerId-sticker-1").performScrollTo().performClick().assertIsOn()
        tag("chat-selection-count").assertTextEquals("已选 2 条")
        if (captureMode == "spacing") shot("chat-multiselect-bubbles", suffix = "")

        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 2 条气泡？").assertIsDisplayed()
        tag("chat-delete-memory-option").assertDoesNotExist()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) {
            vm.messages.any { it.id == plainId && it.text == "哟，洗完啦\n\n擦干没有，不许滴着水玩手机" } &&
                vm.messages.any { it.id == stickerId && it.sticker == null && it.text == "行吧算你乖\n\n那奖励你一个抱抱" }
        }
        tag("chat-selection-count").assertDoesNotExist()
        ui.onNodeWithText("还湿着头发就跑来看我了吧").assertDoesNotExist()
        ui.onNodeWithText("哟，洗完啦", substring = true).assertIsDisplayed()
        ui.onNodeWithText("擦干没有，不许滴着水玩手机", substring = true).assertIsDisplayed()
        ui.onNodeWithText("那奖励你一个抱抱", substring = true).assertIsDisplayed()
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

    @Test fun partialDeleteOfQuotedTextBubbleClearsDraftQuote() {
        val (first, second) = open { ledger, _ ->
            listOf(
                ledger.spoken("第一轮聊聊", "单删引用这一段。\n\n单删保留另一段。"),
                ledger.spoken("第二轮聊聊", "多选引用这一段。\n\n多选保留另一段。")
            )
        }
        val firstId = requireNotNull(first.assistantMessageId)
        val secondId = requireNotNull(second.assistantMessageId)

        // Single-bubble deletion clears draft quote targeting that edited message
        hold(firstId, segment = 0)
        tag("chat-menu-quote").performClick()
        tag("chat-composer-quote").assertIsDisplayed()
        hold(firstId, segment = 0)
        tag("chat-menu-delete").performClick()
        ui.onNodeWithText("删除这条气泡？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == firstId && !it.deleted && it.text == "单删保留另一段。" } }
        tag("chat-composer-quote").assertDoesNotExist()

        // Multi-select partial bubble deletion also clears draft quote targeting that edited message
        hold(secondId, segment = 0)
        tag("chat-menu-quote").performClick()
        tag("chat-composer-quote").assertIsDisplayed()
        hold(secondId, segment = 0)
        tag("chat-menu-select").performClick()
        tag("chat-select-$secondId-text-0").assertIsOn()
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 1 条气泡？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7000) { vm.messages.any { it.id == secondId && !it.deleted && it.text == "多选保留另一段。" } }
        tag("chat-composer-quote").assertDoesNotExist()
    }

    @Test fun cancelledSelectionRestoreDoesNotStickAnchorAndNewMessageFollowsBottom() {
        val turns = open { ledger, _ ->
            (1..14).map { i -> ledger.spoken("填充消息$i。", "回复内容$i。\n\n第二段$i。") }
        }
        val first = requireNotNull(turns.first().assistantMessageId)
        ui.onNodeWithTag("chat-history").performScrollToIndex(0)
        ui.waitForIdle()
        ui.onNodeWithTag("bubble-$first-0", true).assertIsDisplayed()
        hold(first, 0)
        tag("chat-menu-select").performClick()
        waitTag("chat-selection-count")
        // Exit selection and immediately drag: the user gesture takes ownership and cancels the restore.
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithTag("chat-history").performTouchInput {
            val cx = center.x
            val cy = height * 0.72f
            down(Offset(cx, cy))
            moveBy(Offset(0f, -280f), delayMillis = 80)
            moveBy(Offset(0f, -140f), delayMillis = 40)
            up()
        }
        ui.waitForIdle()
        ui.waitUntil(5_000) { runCatching { ui.onNodeWithTag("chat-selection-count").assertDoesNotExist() }.isSuccess }
        val newId = runBlocking {
            val id = vm.processing.store.writableDatabase.insertOrThrow("messages", null, ContentValues().apply {
                put("friend_id", role)
                put("body", "新消息应该滚到底部。")
                put("mine", 1)
                put("created", System.currentTimeMillis())
            })
            withContext(Dispatchers.Main) { vm.refreshChat() }
            id
        }
        ui.waitUntil(7_000) { runCatching { ui.onNodeWithTag("bubble-$newId-0", true).assertIsDisplayed() }.isSuccess }
    }

    @Test fun longMergedGroupMultiSelectAndDeleteAnchorVisibleBubble() {
        val ids = mutableListOf<Long>()
        open { _, repo ->
            ids += seedMergedGroup(repo, 24)
            emptyList()
        }
        val target = ids[11]
        val node = ui.onNodeWithTag("bubble-$target-0", true)
        node.performScrollTo()
        ui.waitForIdle()
        node.assertIsDisplayed()
        val before = node.getUnclippedBoundsInRoot()
        hold(target, 0)
        tag("chat-menu-select").performClick()
        waitTag("chat-select-$target-text-0")
        ui.waitForIdle()
        // The selection timeline turns the long merged group into standalone rows; the visible bubble stays put.
        ui.onNodeWithTag("chat-select-$target-text-0").assertIsDisplayed()
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 1 条气泡？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7_000) { vm.messages.any { it.id == target && !it.deleted && it.text == "合并气泡12下段。" } }
        ui.waitForIdle()
        val afterNode = ui.onNodeWithTag("bubble-$target-0", true)
        afterNode.assertIsDisplayed()
        val after = afterNode.getUnclippedBoundsInRoot()
        assertTrue(
            "长合并组删除后应保持原可见区域 before=${before.top} after=${after.top}",
            kotlin.math.abs(after.top.value - before.top.value) < 160f,
        )
    }

    @Test fun jumpToBottomThenSelectAndDeleteKeepsBottomViewport() {
        val turns = open { ledger, _ ->
            (1..23).map { i -> ledger.spoken("历史消息$i。", "回复历史$i。\n\n第二段$i。") } +
                ledger.spoken("历史消息24。", "底部最后一条。")
        }
        val old = requireNotNull(turns[2].assistantMessageId)
        val bottomTurn = turns.last()
        val bottom = requireNotNull(bottomTurn.assistantMessageId)
        val previous = bottomTurn.userMessageId
        ui.onNodeWithTag("chat-history").performScrollToIndex(6)
        ui.waitForIdle()
        ui.onNodeWithTag("bubble-$old-0", true).assertIsDisplayed()
        // Jump from the old page to the bottom; the old bubbles are recycled with stale bounds left behind.
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-jump-bottom").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-jump-bottom").performClick()
        ui.waitUntil(8_000) { runCatching { ui.onNodeWithTag("bubble-$bottom-0", true).assertIsDisplayed() }.isSuccess }
        ui.waitForIdle()
        hold(bottom, 0)
        tag("chat-menu-select").performClick()
        waitTag("chat-select-$bottom")
        ui.waitForIdle()
        ui.onNodeWithTag("chat-select-$bottom").assertIsDisplayed()
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 1 条消息？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7_000) { vm.messages.any { it.id == bottom && it.deleted } }
        ui.waitForIdle()
        ui.waitUntil(5_000) { runCatching { ui.onNodeWithTag("bubble-$previous-0", true).assertIsDisplayed() }.isSuccess }
        assertTrue(
            "旧气泡残留坐标不得在多选/删除后把视口拉回旧页",
            runCatching { ui.onNodeWithTag("bubble-$old-0", true).assertIsDisplayed() }.isFailure,
        )
    }

    @Test fun deletingAllVisibleMessagesAnchorsTheNextSurvivingNeighborNearTheTop() {
        val turns = open { ledger, _ ->
            (1..14).map { i -> ledger.spoken("历史用户$i。", "历史回复$i。") }
        }
        val ids = turns.flatMap { listOfNotNull(it.userMessageId, it.assistantMessageId) }
        assertEquals(28, ids.size)
        ui.onNodeWithTag("chat-history").performScrollToIndex(10)
        ui.waitForIdle()
        val firstVisible = ids.first { runCatching { ui.onNodeWithTag("bubble-$it-0", true).assertIsDisplayed() }.isSuccess }
        hold(firstVisible, 0)
        tag("chat-menu-select").performClick()
        waitTag("chat-selection-count")
        ui.waitForIdle()
        val visible = ids.filter { runCatching { ui.onNodeWithTag("chat-select-$it").assertIsDisplayed() }.isSuccess }
        assertTrue("middle viewport must expose several messages: $visible", visible.size >= 3)
        assertTrue("first message must be offscreen", ids.first() !in visible)
        for (id in visible) {
            if (id != firstVisible) tag("chat-select-$id").performClick()
        }
        tag("chat-selection-count").assertTextEquals("已选 ${visible.size} 条")
        tag("chat-delete-selected").performClick()
        ui.onNodeWithText("删除所选 ${visible.size} 条消息？").assertIsDisplayed()
        tag("chat-delete-confirm").performClick()
        ui.waitUntil(7_000) { visible.all { id -> vm.messages.any { it.id == id && it.deleted } } }
        ui.waitForIdle()
        val lastVisiblePos = visible.maxOf { ids.indexOf(it) }
        val nextId = ids[lastVisiblePos + 1]
        val next = ui.onNodeWithTag("bubble-$nextId-0", true)
        next.assertIsDisplayed()
        val historyTop = ui.onNodeWithTag("chat-history").getUnclippedBoundsInRoot().top
        val nextTop = next.getUnclippedBoundsInRoot().top
        assertTrue("紧邻幸存邻居应锚定在视口顶部附近，historyTop=$historyTop nextTop=$nextTop", nextTop.value - historyTop.value < 140f)
        assertTrue("不得跳回列表顶部", runCatching { ui.onNodeWithTag("bubble-${ids.first()}-0", true).assertIsDisplayed() }.isFailure)
    }
}
