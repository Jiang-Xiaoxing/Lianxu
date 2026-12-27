package app.lianxu.independent

import androidx.compose.ui.graphics.Color
import org.junit.Assert.*
import org.junit.Test

class ChatProtectedMemoryDiffTest {
    private val bg = Color(0xFFFBF0DC)
    private val ink = Color(0xFF3B2D1E)

    @Test fun highlightsOnlyChangedMiddleSpan() {
        val result = buildProposedDiffAnnotated(
            original = "睡前喜欢喝热红茶，加一点蜂蜜。",
            proposed = "睡前喜欢喝温乌龙茶，加一点蜂蜜。",
            highlightBg = bg,
            highlightInk = ink,
        )
        assertEquals("睡前喜欢喝温乌龙茶，加一点蜂蜜。", result.text)
        assertEquals(1, result.spanStyles.size)
        val span = result.spanStyles.single()
        assertEquals("温乌龙", result.text.substring(span.start, span.end))
        assertEquals(bg, span.item.background)
        assertEquals(ink, span.item.color)
    }

    @Test fun highlightsPureAppendAndPrefixReplacement() {
        val appended = buildProposedDiffAnnotated("早起喝温水", "早起喝温水，再散步", bg, ink)
        assertEquals(1, appended.spanStyles.size)
        assertEquals("，再散步", appended.text.substring(appended.spanStyles.single().start, appended.spanStyles.single().end))

        val prefixed = buildProposedDiffAnnotated("每天跑步半小时", "周末跑步半小时", bg, ink)
        assertEquals(1, prefixed.spanStyles.size)
        assertEquals("周末", prefixed.text.substring(prefixed.spanStyles.single().start, prefixed.spanStyles.single().end))
    }

    @Test fun leavesCompleteRewritePureDeletionAndIdenticalTextUnhighlighted() {
        assertTrue(buildProposedDiffAnnotated("喜欢红茶", "改喝咖啡", bg, ink).spanStyles.isEmpty())
        assertTrue(buildProposedDiffAnnotated("睡前喝热牛奶加蜂蜜", "睡前喝热牛奶", bg, ink).spanStyles.isEmpty())
        assertTrue(buildProposedDiffAnnotated("完全一样", "完全一样", bg, ink).spanStyles.isEmpty())
        assertTrue(buildProposedDiffAnnotated("", "新内容", bg, ink).spanStyles.isEmpty())
        assertTrue(buildProposedDiffAnnotated("旧内容", "", bg, ink).spanStyles.isEmpty())
    }

    @Test fun handlesEmojiSurrogatePairsWithoutSplittingCodePoints() {
        val middle = buildProposedDiffAnnotated("我喜欢😊茶", "我喜欢😂茶", bg, ink)
        assertEquals(1, middle.spanStyles.size)
        val span = middle.spanStyles.single()
        assertEquals("😂", middle.text.substring(span.start, span.end))

        val leading = buildProposedDiffAnnotated("😊A", "😢A", bg, ink)
        assertEquals(1, leading.spanStyles.size)
        val leadSpan = leading.spanStyles.single()
        assertEquals("😢", leading.text.substring(leadSpan.start, leadSpan.end))

        val sharedEmoji = buildProposedDiffAnnotated("😊红茶", "😊绿茶", bg, ink)
        assertEquals(1, sharedEmoji.spanStyles.size)
        val sharedSpan = sharedEmoji.spanStyles.single()
        assertEquals("绿", sharedEmoji.text.substring(sharedSpan.start, sharedSpan.end))
    }
}
