package app.lianxu.independent

import androidx.activity.ComponentActivity
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test

class MemoryRulesMotionTest {
    @get:Rule(order=0) val fixture = MockChatFixture()
    @get:Rule(order=1) val ui = createAndroidComposeRule<ComponentActivity>(
        effectContext = object : MotionDurationScale { override val scaleFactor = 1f })

    @Test fun fixedBarPassesThroughIntermediateWidthOnPresetChange() {
        val vm = ViewModelProvider(ui.activity)[AppState::class.java]
        ui.setContent { LianxuTheme { MemoryRulesScreen(vm) } }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("rules-fixed-track").fetchSemanticsNodes().isNotEmpty() }
        val track = ui.onNodeWithTag("rules-fixed-track")
        fun filledWidth(): Int {
            val b = track.captureToImage().asAndroidBitmap()
            val y = b.height / 2
            val color = b.getPixel(b.width / 4, y)
            return (0 until b.width).count { x -> b.getPixel(x, y) == color }
        }
        val before = filledWidth()
        ui.mainClock.autoAdvance = false
        try {
            ui.onNodeWithTag("rules-preset-40-20").performClick()
            var middle = before
            ui.waitUntil(5000) {
                ui.mainClock.advanceTimeByFrame()
                middle = filledWidth()
                middle < before
            }
            ui.mainClock.advanceTimeBy(320)
            val after = filledWidth()
            assertTrue("进度条应平滑从 75% 经过中间宽度到 50%", after < middle && middle < before)
        } finally { ui.mainClock.autoAdvance = true }
    }

    @Test fun hotConversationMovesTogetherAndPauses() {
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent { LianxuTheme { AdaptiveWindowDemo() } }
            val track = ui.onNodeWithTag("rules-window-track")
            fun centerLine(): List<Int> {
                val image = track.captureToImage().asAndroidBitmap()
                return List(image.width) { x -> image.getPixel(x, image.height / 2) }
            }
            ui.mainClock.advanceTimeBy(1100)
            val full = centerLine()
            val paper = full[full.size * 9 / 10]
            assertNotEquals(paper, full[full.size * 72 / 100])
            ui.mainClock.advanceTimeBy(2600)
            val compact = centerLine()
            assertEquals(paper, compact[compact.size * 72 / 100])
            // Compare all three block colours at their translated positions.
            for (x in listOf(34, 55, 73)) {
                val displacement = ((full.size - with(ui.density) { 18.dp.toPx() }) * .22f).toInt()
                val before = full.size * x / 100
                assertEquals(full[before], compact[before - displacement])
            }
            ui.mainClock.advanceTimeBy(400)
            assertEquals(compact, centerLine())
        } finally { ui.mainClock.autoAdvance = true }
    }
}
