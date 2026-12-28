package app.lianxu.independent

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInlineTextTest {
    private val ink = Color(0xFF2B241E)

    private fun boldRanges(result: AnnotatedString): List<Pair<String, Color>> =
        result.spanStyles
            .filter { it.item.fontWeight == FontWeight.Bold }
            .map { result.text.substring(it.start, it.end) to it.item.color }

    private fun strikeRanges(result: AnnotatedString): List<Pair<String, Color>> =
        result.spanStyles
            .filter { it.item.textDecoration == TextDecoration.LineThrough }
            .map { result.text.substring(it.start, it.end) to it.item.color }

    @Test fun boldKeepsBaseColorWithoutRecoloring() {
        val out = formatChatInlineText("记住 **晚饭一起吃** 呀", ink)
        assertEquals("记住 晚饭一起吃 呀", out.text)
        assertEquals(listOf("晚饭一起吃" to Color.Unspecified), boldRanges(out))
        assertTrue(strikeRanges(out).isEmpty())
    }

    @Test fun strikeUsesMutedSixtyTwoPercentBaseColor() {
        val out = formatChatInlineText("我 ~~刚才忘说了~~ 现在补上", ink)
        assertEquals("我 刚才忘说了 现在补上", out.text)
        assertTrue(boldRanges(out).isEmpty())
        assertEquals(listOf("刚才忘说了" to ink.copy(alpha = 0.62f)), strikeRanges(out))
    }

    @Test fun mixedBoldAndStrikeInSameSentence() {
        val out = formatChatInlineText("**今天**其实~~有点累~~但还是**开心**", ink)
        assertEquals("今天其实有点累但还是开心", out.text)
        assertEquals(listOf("今天" to Color.Unspecified, "开心" to Color.Unspecified), boldRanges(out))
        assertEquals(listOf("有点累" to ink.copy(alpha = 0.62f)), strikeRanges(out))
    }

    @Test fun singleLevelNestingBothOrdersReceiveBothStyles() {
        val strikeOuter = formatChatInlineText("~~**又粗又删**~~", ink)
        assertEquals("又粗又删", strikeOuter.text)
        assertEquals(listOf("又粗又删" to Color.Unspecified), boldRanges(strikeOuter))
        assertEquals(listOf("又粗又删" to ink.copy(alpha = 0.62f)), strikeRanges(strikeOuter))

        val boldOuter = formatChatInlineText("**~~又粗又删~~**", ink)
        assertEquals("又粗又删", boldOuter.text)
        assertEquals(listOf("又粗又删" to Color.Unspecified), boldRanges(boldOuter))
        assertEquals(listOf("又粗又删" to ink.copy(alpha = 0.62f)), strikeRanges(boldOuter))
    }

    @Test fun singleAsteriskAndSingleTildeArePreservedVerbatim() {
        for (sample in listOf("2*3=6", "(*^_^*)", "10~15 分钟", "好呀~")) {
            val out = formatChatInlineText(sample, ink)
            assertEquals(sample, out.text)
            assertTrue(out.spanStyles.isEmpty())
        }
    }

    @Test fun doesNotMatchAcrossNewline() {
        val out = formatChatInlineText("**第一行\n第二行**\n~~上行\n下行~~", ink)
        assertEquals("**第一行\n第二行**\n~~上行\n下行~~", out.text)
        assertTrue(out.spanStyles.isEmpty())
    }

    @Test fun unclosedMarkersStayVerbatimWithoutCrash() {
        for (sample in listOf("**半截加粗", "~~半截删除", "说到一半 **重点")) {
            val out = formatChatInlineText(sample, ink)
            assertEquals(sample, out.text)
            assertTrue(out.spanStyles.isEmpty())
        }
        val trailingValid = formatChatInlineText("**未闭合 **已闭合**", ink)
        assertEquals("**未闭合 已闭合", trailingValid.text)
        assertEquals(listOf("已闭合" to Color.Unspecified), boldRanges(trailingValid))
    }

    @Test fun whitespaceBoundariesAndEmptyMarkersDoNotMatch() {
        for (sample in listOf("a ** b ** c", "**  **", "~~ ~~", "****", "~~~~", "** 空格开头**", "**空格结尾 **")) {
            val out = formatChatInlineText(sample, ink)
            assertEquals(sample, out.text)
            assertTrue("unexpected spans for '$sample': ${out.spanStyles}", out.spanStyles.isEmpty())
        }
    }

    @Test fun fastPathAndAdjacentMarkersAndCrossedMarkersStaySafe() {
        val plain = formatChatInlineText("今天天气真好", ink)
        assertEquals("今天天气真好", plain.text)
        assertTrue(plain.spanStyles.isEmpty())

        val adjacent = formatChatInlineText("**甲****乙**", ink)
        assertEquals("甲乙", adjacent.text)
        assertEquals(listOf("甲" to Color.Unspecified, "乙" to Color.Unspecified), boldRanges(adjacent))

        val crossed = formatChatInlineText("**甲 ~~乙** 丙~~", ink)
        assertEquals("甲 ~~乙 丙~~", crossed.text)
        assertEquals(listOf("甲 ~~乙" to Color.Unspecified), boldRanges(crossed))
        assertTrue(strikeRanges(crossed).isEmpty())
    }
}
