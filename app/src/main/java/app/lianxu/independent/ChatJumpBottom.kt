package app.lianxu.independent

/** Where the chat list should rest the first time a conversation page opens. */
internal sealed interface ChatEntryAnchor {
    /** Scroll to this message once. */
    data class Message(val messageId: Long) : ChatEntryAnchor
    /** Pin the newest bubble to the bottom edge. */
    data object Bottom : ChatEntryAnchor
}

/**
 * Pure entry decision, kept out of the composable so the "don't drag me back to old messages"
 * rule can be tested without a device.
 */
internal object ChatEntry {
    /**
     * A tapped notification always wins. Otherwise only an unread proactive message that came
     * **after** the user's own last line is worth anchoring: it is the newest stretch of the
     * conversation. Anything the user already answered is history, so the page stays at the bottom.
     * Among the qualifying rows the earliest one is shown first.
     */
    fun anchor(notificationTarget: Long?, lastSeen: Long?, unreadProactive: List<Long>, newestUserId: Long?): ChatEntryAnchor = when {
        notificationTarget != null -> ChatEntryAnchor.Message(notificationTarget)
        lastSeen != null -> ChatEntryAnchor.Bottom
        else -> unreadProactive.filter { it > (newestUserId ?: Long.MIN_VALUE) }.minOrNull()
            ?.let { ChatEntryAnchor.Message(it) } ?: ChatEntryAnchor.Bottom
    }
}

/** Distance and copy rules for the "back to the bottom" control. */
internal object ChatJumpBottom {
    /** Items between the last visible row and the end that still allow one smooth scroll. */
    const val NEAR_ITEMS = 10
    /** How far above the end a long history teleports before the final smooth scroll. */
    const val TELEPORT_BACKOFF = 8

    fun label(newCount: Int): String = if (newCount <= 1) "新消息" else "$newCount 条新消息"

    /** True when the end is so far away that animating the whole distance would feel sluggish. */
    fun needsTeleport(lastVisibleIndex: Int, lastIndex: Int): Boolean =
        lastIndex - lastVisibleIndex > NEAR_ITEMS

    fun teleportTarget(lastIndex: Int): Int = (lastIndex - TELEPORT_BACKOFF).coerceAtLeast(0)

    /**
     * Pixels still hidden below the viewport. Zero means the newest bubble is flush with the
     * bottom edge, so a one-pixel offset change never flashes the control.
     */
    fun distanceFromBottom(lastVisibleIndex: Int, lastIndex: Int, lastVisibleEnd: Float, viewportEnd: Float): Float {
        if (lastVisibleIndex < lastIndex) return Float.MAX_VALUE
        return (lastVisibleEnd - viewportEnd).coerceAtLeast(0f)
    }

    fun visible(distance: Float, thresholdPx: Float): Boolean = distance > thresholdPx
}
