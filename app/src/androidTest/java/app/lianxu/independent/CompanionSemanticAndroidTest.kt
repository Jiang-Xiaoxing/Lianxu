package app.lianxu.independent

import android.app.UiModeManager
import android.content.ContentValues
import android.graphics.Bitmap
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * Isolated offline Android 15 verification for v2.4.5:
 * - Source 40+1 pagination, single-turn preview, and 9000-char anti-truncation edit
 * - Summary completion persistent badge (hasCommitted) & ChatSummaryCompletionHost gate
 * - CompanionSemanticVectors storage isolation, fingerprint/model/dim checks, backup exclusion & cleanup
 * - LearningRecordsScreen "初步印象 · 聊天轻度参考" label
 * - MemoryTools.initialCapacityFailure still enforces capacity when noTools() is true
 */
@SdkSuppress(minSdkVersion = 31)
class CompanionSemanticAndroidTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val role = "seed-lin"
    private var reviewReply = """{"records":[{"source":1,"record":null}],"events":[]}"""

    @get:Rule(order = 0)
    val fixture = MockChatFixture({
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                TextChatResult.Success(buildReviewJson(request))

            override suspend fun streamEvents(
                config: ModelConfig,
                key: String,
                request: TextChatRequest,
                onEvent: suspend (TextStreamEvent) -> Unit,
            ): TextChatResult {
                onEvent(TextStreamEvent.Content(buildReviewJson(request)))
                return TextChatResult.Success("stream-complete")
            }
        }
    }, wrapFinalReply = false)

    private var reviewTargetQuote = ""
    private fun buildReviewJson(request: TextChatRequest): String {
        val userPayload = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty()
        val arr = runCatching { org.json.JSONArray(userPayload) }.getOrNull() ?: return reviewReply
        val records = org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val row = arr.getJSONObject(i)
            val srcId = row.getInt("source")
            val text = row.optString("用户原话")
            if (reviewTargetQuote.isNotEmpty() && reviewTargetQuote in text) {
                val learning = JSONObject()
                    .put("id", "").put("kind", "habit").put("scope", "晚间饮品")
                    .put("content", "晚上喜欢喝热姜茶暖身").put("phase", "propose")
                    .put("quote", reviewTargetQuote).put("basis", "observe")
                records.put(JSONObject().put("source", srcId).put("record", JSONObject().put("learning", learning)))
            } else {
                records.put(JSONObject().put("source", srcId).put("record", JSONObject.NULL))
            }
        }
        return JSONObject().put("records", records).put("events", org.json.JSONArray()).toString()
    }

    @get:Rule(order = 1)
    val ui = createAndroidComposeRule<MainActivity>()

    private fun awaitTag(tag: String, timeoutMs: Long = 10_000L) {
        ui.waitUntil(timeoutMs) { ui.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitText(text: String, timeoutMs: Long = 10_000L) {
        ui.waitUntil(timeoutMs) { ui.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        ui.waitForIdle()
        android.os.SystemClock.sleep(450)
        val image = inst.uiAutomation.takeScreenshot()
        try {
            assertEquals("Expected 1080px screenshot width", 1080, image.width)
            assertEquals("Expected 2400px screenshot height", 2400, image.height)
            val dir = File(inst.targetContext.getExternalFilesDir(null), "research-245").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    private fun setDarkMode(dark: Boolean) {
        val mode = ui.activity.getSystemService(UiModeManager::class.java)
        mode.setApplicationNightMode(if (dark) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO)
        ui.waitUntil(10_000L) { ui.activity.resources.configuration.isNightModeActive == dark }
    }

    private suspend fun vmReady(): AppState {
        lateinit var vm: AppState
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(10_000L) { vm.ready }
        return vm
    }

    private suspend fun insertCommittedBatch(repo: ProcessingRepository, friendId: String) {
        repo.tx { db ->
            db.insertWithOnConflict(
                "memory_batches", null,
                ContentValues().apply {
                    put("id", "committed-${System.nanoTime()}")
                    put("friend_id", friendId)
                    put("json", "{}")
                    put("state", "COMMITTED")
                    put("attempt", 1)
                    put("next_retry", 0L)
                },
                android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
    }

    @Test fun lightScreensAndCoreContracts() = exerciseUi(dark = false)
    @Test fun darkScreensAndCoreContracts() = exerciseUi(dark = true)

    private fun exerciseUi(dark: Boolean) = runBlocking {
        val tag = if (dark) "dark" else "light"
        val context = inst.targetContext
        val originalDark = ui.activity.resources.configuration.isNightModeActive
        val originalClock = AppServices.companionClock
        val zone = ZoneId.systemDefault()
        val now = LocalDate.now(zone).atTime(if (dark) 22 else 16, 20).atZone(zone).toInstant().toEpochMilli()
        try {
            AppServices.companionClock = { now }
            setDarkMode(dark)
            val vm = vmReady()
            val store = vm.processing.store
            val repo = vm.processing
            val ledger = ChatLedger(store)

            // 1. Seed 45 turns; newest turn has a 9000-char assistant reply ending in a tail sentinel.
            assertFalse(MemoryBatchRepository(repo).summaryStatus(role).hasCommitted)
            val tailMarker = "TAIL_PRESERVED_9000"
            val longReply = "字".repeat(9000 - tailMarker.length) + tailMarker
            assertEquals(9000, longReply.length)
            var longTurnId = 0L
            for (i in 1..45) {
                val userText = if (i == 45) "最近喜欢晚上喝热姜茶" else "合成原话第 $i 轮"
                val assistantText = if (i == 45) longReply else "收到第 $i 轮"
                val turn = ledger.begin(role, userText, "fixture")
                assertTrue(ledger.finish(turn.id, turn.attempt, assistantText))
                val finished = ledger.all().single { it.id == turn.id }
                repo.tx { db ->
                    val ts = now - (50 - i) * 60_000L
                    db.execSQL("UPDATE messages SET created=? WHERE id IN (?,?)", arrayOf<Any>(ts, finished.userMessageId, finished.assistantMessageId!!))
                    db.execSQL("UPDATE chat_turns SET source_zone='Asia/Shanghai' WHERE id=?", arrayOf(finished.id))
                }
                if (i == 45) longTurnId = finished.userMessageId
            }

            // 1a. Verify 40+1 pagination & single-turn query.
            val page1 = repo.sourcesPage(role, limit = 40, beforeUserMessageId = null)
            assertEquals(40, page1.rows.size)
            assertTrue(page1.hasMore)
            assertEquals(longTurnId, page1.rows.first().source.turnId)
            val page2 = repo.sourcesPage(role, limit = 40, beforeUserMessageId = page1.rows.last().source.turnId)
            assertEquals(5, page2.rows.size)
            assertFalse(page2.hasMore)
            assertTrue(page1.rows.map { it.source.turnId }.intersect(page2.rows.map { it.source.turnId }.toSet()).isEmpty())
            val single = repo.read { db -> repo.sourceByTurnId(db, role, longTurnId) }
            assertEquals(9000, single?.assistant?.text?.length)

            // 1b. Verify 9000-char assistant edit preserves full tail (never silently truncated to 8000).
            val editedLong = "改" + longReply.drop(1)
            assertEquals(9000, editedLong.length)
            val impact = SourceChanges(repo).preview(role, longTurnId, "assistant", editedLong, retract = false)
            assertEquals(9000, impact.text.length)
            assertTrue(impact.text.endsWith(tailMarker))

            // 2. Seed a COMMITTED memory batch and confirm summaryStatus.hasCommitted flips true.
            insertCommittedBatch(repo, role)
            assertTrue(MemoryBatchRepository(repo).summaryStatus(role).hasCommitted)

            // 3. Seed one single-day candidate learning item (for "初步印象 · 聊天轻度参考").
            reviewTargetQuote = "最近喜欢晚上喝热姜茶"
            assertTrue(vm.reviewNow(role))
            reviewTargetQuote = ""
            vm.refreshProcessing()

            // Open MemoryHubScreen directly to MemoryManageSheet -> verify "总结完成" badge & capture screenshot.
            ui.runOnIdle {
                vm.open("processing-role", role)
                vm.maintenanceTarget = role
            }
            awaitTag("memory-manage")
            awaitText("总结完成")
            awaitText("本次总结已完成")
            capture("v245-manage-completed-$tag")

            // Open paged MemorySourcesSheet -> verify 40 loaded, capture screenshot, then load remaining 5.
            ui.onNodeWithTag("processing-sources").performClick()
            awaitTag("memory-sources-sheet")
            awaitText("已加载 40 条")
            capture("v245-sources-$tag")

            ui.onNodeWithTag("memory-sources-list").performScrollToNode(hasTestTag("memory-sources-load-more"))
            ui.onNodeWithTag("memory-sources-load-more").performScrollTo().performClick()
            awaitText("已加载 45 条")
            ui.onNodeWithTag("memory-sources-list").performScrollToNode(hasTestTag("memory-sources-end"))
            ui.onNodeWithTag("memory-sources-end", useUnmergedTree = true).assertExists()

            // Open SourceEditor on the 9000-char turn via top row edit button -> switch to "角色原话" -> reject overflow add!
            ui.onNodeWithTag("memory-sources-list").performScrollToIndex(0)
            ui.onNodeWithTag("source-edit-$longTurnId").performScrollTo().performClick()
            awaitText("编辑原话")
            ui.onNodeWithText("角色原话").performClick()
            ui.waitForIdle()
            ui.onNodeWithTag("source-text").performTextInput("X")
            ui.waitForIdle()
            val afterOverflow = ui.onNodeWithTag("source-text").fetchSemanticsNode()
                .config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.EditableText)?.text.orEmpty()
            assertEquals("Adding past 9000 must be rejected without truncating tail", 9000, afterOverflow.length)
            assertTrue(afterOverflow.endsWith(tailMarker))
            ui.onNodeWithText("取消").performClick()

            // Navigate to Learning tab -> verify "初步印象 · 聊天轻度参考" & capture screenshot.
            ui.runOnIdle { vm.open("role-relationship", role) }
            awaitText("学习")
            ui.onNodeWithText("学习").performClick()
            awaitTag("learning-list")
            awaitText("初步印象 · 聊天轻度参考")
            capture("v245-learning-$tag")
        } finally {
            AppServices.companionClock = originalClock
            setDarkMode(originalDark)
        }
    }

    @Test fun semanticVectorsIsolationBackupExclusionAndCleanup(): Unit = runBlocking {
        val name = "semantic-iso-${System.nanoTime()}"
        val store = Store(inst.targetContext, "$name.db")
        val vault = ModelVault(inst.targetContext, name, store)
        val roleA = "role-sem-a"
        val roleB = "role-sem-b"
        try {
            store.add(listOf(Friend(roleA, "甲", "角色设定"), Friend(roleB, "乙", "角色设定")), false)
            val embCfg = ModelConfig("emb-1", "向量", "custom", "https://example.invalid/v1", "emb-model-v1", 8192, 512)
            vault.save(embCfg, "sk-synth-emb")
            vault.setPurpose(ModelPurpose.EMBEDDING, "emb-1")
            val access = ModelAccess(vault)
            val repo = ProcessingRepository(store)
            val companion = CompanionRepository(store)
            val ledger = ChatLedger(store)
            val now = AppServices.companionClock()

            // Seed one turn + one single-day candidate learning item via ReplyAccounting + one care thought.
            val turn = ledger.begin(roleA, "我晚上想喝热姜茶", "fixture")
            val src = companion.sourceFor(turn)
            assertTrue(ledger.finish(turn.id, turn.attempt, "暖暖的不错"))
            reviewReply = """{"records":[{"source":1,"record":{"learning":{"id":"","kind":"habit","scope":"饮品","content":"晚上爱喝热姜茶","phase":"propose","quote":"我晚上想喝热姜茶","basis":"observe"}}}],"events":[{"kind":"thought","op":"create","topic":"care","line":"记挂她晚上喝热姜茶","evidence":[{"source":1,"quote":"热姜茶"}]}]}"""
            val reviewClient = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) = TextChatResult.Success(reviewReply)
                override suspend fun streamEvents(config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit): TextChatResult {
                    onEvent(TextStreamEvent.Content(reviewReply))
                    return TextChatResult.Success("stream-complete")
                }
            }
            vault.save(ModelConfig("rev-1", "回顾", "custom", "https://example.invalid/v1", "rev", 64000, 1024), "sk-synth-rev")
            vault.setPurpose(ModelPurpose.CHAT, "rev-1")
            assertTrue(ReplyAccounting(store, access, reviewClient).reviewNow(roleA))

            // Seed roleB cache row to ensure roleA deletion never clears roleB.
            repo.tx { db ->
                db.insertWithOnConflict("preferences", null, ContentValues().apply {
                    put("key", CompanionSemanticVectors.itemKey(roleB, "T", "other-thought"))
                    put("value", """{"model":"x","dimension":3,"fingerprint":"y","vector":""}""")
                }, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            }

            val embedClient = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> =
                    texts.map { if ("姜茶" in it) doubleArrayOf(1.0, 0.0, 0.0) else doubleArrayOf(0.0, 1.0, 0.0) }
            }
            val written = CompanionSemanticVectors.indexNow(store, access, embedClient, roleA)
            assertEquals("Expected 1 learning + 1 thought vector written", 2, written)

            // Verify strict table isolation: only preferences companion-semantic-v1: written.
            repo.read { db ->
                val mvCount = db.rawQuery("SELECT COUNT(*) FROM memory_vectors", null).use { it.moveToFirst(); it.getInt(0) }
                val cvCount = db.rawQuery("SELECT COUNT(*) FROM companion_vectors", null).use { it.moveToFirst(); it.getInt(0) }
                val prefCount = db.rawQuery("SELECT COUNT(*) FROM preferences WHERE key GLOB ?", arrayOf(CompanionSemanticVectors.rolePrefix(roleA) + "*"))
                    .use { it.moveToFirst(); it.getInt(0) }
                assertEquals(0, mvCount)
                assertEquals(0, cvCount)
                assertEquals(2, prefCount)
            }

            // Verify scoreRole validates model spaceKey, dimension, and exact fingerprint.
            val roleCtx = repo.read { db -> companion.roleContext(db, roleA, src, innerReview = true) }
            val thoughts = repo.read { db -> InnerEvents.view(db, roleA, InnerPurpose.CHAT, now).thoughts }
            val spaceKey = embeddingSpaceKey(embCfg)
            repo.read { db ->
                val hit = CompanionSemanticVectors.scoreRole(db, roleA, spaceKey, doubleArrayOf(1.0, 0.0, 0.0), roleCtx.learning, thoughts)
                assertEquals(1.0, hit.learning.values.single(), 1e-6)
                assertEquals(1.0, hit.thoughts.values.single(), 1e-6)
                val wrongModel = CompanionSemanticVectors.scoreRole(db, roleA, "other-model", doubleArrayOf(1.0, 0.0, 0.0), roleCtx.learning, thoughts)
                assertTrue(wrongModel.learning.isEmpty() && wrongModel.thoughts.isEmpty())
                val wrongDim = CompanionSemanticVectors.scoreRole(db, roleA, spaceKey, doubleArrayOf(1.0, 0.0), roleCtx.learning, thoughts)
                assertTrue(wrongDim.learning.isEmpty() && wrongDim.thoughts.isEmpty())
                val mutatedLearning = roleCtx.learning.map { it.copy(content = it.content + "改") }
                val wrongFp = CompanionSemanticVectors.scoreRole(db, roleA, spaceKey, doubleArrayOf(1.0, 0.0, 0.0), mutatedLearning, thoughts)
                assertTrue(wrongFp.learning.isEmpty())
            }

            // Verify BackupRepository.export omits all companion-semantic-v1: keys.
            BackupRepository(store, vault).export().use { export ->
                val dumped = export.root.toString()
                assertFalse("Export must exclude companion-semantic-v1 cache", CompanionSemanticVectors.PREFIX in dumped)
            }

            // Seed roleA cache cleanup: verify backup export & deleteRole work cleanly.
            val backup = BackupRepository(store, vault)
            // Also verify RoleArchiveRepository.clearRecords indirectly isn't leaving stale rows; deleteRole clears roleA only.
            val plan = backup.previewRoleDeletion(roleA)
            backup.deleteRole(plan, confirmed = true)
            repo.read { db ->
                val aLeft = db.rawQuery("SELECT COUNT(*) FROM preferences WHERE key GLOB ?", arrayOf(CompanionSemanticVectors.rolePrefix(roleA) + "*"))
                    .use { it.moveToFirst(); it.getInt(0) }
                val bLeft = db.rawQuery("SELECT COUNT(*) FROM preferences WHERE key GLOB ?", arrayOf(CompanionSemanticVectors.rolePrefix(roleB) + "*"))
                    .use { it.moveToFirst(); it.getInt(0) }
                assertEquals(0, aLeft)
                assertEquals(1, bLeft)
            }
        } finally {
            vault.list().forEach { vault.delete(it.id) }
            store.close()
            inst.targetContext.deleteDatabase("$name.db")
        }
    }

    @Test fun noToolsInitialCapacityStillChecksLimitAndWorldBookStrip(): Unit = runBlocking {
        val name = "notools-cap-${System.nanoTime()}"
        val store = Store(inst.targetContext, "$name.db")
        try {
            store.add(listOf(Friend("a", "角色", "简介")), false)
            val repo = ProcessingRepository(store)
            repo.saveMemoryRules(MemoryRules(proactiveRecall = false, immediateWrite = false))
            val turn = ChatLedger(store).begin("a", "你好", "cfg")
            val tools = MemoryTools(
                repo, turn, "你好",
                ProcessingRepository.References(emptyList(), emptyList(), "stamp", 0L),
                allowWrite = false,
                allowQuotes = false,
                active = { true },
            )
            val baseReq = TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "短问")), outputLimit = 100)
            val tooBig = TextChatRequest(listOf(WireMessage("system", "x".repeat(4000)), WireMessage("user", "短问")), outputLimit = 100)
            val tinyCfg = ModelConfig("t", "t", "custom", "https://example.invalid/v1", "m", 512, 100)
            assertEquals(ChatFailure.CONTEXT_CAPACITY, tools.initialCapacityFailure(tinyCfg, tooBig))

            val withWb = WorldBookEngine.apply(baseReq, "${WorldBookEngine.HEADER}\n${"背".repeat(2000)}")
            assertNull("WorldBook strip fallback must allow request that fits without WorldBook", tools.initialCapacityFailure(tinyCfg, withWb))
        } finally {
            store.close()
            inst.targetContext.deleteDatabase("$name.db")
        }
    }

    @Test fun p01RoleDeletedDuringFirstBatchNeverSendsSecondBatch(): Unit = runBlocking {
        val name = "p01-vec-${System.nanoTime()}"
        val store = Store(inst.targetContext, "$name.db")
        val vault = ModelVault(inst.targetContext, name, store)
        val roleId = "role-p01"
        try {
            store.add(listOf(Friend(roleId, "甲", "角色设定")), false)
            val embCfg = ModelConfig("emb-p01", "向量", "custom", "https://example.invalid/v1", "emb-model-v1", 8192, 512)
            vault.save(embCfg, "sk-synth-emb")
            vault.setPurpose(ModelPurpose.EMBEDDING, "emb-p01")
            val access = ModelAccess(vault)
            val ledger = ChatLedger(store)
            val repo = ProcessingRepository(store)
            val companion = CompanionRepository(store)

            // Seed 17 distinct learning items via ReplyAccounting -> splits into 16 + 1 batches.
            val chatCfg = ModelConfig("chat-p01", "聊", "custom", "https://example.invalid/v1", "c", 64000, 1024)
            vault.save(chatCfg, "sk-synth-chat")
            vault.setPurpose(ModelPurpose.CHAT, "chat-p01")
            val reviewClient = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) = error("must stream")
                override suspend fun streamEvents(config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit): TextChatResult {
                    val rows = org.json.JSONArray(request.messages.last { it.role == "user" }.content)
                    val recs = org.json.JSONArray()
                    for (i in 0 until rows.length()) {
                        val r = rows.getJSONObject(i)
                        val q = r.getString("用户原话")
                        val learning = org.json.JSONObject()
                            .put("id", "").put("kind", "habit").put("scope", "类别${i + 1}")
                            .put("content", q).put("phase", "propose")
                            .put("quote", q).put("basis", "observe")
                        recs.put(org.json.JSONObject().put("source", r.getInt("source")).put("record", org.json.JSONObject().put("learning", learning)))
                    }
                    val json = org.json.JSONObject().put("records", recs).put("events", org.json.JSONArray()).toString()
                    onEvent(TextStreamEvent.Content(json))
                    return TextChatResult.Success("stream-complete")
                }
            }
            for (i in 1..17) {
                val text = "第${i}条独立习惯内容"
                val t = ledger.begin(roleId, text, "chat-p01")
                assertTrue(ledger.finish(t.id, t.attempt, "收到$i"))
            }
            assertTrue(ReplyAccounting(store, access, reviewClient).reviewNow(roleId))
            val totalLearning = repo.read { db -> companion.roleContext(db, roleId, innerReview = true).learning.size }
            assertTrue("Need >= 17 distinct learning items to force 2 batches, got $totalLearning", totalLearning >= 17)

            var embedCalls = 0
            val embedClient = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                    embedCalls++
                    if (embedCalls == 1) {
                        // Delete role during batch 1 before returning vectors -> batch 2 must NEVER be sent.
                        val backup = BackupRepository(store, vault)
                        val plan = backup.previewRoleDeletion(roleId)
                        backup.deleteRole(plan, confirmed = true)
                    }
                    return texts.map { doubleArrayOf(1.0, 0.0, 0.0) }
                }
            }
            val written = CompanionSemanticVectors.indexNow(store, access, embedClient, roleId)
            assertEquals("Batch 2 must never be sent after role deletion during batch 1", 1, embedCalls)
            assertEquals(0, written)
            repo.read { db ->
                val left = db.rawQuery("SELECT COUNT(*) FROM preferences WHERE key GLOB ?", arrayOf(CompanionSemanticVectors.rolePrefix(roleId) + "*"))
                    .use { it.moveToFirst(); it.getInt(0) }
                assertEquals(0, left)
            }
        } finally {
            vault.list().forEach { vault.delete(it.id) }
            store.close()
            inst.targetContext.deleteDatabase("$name.db")
        }
    }

    @Test fun p02LearningDeletedDuringWaitNeverEntersPreparedRequest(): Unit = runBlocking {
        val name = "p02-epoch-${System.nanoTime()}"
        val store = Store(inst.targetContext, "$name.db")
        val vault = ModelVault(inst.targetContext, name, store)
        val roleId = "role-p02"
        try {
            store.add(listOf(Friend(roleId, "乙", "角色设定")), false)
            val chatCfg = ModelConfig("chat-p02", "聊", "custom", "https://example.invalid/v1", "c", 64000, 1024)
            vault.save(chatCfg, "sk-synth-chat")
            vault.setPurpose(ModelPurpose.CHAT, "chat-p02")
            val access = ModelAccess(vault)
            val ledger = ChatLedger(store)
            val companion = CompanionRepository(store)
            val now = AppServices.companionClock()

            val t1 = ledger.begin(roleId, "晚上喜欢喝桂花乌龙", "chat-p02")
            assertTrue(ledger.finish(t1.id, t1.attempt, "记住了"))
            val reviewClient = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) = error("must stream")
                override suspend fun streamEvents(config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit): TextChatResult {
                    val json = """{"records":[{"source":1,"record":{"learning":{"id":"","kind":"habit","scope":"饮品","content":"晚上喜欢喝桂花乌龙","phase":"propose","quote":"晚上喜欢喝桂花乌龙","basis":"observe"}}}],"events":[]}"""
                    onEvent(TextStreamEvent.Content(json))
                    return TextChatResult.Success("stream-complete")
                }
            }
            assertTrue(ReplyAccounting(store, access, reviewClient).reviewNow(roleId))

            val t2 = ledger.begin(roleId, "今晚喝点什么呢", "chat-p02")
            val curSource = companion.sourceFor(t2)
            val (oldEpoch, oldRoleState) = companion.roleContextWithEpoch(roleId, curSource)
            val targetId = oldRoleState.learning.single { "桂花乌龙" in it.content }.id

            // Simulate user forgetting/deleting that soft impression while scoresJob is awaiting.
            companion.controlLearning(roleId, targetId, "delete")

            val (snap, freshRoleState) = companion.snapshotWithRoleContext(
                roleId, curSource, "今晚喝点什么呢", tokenBudget = 4000, includeSoftImpressions = true,
            )
            assertNotEquals("Deleting learning must advance companion_state.epoch", oldEpoch, snap.epoch)
            assertTrue("Fresh roleState must drop deleted learning", freshRoleState.learning.none { it.id == targetId })

            val base = CompanionPrompt.build(Friend(roleId, "乙", "角色设定"), RolePrompts(), emptyList(), "今晚喝点什么呢", capacity = 64000, outputLimit = 1024) as PromptBuild.Ready
            val dummyClient = object : TextChatClient { override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) = error("no call") }
            val prepared = RolePlanner(dummyClient).prepareReply(
                base, chatCfg, "今晚喝点什么呢", ExperienceProposal(), freshRoleState, now,
                readAllowed = false, semantic = emptyMap(), toolReserve = 0, recordEnabled = false,
                adaptive = true, includeSoftImpressions = true,
            ) as PromptBuild.Ready
            assertFalse("Deleted learning must never enter outgoing prompt", prepared.request.messages.any { "桂花乌龙" in it.content })
        } finally {
            vault.list().forEach { vault.delete(it.id) }
            store.close()
            inst.targetContext.deleteDatabase("$name.db")
        }
    }

    @Test fun p03ConcurrentEditorsCannotOverwriteUnlinkedLongSource(): Unit = runBlocking {
        val name = "p03-src-${System.nanoTime()}"
        val store = Store(inst.targetContext, "$name.db")
        val roleId = "role-p03"
        try {
            store.add(listOf(Friend(roleId, "丙", "角色设定")), false)
            val repo = ProcessingRepository(store)
            val ledger = ChatLedger(store)
            val initialTail = "ORIGINAL_TAIL_9000"
            val initialReply = "头" + "字".repeat(9000 - 1 - initialTail.length) + initialTail
            assertEquals(9000, initialReply.length)

            val turn = ledger.begin(roleId, "测试无关联长回复并发编辑", "cfg")
            assertTrue(ledger.finish(turn.id, turn.attempt, initialReply))
            val openedA = requireNotNull(repo.read { db -> repo.sourceByTurnId(db, roleId, turn.userMessageId) })
            val openedB = requireNotNull(repo.read { db -> repo.sourceByTurnId(db, roleId, turn.userMessageId) })
            val changes = SourceChanges(repo)

            // Editor A edits tail and saves first (no linked memories).
            val tailEdited = initialReply.dropLast(initialTail.length) + "EDITOR_A_TAIL_9000"
            val impactA = changes.preview(
                roleId, openedA.source.turnId, "assistant", tailEdited, retract = false,
                expectedVersion = openedA.source.version,
                expectedRequestId = openedA.requestId,
                expectedTargetMessageId = openedA.assistant!!.id,
            )
            assertTrue(impactA.memories.isEmpty() && impactA.candidates.isEmpty())
            changes.confirm(impactA)

            // Editor B still holds stale (version, requestId, assistantId) and edits the head -> must fail with SOURCE_CHANGED!
            val headEdited = "乙" + initialReply.drop(1)
            val rejected = try {
                changes.preview(
                    roleId, openedB.source.turnId, "assistant", headEdited, retract = false,
                    expectedVersion = openedB.source.version,
                    expectedRequestId = openedB.requestId,
                    expectedTargetMessageId = openedB.assistant!!.id,
                )
                null
            } catch (e: ProcessingRejected) {
                e.code
            }
            assertEquals("SOURCE_CHANGED", rejected)

            val persisted = requireNotNull(repo.read { db -> repo.sourceByTurnId(db, roleId, turn.userMessageId) })
            assertEquals(tailEdited, persisted.assistant!!.text)
            assertTrue(persisted.assistant!!.text.endsWith("EDITOR_A_TAIL_9000"))
        } finally {
            store.close()
            inst.targetContext.deleteDatabase("$name.db")
        }
    }
}
