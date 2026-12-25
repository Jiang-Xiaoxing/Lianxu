package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class V230P0RegressionAndroidTest {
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

    @Test fun p01ExportPreviewDefaultsBooksAndDirectivesUncheckedAndRefreshesScreenshot() {
        ui.waitUntil(15_000) { app().ready }
        val vm = app()
        val role = vm.friends.first().id
        runBlocking {
            val wb = vm.worldBooks.saveBook(
                WorldBook(
                    id = "p01-wb",
                    name = "旧城档案",
                    enabled = true,
                    entries = listOf(WorldBookEntry("e1", "钟楼", keys = listOf("钟楼"), content = "{{char}}听见钟声。")),
                ),
            )
            vm.worldBooks.saveLinks(role, listOf(wb.id))
            vm.processing.store.updateRolePrompts(role) { old ->
                old.copy(
                    characterDefinition = "住在旧城书阁的观察者。",
                    opening = "外面下雨了，进来坐坐吧。",
                    cardStyleMode = "daily",
                    cardSystemPrompt = "隐藏系统提示原文",
                    cardPostHistory = "隐藏后置指令原文",
                    cardMesExample = "隐藏对话示例原文",
                )
            }
            vm.bumpWorldBookRevision()
            vm.refreshChat()
        }

        ui.runOnIdle { vm.open("card-export", role) }
        ui.waitUntil(8_000) { ui.onAllNodesWithTag("card-export-books").fetchSemanticsNodes().isNotEmpty() }

        // Default: both WorldBook and original card directives MUST be unchecked and collapsed.
        ui.onNodeWithTag("card-export-books").performScrollTo().assertIsOff()
        ui.onNodeWithTag("card-export-directives").performScrollTo().assertIsOff()
        ui.onNodeWithTag("card-export-system").assertDoesNotExist()
        ui.onNodeWithTag("card-export-post").assertDoesNotExist()
        ui.onNodeWithTag("card-export-example").assertDoesNotExist()
        shot("card-export-preview")

        // Checking directives reveals all 3 fields for explicit inspection/editing.
        ui.onNodeWithTag("card-export-directives").performScrollTo().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("card-export-system").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("card-export-post").performScrollTo().assertExists()
        ui.onNodeWithTag("card-export-example").performScrollTo().assertExists()

        // Confirm default-unchecked draft JSON stays clean without leaking hidden directives or books.
        val cleanDraft = CharacterCardExportDraft(name = "晚星", characterDefinition = "设定", books = emptyList())
        val exportedJson = CharacterCardCodec.exportV2Json(cleanDraft, includeBooks = false)
        assertFalse(exportedJson.contains("隐藏系统提示原文"))
        assertFalse(exportedJson.contains("character_book"))
    }

    @Test fun p03AndP04PagedLegacyRescueAndSingleItemBatching() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-p034-${System.nanoTime()}.db"
        val ns = "v230-p034-${System.nanoTime()}"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, ns, store)
        val repo = ProcessingRepository(store)
        val access = ModelAccess(vault)
        try {
            val role = "r-p034"
            store.add(listOf(Friend(role, "栖月", "测试")), demoGreeting = false)
            // qianfan tao-8k enforces MemoryEmbeddingLimits.items == 1.
            val cfg = ModelConfig("emb-single", "千帆", "qianfan", "https://qianfan.baidubce.com/v2", "tao-8k", 64000, 2048, embedding = true)
            assertEquals(1, MemoryEmbeddingLimits.of(cfg).items)
            vault.save(cfg, "synthetic-embed-key")
            vault.setPurpose(ModelPurpose.EMBEDDING, cfg.id)
            val cred = requireNotNull(access.credential(ModelPurpose.EMBEDDING))
            val spaceKey = embeddingSpaceKey(cred.config)
            val oldGroup = "d".repeat(64)
            val tmpIdx = MemoryVectorIndex(repo, access)

            // 40 valid legacy rows (spans 2 pages of LIMIT 32) + 1 corrupt row.
            val rows = (1..40).map { i ->
                StoredMemory("pm-${i.toString().padStart(2, '0')}", role, MemoryCategory.STATE_FACT, "分页核验记忆样本 $i", manual = true, about = MemoryAbout.USER)
            }
            val bad = StoredMemory("pm-bad", role, MemoryCategory.STATE_FACT, "损坏向量行", manual = true, about = MemoryAbout.USER)
            repo.tx { db ->
                (rows + bad).forEach { repo.saveMemory(db, it) }
                rows.forEach { m ->
                    MemoryVectorStore.put(db, role, m.id, oldGroup, tmpIdx.fingerprint(m), doubleArrayOf(1.0, 0.0))
                }
                db.insertWithOnConflict(
                    "memory_vectors", null,
                    ContentValues().apply {
                        put("friend_id", role); put("memory_id", bad.id); put("model", oldGroup)
                        put("fingerprint", tmpIdx.fingerprint(bad)); put("vector", "%%%invalid%%%")
                    },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
            }

            // Failure on 2nd single-item probe must abort cleanly without migrating any legacy rows.
            val failCalls = AtomicInteger()
            val failSecondClient = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                    assertEquals("items=1 provider must receive 1 text per request", 1, texts.size)
                    if (failCalls.incrementAndGet() == 2) {
                        throw EmbeddingHttpException(429, BackgroundModelAlerts.fromHttpStatus(429))
                    }
                    return listOf(doubleArrayOf(1.0, 0.0))
                }
            }
            val err = MemoryVectorIndex(repo, access, failSecondClient).rescueOldVectors(role, cred)
            assertNotNull(err)
            assertEquals(2, failCalls.get())
            assertEquals(
                41,
                store.readableDatabase.rawQuery("SELECT COUNT(*) FROM memory_vectors WHERE friend_id=? AND model=?", arrayOf(role, oldGroup)).use { it.moveToFirst(); it.getInt(0) },
            )

            // Matching single-item batches rescue all 40 valid rows across pages, skipping corrupt row.
            val okBatchSizes = CopyOnWriteArrayList<Int>()
            val okClient = object : MemoryEmbeddingClient {
                override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                    okBatchSizes += texts.size
                    return texts.map { doubleArrayOf(1.0, 0.0) }
                }
            }
            assertNull(MemoryVectorIndex(repo, access, okClient).rescueOldVectors(role, cred))
            assertEquals(listOf(1, 1), okBatchSizes)
            assertEquals(
                40,
                store.readableDatabase.rawQuery("SELECT COUNT(*) FROM memory_vectors WHERE friend_id=? AND model=?", arrayOf(role, spaceKey)).use { it.moveToFirst(); it.getInt(0) },
            )
            assertEquals(
                oldGroup,
                store.readableDatabase.rawQuery("SELECT model FROM memory_vectors WHERE friend_id=? AND memory_id=?", arrayOf(role, bad.id)).use { it.moveToFirst(); it.getString(0) },
            )
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun p05DirectImageRouteStripsWorldBookOnContextCapacity() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-p05-${System.nanoTime()}.db"
        val ns = "v230-p05-${System.nanoTime()}"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, ns, store)
        try {
            val role = "r-p05"
            store.add(listOf(Friend(role, "晚星", "测试")), demoGreeting = false)
            ChatImages.setEnabled(store.writableDatabase, false)
            val chatCfg = ModelConfig("chat-p05", "测试", "custom", "https://example.invalid/v1", "vision-small", contextTokens = 4096, outputTokens = 256)
            vault.save(chatCfg, "synthetic-key")
            vault.setPurpose(ModelPurpose.CHAT, chatCfg.id)

            val prepared = ChatImages.prepare(CharacterCardAvatars.placeholderPng("图").inputStream())
            val turn = ChatLedger(store).begin(role, "看看这张图", chatCfg.id, image = prepared)
            val imgRef = requireNotNull(ChatImages.ref(store.readableDatabase, turn.userMessageId))

            var sentRequest: TextChatRequest? = null
            val fakeClient = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    sentRequest = request
                    return TextChatResult.Success("看到了。")
                }
            }
            val route = ChatImageRoute(store, vault, fakeClient, turn, chatCfg, AppMutationGate.dataEpoch()) { true }
            val wbText = WorldBookEngine.HEADER + "\n" + "世界书长背景".repeat(700)
            assertTrue("wbText tokens should exceed room", ConservativeTokens.tokens(wbText) > 2000)
            val request = TextChatRequest(
                messages = listOf(
                    WireMessage("system", "角色设定"),
                    WireMessage("system", "动态参考"),
                    WireMessage("system", wbText, worldBook = true),
                    WireMessage("user", "看看这张图", sourceMessageId = turn.userMessageId.toString(), imageRefs = listOf(imgRef)),
                ),
                outputLimit = 256,
            )
            val res = route.complete(chatCfg, "synthetic-key", request)
            assertTrue(res is TextChatResult.Success)
            val actual = requireNotNull(sentRequest)
            assertTrue("WorldBook block should be stripped when direct image hits context cap", actual.messages.none { it.worldBook })
            assertTrue("Non-worldbook dynamic message must remain", actual.messages.any { it.content.contains("动态参考") })
            assertTrue("Image must still be attached", actual.messages.any { it.images.isNotEmpty() })
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun p06ResearchDynamicBrowserStampRoundTripsWithWorldBook() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-p06-${System.nanoTime()}.db"
        val ns = "v230-p06-${System.nanoTime()}"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, ns, store)
        try {
            val role = "r-p06"
            store.add(listOf(Friend(role, "晚星", "测试")), demoGreeting = false)
            val chatCfg = ModelConfig("chat-p06", "测试", "custom", "https://example.invalid/v1", "demo", 64000, 2048)
            vault.save(chatCfg, "synthetic-key")
            vault.setPurpose(ModelPurpose.CHAT, chatCfg.id)
            val access = ModelAccess(vault)
            val registry = ToolRegistry(store)
            registry.setSwitch("read", true)
            registry.setSwitch("browser", true)
            val wbRepo = WorldBookRepository(store)
            val book = wbRepo.saveBook(WorldBook("wb-p06", "旧城", entries = listOf(WorldBookEntry("e1", "钟楼", keys = listOf("钟楼"), content = "旧设定"))))
            wbRepo.saveLinks(role, listOf(book.id))

            val modelStamp = requireNotNull(access.researchCredential()).stamp
            val browserTarget = registry.targets().first { it.id == "browser" }
            val initialStamp = ResearchRuntime.admissionStamp(store, modelStamp, browserTarget, role)
            val parsed = ParsedResearchStamp.parse(initialStamp)
            assertTrue(parsed.browserPermit.isNotEmpty())
            assertNotNull(parsed.worldBook)
            assertFalse(parsed.rendering)

            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val turn = ledger.begin(role, "查动态页面", chatCfg.id)
            val taskId = tasks.submit(turn, "查动态页面", "browser", initialStamp) { true }
            assertTrue(tasks.claim(taskId, "owner-p06"))
            val renderingStamp = parsed.withRendering().format()
            assertTrue(tasks.markBrowser(taskId, initialStamp, renderingStamp) { true })
            assertTrue(tasks.finish(taskId, "ready", "查到了最新结果。", emptyList()) { true })
            assertTrue(ledger.fail(turn.id, turn.attempt, ChatFailure.NETWORK))

            // Deliver succeeds with rendering=true when both browserPermit and worldBook are unchanged.
            val msgId = tasks.deliver(taskId, rendered = true) { stamp ->
                val p = ParsedResearchStamp.parse(stamp)
                p.rendering && p.browserPermit == parsed.browserPermit && p.worldBook == WorldBookStore.stamp(store.readableDatabase, role)
            }
            assertNotNull(msgId)
            assertEquals("done", tasks.one(taskId)!!.state)

            // Changing WorldBook rejects a second rendering task.
            val turn2 = ledger.begin(role, "再查动态页面", chatCfg.id)
            val taskId2 = tasks.submit(turn2, "再查动态页面", "browser", initialStamp) { true }
            assertTrue(tasks.claim(taskId2, "owner-p06-2"))
            assertTrue(tasks.markBrowser(taskId2, initialStamp, renderingStamp) { true })
            assertTrue(tasks.finish(taskId2, "ready", "旧背景结果。", emptyList()) { true })
            assertTrue(ledger.fail(turn2.id, turn2.attempt, ChatFailure.NETWORK))
            wbRepo.saveBook(book.copy(entries = listOf(WorldBookEntry("e1", "钟楼", keys = listOf("钟楼"), content = "新设定"))))
            val msgId2 = tasks.deliver(taskId2, rendered = true) { true }
            assertNotNull(msgId2)
            assertEquals("failed", tasks.one(taskId2)!!.state)
        } finally {
            ToolRegistry(store).setSwitch("browser", false)
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun p07PersonaAutoSaveRapidABADoesNotLetLateBOverwriteA() {
        ui.waitUntil(15_000) { app().ready }
        val vm = app()
        val a = UserPersona("甲用户", "阿甲", "初始介绍")
        val b = UserPersona("乙用户", "阿乙", "中间介绍")
        runBlocking {
            vm.processing.store.savePersona(a)
        }
        val g1 = vm.nextPersonaDraftGeneration()
        val g2 = vm.nextPersonaDraftGeneration()
        ui.runOnIdle {
            vm.savePersonaQuiet(b, g1)
            vm.savePersonaQuiet(a, g2)
        }
        ui.waitUntil(10_000) {
            vm.persona == a && runBlocking { vm.processing.store.persona() } == a
        }
        // Even if g1 arrives out of order after g2, latest-generation guard rejects it.
        ui.runOnIdle { vm.savePersonaQuiet(b, g1) }
        android.os.SystemClock.sleep(500)
        assertEquals(a, vm.persona)
        assertEquals(a, runBlocking { vm.processing.store.persona() })
    }
}
