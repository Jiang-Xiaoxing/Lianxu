package app.lianxu.independent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class SimilarMemoryStamp(val id: String, val version: Int, val score: Double)

/** Session-only Top-5 LRU of lightweight score stamps; vectors and memory bodies never live here. */
internal class SimilarMemoryCache(private val maxEntries: Int = 32) {
    private val entries = object : LinkedHashMap<String, List<SimilarMemoryStamp>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<SimilarMemoryStamp>>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: String): List<SimilarMemoryStamp>? = entries[key]?.toList()

    @Synchronized
    fun put(key: String, hits: List<SimilarMemoryHit>) {
        entries[key] = hits.take(5).map { SimilarMemoryStamp(it.memory.id, it.memory.version, it.score) }
    }

    @Synchronized
    fun remove(key: String) {
        entries.remove(key)
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val CAPACITY = 32

        fun anchorFingerprint(m: StoredMemory): String = stableDigest(
            m.id + "@" + m.version + ":" + m.text + ":" + m.tags.joinToString(" ") + ":" + m.eventDate.orEmpty(),
        )

        fun key(roleId: String, target: StoredMemory, modelStamp: String, availability: String, vectorGeneration: Int): String =
            stableDigest(
                listOf(roleId, anchorFingerprint(target), modelStamp, availability, vectorGeneration.toString())
                    .joinToString("\u0000"),
            )
    }
}

/** Shared loader used by normal detail, similar subpage and star-map companions. */
internal suspend fun loadSharedSimilarMemories(
    cache: SimilarMemoryCache,
    key: String,
    currentKey: suspend () -> String,
    verify: suspend (List<SimilarMemoryStamp>) -> List<SimilarMemoryHit>?,
    compute: suspend () -> List<SimilarMemoryHit>,
): List<SimilarMemoryHit>? {
    val cached = cache.get(key)
    if (cached != null) {
        val verified = verify(cached)
        currentCoroutineContext().ensureActive()
        if (currentKey() == key) {
            if (verified != null) return verified
        } else return null
        cache.remove(key)
    }
    val hits = compute()
    currentCoroutineContext().ensureActive()
    if (currentKey() != key) return null
    cache.put(key, hits)
    return hits
}

@Composable
internal fun rememberSharedSimilarHits(
    vm: AppState,
    role: String,
    target: StoredMemory?,
    memories: List<StoredMemory>,
    vectorState: VectorBackfillState?,
): List<SimilarMemoryHit>? {
    val vaultVersion = ModelVaultCache.version(vm.modelVault.statusNamespace)
    val availability = remember(memories, role) {
        stableDigest(memories.joinToString("|") { "${it.id}@${it.version}:${it.valid}:${it.life.name}" })
    }
    val state = produceState<List<SimilarMemoryHit>?>(
        null,
        role,
        target?.id,
        target?.version,
        target?.text,
        target?.tags,
        target?.eventDate,
        availability,
        vectorState?.configured,
        vectorState?.indexed,
        vm.processingRevision,
        vm.vectorWriteGeneration,
        vaultVersion,
    ) {
        val currentTarget = target
        if (currentTarget == null) {
            value = emptyList()
            return@produceState
        }
        val availabilityNow = availability
        suspend fun currentModelStamp(): String = withContext(Dispatchers.IO) {
            runCatching { vm.modelAccess.embeddingSelectionStamp() }.getOrDefault("")
        }
        suspend fun keyNow(stamp: String) = SimilarMemoryCache.key(
            role, currentTarget, stamp, availabilityNow, vm.vectorWriteGeneration,
        )
        suspend fun keyCurrent() = keyNow(currentModelStamp())
        val key = keyCurrent()
        value = null
        val result = try {
            loadSharedSimilarMemories(
                cache = vm.similarMemoryCache,
                key = key,
                currentKey = { keyCurrent() },
                verify = { stamps ->
                    withContext(Dispatchers.IO) {
                        vm.processing.read { db ->
                            val usable = vm.processing.usableMemoriesByIds(db, role, listOf(currentTarget.id) + stamps.map { it.id })
                            val authoritative = usable[currentTarget.id]
                            if (authoritative == null || authoritative.version != currentTarget.version ||
                                SimilarMemoryCache.anchorFingerprint(authoritative) != SimilarMemoryCache.anchorFingerprint(currentTarget)
                            ) null
                            else {
                                val resolved = stamps.mapNotNull { stamp ->
                                    usable[stamp.id]?.takeIf { it.version == stamp.version }?.let { SimilarMemoryHit(it, stamp.score) }
                                }
                                resolved.takeIf { it.size == stamps.size }
                            }
                        }
                    }
                },
                compute = { vm.vectorIndex().similarMemories(role, currentTarget, limit = 5) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (result != null) value = result else value = emptyList()
    }
    return state.value
}
