package app.lianxu.independent

import android.content.ContentValues
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class V230Round2AndroidTest {
    @get:Rule(order = 0) val mock = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun app(): AppState {
        lateinit var v: AppState
        ui.activityRule.scenario.onActivity { v = ViewModelProvider(it)[AppState::class.java] }
        return v
    }

    private fun shot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val out = File(inst.targetContext.getExternalFilesDir(null), "research-230").apply { mkdirs() }
        ui.waitForIdle()
        inst.uiAutomation.waitForIdle(400, 4000)
        android.os.SystemClock.sleep(1000)
        val image = inst.uiAutomation.takeScreenshot()
        try {
            File(out, "$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 10_000) = ui.waitUntil(timeout) {
        ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun researchDeliverRejectsWhenWorldBookModifiedOrUnboundAfterReady() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-r11-${System.nanoTime()}.db"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, "v230-r11-${System.nanoTime()}", store)
        try {
            val role = "r-wb"
            store.add(listOf(Friend(role, "晚星", "测试")), demoGreeting = false)
            val wbRepo = WorldBookRepository(store)
            val book = wbRepo.saveBook(
                WorldBook("wb-1", "旧城", entries = listOf(WorldBookEntry("e1", "钟楼", keys = listOf("钟楼"), content = "旧设定"))),
            )
            wbRepo.saveLinks(role, listOf(book.id))

            val ledger = ChatLedger(store)
            val turn = ledger.begin(role, "钟楼几点敲钟？", "cfg")
            val tasks = ResearchTasks(store)
            val target = ResearchTarget("search", "内置搜索", "1")
            val stamp = ResearchRuntime.admissionStamp(store, "m-stamp", target, role)
            val taskId = tasks.submit(turn, "钟楼几点敲钟？", "search", stamp) { true }
            assertTrue(tasks.claim(taskId, "owner-1"))
            assertTrue(tasks.finish(taskId, "ready", "十点敲钟。", emptyList()) { true })
            assertTrue(ledger.fail(turn.id, turn.attempt, ChatFailure.NETWORK))

            // Modify world book after task became ready: deliver must reject stale background reply.
            wbRepo.saveBook(book.copy(entries = listOf(WorldBookEntry("e1", "钟楼", keys = listOf("钟楼"), content = "新设定"))))
            val msgId = tasks.deliver(taskId, rendered = false) { true }
            assertNotNull(msgId)
            val delivered = tasks.one(taskId)!!
            assertEquals("failed", delivered.state)
            assertEquals("查资料的配置已变化，请重试", delivered.answer)

            // Unbind world book also rejects a fresh ready task.
            val turn2 = ledger.begin(role, "钟楼还在吗？", "cfg")
            val stamp2 = ResearchRuntime.admissionStamp(store, "m-stamp", target, role)
            val task2 = tasks.submit(turn2, "钟楼还在吗？", "search", stamp2) { true }
            assertTrue(tasks.claim(task2, "owner-2"))
            assertTrue(tasks.finish(task2, "ready", "还在。", emptyList()) { true })
            assertTrue(ledger.fail(turn2.id, turn2.attempt, ChatFailure.NETWORK))
            wbRepo.saveLinks(role, emptyList())
            val msg2 = tasks.deliver(task2, rendered = false) { true }
            assertNotNull(msg2)
            assertEquals("failed", tasks.one(task2)!!.state)
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun vectorExactClaimLegacyProtectionTwoProbeRescueAndAbortOn429() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-vec-${System.nanoTime()}.db"
        val ns = "v230-vec-${System.nanoTime()}"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, ns, store)
        val repo = ProcessingRepository(store)
        val access = ModelAccess(vault)
        try {
            val role = "r-vec"
            store.add(listOf(Friend(role, "栖月", "测试")), demoGreeting = false)
            val cfg = ModelConfig("emb-1", "硅基流动", "silicon-cn", "https://api.siliconflow.cn/v1", "qwen3-embedding-8b", 64000, 2048, embedding = true)
            vault.save(cfg, "synthetic-embed-key")
            vault.setPurpose(ModelPurpose.EMBEDDING, cfg.id)
            val cred = requireNotNull(access.credential(ModelPurpose.EMBEDDING))
            val spaceKey = embeddingSpaceKey(cred.config)
            assertTrue(spaceKey.startsWith("v2:"))

            val m1 = StoredMemory("m1", role, MemoryCategory.STATE_FACT, "喜欢桂花乌龙茶", manual = true, about = MemoryAbout.USER)
            val m2 = StoredMemory("m2", role, MemoryCategory.STATE_FACT, "周末常去旧书店", manual = true, about = MemoryAbout.USER)
            val m3 = StoredMemory("m3", role, MemoryCategory.STATE_FACT, "养了一只三花猫", manual = true, about = MemoryAbout.USER)
            val m4 = StoredMemory("m4", role, MemoryCategory.STATE_FACT, "雨天听黑胶唱片", manual = true, about = MemoryAbout.USER)
            val mBad = StoredMemory("mBad", role, MemoryCategory.STATE_FACT, "坏掉的向量行", manual = true, about = MemoryAbout.USER)
            val mNew = StoredMemory("mNew", role, MemoryCategory.STATE_FACT, "新来的记忆条目", manual = true, about = MemoryAbout.USER)
            val mSolo = StoredMemory("mSolo", role, MemoryCategory.STATE_FACT, "孤立旧组样本", manual = true, about = MemoryAbout.USER)
            val mDiff1 = StoredMemory("mDiff1", role, MemoryCategory.STATE_FACT, "旧模型甲样本一", manual = true, about = MemoryAbout.USER)
            val mDiff2 = StoredMemory("mDiff2", role, MemoryCategory.STATE_FACT, "旧模型甲样本二", manual = true, about = MemoryAbout.USER)
            val mDiff3 = StoredMemory("mDiff3", role, MemoryCategory.STATE_FACT, "旧模型甲样本三", manual = true, about = MemoryAbout.USER)
            val tmpIdx = MemoryVectorIndex(repo, access)
            repo.tx { db ->
                listOf(m1, m2, m3, m4, mBad, mNew, mSolo, mDiff1, mDiff2, mDiff3).forEach { repo.saveMemory(db, it) }
                // Exact-stamp legacy row for m1.
                MemoryVectorStore.put(db, role, m1.id, cred.stamp, tmpIdx.fingerprint(m1), doubleArrayOf(1.0, 0.0, 0.0))
            }

            // 1) Exact-stamp offline claim with 0 HTTP calls.
            val requests = CopyOnWriteArrayList<List<String>>()
            val matchClient = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                    requests += texts
                    return texts.map { t ->
                        when {
                            t.startsWith("周末") -> doubleArrayOf(1.0, 0.0, 0.0)
                            t.startsWith("养了一只") -> doubleArrayOf(0.0, 1.0, 0.0)
                            t.startsWith("雨天") -> doubleArrayOf(0.0, 0.0, 1.0)
                            t.startsWith("新来") -> doubleArrayOf(0.5, 0.5, 0.0)
                            t.startsWith("孤立") -> doubleArrayOf(0.2, 0.8, 0.0)
                            else -> doubleArrayOf(0.0, 0.0, 1.0) // Deliberately orthogonal to diff group's [1,0,0]
                        }
                    }
                }
            }
            val matchIdx = MemoryVectorIndex(repo, access, matchClient)
            matchIdx.index(role)
            // m1 exact stamp claimed offline; other memories were indexed since no unknown non-v2 rows yet.
            assertEquals(spaceKey, store.readableDatabase.rawQuery("SELECT model FROM memory_vectors WHERE memory_id=?", arrayOf("m1")).use { it.moveToFirst(); it.getString(0) })

            // Now seed legacy non-v2 groups + corrupt row + unindexed new memory.
            val oldMatch = "a".repeat(64)
            val oldSolo = "b".repeat(64)
            val oldDiff = "c".repeat(64)
            repo.tx { db ->
                db.delete("memory_vectors", "friend_id=?", arrayOf(role))
                MemoryVectorStore.put(db, role, m2.id, oldMatch, tmpIdx.fingerprint(m2), doubleArrayOf(1.0, 0.0, 0.0))
                MemoryVectorStore.put(db, role, m3.id, oldMatch, tmpIdx.fingerprint(m3), doubleArrayOf(0.0, 1.0, 0.0))
                MemoryVectorStore.put(db, role, m4.id, oldMatch, tmpIdx.fingerprint(m4), doubleArrayOf(0.0, 0.0, 1.0))
                db.insertWithOnConflict(
                    "memory_vectors", null,
                    ContentValues().apply {
                        put("friend_id", role); put("memory_id", mBad.id); put("model", oldMatch)
                        put("fingerprint", tmpIdx.fingerprint(mBad)); put("vector", "!!!corrupt!!!")
                    },
                    android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
                )
                MemoryVectorStore.put(db, role, mSolo.id, oldSolo, tmpIdx.fingerprint(mSolo), doubleArrayOf(0.2, 0.8, 0.0))
                MemoryVectorStore.put(db, role, mDiff1.id, oldDiff, tmpIdx.fingerprint(mDiff1), doubleArrayOf(1.0, 0.0, 0.0))
                MemoryVectorStore.put(db, role, mDiff2.id, oldDiff, tmpIdx.fingerprint(mDiff2), doubleArrayOf(1.0, 0.0, 0.0))
                MemoryVectorStore.put(db, role, mDiff3.id, oldDiff, tmpIdx.fingerprint(mDiff3), doubleArrayOf(1.0, 0.0, 0.0))
            }

            // 2) Background index() must NOT overwrite unverified legacy rows, only embed brand-new mNew.
            requests.clear()
            matchIdx.index(role)
            assertEquals(oldMatch, store.readableDatabase.rawQuery("SELECT model FROM memory_vectors WHERE memory_id=?", arrayOf("m2")).use { it.moveToFirst(); it.getString(0) })
            assertEquals(spaceKey, store.readableDatabase.rawQuery("SELECT model FROM memory_vectors WHERE memory_id=?", arrayOf("mNew")).use { it.moveToFirst(); it.getString(0) })

            // 3) HTTP 429 during rescueOldVectors aborts immediately, records alert, leaves legacy rows untouched.
            val err429Client = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                    throw EmbeddingHttpException(429, BackgroundModelAlerts.fromHttpStatus(429))
                }
            }
            val errMsg = MemoryVectorIndex(repo, access, err429Client).rescueOldVectors(role, cred)
            assertNotNull(errMsg)
            assertTrue(errMsg!!.contains("旧向量已保留"))
            assertNotNull(BackgroundModelAlerts.forPurpose(store, ModelPurpose.EMBEDDING))
            assertEquals(oldMatch, store.readableDatabase.rawQuery("SELECT model FROM memory_vectors WHERE memory_id=?", arrayOf("m2")).use { it.moveToFirst(); it.getString(0) })

            // 4) 2-probe rescue claims matching group (m2, m3, m4) skipping corrupt mBad;
            //    solo group writes only mSolo; mismatched group writes only 2 probes (mDiff1, mDiff2) leaving mDiff3 untouched.
            assertNull(matchIdx.rescueOldVectors(role, cred))
            fun modelOf(id: String) = store.readableDatabase.rawQuery("SELECT model FROM memory_vectors WHERE memory_id=?", arrayOf(id)).use { it.moveToFirst(); it.getString(0) }
            assertEquals(spaceKey, modelOf("m2"))
            assertEquals(spaceKey, modelOf("m3"))
            assertEquals(spaceKey, modelOf("m4"))
            assertEquals(oldMatch, modelOf("mBad"))
            assertEquals(spaceKey, modelOf("mSolo"))
            assertEquals(spaceKey, modelOf("mDiff1"))
            assertEquals(spaceKey, modelOf("mDiff2"))
            assertEquals(oldDiff, modelOf("mDiff3"))

            // 5) CompanionVectorIndex exact-stamp offline claim migrates row to v2 spaceKey.
            val companion = CompanionRepository(store)
            val ledger = ChatLedger(store)
            val turn = ledger.begin(role, "我们一起去看过海", "cfg")
            ledger.finish(turn.id, turn.attempt, "记得那天的海风。")
            store.writableDatabase.insertWithOnConflict(
                "companion_vectors", null,
                ContentValues().apply {
                    put("role", role); put("source_id", turn.userMessageId); put("revision", 1L)
                    put("config_stamp", cred.stamp); put("fingerprint", "fp-old"); put("dimension", 3)
                    put("vector", "[1.0,0.0,0.0]")
                },
                android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            )
            CompanionVectorIndex(companion, access, matchClient).index(role)
            val migratedStamp = store.readableDatabase.rawQuery(
                "SELECT config_stamp FROM companion_vectors WHERE role=? AND source_id=?",
                arrayOf(role, turn.userMessageId.toString()),
            ).use { assertTrue(it.moveToFirst()); it.getString(0) }
            assertEquals(spaceKey, migratedStamp)
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun unrelatedModelChangeDoesNotCancelVectorBackfill() {
        ui.waitUntil(15_000) { app().ready }
        val vm = app()
        val role = vm.friends.first().id
        val vault = ModelVault(InstrumentationRegistry.getInstrumentation().targetContext, AppServices.vaultNamespace)
        val emb = ModelConfig("emb-v7", "向量", "custom", "https://example.invalid/v1", "emb-a", 64000, 2048, embedding = true)
        val chat2 = ModelConfig("chat-v7", "聊天二", "custom", "https://example.invalid/v1", "chat-b", 64000, 2048)
        vault.save(emb, "synthetic-only")
        vault.setPurpose(ModelPurpose.EMBEDDING, emb.id)
        vault.save(chat2, "synthetic-only")
        runBlocking {
            vm.processing.tx { db -> vm.processing.saveMemory(db, StoredMemory("v7-m1", role, MemoryCategory.STATE_FACT, "测试不误杀", manual = true, about = MemoryAbout.USER)) }
        }
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        ui.runOnIdle {
            vm.vectorEmbeddingClient = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                    started.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }
            }
            vm.vectorNetworkMetered = { false }
            vm.startVectorBackfill(role)
        }
        runBlocking { withTimeout(3000) { started.await() } }
        ui.runOnIdle { vault.setPurpose(ModelPurpose.CHAT, chat2.id) }
        assertFalse(vm.handleVectorVaultChange())
        assertTrue(vm.vectorBackfillStates.value[role]?.running == true)
        ui.runOnIdle { vault.setPurpose(ModelPurpose.EMBEDDING, "") }
        runBlocking { withTimeout(3000) { stopped.await() } }
        ui.waitUntil(5000) { vm.vectorBackfillStates.value[role]?.running == false }
    }

    @Test fun memoryUpdateAndRetractResolvesConflictsAllowsBlankQuoteAndHandlesLockedAndLegacy() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-retract-${System.nanoTime()}.db"
        val store = Store(ctx, dbName)
        val repo = ProcessingRepository(store)
        try {
            val role = "r-ret"
            store.add(listOf(Friend(role, "晚星", "测试")), demoGreeting = false)
            repo.saveMemoryRules(MemoryRules(immediateWrite = true))
            val ledger = ChatLedger(store)
            val prevTurn = ledger.begin(role, "我喜欢冰美式", "cfg")
            assertTrue(ledger.finish(prevTurn.id, prevTurn.attempt, "记住啦。"))
            val oldRef = SourceRef(role, prevTurn.userMessageId, 1L)
            val ev = MemoryEvidence(oldRef, "user", "我喜欢冰美式", "我喜欢冰美式", System.currentTimeMillis(), "UTC")
            val inputText = "咖啡、冰美式、旧习惯和旧分类都更新下，删掉旧记录，改喝热拿铁"
            val turn = ledger.begin(role, inputText, "cfg")
            val m1 = StoredMemory("m1", role, MemoryCategory.PREFERENCE_BOUNDARY, "喜欢喝咖啡", core = false, manual = false, locked = false, about = MemoryAbout.USER, evidence = listOf(ev))
            val m2 = StoredMemory("m2", role, MemoryCategory.PREFERENCE_BOUNDARY, "只喝冰美式", core = false, manual = false, locked = false, about = MemoryAbout.USER, evidence = listOf(ev))
            val mLocked = StoredMemory("mLock", role, MemoryCategory.PREFERENCE_BOUNDARY, "用户手动锁定的旧习惯", core = true, manual = true, locked = true, about = MemoryAbout.USER)
            val mLegacy = StoredMemory("mLeg", role, MemoryCategory.EXPERIENCE, "旧分类里的过时记录", core = false, manual = false, locked = false, about = MemoryAbout.USER, evidence = listOf(ev))
            repo.tx { db -> listOf(m1, m2, mLocked, mLegacy).forEach { repo.saveMemory(db, it) } }

            val initial = repo.references(role, inputText, turn.userMessageId)
            // Verify blank/null quote fallback in ImmediateMemoryEvidence.quote().
            val blankQuote = ImmediateMemoryEvidence.quote(ev, org.json.JSONObject().put("op", "retract").put("quote", ""))
            assertEquals(ev.snapshot, blankQuote.snapshot)
            val nullQuote = ImmediateMemoryEvidence.quote(ev, org.json.JSONObject().put("op", "retract").put("quote", org.json.JSONObject.NULL))
            assertEquals(ev.snapshot, nullQuote.snapshot)

            // Verify memoryWriteToolDefinition positively guides retract.
            val defText = memoryWriteToolDefinition(true).toString()
            assertTrue(defText.contains("retract"))
            assertTrue(defText.contains("冲突"))

            val req = CompanionPrompt.build(Friend(role, "晚星", "测试"), RolePrompts(), emptyList(), inputText, initial.valid) as PromptBuild.Ready
            val step = intArrayOf(0)
            val cfg = ModelConfig("c", "测试", "custom", "https://example.invalid/v1", "fixture", 64000, 2048)
            val fakeClient = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    return if (step[0]++ == 0) {
                        val wireText = request.messages.joinToString("\n") { it.content }
                        assertFalse(wireText.contains("[已有记忆编号]"))
                        assertFalse(wireText.contains("mLock@"))
                        TextChatResult.Success(
                            "",
                            toolCalls = listOf(
                                ChatToolCall("t1", "agent_memory_update", """{"op":"update","target_text":"喜欢喝咖啡","content":"改喝热拿铁","category":"PREFERENCE_BOUNDARY","about":"USER","quote":"改喝热拿铁"}"""),
                                ChatToolCall("t2", "agent_memory_update", """{"op":"retract","target_text":"只喝冰美式","quote":""}"""),
                                ChatToolCall("t3", "agent_memory_update", """{"op":"retract","target_text":"用户手动锁定的旧习惯","quote":null}"""),
                                ChatToolCall("t4", "agent_memory_update", """{"op":"retract","target_text":"旧分类里的过时记录","quote":""}"""),
                            ),
                        )
                    } else {
                        TextChatResult.Success("好，以后我就给你记着热拿铁啦。")
                    }
                }
            }
            val tools = MemoryTools(repo, turn, inputText, initial, allowWrite = true, active = { true })
            val res = tools.run(cfg, "synthetic-only", req.request, fakeClient)
            assertTrue(res is TextChatResult.Success)
            // Apply committed tool writes (matching ConversationRunner: finish writes assistant row before MemoryTools.commit).
            assertTrue(ledger.finish(turn.id, turn.attempt, (res as TextChatResult.Success).text))
            repo.tx { db -> tools.commit(db) }
            val remaining = repo.memories(role).associateBy { it.id }
            assertEquals("改喝热拿铁", remaining["m1"]?.text)
            assertNull(remaining["m2"])
            assertNull(remaining["mLeg"])
            assertNotNull(remaining["mLock"])
            assertTrue(repo.candidates(role).any { it.proposed.id == "mLock" && it.proposed.life == MemoryLife.RETRACTED })
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun captureFiveRound2Screens() {
        ui.waitUntil(15_000) { app().ready }
        val vm = app()
        val role = vm.friends.first().id
        val vault = ModelVault(InstrumentationRegistry.getInstrumentation().targetContext, AppServices.vaultNamespace)
        val emb1 = ModelConfig("embed-r2-1", "硅基流动", "silicon-cn", "https://api.siliconflow.cn/v1", "qwen3-embedding-8b", 64000, 2048, embedding = true)
        val emb2 = ModelConfig("embed-r2-2", "智谱", "zhipu", "https://open.bigmodel.cn/api/paas/v4", "embedding-3", 64000, 2048, embedding = true)
        val chat = ModelConfig("chat-r2-1", "示例聊天", "custom", "https://example.invalid/v1", "demo-chat", 64000, 2048)
        vault.save(chat, "synthetic-chat-key")
        vault.setPurpose(ModelPurpose.CHAT, chat.id)
        vault.save(emb1, "synthetic-emb-1")
        vault.save(emb2, "synthetic-emb-2")
        vault.setPurpose(ModelPurpose.EMBEDDING, emb1.id)

        runBlocking {
            val rows = (1..5).map { i ->
                StoredMemory("r2-m$i", role, MemoryCategory.STATE_FACT, "合成回忆条目 $i", manual = true, about = MemoryAbout.USER)
            }
            val cred = requireNotNull(vm.modelAccess.credential(ModelPurpose.EMBEDDING))
            val key = embeddingSpaceKey(cred.config)
            val idx = MemoryVectorIndex(vm.processing, vm.modelAccess)
            vm.processing.tx { db ->
                rows.forEach { vm.processing.saveMemory(db, it) }
                rows.take(3).forEach { MemoryVectorStore.put(db, role, it.id, key, idx.fingerprint(it), doubleArrayOf(1.0, 0.0, 0.0)) }
            }
            vm.processing.store.saveRoleCard(
                role,
                RoleCard("20岁 · 专属恋人", listOf("温柔体贴", "爱吃甜品", "慢热清醒", "深夜陪聊"), "住在旧城书店楼上，声音轻柔，喜欢桂花乌龙和下雨天的黑胶唱片。", listOf("rose", "amber", "azure", "jade")),
            )
            vm.refreshProcessing()
            vm.refreshChat()
        }

        // 1. vector-page-v2.png
        ui.runOnIdle { vm.open("processing-role", role) }
        waitTag("memory-hub-tab-vectors")
        ui.onNodeWithTag("memory-hub-tab-vectors").performClick()
        waitTag("vector-model-id")
        shot("vector-page-v2")

        // 2. memory-manage-sheet.png
        ui.onNodeWithTag("memory-hub-tab-list").performClick()
        waitTag("memory-maintenance")
        ui.onNodeWithTag("memory-maintenance").performClick()
        waitTag("memory-manage")
        shot("memory-manage-sheet")
        ui.runOnIdle { vm.home() }

        // 3. qizhi-top-newchat.png
        ui.runOnIdle {
            vm.qizhiSession.lastReport = QizhiHealthReport(
                readiness = QizhiReadiness.READY, configCount = 3, chatCapableCount = 1, embeddingCount = 2,
                chatPurposeSelected = true, chatKeyPresent = true, vaultReadError = false,
                purposes = mapOf(ModelPurpose.CHAT to true, ModelPurpose.EMBEDDING to true),
                protocols = emptyList(), thinkingModes = emptyList(), background = BackgroundAccessState(false, false),
                messageChannelBlocked = false, roles = 1, activeMemories = 5, indexedVectors = 3,
                memoryRecall = true, immediateWrite = true, searchEnabled = false, readEnabled = false,
                browserEnabled = false, voiceConfigured = false, bilibiliLoggedIn = false,
                recentErrors = emptyMap(), processExits = emptyMap(), items = emptyList(), warningCount = 0,
            )
            vm.open("qizhi-steward")
        }
        waitTag("qizhi-new-chat")
        shot("qizhi-top-newchat")

        // 4. vector-switch-dialog.png
        ui.runOnIdle { vm.open("models-purposes") }
        waitTag("purpose-select-embedding")
        ui.onNodeWithTag("purpose-select-embedding").performScrollTo().performClick()
        waitTag("purpose-option-embedding-embed-r2-2")
        ui.onNodeWithTag("purpose-option-embedding-embed-r2-2").performClick()
        waitTag("vector-switch-goto")
        shot("vector-switch-dialog")
        ui.onNodeWithTag("vector-switch-later").performClick()

        // 5. role-card-glass-pills.png
        ui.runOnIdle { vm.open("detail", role) }
        waitTag("role-card-tags")
        shot("role-card-glass-pills")
    }
}
