package app.lianxu.independent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

class MemoryStarMap3DTest {
    @Test fun quaternionFullTwoTurnsStaysUnitLengthWithZeroNaNAndNoGimbalLock() {
        var q = INITIAL_STAR_ORIENT
        val step = (2.0 * PI / 60.0).toFloat()
        // Rotate 720 degrees in pitch and 720 degrees in yaw continuously across poles.
        repeat(120) {
            q = applyTrackballDelta(q, 0f, step)
            val norm = sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z)
            assertTrue("non-finite quaternion $q", norm.isFinite())
            assertTrue("quaternion drifted from unit norm: $norm", abs(norm - 1f) < 1e-4f)
        }
        repeat(120) {
            q = applyTrackballDelta(q, step, step * 0.37f)
            val norm = sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z)
            assertTrue(norm.isFinite())
            assertTrue(abs(norm - 1f) < 1e-4f)
        }
        val rotated = qRotateVec(q, StarVec3(1f, 0f, 0f))
        val vecLen = sqrt(rotated.x * rotated.x + rotated.y * rotated.y + rotated.z * rotated.z)
        assertTrue(vecLen.isFinite() && abs(vecLen - 1f) < 1e-4f)
    }

    @Test fun easeAndSpeedInOutQuartMatchAnalyticalCurve() {
        var prev = -1f
        for (i in 0..100) {
            val t = i / 100f
            val e = easeInOutQuart(t)
            assertTrue("easeInOutQuart must be monotonic at t=$t ($prev -> $e)", e >= prev - 1e-6f)
            prev = e
            val sym = easeInOutQuart(1f - t)
            assertTrue("easeInOutQuart must be symmetric around 0.5 at t=$t", abs((e + sym) - 1f) < 1e-4f)
        }
        assertEquals(0f, easeInOutQuart(0f), 1e-5f)
        assertEquals(0.5f, easeInOutQuart(0.5f), 1e-5f)
        assertEquals(1f, easeInOutQuart(1f), 1e-5f)

        assertEquals(0f, speedInOutQuart(0f), 1e-5f)
        assertEquals(1f, speedInOutQuart(0.5f), 1e-5f)
        assertEquals(0f, speedInOutQuart(1f), 1e-5f)
        assertTrue(speedInOutQuart(0.25f) < speedInOutQuart(0.5f))
        assertTrue(speedInOutQuart(0.75f) < speedInOutQuart(0.5f))
    }

    @Test fun selectBackgroundGalaxiesUsesRealPagesExcludesActiveAndDeduplicatesBridge() {
        val pages = (0 until 15).map { idx -> StarMapPage(idx, "星域 $idx", emptyList()) }
        val idle = selectBackgroundGalaxies(pages, anchorPage = 2, excludedPages = setOf(2), bridgedPageIndex = 3)
        assertTrue(idle.size <= MAX_BACKGROUND_GALAXIES)
        val ids = idle.map { it.pageIndex }
        assertEquals("no duplicate galaxy slots", ids.distinct().size, ids.size)
        assertFalse("anchor page must be excluded", 2 in ids)
        assertTrue("all indices must be real pages", ids.all { it in pages.indices })
        assertEquals("bridged neighbor should appear once and be marked bridged", 1, idle.count { it.pageIndex == 3 && it.isBridged && it.isNeighbor })
        assertTrue("previous neighbor should be included", idle.any { it.pageIndex == 1 && it.isNeighbor })

        val flying = selectBackgroundGalaxies(pages, anchorPage = 2, excludedPages = setOf(2, 7), bridgedPageIndex = null)
        val flyIds = flying.map { it.pageIndex }
        assertFalse(2 in flyIds)
        assertFalse(7 in flyIds)
        assertEquals(flyIds.distinct().size, flyIds.size)
    }

    @Test fun starSpherePositionClampsRadiusAndProjectsValidly() {
        val corner = starSpherePosition(StarMapStar("s1", 0.99f, 0.99f, emptyList(), z = 1f))
        val len = sqrt(corner.x * corner.x + corner.y * corner.y + corner.z * corner.z)
        assertTrue("corner star should stay within sphere radius 0.96: $len", len <= 0.961f)
        val proj = projectSphere3D(corner.x, corner.y, corner.z, 360f, 918f, 882f, 540f, 700f)
        assertTrue(proj != null && proj.sx.isFinite() && proj.sy.isFinite() && proj.scale > 0f)
    }

    @Test fun trackballDeltaMovesFrontHemisphereWithFingerDirection() {
        val front = StarVec3(0f, 0f, -1f)
        val right = qRotateVec(applyTrackballDelta(IDENTITY_STAR_QUAT, 0.2f, 0f), front)
        assertTrue("right drag must move front hemisphere right (+x): $right", right.x > 0.1f)
        val down = qRotateVec(applyTrackballDelta(IDENTITY_STAR_QUAT, 0f, 0.2f), front)
        assertTrue("down drag must move front hemisphere down (+y): $down", down.y > 0.1f)
    }

    @Test fun flightSkyOrientationMovesFrontSkyOppositeFlightDirection() {
        val front = StarVec3(0f, 0f, -1f)
        val flyRight = qRotateVec(flightSkyOrientation(IDENTITY_STAR_QUAT, 1f, 0f, 1f), front)
        assertTrue("flying right must shift front sky left (-x): $flyRight", flyRight.x < -0.1f)
        val flyUpRight = qRotateVec(flightSkyOrientation(IDENTITY_STAR_QUAT, 0.707f, -0.707f, 1f), front)
        assertTrue(
            "flying up-right must shift front sky down-left (-x, +y): $flyUpRight",
            flyUpRight.x < -0.1f && flyUpRight.y > 0.1f,
        )
    }
}
