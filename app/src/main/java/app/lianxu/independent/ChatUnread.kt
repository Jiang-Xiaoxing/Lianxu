package app.lianxu.independent

internal object ChatUnread {
    const val KEY_PREFIX = "chat-read-watermark:"

    fun settled(messages: List<Message>, pending: Set<Long>) =
        messages.filter { !it.mine && it.text != "【已撤回】" && it.id !in pending }

    fun initial(messages: List<Message>, unreadReceipts: Set<Long>): Long {
        val earliest = messages.filter { it.id in unreadReceipts }.minOfOrNull { it.id }
        return earliest?.let { (it - 1).coerceAtLeast(0) } ?: latest(messages)
    }

    fun latest(messages: List<Message>) = messages.maxOfOrNull { it.id } ?: 0L
    fun count(messages: List<Message>, watermark: Long) = messages.count { it.id > watermark }
}
