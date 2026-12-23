package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySimilarCacheTest {
    private fun memory(id: String, version: Int = 1, text: String = "合成记忆$id", friend: String = "role-a") =
        StoredMemory(id, friend, MemoryCategory.STATE_FACT, text, version = version, manual = true)

    private fun hit(id: String, version: Int = 1, score: Double = 0.9) = SimilarMemoryHit(memory(id, version), score)

    @Test fun cacheKeepsLightweightTopFiveStampsAndEvictsOldestBeyondThirtyTwo() {
        val cache = SimilarMemoryCache(32)
        assertNotNull(cache)
        val stamps = cache.apply {
            put("k0", listOf(hit("a"), hit("b", score = .8), hit("c", score = .7)))
        }.get("k0")!!
        assertEquals(3, stamps.size)
        assertEquals(SimilarMemoryStamp("a", 1, 0.9), stamps.first())
        val many = (0 until 40).map { hit("m$it", score = 1.0 - it * 0.01) }
        cache.put("many", many)
        assertEquals(5, cache.get("many")!!.size)
        cache.clear()
        for (i in 0..31) cache.put("key-$i", listOf(hit("x$i")))
        assertEquals(32, cache.size())
        assertNotNull(cache.get("key-0"))
        assertNotNull(cache.get("key-31"))
        assertNotNull(cache.get("key-1"))
        cache.put("key-32", listOf(hit("x32")))
        assertNull(cache.get("key-2"))
        assertNotNull(cache.get("key-0"))
        assertNotNull(cache.get("key-1"))
        assertNotNull(cache.get("key-32"))
    }

    @Test fun keyIncludesRoleAnchorModelAvailabilityAndVectorGeneration() {
        val target = memory("a", version = 2, text = "原文")
        val base = SimilarMemoryCache.key("role-a", target, "model-1", "avail-1", 0)
        assertTrue(base != SimilarMemoryCache.key("role-b", target, "model-1", "avail-1", 0))
        assertTrue(base != SimilarMemoryCache.key("role-a", target.copy(version = 3), "model-1", "avail-1", 0))
        assertTrue(base != SimilarMemoryCache.key("role-a", target.copy(text = "改了"), "model-1", "avail-1", 0))
        assertTrue(base != SimilarMemoryCache.key("role-a", target, "model-2", "avail-1", 0))
        assertTrue(base != SimilarMemoryCache.key("role-a", target, "model-1", "avail-2", 0))
        assertTrue(base != SimilarMemoryCache.key("role-a", target, "model-1", "avail-1", 1))
    }

    @Test fun validHitUsesVerificationAndSkipsCompute() = runBlocking {
        val cache = SimilarMemoryCache()
        cache.put("k", listOf(hit("m1")))
        var computed = 0
        val result = loadSharedSimilarMemories(
            cache, "k", currentKey = { "k" },
            verify = { stamps -> stamps.map { hit(it.id, it.version, it.score) } },
            compute = { computed++; error("must not compute") },
        )
        assertEquals("m1", result!!.single().memory.id)
        assertEquals(0, computed)
    }

    @Test fun invalidatedCachedHitRemovesEntryAndRecomputes() = runBlocking {
        val cache = SimilarMemoryCache()
        cache.put("k", listOf(hit("old", version = 1)))
        val fresh = listOf(hit("new", version = 2))
        val result = loadSharedSimilarMemories(
            cache, "k", currentKey = { "k" }, verify = { null }, compute = { fresh },
        )
        assertEquals("new", result!!.single().memory.id)
        assertEquals(listOf(SimilarMemoryStamp("new", 2, 0.9)), cache.get("k"))
    }

    @Test fun staleResultIsNotWrittenWhenKeyChangesDuringCompute() = runBlocking {
        val cache = SimilarMemoryCache()
        val result = loadSharedSimilarMemories(
            cache, "old-key", currentKey = { "new-key" },
            verify = { null },
            compute = { listOf(hit("stale")) },
        )
        assertNull(result)
        assertNull(cache.get("old-key"))
        assertEquals(0, cache.size())
    }

    @Test fun cancellationDuringComputePropagatesAndNeverWritesCache() = runBlocking {
        val cache = SimilarMemoryCache()
        val started = CompletableDeferred<Unit>()
        val job = async {
            loadSharedSimilarMemories(
                cache, "k", currentKey = { "k" },
                verify = { null },
                compute = { started.complete(Unit); awaitCancellation() },
            )
        }
        started.await()
        job.cancel()
        assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
        assertEquals(0, cache.size())
    }
}
