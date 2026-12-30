package app.lianxu.independent

/** Pure local keyword/constant WorldBook matcher with an independent token cap. */
internal object WorldBookEngine {
    const val MAX_WORLD_BOOK_TOKENS = 2_000
    const val HEADER = "[世界书设定，仅作背景参考]"
    private const val RECENT_MESSAGES_SCAN = 4

    data class Selection(
        val entries: List<WorldBookEntry>,
        val text: String,
        val tokens: Int,
    )

    fun scanCorpus(currentInput: String, recentMessages: List<Message>): String {
        val recentTexts = recentMessages
            .asSequence()
            .filter { it.text.isNotBlank() }
            .toList()
            .takeLast(RECENT_MESSAGES_SCAN)
            .map { it.text }
        return (recentTexts + currentInput).joinToString("\n").lowercase()
    }

    fun matches(entry: WorldBookEntry, haystackLower: String): Boolean {
        if (!entry.enabled) return false
        if (entry.constant) return true
        val primary = entry.keys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (primary.isEmpty()) return false
        if (primary.none { it in haystackLower }) return false
        if (entry.selective) {
            val secondary = entry.secondaryKeys.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            if (secondary.isNotEmpty() && secondary.none { it in haystackLower }) return false
        }
        return true
    }

    /**
     * Selects matching entries in linked-book order (constant first, then entry.order, then original index).
     * Never mutates stored books and never deduplicates distinct entries sharing identical content.
     */
    fun select(
        books: List<WorldBook>,
        currentInput: String,
        recentMessages: List<Message>,
        friendName: String,
        persona: UserPersona,
        budgetTokens: Int = MAX_WORLD_BOOK_TOKENS,
    ): Selection {
        val limit = minOf(MAX_WORLD_BOOK_TOKENS, budgetTokens).coerceAtLeast(0)
        if (books.isEmpty() || limit <= 0) return Selection(emptyList(), "", 0)
        val headerCost = ConservativeTokens.tokens(HEADER) + 8
        if (headerCost >= limit) return Selection(emptyList(), "", 0)

        val haystack = scanCorpus(currentInput, recentMessages)
        val candidates = mutableListOf<Triple<Int, Int, WorldBookEntry>>()
        books.forEachIndexed { bookIdx, book ->
            if (!book.enabled) return@forEachIndexed
            book.entries.withIndex()
                .filter { (_, entry) -> entry.content.isNotBlank() && matches(entry, haystack) }
                .sortedWith(compareBy({ if (it.value.constant) 0 else 1 }, { it.value.order }, { it.index }))
                .forEach { (entryIdx, entry) -> candidates += Triple(bookIdx, entryIdx, entry) }
        }
        if (candidates.isEmpty()) return Selection(emptyList(), "", 0)

        val picked = mutableListOf<WorldBookEntry>()
        val body = StringBuilder(HEADER)
        var used = headerCost
        for ((_, _, entry) in candidates) {
            val expanded = UserPersona.expand(entry.content, friendName, persona)
            val block = buildString {
                if (entry.title.isNotBlank()) append("【").append(entry.title.trim()).append("】\n")
                append(expanded)
            }
            val cost = ConservativeTokens.tokens(block) + 4
            if (used + cost <= limit) {
                body.append("\n\n").append(block)
                used += cost
                picked += entry
            }
        }
        if (picked.isEmpty()) return Selection(emptyList(), "", 0)
        val fullText = body.toString()
        val finalTokens = ConservativeTokens.tokens(fullText) + 8
        return if (finalTokens <= limit) Selection(picked, fullText, finalTokens) else Selection(emptyList(), "", 0)
    }

    /** Inserts at most one dynamic WorldBook system block after head; never throws or blocks chat. */
    fun fitIntoRequest(
        request: TextChatRequest,
        books: List<WorldBook>,
        currentInput: String,
        recentMessages: List<Message>,
        friendName: String,
        persona: UserPersona,
        capacity: Int,
        outputLimit: Int,
        toolReserve: Int = 0,
        adaptive: Boolean = false,
    ): TextChatRequest {
        if (books.isEmpty()) return request
        val inputLimit = if (adaptive) AdaptiveContext.inputLimit(capacity, outputLimit, toolReserve)
        else (capacity - outputLimit - toolReserve).coerceAtLeast(0)
        val currentCost = request.messages.sumOf { ConservativeTokens.tokens(it.content) + 8 }
        val remaining = (inputLimit - currentCost - 16).coerceAtLeast(0)
        if (remaining <= 0) return request
        val picked = select(books, currentInput, recentMessages, friendName, persona, remaining)
        if (picked.text.isBlank()) return request
        return apply(request, picked.text)
    }

    fun apply(request: TextChatRequest, text: String): TextChatRequest {
        if (text.isBlank()) return request
        val messages = request.messages.toMutableList()
        val clean = messages.filterNot { it.worldBook }.toMutableList()
        val insertAt = CompanionPrompt.postHistoryWorldBookInsertIndex(clean)
        clean.add(insertAt, WireMessage("system", text, turnContext = true, worldBook = true))
        return request.copy(messages = clean)
    }

    fun strip(request: TextChatRequest): TextChatRequest {
        if (request.messages.none { it.worldBook }) return request
        return request.copy(messages = request.messages.filterNot { it.worldBook })
    }
}
