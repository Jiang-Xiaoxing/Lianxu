package app.lianxu.independent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingDisplayTest {
    @Test fun keysLabelsAndDefaultMatchProductContract() {
        assertEquals("expand", ThinkingDisplay.EXPAND.key)
        assertEquals("collapsed", ThinkingDisplay.COLLAPSED.key)
        assertEquals("hidden", ThinkingDisplay.HIDDEN.key)
        assertEquals("思考时展开", ThinkingDisplay.EXPAND.label)
        assertEquals("始终收起", ThinkingDisplay.COLLAPSED.label)
        assertEquals("隐藏", ThinkingDisplay.HIDDEN.label)
        assertEquals("thinking-display", ThinkingDisplay.KEY)
        assertEquals(ThinkingDisplay.EXPAND, ThinkingDisplay.DEFAULT)
        assertEquals(ThinkingDisplay.EXPAND, ThinkingDisplay.from(null))
        assertEquals(ThinkingDisplay.EXPAND, ThinkingDisplay.from(""))
        assertEquals(ThinkingDisplay.COLLAPSED, ThinkingDisplay.parse("collapsed"))
        assertNull(ThinkingDisplay.parse("invalid"))
        assertEquals(ThinkingDisplay.EXPAND, ThinkingDisplay.from("invalid"))
    }

    @Test fun chatThinkingInitialStateFollowsThreeModes() {
        assertTrue(chatThinkingInitiallyExpanded(ThinkingDisplay.EXPAND, inProgress = true, defaultExpanded = false))
        assertTrue(chatThinkingInitiallyExpanded(ThinkingDisplay.EXPAND, inProgress = false, defaultExpanded = true))
        assertFalse(chatThinkingInitiallyExpanded(ThinkingDisplay.EXPAND, inProgress = false, defaultExpanded = false))
        assertFalse(chatThinkingInitiallyExpanded(ThinkingDisplay.COLLAPSED, inProgress = true, defaultExpanded = true))
        assertFalse(chatThinkingInitiallyExpanded(ThinkingDisplay.HIDDEN, inProgress = true, defaultExpanded = true))
    }

    @Test fun hiddenThinkingDropsTextOnlyAndAlwaysKeepsToolReceipts() {
        val tool = ChatToolActivity("tool-1", 1, "让我想一想", "success")
        val parts = listOf(ChatThinkingPart.Text("先想一段"), ChatThinkingPart.Tool(tool), ChatThinkingPart.Text("再想一段"))
        val visible = chatThinkingVisibleParts(parts, ThinkingDisplay.HIDDEN)
        assertEquals(1, visible.size)
        assertTrue(visible.single() is ChatThinkingPart.Tool)
        assertEquals("tool-1", (visible.single() as ChatThinkingPart.Tool).item.id)
        assertEquals(3, chatThinkingVisibleParts(parts, ThinkingDisplay.COLLAPSED).size)
        assertEquals(3, chatThinkingVisibleParts(parts, ThinkingDisplay.EXPAND).size)
    }
}
