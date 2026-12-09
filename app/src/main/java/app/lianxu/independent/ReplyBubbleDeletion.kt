package app.lianxu.independent

internal data class ReplyBubbleEdit(val body: String, val layout: String?, val stickerPosition: Int?)

/** Null means the tapped bubble is the whole message. Indices follow the layout used by the chat. */
internal fun removeReplyBubble(message: Message, hasTurn: Boolean, layout: String?, index: Int, kind: String): ReplyBubbleEdit? {
    if (message.mine) return null
    val ordered = if (hasTurn) OrderedChatReply.forMessage(message,layout) else null
    if (ordered != null) {
        if (ordered.size <= 1) return null
        val part = ordered.getOrNull(index)
        rejectUnless(part!=null && part.sticker==(kind=="sticker") && (kind!="voice" || part.voice),"SOURCE_CHANGED")
        val remaining = ordered.mapIndexedNotNull { position,value ->
            when {
                position==index -> null
                value.voice && value.audioOrigin==null -> value.copy(audioOrigin=OrderedChatReply.audioOrigin(message.text,position))
                else -> value
            }
        }
        return ReplyBubbleEdit(OrderedChatReply.body(remaining),OrderedChatReply.encode(remaining),
            remaining.indexOfFirst { it.sticker }.takeIf { it>=0 })
    }
    // A legacy voice file represents the entire reply, even if its transcript has blank lines.
    if(kind=="voice") return null
    val parts = ChatBubbleSegments.forMessage(message.text,false)
    if(parts.size+(if(message.sticker==null)0 else 1)<=1) return null
    return if(kind=="sticker") {
        rejectUnless(message.sticker!=null,"SOURCE_CHANGED")
        ReplyBubbleEdit(message.text,null,null)
    } else {
        rejectUnless(kind=="text" && index in parts.indices,"SOURCE_CHANGED")
        ReplyBubbleEdit(parts.filterIndexed { position,_ -> position!=index }.joinToString("\n\n"),null,
            message.sticker?.let { message.stickerPosition })
    }
}
