package app.lianxu.independent

import java.lang.ref.SoftReference
import kotlin.math.sqrt

/**
 * Single-slot RAM cache holding normalized FloatArray embeddings for the most recently active role.
 * SoftReference lets Android reclaim it under memory pressure without risking OOM.
 */
internal object MemoryVectorRamCache {
    const val MAX_CACHE_BYTES = 48L * 1024L * 1024L
    private const val ENTRY_OVERHEAD_BYTES = 96L

    data class CacheScope(
        val dbKey: String,
        val friendId: String,
        val spaceKey: String,
        val dataEpoch: Long,
    )

    class CachedUnitVector(
        val fingerprint: String,
        val unit: FloatArray,
    )

    class Snapshot(
        val scope: CacheScope,
        val entries: Map<String, CachedUnitVector>,
        val approxBytes: Long,
    )

    private var slot: SoftReference<Snapshot>? = null

    fun entryBytes(dim: Int): Long = dim * 4L + ENTRY_OVERHEAD_BYTES

    @Synchronized
    fun get(scope: CacheScope): Snapshot? {
        val current = slot?.get() ?: return null
        return if (current.scope == scope) current else null
    }

    @Synchronized
    fun put(snapshot: Snapshot) {
        if (snapshot.entries.isEmpty() || snapshot.approxBytes > MAX_CACHE_BYTES) return
        slot = SoftReference(snapshot)
    }

    @Synchronized
    fun invalidateFriend(friendId: String) {
        val current = slot?.get() ?: return
        if (current.scope.friendId == friendId) slot = null
    }

    @Synchronized
    fun invalidateEntry(friendId: String, memoryId: String) {
        val current = slot?.get() ?: return
        if (current.scope.friendId != friendId) return
        val removed = current.entries[memoryId] ?: return
        if (current.entries.size <= 1) {
            slot = null
            return
        }
        val remaining = LinkedHashMap<String, CachedUnitVector>(current.entries.size - 1)
        for ((k, v) in current.entries) if (k != memoryId) remaining[k] = v
        val nextBytes = (current.approxBytes - entryBytes(removed.unit.size)).coerceAtLeast(0L)
        slot = SoftReference(Snapshot(current.scope, remaining, nextBytes))
    }

    @Synchronized
    fun clear() {
        slot = null
    }

    /** L2-normalizes a DoubleArray in Double precision before storing compact FloatArray weights. */
    fun normalizeToFloat(v: DoubleArray): FloatArray? {
        if (!MemoryVectorIndex.valid(v)) return null
        var sumSq = 0.0
        for (x in v) {
            val sq = x * x
            if (!sq.isFinite()) return null
            sumSq += sq
        }
        val norm = sqrt(sumSq)
        if (!norm.isFinite() || norm <= 0.0) return null
        val out = FloatArray(v.size)
        var anyNonZero = false
        for (i in v.indices) {
            val f = (v[i] / norm).toFloat()
            if (!f.isFinite()) return null
            if (f != 0f) anyNonZero = true
            out[i] = f
        }
        return if (anyNonZero) out else null
    }

    /** Dot product of two normalized FloatArrays accumulated in Double to prevent 4096-d drift. */
    fun unitDot(a: FloatArray, b: FloatArray): Double? {
        if (a.isEmpty() || a.size != b.size) return null
        var dot = 0.0
        for (i in a.indices) {
            val prod = a[i].toDouble() * b[i].toDouble()
            if (!prod.isFinite()) return null
            dot += prod
        }
        return if (dot.isFinite()) dot.coerceIn(0.0, 1.0) else null
    }
}
