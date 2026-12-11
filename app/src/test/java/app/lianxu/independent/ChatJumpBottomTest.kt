package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

/** Entry anchoring and the bottom-jump control decide without Compose, so a plain JVM test covers them. */
class ChatJumpBottomTest {
    @Test fun tappedNotificationAlwaysWinsOverEveryOtherRule(){
        assertEquals(ChatEntryAnchor.Message(9L), ChatEntry.anchor(9L, null, listOf(5L), 7L))
        assertEquals(ChatEntryAnchor.Message(9L), ChatEntry.anchor(9L, 100L, emptyList(), 120L))
    }

    @Test fun onlyTheFirstOpenConsidersAnUnreadProactiveMessage(){
        assertEquals(ChatEntryAnchor.Message(5L), ChatEntry.anchor(null, null, listOf(5L), 3L))
        assertEquals(ChatEntryAnchor.Message(5L), ChatEntry.anchor(null, null, listOf(5L), null))
        // Re-entering the same page (lastSeen set) must never drag the user back up.
        assertEquals(ChatEntryAnchor.Bottom, ChatEntry.anchor(null, 40L, listOf(5L), 3L))
    }

    @Test fun unreadThatTheUserAlreadyAnsweredIsHistoryNotAnAnchor(){
        assertEquals(ChatEntryAnchor.Bottom, ChatEntry.anchor(null, null, listOf(5L), 6L))
        assertEquals(ChatEntryAnchor.Bottom, ChatEntry.anchor(null, null, listOf(5L), 500L))
        assertEquals(ChatEntryAnchor.Bottom, ChatEntry.anchor(null, null, emptyList(), 6L))
        assertEquals(ChatEntryAnchor.Bottom, ChatEntry.anchor(null, null, emptyList(), null))
    }

    /** Old unread A -> user reply -> new unread B/C: jump to B, never back to A. */
    @Test fun onlyUnreadRowsAfterTheUsersLastLineAreAnchorCandidates(){
        assertEquals(ChatEntryAnchor.Message(7L), ChatEntry.anchor(null, null, listOf(1L, 7L, 9L), 5L))
        assertEquals(ChatEntryAnchor.Message(12L), ChatEntry.anchor(null, null, listOf(12L), 5L))
        assertEquals(ChatEntryAnchor.Bottom, ChatEntry.anchor(null, null, listOf(1L, 2L), 5L))
    }

    @Test fun capsuleCopyStaysShort(){
        assertEquals("\u65b0\u6d88\u606f", ChatJumpBottom.label(0))
        assertEquals("\u65b0\u6d88\u606f", ChatJumpBottom.label(1))
        assertEquals("2 \u6761\u65b0\u6d88\u606f", ChatJumpBottom.label(2))
        assertEquals("12 \u6761\u65b0\u6d88\u606f", ChatJumpBottom.label(12))
    }

    @Test fun farEndTeleportsNearTheTailBeforeTheFinalSmoothScroll(){
        assertFalse(ChatJumpBottom.needsTeleport(40, 50))
        assertTrue(ChatJumpBottom.needsTeleport(39, 50))
        assertEquals(42, ChatJumpBottom.teleportTarget(50))
        assertEquals(0, ChatJumpBottom.teleportTarget(5))
        assertEquals(0, ChatJumpBottom.teleportTarget(0))
    }

    @Test fun distanceOnlyCountsWhatIsStillHiddenBelow(){
        // An earlier row is visible, so the end is far away.
        assertEquals(Float.MAX_VALUE, ChatJumpBottom.distanceFromBottom(3, 9, 900f, 1000f), 0f)
        // The last row ends past the viewport bottom: that remainder is the distance.
        assertEquals(120f, ChatJumpBottom.distanceFromBottom(9, 9, 1120f, 1000f), 0f)
        // Flush with the bottom edge: nothing hidden, so the control stays hidden.
        assertEquals(0f, ChatJumpBottom.distanceFromBottom(9, 9, 980f, 1000f), 0f)
    }

    @Test fun tinyFractionalOffsetsDoNotFlashTheControl(){
        assertFalse(ChatJumpBottom.visible(0f, 24f))
        assertFalse(ChatJumpBottom.visible(24f, 24f))
        assertTrue(ChatJumpBottom.visible(25f, 24f))
    }
}
