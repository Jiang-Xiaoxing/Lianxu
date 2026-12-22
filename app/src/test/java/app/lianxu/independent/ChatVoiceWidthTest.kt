package app.lianxu.independent

import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class ChatVoiceWidthTest {
    @Test fun approvedWidthsUseEachClipsTotalMilliseconds() {
        val times = listOf(2000L, 8000L, 20000L, 2000L)
        assertEquals(listOf(68.dp, 90.8.dp, 122.dp, 68.dp), times.map { voiceBubbleWidth(it, 320.dp) })
        assertEquals(69.9.dp, voiceBubbleWidth(2500, 320.dp))
        assertEquals(106.dp, voiceBubbleWidth(12000, 320.dp))
        assertEquals(142.dp, voiceBubbleWidth(30000, 320.dp))
        assertEquals(142.dp, voiceBubbleWidth(60000, 320.dp))
    }

    @Test fun unknownShortAndVeryLongAreBounded() {
        for (duration in listOf(null, -1L, 0L, 1L, 750L, 1999L)) {
            assertEquals(68.dp, voiceBubbleWidth(duration, 320.dp))
        }
        assertEquals(142.dp, voiceBubbleWidth(Long.MAX_VALUE, 320.dp))
        val samples = (0L..30000L step 100).map { voiceBubbleWidth(it, 320.dp).value }
        assertTrue(samples.zipWithNext().all { (left, right) -> right >= left && right - left <= 0.381f })
    }

    @Test fun narrowParentsRetainRoomAndLargeLabelsFitWherePossible() {
        assertEquals(122.dp, voiceBubbleWidth(20000, 150.dp))
        assertEquals(108.dp, voiceBubbleWidth(60000, 120.dp))
        assertEquals(68.dp, voiceBubbleWidth(2000, 90.dp))
        assertEquals(68.dp, voiceBubbleWidth(null, 70.dp))
        assertEquals(0.dp, voiceBubbleWidth(20000, 0.dp))
        assertEquals(92.dp, voiceBubbleWidth(2000, 320.dp, 40.dp))
        assertEquals(132.dp, voiceBubbleWidth(20000, 150.dp, 80.dp))
    }
}
