package app.lianxu.independent

import android.app.UiModeManager
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** Device UI acceptance for Qizhi readiness states, arch portrait, chat receipts/live capsule, private style, summary privacy and screenshots. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class QizhiStewardUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-218-shots").apply { mkdirs() }
    private val responder = AtomicReference<suspend (TextChatRequest) -> TextChatResult> { TextChatResult.Success("收到") }
    private val requests = CopyOnWriteArrayList<TextChatRequest>()

    @get:Rule(order = 0) val fixture = MockChatFixture(clientFactory = {
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                requests += request
                return responder.get().invoke(request)
            }
        }
    }, wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        QizhiPreferences(context).saveStyle(QizhiStyle.TSUNDERE)
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun openSettings() {
        ui.runOnIdle { vm.home(); vm.tab = 2 }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("settings-home").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun openQizhiFromSettings() {
        openSettings()
        ui.onNodeWithTag("settings-qizhi-steward").performScrollTo().assertIsDisplayed().performClick()
        ui.waitUntil(15000) { vm.page == "qizhi-steward" }
    }

    private fun waitTag(tag: String, timeout: Long = 15000) =
        ui.waitUntil(timeout) { runCatching { ui.onNodeWithTag(tag).assertExists(); true }.getOrDefault(false) }

    private fun waitGone(tag: String, timeout: Long = 15000) =
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty() }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(3600)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun clipboardText(): String {
        val manager = context.getSystemService(ClipboardManager::class.java)
        return manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    @Test fun a_settingsQizhiEntryAndNoApiGuideState() {
        app()
        val vault = ModelVault(context, fixture.namespace)
        vault.list().forEach { vault.delete(it.id) }
        openSettings()
        val row = ui.onNodeWithTag("settings-qizhi-steward").performScrollTo()
        row.assertIsDisplayed()
        ui.onNodeWithText("栖枝").assertIsDisplayed()
        ui.onNodeWithText("有问必答").assertIsDisplayed()
        ui.onNodeWithText("栖枝 · 恋叙管家").assertDoesNotExist()
        shot("settings-qizhi-entry")
        row.performClick()
        waitTag("qizhi-guide-no-api")
        ui.onNodeWithTag("qizhi-arch-portrait").assertIsDisplayed()
        ui.onNodeWithText("✦ 栖枝 ✦").assertExists()
        ui.onNodeWithText("去添加 API 配置 ›").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-step-progress").assertExists()
        ui.onNodeWithText("● 添加 API").assertExists()
        ui.onNodeWithText("○ 选定用途").assertExists()
        ui.onNodeWithTag("qizhi-guide-link").assertTextEquals("第一次配？看看使用指南 ›")
        ui.onNodeWithTag("qizhi-input").assertDoesNotExist()
        ui.onNodeWithText("新对话").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-settings-open").assertIsDisplayed()
        shot("qizhi-guide-no-api")

        ui.onNodeWithTag("qizhi-settings-open").performClick()
        waitTag("qizhi-settings-page")
        ui.onNodeWithTag("qizhi-settings-guide").performClick()
        waitTag("qizhi-guide-sheet")
        ui.onNodeWithTag("qizhi-guide-api").assertExists()
        ui.onNodeWithTag("qizhi-copy-summary").assertExists().assertTextEquals("复制排查摘要（不含密钥与聊天）")
        ui.onNodeWithTag("qizhi-guide-list").performScrollToNode(hasTestTag("qizhi-guide-backup"))
        ui.onNodeWithTag("qizhi-guide-backup").assertExists()
        ui.onNodeWithContentDescription("关闭使用指南").performClick()
        waitGone("qizhi-guide-sheet", 8000)

        ui.onNodeWithTag("qizhi-style-gentle").performClick()
        assertEquals(QizhiStyle.GENTLE, QizhiPreferences(context).style())
        ui.onNodeWithTag("qizhi-settings-back").performClick()
        waitTag("qizhi-guide-no-api")
        val dbKeys = vm.processing.store.readableDatabase.rawQuery("SELECT key FROM preferences WHERE key LIKE '%qizhi%'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertTrue(dbKeys.isEmpty())
    }

    @Test fun b_noPurposeGuideOpensModelsPurposesAndReturnRefreshesReady() {
        app()
        val fixtureVault = ModelVault(context, fixture.namespace)
        fixtureVault.setPurpose(ModelPurpose.CHAT, "")
        openQizhiFromSettings()
        waitTag("qizhi-guide-no-purpose")
        ui.onNodeWithTag("qizhi-arch-portrait").assertIsDisplayed()
        ui.onNodeWithText("去选择「聊天」用途 ›").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-step-progress").assertExists()
        ui.onNodeWithText("✓ 已添配置").assertExists()
        ui.onNodeWithText("● 选「聊天」用途").assertExists()
        ui.onNodeWithTag("qizhi-guide-link").assertTextEquals("用途怎么分？看看使用指南 ›")
        shot("qizhi-guide-no-purpose")
        ui.onNodeWithTag("qizhi-primary-action").performClick()
        ui.waitUntil(12000) { vm.page == "models-purposes" }
        fixtureVault.setPurpose(ModelPurpose.CHAT, "fixture")
        ui.runOnIdle { vm.back() }
        ui.waitUntil(12000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready")
        ui.onNodeWithTag("qizhi-arch-portrait").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-health-toggle").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-quick-voice").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-health-toggle").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-arch-badge").assertExists()
    }

    @Test fun c_readyHomePureChatReceiptLiveOverlayPrivacyAndScreenshots() {
        app()
        val store = vm.processing.store
        runBlocking {
            vm.processing.tx { db ->
                vm.processing.saveMemory(db, StoredMemory("secret-memory", "seed-lin", MemoryCategory.STATE_FACT,
                    "记忆原文哨兵_不要进摘要", manual = true))
            }
        }
        openQizhiFromSettings()
        waitTag("qizhi-home-ready")
        shot("qizhi-home-ready")
        ui.onNodeWithTag("qizhi-arch-portrait").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-arch-badge").assertExists()
        ui.onNodeWithText("✦ 栖枝 ✦").assertExists()
        ui.onNodeWithTag("qizhi-home-hint").assertTextEquals("配置、用法或报错，都可以直接问")
        ui.onNodeWithTag("qizhi-health-toggle").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-quick-voice").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-quick-vector").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-quick-guide").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-input").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-send").assertIsDisplayed()

        val gate = CompletableDeferred<Unit>()
        responder.set {
            if (requests.size == 1) TextChatResult.Success("先查一下本机状态。", listOf(ChatToolCall("health-1", "read_health_report", "{}")))
            else {
                gate.await()
                TextChatResult.Success("查清了，状态正常。\n[actions:open_thinking_display]", emptyList())
            }
        }
        ui.onNodeWithTag("qizhi-input").performTextInput("帮我看看状态")
        ui.onNodeWithTag("qizhi-input").assertTextContains("帮我看看状态")
        ui.onNodeWithTag("qizhi-send").assertIsEnabled().performClick()
        ui.waitUntil(10000) { requests.size >= 2 }
        waitTag("qizhi-live-capsule")
        ui.onNodeWithTag("qizhi-live-title", useUnmergedTree = true).assertTextEquals("正在查看软件状态…")
        ui.onNodeWithTag("qizhi-replying").assertDoesNotExist()
        ui.waitUntil(3000) {
            val bubble = ui.onAllNodesWithTag("qizhi-user-bubble-1").fetchSemanticsNodes().firstOrNull()?.boundsInRoot
            val capsule = ui.onAllNodesWithTag("qizhi-live-capsule").fetchSemanticsNodes().firstOrNull()?.boundsInRoot
            bubble != null && capsule != null && bubble.top >= capsule.bottom
        }
        shot("qizhi-chat-live-capsule")

        ui.onNodeWithTag("qizhi-live-capsule").performClick()
        waitTag("qizhi-live-card")
        waitTag("qizhi-live-step-0")
        ui.onNodeWithTag("qizhi-live-step-label-0", useUnmergedTree = true).assertTextEquals("已查看软件状态")
        ui.onNodeWithTag("qizhi-live-step-count-0", useUnmergedTree = true).assertTextEquals("完成")
        gate.complete(Unit)
        ui.waitUntil(15000) { ui.onAllNodesWithTag("qizhi-action-open_thinking_display").fetchSemanticsNodes().isNotEmpty() }
        SystemClock.sleep(2000)
        ui.waitForIdle()
        // An expanded live card stays until the user collapses it.
        ui.onNodeWithTag("qizhi-live-card").assertExists()
        ui.onNodeWithTag("qizhi-live-collapse").performClick()
        waitGone("qizhi-live-capsule", 5000)
        ui.onNodeWithTag("qizhi-live-card").assertDoesNotExist()

        assertEquals(2, requests.size)
        assertTrue(requests.all { it.omitPayloadLogs })
        assertEquals(1, requests.map { it.conversationId }.distinct().size)
        assertEquals(
            setOf("read_help_topic", "read_health_report", "read_recent_diagnostics", "read_recent_turns", "update_qizhi_memory"),
            requests.first().tools.map { toolNameOf(it) }.toSet(),
        )
        ui.onNodeWithTag("qizhi-settings-open").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-new-chat").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-trace-2").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-receipt-2").assertIsDisplayed().assertTextContains("核对了 1 项记录", substring = true)
        ui.onNodeWithTag("qizhi-receipt-2").performClick()
        waitTag("qizhi-evidence-sheet")
        ui.onNodeWithTag("qizhi-evidence-0").assertExists()
        ui.onNodeWithText("读取本机离线健康快照（不含密钥与正文）", substring = true).assertExists()
        ui.onNodeWithContentDescription("关闭核对记录").performClick()
        waitGone("qizhi-evidence-sheet", 8000)
        shot("qizhi-chat-active")

        ui.onNodeWithTag("qizhi-action-open_thinking_display").performClick()
        waitTag("thinking-display-sheet")
        ui.onNodeWithTag("thinking-demo-card").assertExists()
        ui.onNodeWithTag("thinking-demo-chevron").assertExists()
        shot("thinking-display-sheet")
        ui.onNodeWithTag("thinking-mode-collapsed").performClick()
        ui.onNodeWithTag("thinking-save").performClick()
        ui.waitUntil(8000) { runBlocking { ThinkingDisplay.current(store) } == ThinkingDisplay.COLLAPSED }
        waitGone("thinking-display-sheet", 8000)
        ui.onNodeWithTag("qizhi-settings-open").performClick()
        waitTag("qizhi-settings-page")
        ui.onNodeWithTag("qizhi-new-chat").performScrollTo().performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready")
        ui.onNodeWithTag("qizhi-health-toggle").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-home-hint").performClick()
        waitTag("qizhi-settings-page")
        ui.onNodeWithTag("qizhi-settings-guide").performClick()
        waitTag("qizhi-guide-sheet")
        ui.onNodeWithTag("qizhi-copy-summary").performClick()
        waitTag("qizhi-copied")
        val summary = clipboardText()
        assertTrue(summary.contains("恋叙 · 栖枝排查摘要"))
        for (sentinel in listOf("synthetic-key-only", "记忆原文哨兵_不要进摘要", "聊天正文哨兵_不要进摘要")) {
            assertFalse(sentinel, summary.contains(sentinel))
        }
    }

    @Test fun d_stopAndNewChatDiscardLateReplyAndNewChatClearsStorage() {
        app()
        openQizhiFromSettings()
        waitTag("qizhi-home-ready")
        val sessionStore = QizhiSessionStore(context, vm.processing.store, fixture.namespace)
        responder.set { TextChatResult.Success("第一轮已经完成。") }
        ui.onNodeWithTag("qizhi-input").performTextInput("先记住这一轮")
        ui.onNodeWithTag("qizhi-send").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText("第一轮已经完成。", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitUntil(10000) { runBlocking { sessionStore.load()?.messages?.size == 2 } }

        val late = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        responder.set {
            try {
                late.await()
                TextChatResult.Success("LATE_REPLY_SENTINEL")
            } catch (_: CancellationException) {
                cancelled.complete(Unit)
                TextChatResult.Success("LATE_REPLY_SENTINEL")
            }
        }
        ui.onNodeWithTag("qizhi-input").performTextInput("停止测试")
        ui.onNodeWithTag("qizhi-send").performClick()
        waitTag("qizhi-stop")
        waitTag("qizhi-typing-bubble")
        ui.onNodeWithTag("qizhi-stop").performClick()
        late.complete(Unit)
        ui.waitUntil(5000) { cancelled.isCompleted }
        SystemClock.sleep(500)
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("LATE_REPLY_SENTINEL", substring = true).fetchSemanticsNodes().isEmpty())
        waitTag("qizhi-send")
        assertTrue(ui.onAllNodesWithTag("qizhi-typing-bubble").fetchSemanticsNodes().isEmpty())
        assertTrue(ui.onAllNodesWithTag("qizhi-live-capsule").fetchSemanticsNodes().isEmpty())
        val afterStop = runBlocking { sessionStore.load() }
        assertNotNull(afterStop)
        assertEquals(2, afterStop!!.messages.size)
        val sessionFile = QizhiSessionStore.fileIn(
            context.noBackupFilesDir, vm.processing.store.databaseFileName, fixture.namespace,
        )
        assertFalse(sessionFile.readText(Charsets.UTF_8).contains("LATE_REPLY_SENTINEL"))

        val gate = CompletableDeferred<Unit>()
        val newChatCancelled = CompletableDeferred<Unit>()
        responder.set {
            try {
                gate.await()
                TextChatResult.Success("LATE_REPLY_SENTINEL")
            } catch (_: CancellationException) {
                newChatCancelled.complete(Unit)
                TextChatResult.Success("LATE_REPLY_SENTINEL")
            }
        }
        ui.onNodeWithTag("qizhi-input").performTextInput("新对话测试")
        ui.onNodeWithTag("qizhi-send").performClick()
        waitTag("qizhi-stop")
        ui.onNodeWithTag("qizhi-settings-open").performClick()
        waitTag("qizhi-settings-page")
        ui.onNodeWithTag("qizhi-new-chat").performScrollTo().performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready")
        gate.complete(Unit)
        ui.waitUntil(5000) { newChatCancelled.isCompleted }
        SystemClock.sleep(400)
        ui.waitForIdle()
        assertTrue(ui.onAllNodesWithText("LATE_REPLY_SENTINEL", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(vm.qizhiSession.messages.isEmpty())
        assertFalse(vm.qizhiSession.busy)
        ui.waitUntil(10000) { !sessionFile.exists() }
        assertNull(runBlocking { sessionStore.load() })
    }

    @Test fun e_collapsedLiveCapsuleFadesShortlyAfterCompletion() {
        app()
        openQizhiFromSettings()
        waitTag("qizhi-home-ready")
        val gate = CompletableDeferred<Unit>()
        responder.set {
            if (requests.size == 1) TextChatResult.Success("先看看。", listOf(ChatToolCall("health-e", "read_health_report", "{}")))
            else {
                gate.await()
                TextChatResult.Success("看好了。", emptyList())
            }
        }
        ui.onNodeWithTag("qizhi-input").performTextInput("状态如何")
        ui.onNodeWithTag("qizhi-send").performClick()
        ui.waitUntil(10000) { requests.size >= 2 }
        waitTag("qizhi-live-capsule")
        ui.onNodeWithTag("qizhi-live-title", useUnmergedTree = true).assertTextEquals("正在查看软件状态…")
        gate.complete(Unit)
        waitTag("qizhi-receipt-2")
        waitGone("qizhi-live-capsule", 6000)
    }

    @Test fun f_typingBubbleImmediateFeedbackPageSwitchKeepAlivePersistenceAndNewChat() {
        app()
        openQizhiFromSettings()
        waitTag("qizhi-home-ready")
        val sessionStore = QizhiSessionStore(context, vm.processing.store, fixture.namespace)
        val firstGate = CompletableDeferred<Unit>()
        val finalGate = CompletableDeferred<Unit>()
        responder.set {
            if (requests.size == 1) {
                firstGate.await()
                TextChatResult.Success("先查一下。", listOf(ChatToolCall("health-f", "read_health_report", "{}")))
            } else {
                finalGate.await()
                TextChatResult.Success("切页回来也能看到完整回复。\n[actions:open_thinking_display]", emptyList())
            }
        }
        ui.onNodeWithTag("qizhi-input").performTextInput("帮我看看本机状态")
        ui.onNodeWithTag("qizhi-send").performClick()
        waitTag("qizhi-typing-bubble")
        ui.onNodeWithTag("qizhi-typing-label", useUnmergedTree = true).assertTextEquals("正在查看…")
        ui.onNodeWithTag("qizhi-user-bubble-1").assertIsDisplayed()
        assertTrue(ui.onAllNodesWithTag("qizhi-live-capsule").fetchSemanticsNodes().isEmpty())

        firstGate.complete(Unit)
        ui.waitUntil(10000) { requests.size >= 2 }
        ui.waitUntil(5000) {
            runCatching {
                ui.onNodeWithTag("qizhi-typing-label", useUnmergedTree = true).assertTextEquals("正在整理回复…")
                true
            }.getOrDefault(false)
        }

        ui.onNodeWithTag("qizhi-back").performClick()
        ui.waitUntil(10000) { vm.page != "qizhi-steward" }
        waitTag("settings-home", 10000)
        SystemClock.sleep(300)
        assertTrue("in-app page switch must not cancel the in-flight ask", vm.qizhiSession.busy)
        finalGate.complete(Unit)
        ui.waitUntil(10000) { !vm.qizhiSession.busy && vm.qizhiSession.messages.size == 2 }
        ui.waitUntil(10000) { runBlocking { sessionStore.load()?.messages?.size == 2 } }

        ui.onNodeWithTag("settings-qizhi-steward").performScrollTo().assertIsDisplayed().performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-receipt-2")
        ui.onNodeWithText("切页回来也能看到完整回复。", substring = true).assertIsDisplayed()
        ui.onNodeWithTag("qizhi-action-open_thinking_display").assertExists()
        ui.onNodeWithTag("qizhi-receipt-2").performClick()
        waitTag("qizhi-evidence-sheet")
        ui.onNodeWithTag("qizhi-evidence-0").assertExists()
        ui.onNodeWithContentDescription("关闭核对记录").performClick()
        waitGone("qizhi-evidence-sheet", 8000)

        val persisted = runBlocking { sessionStore.load() }
        assertNotNull(persisted)
        assertEquals(2, persisted!!.messages.size)
        val persistedAssistant = persisted.messages[1] as QizhiChatMessage.Assistant
        assertTrue(persistedAssistant.evidence.isEmpty())
        assertEquals(listOf(QizhiAction.OPEN_THINKING_DISPLAY), persistedAssistant.actions)

        ui.activityRule.scenario.recreate()
        ui.waitUntil(15000) { vm.ready }
        waitTag("qizhi-receipt-2", 15000)
        ui.onNodeWithText("切页回来也能看到完整回复。", substring = true).assertIsDisplayed()

        val coldScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val cold = QizhiSessionState(
                scope = coldScope,
                store = QizhiSessionStore(context, vm.processing.store, fixture.namespace),
                runtimeFactory = { error("cold load only") },
            )
            cold.ensureLoaded()
            ui.waitUntil(10000) { cold.messages.size == 2 }
            val coldAssistant = cold.messages[1] as QizhiChatMessage.Assistant
            assertEquals("切页回来也能看到完整回复。", coldAssistant.text)
            assertTrue(coldAssistant.evidence.isEmpty())
            assertEquals(listOf(QizhiAction.OPEN_THINKING_DISPLAY), coldAssistant.actions)
        } finally {
            coldScope.cancel()
        }

        ui.onNodeWithTag("qizhi-settings-open").performClick()
        waitTag("qizhi-settings-page")
        ui.onNodeWithTag("qizhi-new-chat").performScrollTo().performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-steward" }
        waitTag("qizhi-home-ready")
        ui.waitUntil(10000) { vm.qizhiSession.messages.isEmpty() && !vm.qizhiSession.busy }
        val sessionFile = QizhiSessionStore.fileIn(
            context.noBackupFilesDir, vm.processing.store.databaseFileName, fixture.namespace,
        )
        ui.waitUntil(10000) { !sessionFile.exists() }
        ui.waitUntil(10000) { runBlocking { sessionStore.load() == null } }
    }

    @Test fun h_settingsMemoryReceiptAndStickerPreserveDraftForScreenshots() {
        app()
        val addedSticker = runBlocking {
            val bytes = OriginalImageFixtures.picture(180, 180, Bitmap.CompressFormat.PNG)
            assertTrue(Stickers.add(vm.processing.store, bytes.inputStream()))
            val entry = Stickers.list(vm.processing.store.readableDatabase).first()
            assertTrue(Stickers.update(vm.processing.store.writableDatabase, entry, "摸鱼"))
            Stickers.list(vm.processing.store.readableDatabase).first { it.id == entry.id }
        }
        openQizhiFromSettings()
        waitTag("qizhi-home-ready")
        responder.set { call ->
            if (call.tools.any { toolNameOf(it) == "update_qizhi_memory" } && requests.size == 1) {
                TextChatResult.Success("记下啦。", listOf(ChatToolCall("mem-1", "update_qizhi_memory", """{"content":"主力机是安卓 15，喜欢简洁分点回复。"}""")))
            } else if (call.messages.lastOrNull()?.content?.contains("[表情：摸鱼]") == true) {
                TextChatResult.Success("收到表情啦，我也在摸鱼～")
            } else {
                TextChatResult.Success("已记住你的偏好，以后都会按简短分点来回复。")
            }
        }
        ui.onNodeWithTag("qizhi-input").performTextInput("以后回复尽量简短分点，我主力机是安卓15")
        ui.onNodeWithTag("qizhi-send").performClick()
        waitTag("qizhi-memory-updated", 15000)
        ui.waitUntil(10000) { !vm.qizhiSession.busy }
        ui.onNodeWithTag("qizhi-memory-updated").assertTextContains("已更新长期记忆", substring = true)

        ui.onNodeWithTag("qizhi-input").performTextInput("这段草稿别吞掉")
        ui.onNodeWithTag("qizhi-stickers").performClick()
        waitTag("tray-tab-stickers")
        ui.onNodeWithTag("tray-tab-stickers").performClick()
        waitTag("sticker-${addedSticker.id}", 10000)
        ui.onNodeWithTag("sticker-${addedSticker.id}").performClick()
        ui.waitUntil(15000) { !vm.qizhiSession.busy && vm.qizhiSession.messages.size == 4 }
        assertEquals("这段草稿别吞掉", vm.qizhiSession.draft.text)
        shot("qizhi-chat-main")

        // Tap memory receipt -> memory page -> back returns to qizhi-steward
        ui.onNodeWithTag("qizhi-memory-updated").performClick()
        waitTag("qizhi-memory-page")
        ui.onNodeWithTag("qizhi-memory-input").assertTextContains("安卓 15", substring = true)
        shot("qizhi-memory-editor")
        ui.onNodeWithTag("qizhi-memory-back").performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-steward" }

        // Open settings page -> verify clean layout and zero-subtitle copy
        ui.onNodeWithTag("qizhi-settings-open").performClick()
        waitTag("qizhi-settings-page")
        ui.onNodeWithTag("qizhi-settings-model").assertExists()
        ui.onNodeWithTag("qizhi-settings-memory").assertExists()
        ui.onNodeWithTag("qizhi-style-tsundere").assertExists()
        ui.onNodeWithTag("qizhi-style-gentle").assertExists()
        ui.onNodeWithTag("qizhi-style-crisp").assertExists()
        ui.onNodeWithTag("qizhi-new-chat").assertExists()
        shot("qizhi-settings-clean")

        // Settings -> memory -> back returns to qizhi-settings
        ui.onNodeWithTag("qizhi-settings-memory").performClick()
        waitTag("qizhi-memory-page")
        ui.onNodeWithTag("qizhi-memory-back").performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-settings" }
        ui.onNodeWithTag("qizhi-settings-model").performClick()
        waitTag("qizhi-model-sheet")
        ui.onNodeWithTag("qizhi-model-manage").performClick()
        ui.waitUntil(10000) { vm.page == "models" }
        ui.runOnIdle { vm.back() }
        ui.waitUntil(10000) { vm.page == "qizhi-settings" }
    }

    @Test fun g_typingBubbleLightAndDarkScreenshotsSurviveThemeReconfiguration() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        var gate: CompletableDeferred<Unit>? = null
        var appStarted = false
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            appStarted = true
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }
            openQizhiFromSettings()
            waitTag("qizhi-home-ready")
            val finishGate = CompletableDeferred<Unit>()
            gate = finishGate
            responder.set {
                finishGate.await()
                TextChatResult.Success("截图用回复")
            }
            ui.onNodeWithTag("qizhi-input").performTextInput("栖枝即时反馈")
            ui.onNodeWithTag("qizhi-send").performClick()
            waitTag("qizhi-typing-bubble")
            ui.onNodeWithTag("qizhi-typing-label", useUnmergedTree = true).assertTextEquals("正在查看…")
            shot("qizhi-typing-light")

            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_YES)
            ui.waitUntil(20000) { context.resources.configuration.isNightModeActive }
            ui.waitUntil(15000) { vm.ready && vm.page == "qizhi-steward" }
            waitTag("qizhi-typing-bubble", 15000)
            ui.onNodeWithTag("qizhi-typing-label", useUnmergedTree = true).assertTextEquals("正在查看…")
            shot("qizhi-typing-dark")

            finishGate.complete(Unit)
            ui.waitUntil(15000) { !vm.qizhiSession.busy && vm.qizhiSession.messages.size == 2 }
            ui.onNodeWithText("截图用回复", substring = true).assertExists()
        } finally {
            runCatching { gate?.complete(Unit) }
            if (appStarted) runCatching { ui.waitUntil(10000) { !vm.qizhiSession.busy } }
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
            if (appStarted) runCatching {
                ui.waitUntil(20000) { context.resources.configuration.isNightModeActive == initialNight }
            }
        }
    }
}
