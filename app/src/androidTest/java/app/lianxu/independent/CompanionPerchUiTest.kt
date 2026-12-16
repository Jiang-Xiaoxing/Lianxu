package app.lianxu.independent

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CompanionPerchUiTest {
    @get:Rule val ui = createComposeRule()

    // Sample the wood between the feet and the tail, in the illustration's coordinates.
    private fun branchY(frame: Bitmap, at: Int): Float {
        val scale = frame.width / 1190f
        val x0 = ((at - 390 - 12) * scale).toInt()
        val x1 = ((at - 390 + 12) * scale).toInt()
        var sum = 0
        var count = 0
        // The ochre wing shares some of the twig's colors. Follow its lower edge from below.
        for (x in x0..x1) for (y in frame.height - 1 downTo frame.height / 2) {
            val c = frame.getPixel(x, y)
            if (abs(Color.red(c) - 168) < 12 && abs(Color.green(c) - 138) < 12 &&
                abs(Color.blue(c) - 83) < 12) {
                sum += y
                count++
                break
            }
        }
        assertTrue("missing branch at x=$at", count > 0)
        return sum.toFloat() / count / scale
    }

    // In the two exposed spans the only paint below the midline is the twig on white paper.
    private fun checkSmoothEdges(frame: Bitmap) {
        val scale = frame.width / 1190f
        var sampled = 0
        var blended = 0
        var coverage = 0f
        for (x in 0 until frame.width) {
            val position = (x + .5f) / scale + 390f
            if (position !in 440f..570f && position !in 935f..1010f) continue
            sampled++
            var edge = false
            for (y in frame.height / 2 until frame.height) {
                val alpha = ((255 - Color.blue(frame.getPixel(x, y))) / (255f - 83f)).coerceIn(0f, 1f)
                if (alpha in 0.1f..0.9f) edge = true
                coverage += alpha
            }
            if (edge) blended++
        }
        assertTrue("edge coverage $blended / $sampled", blended > sampled * .6f)
        assertTrue("stroke width changed", coverage / sampled / scale in 8f..13f)
    }

    @Test fun eachLandingBendsOnlyTheLoadedSideAndThePerchSettles() {
        val moving = ValueAnimator.areAnimatorsEnabled()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val shots = File(context.getExternalFilesDir(null), "perch-shots/$moving")
        check(shots.mkdirs() || shots.isDirectory)
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                Box(Modifier.testTag("perched").background(androidx.compose.ui.graphics.Color.White)) {
                    CompanionBirds()
                }
            }
            ui.mainClock.advanceTimeByFrame()
            val start = ui.mainClock.currentTime
            fun frame(time: Long): Bitmap {
                ui.mainClock.advanceTimeBy(start + time - ui.mainClock.currentTime)
                val bitmap = ui.onNodeWithTag("perched").captureToImage().asAndroidBitmap()
                File(shots, "$time.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                return bitmap
            }
            // Let the renderer upload the artwork before the first pixel-for-pixel comparison.
            frame(64)
            val rest = frame(4608)
            checkSmoothEdges(rest)
            for ((hop, left) in listOf(5000L to true, 8500L to false, 18300L to false, 21300L to true)) {
                val airborne = frame(hop + 144)
                val landed = frame(hop + 384)
                val rebound = frame(hop + 560)
                val settled = frame(hop + 1200)
                checkSmoothEdges(landed)
                if (!moving) {
                    for (sample in listOf(airborne, landed, rebound, settled)) assertTrue(rest.sameAs(sample))
                    continue
                }
                val near = if (left) 724 else 1230
                val far = if (left) 1230 else 724
                fun change(b: Bitmap, x: Int = near) = branchY(b, x) - branchY(rest, x)
                assertTrue("lift $hop", change(airborne) < -3f)
                assertTrue("landing $hop", change(landed) > 6f)
                assertTrue("carried motion $hop", change(landed, far) > 0f)
                assertTrue("strongest at contact $hop", change(landed) > change(landed, far))
                assertTrue("rebound $hop", change(rebound) < 0f)
                assertEquals(0f, change(settled), 1f)
                assertEquals(0f, change(landed, 460), 2f)
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }
}
