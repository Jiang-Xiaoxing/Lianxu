package app.lianxu.independent

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class MemoryVectorRamCacheTest {
    @Before fun before() = MemoryVectorRamCache.clear()
    @After fun after() = MemoryVectorRamCache.clear()

    private fun scope(db: String = "d.db", role: String = "a", space: String = "v2:s1", epoch: Long = 1L) =
        MemoryVectorRamCache.CacheScope(db, role, space, epoch)

    @Test fun normalizeToFloatAndUnitDotMatchDoubleCosineWithinTolerance() {
        val dim = 4096
        val a = DoubleArray(dim) { i -> sin(i * 0.13) + 0.25 }
        val b = DoubleArray(dim) { i -> cos(i * 0.17) + 0.25 }
        val expected = MemoryVectorIndex.cosine(a, b).coerceIn(0.0, 1.0)
        val ua = requireNotNull(MemoryVectorRamCache.normalizeToFloat(a))
        val ub = requireNotNull(MemoryVectorRamCache.normalizeToFloat(b))
        val actual = requireNotNull(MemoryVectorRamCache.unitDot(ua, ub))
        assertTrue("expected=$expected actual=$actual", abs(expected - actual) < 1e-4)

        // Subnormal-safe small vector scales cleanly to unit length.
        val smallNormal = doubleArrayOf(1e-150, 0.0, 0.0)
        assertEquals(1f, requireNotNull(MemoryVectorRamCache.normalizeToFloat(smallNormal))[0], 1e-6f)
        val tiny = doubleArrayOf(1e-160, 0.0, 0.0)
        assertEquals(1f, requireNotNull(MemoryVectorRamCache.normalizeToFloat(tiny))[0], 1e-4f)

        // Zero, NaN, Infinity, ultra-underflow, mismatched lengths are rejected safely.
        assertNull(MemoryVectorRamCache.normalizeToFloat(DoubleArray(4)))
        assertNull(MemoryVectorRamCache.normalizeToFloat(doubleArrayOf(Double.NaN, 1.0)))
        assertNull(MemoryVectorRamCache.normalizeToFloat(doubleArrayOf(Double.POSITIVE_INFINITY, 1.0)))
        assertNull(MemoryVectorRamCache.normalizeToFloat(doubleArrayOf(1e-200, 2e-200)))
        assertNull(MemoryVectorRamCache.unitDot(FloatArray(3), FloatArray(4)))
        assertNull(MemoryVectorRamCache.unitDot(FloatArray(0), FloatArray(0)))
    }

    @Test fun singleSlotEvictsPreviousRoleAndInvalidatesOnEpochOrModelChange() {
        val u = requireNotNull(MemoryVectorRamCache.normalizeToFloat(doubleArrayOf(1.0, 2.0, 3.0)))
        val sA = scope(role = "a", epoch = 10L)
        MemoryVectorRamCache.put(
            MemoryVectorRamCache.Snapshot(
                sA,
                mapOf("m1" to MemoryVectorRamCache.CachedUnitVector("fp1", u)),
                MemoryVectorRamCache.entryBytes(u.size),
            ),
        )
        assertNotNull(MemoryVectorRamCache.get(sA))
        assertNull(MemoryVectorRamCache.get(scope(role = "a", epoch = 11L)))
        assertNull(MemoryVectorRamCache.get(scope(role = "a", space = "v2:s2", epoch = 10L)))
        assertNull(MemoryVectorRamCache.get(scope(db = "other.db", role = "a", epoch = 10L)))

        val sB = scope(role = "b", epoch = 10L)
        MemoryVectorRamCache.put(
            MemoryVectorRamCache.Snapshot(
                sB,
                mapOf("m2" to MemoryVectorRamCache.CachedUnitVector("fp2", u)),
                MemoryVectorRamCache.entryBytes(u.size),
            ),
        )
        assertNull(MemoryVectorRamCache.get(sA))
        assertNotNull(MemoryVectorRamCache.get(sB))

        MemoryVectorRamCache.invalidateFriend("a")
        assertNotNull(MemoryVectorRamCache.get(sB))
        MemoryVectorRamCache.invalidateFriend("b")
        assertNull(MemoryVectorRamCache.get(sB))
    }

    @Test fun rejectsSnapshotsOverFortyEightMiBCapAndPrunesDeletedEntries() {
        val u = requireNotNull(MemoryVectorRamCache.normalizeToFloat(doubleArrayOf(1.0, 0.0)))
        val s = scope()
        MemoryVectorRamCache.put(
            MemoryVectorRamCache.Snapshot(
                s,
                mapOf("huge" to MemoryVectorRamCache.CachedUnitVector("fp", u)),
                MemoryVectorRamCache.MAX_CACHE_BYTES + 1L,
            ),
        )
        assertNull(MemoryVectorRamCache.get(s))

        val entries = mapOf(
            "keep" to MemoryVectorRamCache.CachedUnitVector("fp1", u),
            "drop" to MemoryVectorRamCache.CachedUnitVector("fp2", u),
        )
        MemoryVectorRamCache.put(
            MemoryVectorRamCache.Snapshot(s, entries, MemoryVectorRamCache.entryBytes(u.size) * 2),
        )
        MemoryVectorRamCache.invalidateEntry("a", "drop")
        val after = requireNotNull(MemoryVectorRamCache.get(s))
        assertEquals(setOf("keep"), after.entries.keys)
        assertEquals(MemoryVectorRamCache.entryBytes(u.size), after.approxBytes)

        MemoryVectorRamCache.invalidateEntry("a", "keep")
        assertNull(MemoryVectorRamCache.get(s))
    }
}
