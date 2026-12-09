package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class ReplyBubbleDeletionTest {
    private val sticker = StickerSnapshot("hash", "test", "manual")
    private val stickerPart = ReplyPart("", false, true)
    private fun message(body: String, stickerPosition: Int? = null) =
        Message(2, "role", body, false, 1, sticker = stickerPosition?.let { sticker }, stickerPosition = stickerPosition ?: 0)

    @Test fun plainDeletionUsesVisibleSegmentsAndLeavesTheLastForWholeMessageDeletion() {
        val reply = message("first\n\n```\na\n\nb\n```\n\nlast")
        assertEquals(ReplyBubbleEdit("```\na\n\nb\n```\n\nlast", null, null), removeReplyBubble(reply, true, null, 0, "text"))
        assertNull(removeReplyBubble(message("last"), true, null, 0, "text"))
        assertNull(removeReplyBubble(reply.copy(mine = true), true, null, 0, "text"))
        assertEquals("SOURCE_CHANGED", (runCatching { removeReplyBubble(reply, true, null, 3, "text") }
            .exceptionOrNull() as? ProcessingRejected)?.code)
    }

    @Test fun standaloneTextAndStickerKeepTheUntappedBubble() {
        val reply = message("text", 0)
        assertEquals(ReplyBubbleEdit("text", null, null), removeReplyBubble(reply, false, null, 0, "sticker"))
        assertEquals(ReplyBubbleEdit("", null, 0), removeReplyBubble(reply, false, null, 0, "text"))
        assertNull(removeReplyBubble(message("", 0), false, null, 0, "sticker"))
    }

    @Test fun orderedStickerShiftsAndDeletingTheStickerKeepsExactTextBoundaries() {
        val first = ReplyPart("first\n\nline", false)
        val last = ReplyPart("last", false)
        val parts = listOf(first, stickerPart, last)
        val reply = message(OrderedChatReply.body(parts), 1)
        val layout = OrderedChatReply.encode(parts)
        val textEdit = requireNotNull(removeReplyBubble(reply, true, layout, 0, "text"))
        assertEquals(0, textEdit.stickerPosition)
        assertEquals(listOf(stickerPart, last), OrderedChatReply.decode(textEdit.body, textEdit.layout))
        val stickerEdit = requireNotNull(removeReplyBubble(reply, true, layout, 1, "sticker"))
        assertNull(stickerEdit.stickerPosition)
        assertEquals(listOf(first, last), OrderedChatReply.decode(stickerEdit.body, stickerEdit.layout))
    }

    @Test fun survivingVoiceKeepsItsCacheKeyAfterTwoShifts() {
        val turn = ChatTurn("turn", "role", 1, 2, TurnState.COMPLETED, 1, "test", null)
        val parts = listOf(ReplyPart("first", false), ReplyPart("voice one", true), ReplyPart("voice two", true))
        val body = OrderedChatReply.body(parts)
        val first = requireNotNull(removeReplyBubble(message(body), true, OrderedChatReply.encode(parts), 0, "text"))
        val second = requireNotNull(removeReplyBubble(message(first.body), true, first.layout, 0, "voice"))
        val survivor = requireNotNull(OrderedChatReply.decode(second.body, second.layout)).single()
        assertEquals("voice two", survivor.text)
        assertEquals(OrderedChatReply.audioKey(turn, body, 2), OrderedChatReply.audioKey(turn, second.body, 0, survivor))
        assertNull(removeReplyBubble(message(second.body), true, second.layout, 0, "voice"))
    }
}
