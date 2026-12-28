package app.lianxu.independent

import android.app.Application
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class V243RolePromptsModulesAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as Application
    private val shots get() = File(context.getExternalFilesDir(null), "research-243").apply { mkdirs() }

    @get:Rule(order = 0) val isolated = MockChatFixture(wrapFinalReply = false, seedLegacyRoles = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(650)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun fiveModulesUiLightDarkGuideSheetPersistenceAndReset() {
        val store = Store(context, isolated.database)
        try {
            runBlocking {
                store.addConfigured(
                    Friend("wanxing-v243", "晚星", "温柔爱记录日常的陪聊伙伴"),
                    RolePrompts(characterDefinition = "晚星的合成角色设定", extra = ""),
                )
            }
        } finally {
            store.close()
        }

        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("v243-ui", it) }
        try {
            ui.waitUntil(10_000L) { vm.ready }
            val darkState = mutableStateOf(false)
            ui.setContent {
                LianxuTheme(dark = darkState.value) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        Lianxu(vm)
                    }
                }
            }
            ui.runOnIdle { vm.open("role-prompts", "wanxing-v243") }
            ui.waitUntil(10_000L) { ui.onAllNodesWithTag("role-tab-3").fetchSemanticsNodes().isNotEmpty() }

            // Tab 1 (对话) no longer contains the old thinking prompt editor.
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("role-expression").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-thinking").assertDoesNotExist()

            // Tab 3 (提示词): default light & dark screenshots.
            ui.onNodeWithTag("role-tab-3").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-mod-living").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-prompt-guide-open").assertIsDisplayed()
            ui.onNodeWithTag("prompt-mod-living").assertIsDisplayed()
            ui.onNodeWithTag("prompt-mod-wechat").assertIsDisplayed()
            ui.onNodeWithTag("prompt-mod-thinking").assertIsDisplayed()
            ui.onNodeWithTag("prompt-mod-tail-anchor").assertIsDisplayed()
            ui.onNodeWithTag("prompt-mod-custom-tail").assertIsDisplayed()
            ui.onNodeWithText("开思考生效").assertIsDisplayed()
            ui.onNodeWithText("去填写 ›").assertIsDisplayed()
            shot("v243-prompts-light")

            ui.runOnIdle { darkState.value = true }
            ui.onNodeWithTag("prompt-mod-living").assertIsDisplayed()
            shot("v243-prompts-dark")

            // Open vector guide sheet in dark & light.
            ui.onNodeWithTag("role-prompt-guide-open").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-guide-sheet").fetchSemanticsNodes().isNotEmpty() }
            shot("v243-prompt-guide-dark")

            ui.runOnIdle { darkState.value = false }
            ui.onNodeWithTag("prompt-guide-sheet").assertIsDisplayed()
            shot("v243-prompt-guide-light")

            ui.onNodeWithTag("prompt-guide-close").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-guide-sheet").fetchSemanticsNodes().isEmpty() }

            // Toggle switches, edit customTail and livingOverride, save, and verify persistence on reopen.
            ui.onNodeWithTag("prompt-sw-wechat").performClick()
            ui.onNodeWithTag("prompt-mod-living").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("prompt-editor-input").performTextReplacement("自定义活人感-V243")
            ui.onNodeWithTag("prompt-editor-done").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
            assertTrue(ui.onAllNodesWithText("已改").fetchSemanticsNodes().isNotEmpty())

            ui.onNodeWithTag("prompt-mod-custom-tail").performScrollTo().performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("prompt-editor-input").performTextReplacement("合成尾槽补充内容")
            ui.onNodeWithTag("prompt-editor-done").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText("已填 8 字 ›").assertIsDisplayed()

            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10_000L) { !vm.busy && vm.page != "role-prompts" }
            val saved = runBlocking { vm.rolePrompts("wanxing-v243") }
            assertFalse(saved.wechatEnabled)
            assertEquals("自定义活人感-V243", saved.livingOverride)
            assertEquals("合成尾槽补充内容", saved.customTail)
            assertTrue(saved.thinkingEnabled)
            assertFalse(saved.thinkingCleared)

            // Reopen and reset all to defaults.
            ui.runOnIdle { vm.open("role-prompts", "wanxing-v243") }
            ui.waitUntil(10_000L) { ui.onAllNodesWithTag("role-tab-3").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-3").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-reset-all").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("prompt-reset-all").performScrollTo().performClick()
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10_000L) { !vm.busy && vm.page != "role-prompts" }
            val reset = runBlocking { vm.rolePrompts("wanxing-v243") }
            assertTrue(reset.wechatEnabled)
            assertNull(reset.livingOverride)
            assertEquals("", reset.customTail)
            assertTrue(reset.livingEnabled)
            assertTrue(reset.thinkingEnabled)
            assertFalse(reset.thinkingCleared)
            assertTrue(reset.tailAnchorEnabled)
            assertNull(reset.tailAnchorOverride)
        } finally {
            ui.runOnIdle { vmStore.clear() }
        }
    }

    @Test fun backupRoundTripPreservesFiveModulesAndBurstKeepsOpeningEligible() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val custom = RolePrompts(
                characterDefinition = "晚星设定",
                opening = "你好呀，终于等到你了。",
                livingEnabled = false,
                livingOverride = "自定义活人感",
                wechatEnabled = true,
                wechatOverride = "古风短句",
                thinkingEnabled = true,
                thinkingPrompt = "按古风心里想",
                thinkingCleared = false,
                tailAnchorEnabled = false,
                tailAnchorOverride = "私有临门",
                customTail = "synth-tail-sentinel-9472",
            )
            store.addConfigured(Friend("r-v243", "晚星", "简介"), custom)

            // First-round unanswered burst: turn 1 SUPERSEDED with assistant_message_id == NULL keeps openingEligible == true.
            val ledger = ChatLedger(store)
            val t1 = ledger.begin("r-v243", "第一句", "fixture")
            store.writableDatabase.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?", arrayOf(t1.id))
            val t2 = ledger.begin("r-v243", "第二句", "fixture")
            assertTrue("Unanswered first-round burst must keep openingEligible=true", ledger.context(t2.id).openingEligible)
            ledger.finish(t2.id, t2.attempt, "你好呀")
            val t3 = ledger.begin("r-v243", "第三句", "fixture")
            assertFalse("After an assistant reply completes, openingEligible must become false", ledger.context(t3.id).openingEligible)

            // Full backup ADD & REPLACE preserve all 5 module fields under remapped role id.
            val backup = BackupRepository(store, ModelVault(context, isolated.namespace, store))
            for (mode in listOf("ADD", "REPLACE")) {
                val dbName = "v243-bk-${mode.lowercase()}-${System.nanoTime()}.db"
                val targetStore = Store(context, dbName)
                val export = backup.export(null, includeKeys = false)
                try {
                    val targetBackup = BackupRepository(targetStore, ModelVault(context, "v243-$mode-${System.nanoTime()}", targetStore))
                    val ids = BackupArchive.Package(export.root, export.files, "digest-v243-$mode").use { pkg ->
                        val plan = targetBackup.preview(pkg, mode)
                        targetBackup.commit(plan, confirmed = true)
                    }
                    val restoredId = ids.single()
                    val restored = RolePromptStore.decode(targetStore.preference(RolePromptStore.key(restoredId), ""))
                    assertEquals(false, restored.livingEnabled)
                    assertEquals("自定义活人感", restored.livingOverride)
                    assertEquals("古风短句", restored.wechatOverride)
                    assertEquals("按古风心里想", restored.thinkingPrompt)
                    assertEquals(false, restored.tailAnchorEnabled)
                    assertEquals("私有临门", restored.tailAnchorOverride)
                    assertEquals("synth-tail-sentinel-9472", restored.customTail)
                } finally {
                    export.close()
                    targetStore.close()
                    context.deleteDatabase(dbName)
                }
            }
        } finally {
            store.close()
        }
    }

    @Test fun legacyFiveThousandCharThinkingPromptPreservesTailAndRejectsOverflow() {
        val tailMark = "TAIL_MARK_5000"
        val original = "开头" + "字".repeat(5000 - 2 - tailMark.length) + tailMark
        assertEquals(5000, original.length)
        val store = Store(context, isolated.database)
        try {
            runBlocking {
                store.addConfigured(
                    Friend("r-think-5k", "青灯", "古风角色"),
                    RolePrompts(characterDefinition = "设定", thinkingPrompt = original),
                )
            }
        } finally {
            store.close()
        }

        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("v243-5k", it) }
        try {
            ui.waitUntil(10_000L) { vm.ready }
            ui.setContent {
                LianxuTheme(dark = false) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        Lianxu(vm)
                    }
                }
            }
            ui.runOnIdle { vm.open("role-prompts", "r-think-5k") }
            ui.waitUntil(10_000L) { ui.onAllNodesWithTag("role-tab-3").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-3").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-mod-thinking").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("prompt-mod-thinking").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("5000 / 8000").assertIsDisplayed()

            // Verify hitting the 8000 cap rejects overflow instead of truncating the tail.
            val atCap = "甲".repeat(8000 - tailMark.length) + tailMark
            ui.onNodeWithTag("prompt-editor-input").performTextReplacement(atCap)
            ui.onNodeWithText("8000 / 8000").assertIsDisplayed()
            val overCap = "乙".repeat(8005 - tailMark.length) + tailMark
            ui.onNodeWithTag("prompt-editor-input").performTextReplacement(overCap)
            ui.onNodeWithText("8000 / 8000").assertIsDisplayed()
            ui.onNodeWithTag("prompt-editor-input").performTextInput("超")
            ui.onNodeWithText("8000 / 8000").assertIsDisplayed()
            ui.onNodeWithTag("prompt-editor-done").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10_000L) { !vm.busy && vm.page != "role-prompts" }
            val savedCap = runBlocking { vm.rolePrompts("r-think-5k") }
            assertEquals(8000, savedCap.thinkingPrompt.length)
            assertTrue(savedCap.thinkingPrompt.startsWith("甲"))
            assertTrue(savedCap.thinkingPrompt.endsWith(tailMark))

            // Edit near the beginning of the 5000-char legacy prompt and confirm >5000 chars with tail preserved.
            val edited = "新$original"
            ui.runOnIdle { vm.open("role-prompts", "r-think-5k") }
            ui.waitUntil(10_000L) { ui.onAllNodesWithTag("role-tab-3").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-3").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-mod-thinking").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("prompt-mod-thinking").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("prompt-editor-input").performTextReplacement(edited)
            ui.onNodeWithText("5001 / 8000").assertIsDisplayed()
            ui.onNodeWithTag("prompt-editor-done").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("prompt-editor-sheet").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10_000L) { !vm.busy && vm.page != "role-prompts" }
            val saved = runBlocking { vm.rolePrompts("r-think-5k") }
            assertEquals(5001, saved.thinkingPrompt.length)
            assertTrue(saved.thinkingPrompt.startsWith("新开头"))
            assertTrue(saved.thinkingPrompt.endsWith(tailMark))
        } finally {
            ui.runOnIdle { vmStore.clear() }
        }
    }

    @Test fun crossVersionColdRestoreAcceptsLegacyBurstStampAndRejectsRealSourceChange() = runBlocking {
        fun sha256(value: String): String =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

        fun legacy242Stamp(db: android.database.sqlite.SQLiteDatabase, ctx: ChatLedger.Context, userMessageId: Long, friendId: String): String {
            val raw = listOf(
                ctx.friend.toString(),
                ctx.recent.joinToString("\u0000"),
                userMessageId.toString(),
                ctx.input,
                ctx.rawPrompts,
                ctx.persona.encode(),
                "false", // 2.4.2 computed openingEligible=false when a prior SUPERSEDED turn existed with assistant_message_id IS NULL.
                ctx.image.toString(),
                "",
                WorldBookStore.stamp(db, friendId),
            ).joinToString("\u0001")
            return sha256(raw)
        }

        val store = Store(context, isolated.database)
        val vault = ModelVault(context, "v243-compat-${System.nanoTime()}", store)
        val cfg = ModelConfig("cfg-compat", "合成模型", "custom", "https://example.invalid/v1", "fake", 64000, 2048, streamReplies = true)
        val repo = ProcessingRepository(store)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            vault.save(cfg, "synthetic-only")
            vault.setPurpose(ModelPurpose.CHAT, cfg.id)
            store.addConfigured(Friend("r-compat-ok", "晚星", "简介"), RolePrompts(characterDefinition = "晚星设定"))
            store.addConfigured(Friend("r-compat-bad", "秋蝉", "简介"), RolePrompts(characterDefinition = "秋蝉设定"))

            val oldLedger = ChatLedger(store, "session-242-old")
            val companion = CompanionRepository(store) { System.currentTimeMillis() }
            companion.checkContinuity(CompanionRuntime.owner)

            // 1. Valid 2.4.2 first-round unanswered burst -> cold restore succeeds and keeps both bubbles.
            companion.beginInput("r-compat-ok")
            val okFirst = oldLedger.begin("r-compat-ok", "第一句", cfg.id)
            store.writableDatabase.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?", arrayOf(okFirst.id))
            val okTurn = oldLedger.begin("r-compat-ok", "第二句", cfg.id)
            val okCtx = oldLedger.context(okTurn.id)
            assertTrue(okCtx.openingEligible)
            val okLegacyStamp = legacy242Stamp(store.readableDatabase, okCtx, okTurn.userMessageId, "r-compat-ok")
            assertNotEquals(okCtx.stamp, okLegacyStamp)
            assertTrue(okLegacyStamp in okCtx.compatStamps)
            val okReply = ReceivedChatReply(
                bubbles = listOf("冷恢复第一泡", "冷恢复第二泡"),
                reasoning = "",
                contextStamp = okLegacyStamp,
                referencesStamp = repo.referenceStamp(store.readableDatabase, "r-compat-ok"),
                configStamp = stableDigest(cfg.toString()),
                companion = companion.snapshot("r-compat-ok"),
                images = ReceivedImageEffects(false, "", emptyMap(), emptyList(), emptyList(), null),
                memory = ReceivedMemoryEffects(emptyMap(), 0, stableDigest(Gson().toJson(repo.memoryRules(store.readableDatabase)))),
                recordAccepted = false,
            )
            assertTrue(oldLedger.saveReceived(okTurn, okReply, ChatAttemptLease()) { true })

            // 2. Same 2.4.2 burst fixture, followed by a real source edit -> cold restore strictly rejects as SOURCE_CHANGED.
            companion.beginInput("r-compat-bad")
            val badFirst = oldLedger.begin("r-compat-bad", "第一句", cfg.id)
            store.writableDatabase.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?", arrayOf(badFirst.id))
            val badTurn = oldLedger.begin("r-compat-bad", "第二句", cfg.id)
            val badCtx = oldLedger.context(badTurn.id)
            val badLegacyStamp = legacy242Stamp(store.readableDatabase, badCtx, badTurn.userMessageId, "r-compat-bad")
            val badReply = ReceivedChatReply(
                bubbles = listOf("不应写入"),
                reasoning = "",
                contextStamp = badLegacyStamp,
                referencesStamp = repo.referenceStamp(store.readableDatabase, "r-compat-bad"),
                configStamp = stableDigest(cfg.toString()),
                companion = companion.snapshot("r-compat-bad"),
                images = ReceivedImageEffects(false, "", emptyMap(), emptyList(), emptyList(), null),
                memory = ReceivedMemoryEffects(emptyMap(), 0, stableDigest(Gson().toJson(repo.memoryRules(store.readableDatabase)))),
                recordAccepted = false,
            )
            assertTrue(oldLedger.saveReceived(badTurn, badReply, ChatAttemptLease()) { true })
            store.writableDatabase.execSQL("UPDATE messages SET body=? WHERE id=?", arrayOf("被改写的原话", badTurn.userMessageId.toString()))

            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    error("unexpected network during cold restore")
            }
            val runner = ConversationRunner(
                scope, store, vault, client, repo,
                MemoryEngine(scope, repo, ModelAccess(vault), client, {}), {}, {}, displayReplies = true,
            )
            withContext(Dispatchers.Main.immediate) { runner.restoreReceived() }
            withTimeout(15_000L) {
                while (withContext(Dispatchers.Main) { runner.previews["r-compat-ok"]?.bubbles?.size != 2 }) delay(10)
            }
            val preview = withContext(Dispatchers.Main) { runner.previews.getValue("r-compat-ok") }
            assertEquals(listOf("冷恢复第一泡", "冷恢复第二泡"), preview.bubbles)
            withContext(Dispatchers.Main) {
                runner.acknowledge("r-compat-ok", preview.turnId, preview.attempt, 1)
            }
            withTimeout(15_000L) {
                while (withContext(Dispatchers.Main) { (runner.previews["r-compat-ok"]?.visible ?: 0) < 1 }) delay(10)
            }
            withContext(Dispatchers.Main) {
                runner.acknowledge("r-compat-ok", preview.turnId, preview.attempt, 2)
            }
            withTimeout(15_000L) {
                while (withContext(Dispatchers.Main) { "r-compat-ok" in runner.sending || "r-compat-bad" in runner.sending }) delay(10)
            }

            val freshLedger = ChatLedger(store)
            val okDone = freshLedger.all().single { it.id == okTurn.id }
            assertEquals(TurnState.COMPLETED, okDone.state)
            assertEquals("冷恢复第一泡\n\n冷恢复第二泡", store.messagesFor("r-compat-ok").last().text)

            val badDone = freshLedger.all().single { it.id == badTurn.id }
            assertEquals(TurnState.FAILED, badDone.state)
            assertEquals(ChatFailure.SOURCE_CHANGED, badDone.failure)
            assertTrue(store.messagesFor("r-compat-bad").none { !it.mine })
            assertTrue(freshLedger.claimReceived().isEmpty())
        } finally {
            scope.cancel()
            store.close()
        }
    }
}
