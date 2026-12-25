package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class V235SendLatencyPerfAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store: Store
    private lateinit var repo: ProcessingRepository
    private lateinit var vault: ModelVault
    private lateinit var dbName: String
    private val embedCfg = ModelConfig(
        "emb-235", "Synthetic Embedding", "custom",
        "https://example.invalid/v1", "emb-model-a", 64000, 2048, embedding = true,
    )
    private val chatCfg = ModelConfig(
        "chat-235", "Synthetic Chat", "custom",
        "https://example.invalid/v1", "chat-model", 16000, 2000,
    )

    @Before fun setup() = runBlocking {
        MemoryVectorRamCache.clear()
        dbName = "v235-perf-${System.nanoTime()}.db"
        store = Store(context, dbName)
        repo = ProcessingRepository(store)
        store.add(listOf(Friend("a", "角色甲", "设定甲"), Friend("b", "角色乙", "设定乙")), false)
        vault = ModelVault(context, "v235-ns-${System.nanoTime()}", store)
        vault.save(embedCfg, "synthetic-emb-key")
        vault.setPurpose(ModelPurpose.EMBEDDING, embedCfg.id)
        vault.save(chatCfg, "synthetic-chat-key")
        vault.setPurpose(ModelPurpose.CHAT, chatCfg.id)
    }

    @After fun cleanup() {
        MemoryVectorRamCache.clear()
        vault.list().forEach { vault.delete(it.id) }
        store.close()
        context.deleteDatabase(dbName)
    }

    private fun vecFor(seed: Int, dim: Int = 64): DoubleArray =
        DoubleArray(dim) { i -> sin((seed + 1) * 0.37 + i * 0.11) + 0.3 }

    private fun queryVec(dim: Int = 64): DoubleArray =
        DoubleArray(dim) { i -> cos(i * 0.19) + 0.3 }

    @Test fun ramCacheWarmHitIncrementalUpdateDeleteRoleSwitchAndEpochInvalidation() = runBlocking {
        val m1 = repo.manualSave("a", null, "喜欢蓝莓", MemoryCategory.STATE_FACT, false, true, MemoryAbout.USER)
        val m2 = repo.manualSave("a", null, "喜欢咖啡", MemoryCategory.STATE_FACT, false, true, MemoryAbout.USER)
        val mb = repo.manualSave("b", null, "角色乙的记忆", MemoryCategory.STATE_FACT, false, true, MemoryAbout.USER)
        val vecMap = mutableMapOf(
            "喜欢蓝莓" to vecFor(1),
            "喜欢咖啡" to vecFor(2),
            "角色乙的记忆" to vecFor(3),
            "喜欢抹茶" to vecFor(4),
            "喜欢乌龙茶" to vecFor(5),
        )
        val client = object : MemoryEmbeddingClient {
            override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> =
                texts.map { t -> vecMap[t.trim()] ?: queryVec() }
        }
        val pages = AtomicInteger(0)
        val index = MemoryVectorIndex(repo, ModelAccess(vault), client, afterCachePage = { reason ->
            if (reason == "score") pages.incrementAndGet()
        })
        index.index("a")
        index.index("b")
        MemoryVectorRamCache.clear()

        // 1. Cold scan paginates SQLite and populates single-slot cache.
        val cold = index.scores("a", "今天喝什么")
        assertEquals(2, cold.size)
        assertTrue("cold scan must hit paginated SQLite read", pages.get() > 0)
        val dbKey = store.readableDatabase.path.orEmpty().ifBlank { store.databaseFileName }
        val spaceA = embeddingSpaceKey(embedCfg)
        val scopeA = MemoryVectorRamCache.CacheScope(dbKey, "a", spaceA, AppMutationGate.dataEpoch())
        assertNotNull(MemoryVectorRamCache.get(scopeA))

        // 2. Warm hit skips pagination and keeps cosine precision < 1e-4.
        pages.set(0)
        val warm = index.scores("a", "今天喝什么")
        assertEquals(0, pages.get())
        assertEquals(cold.keys, warm.keys)
        for ((k, v) in cold) {
            assertTrue("drift on $k: cold=$v warm=${warm[k]}", abs(v - warm.getValue(k)) < 1e-4)
        }

        // 3. Add 1 memory -> incremental rowsByIds fetch (still 0 pages) includes new entry.
        val m3 = repo.manualSave("a", null, "喜欢抹茶", MemoryCategory.STATE_FACT, false, true, MemoryAbout.USER)
        index.index("a")
        pages.set(0)
        val afterAdd = index.scores("a", "今天喝什么")
        assertEquals(0, pages.get())
        assertEquals(3, afterAdd.size)
        val expectedM3 = MemoryVectorIndex.cosine(queryVec(), vecFor(4)).coerceIn(0.0, 1.0)
        assertTrue(abs(afterAdd.getValue("${m3.id}@${m3.version}") - expectedM3) < 1e-4)

        // 4. Modify m2 -> old version gone, new version scored accurately without full scan.
        val m2v2 = repo.manualSave("a", MemoryEditTarget(m2), "喜欢乌龙茶", MemoryCategory.STATE_FACT, false, true, MemoryAbout.USER)
        index.index("a")
        pages.set(0)
        val afterEdit = index.scores("a", "今天喝什么")
        assertEquals(0, pages.get())
        assertFalse(afterEdit.containsKey("${m2.id}@${m2.version}"))
        val expectedM2v2 = MemoryVectorIndex.cosine(queryVec(), vecFor(5)).coerceIn(0.0, 1.0)
        assertTrue(abs(afterEdit.getValue("${m2v2.id}@${m2v2.version}") - expectedM2v2) < 1e-4)

        // 5. Delete m1 -> removed immediately from RAM cache and scores.
        repo.deleteMemory("a", m1.id)
        pages.set(0)
        val afterDelete = index.scores("a", "今天喝什么")
        assertEquals(0, pages.get())
        assertEquals(2, afterDelete.size)
        assertFalse(afterDelete.keys.any { it.startsWith("${m1.id}@") })
        assertNull(MemoryVectorRamCache.get(scopeA)?.entries?.get(m1.id))

        // 6. Switch role to "b" -> evicts role "a" slot.
        pages.set(0)
        val scoresB = index.scores("b", "乙的查询")
        assertTrue(pages.get() > 0)
        assertEquals(setOf("${mb.id}@${mb.version}"), scoresB.keys)
        assertNull(MemoryVectorRamCache.get(scopeA))

        // 7. dataEpoch increment invalidates cached role "b" slot.
        val scopeB = MemoryVectorRamCache.CacheScope(dbKey, "b", spaceA, AppMutationGate.dataEpoch())
        assertNotNull(MemoryVectorRamCache.get(scopeB))
        AppMutationGate.writeData {}
        val nextScopeB = scopeB.copy(dataEpoch = AppMutationGate.dataEpoch())
        assertNull(MemoryVectorRamCache.get(nextScopeB))
        pages.set(0)
        assertEquals(1, index.scores("b", "乙的查询").size)
        assertTrue("new epoch must re-scan", pages.get() > 0)

        // 8. Model switch invalidates cache space key cleanly.
        val altCfg = embedCfg.copy(id = "emb-235-b", modelId = "emb-model-b")
        vault.save(altCfg, "synthetic-emb-key-2")
        vault.setPurpose(ModelPurpose.EMBEDDING, altCfg.id)
        index.index("b")
        pages.set(0)
        assertEquals(1, index.scores("b", "新模型查询").size)
        assertTrue("model change must re-scan under new space key", pages.get() > 0)
    }

    @Test fun inputTextMatchesPromptChangeMidEmbedCancelsVectorAndFailsSourceChanged() = runBlocking {
        repo.manualSave("a", null, "测试记忆", MemoryCategory.STATE_FACT, false, true, MemoryAbout.USER)
        val embedStarted = CompletableDeferred<Unit>()
        val embedCancelled = CompletableDeferred<Unit>()
        val holdEmbed = CompletableDeferred<Unit>()
        val embedClient = object : MemoryEmbeddingClient {
            override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
                if (texts.singleOrNull() == "原话检查") {
                    embedStarted.complete(Unit)
                    try {
                        holdEmbed.await()
                    } catch (e: CancellationException) {
                        embedCancelled.complete(Unit)
                        throw e
                    }
                }
                return texts.map { vecFor(1) }
            }
        }
        val index = MemoryVectorIndex(repo, ModelAccess(vault), embedClient)
        index.index("a")
        val ledger = ChatLedger(store)
        val checkTurn = ledger.begin("a", "精确原话ABC", chatCfg.id)
        assertEquals("精确原话ABC", ledger.inputText(checkTurn.id))
        assertTrue(ledger.cancel(checkTurn.id, checkTurn.attempt))

        // Direct structured-concurrency check: sibling SOURCE_CHANGED cancels in-flight embedding.
        val cancelObserved = runCatching {
            coroutineScope {
                val job = async(Dispatchers.IO) {
                    index.scores("a", "原话检查")
                }
                withTimeout(10000) { embedStarted.await() }
                try {
                    throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                } finally {
                    job.cancel()
                }
            }
        }.exceptionOrNull()
        assertTrue(cancelObserved is CompanionModelFailure)
        withTimeout(5000) { embedCancelled.await() }
        holdEmbed.complete(Unit)

        // End-to-end ConversationRunner check: role prompt change in settled() still triggers SOURCE_CHANGED with 0 chat calls.
        var chatCalls = 0
        val chatClient = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                chatCalls++
                return syntheticCompanionStage(request) ?: TextChatResult.Success("不应发出")
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            val runner = ConversationRunner(
                scope, store, vault, chatClient, repo,
                MemoryEngine(scope, repo, ModelAccess(vault), chatClient, {}), {}, {},
                settled = {
                    store.savePreference(
                        RolePromptStore.key("a"),
                        RolePromptStore.encode(RolePrompts(expression = "中途改过的人设")),
                    )
                },
            )
            withContext(Dispatchers.Main) { assertTrue(runner.send("a", "并发人设校验", {})) }
            withTimeout(10000) {
                while (withContext(Dispatchers.Main) { runner.sending.isNotEmpty() }) delay(15)
            }
            val last = ledger.all().last()
            assertEquals(TurnState.FAILED, last.state)
            assertEquals(ChatFailure.SOURCE_CHANGED, last.failure)
            assertEquals(0, chatCalls)
        } finally {
            scope.cancel()
        }
    }

    private fun assertFalse(condition: Boolean) = org.junit.Assert.assertFalse(condition)
}
