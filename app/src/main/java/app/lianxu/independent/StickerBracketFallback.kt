package app.lianxu.independent

/**
 * Post-processes exact standalone `[label]` / `［label］` lines that match the current sticker offer,
 * and strips exact legacy `[历史记录]` sticker template lines for the active character outside code fences.
 * Never alters prompts, tool schemas, unknown bracket text, inline brackets, or fenced code blocks.
 */
internal object StickerBracketFallback {
    private const val LEGACY_MARKER = "[历史记录]"

    data class Parsed(val entry: StickerEntry, val parts: List<ReplyPart>, val strippedExtras: Int)

    private data class LineSpan(val start: Int, val end: Int, val text: String, val fenced: Boolean)

    private class FenceState(var char: Char? = null, var width: Int = 0)

    fun index(offer: StickerCandidates): Map<String, StickerEntry> = offer.byLabel

    private fun hasBracket(text: String): Boolean = text.indexOf('[') >= 0 || text.indexOf('［') >= 0

    private fun legacyPatterns(speaker: String): Pair<Regex, Regex> {
        val name = speaker.trim()
        val esc = if (name.isEmpty()) "" else Regex.escape(name)
        val full = Regex("""^\[历史记录\]\s*${esc}(?:上条回复附发了表情包|此时发送了表情包)[（(]标签[:：]\s*([^\r\n]+?)\s*[）)]$""")
        val prefix = Regex("""^\[历史记录\]\s*${esc}(?:上条回复附发了表情包|此时发送了表情包)\s*(?:$|[（(])""")
        return full to prefix
    }

    private fun matchLegacyLabel(line: String, full: Regex): String? {
        val trimmed = line.trim()
        if (!trimmed.startsWith(LEGACY_MARKER)) return null
        return full.matchEntire(trimmed)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun matchLine(line: String, labels: Map<String, StickerEntry>): StickerEntry? {
        val trimmed = line.trim()
        if (trimmed.length < 3) return null
        val closed = (trimmed.startsWith('[') && trimmed.endsWith(']')) ||
            (trimmed.startsWith('［') && trimmed.endsWith('］'))
        if (!closed) return null
        val inner = StickerCandidates.normalizeLabel(trimmed.substring(1, trimmed.length - 1))
        if (inner.isEmpty() || inner.any { it == '[' || it == ']' || it == '［' || it == '］' }) return null
        return labels[StickerCandidates.lookupKey(inner)]
    }

    private fun scanLines(text: String, state: FenceState = FenceState()): List<LineSpan> {
        val spans = mutableListOf<LineSpan>()
        var start = 0
        var i = 0
        while (i <= text.length) {
            val atEnd = i == text.length
            val ch = if (atEnd) '\u0000' else text[i]
            if (atEnd || ch == '\n' || ch == '\r') {
                val line = text.substring(start, i)
                var pos = 0
                while (pos < line.length && line[pos] == ' ') pos++
                var runChar = ' '
                var run = 0
                if (pos < line.length && (line[pos] == '`' || line[pos] == '~')) {
                    runChar = line[pos]
                    while (pos + run < line.length && line[pos + run] == runChar) run++
                }
                val rest = if (run >= 3) line.substring(pos + run) else ""
                val hasInfo = rest.any { !it.isWhitespace() }
                val opensFence = state.char == null && run >= 3 && !(runChar == '`' && rest.contains('`'))
                val closesFence = state.char != null && run >= state.width && runChar == state.char && !hasInfo
                val lineFenced = state.char != null || opensFence
                if (opensFence) {
                    state.char = runChar
                    state.width = run
                } else if (closesFence) {
                    state.char = null
                    state.width = 0
                }
                spans += LineSpan(start, i, line, lineFenced)
                if (atEnd) break
                if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                start = i + 1
            }
            i++
        }
        return spans
    }

    /**
     * Removes exact standalone legacy `[历史记录]` sticker template lines for [speaker] outside code fences,
     * keeping the original String reference untouched when nothing matches.
     */
    fun stripLegacyHistoryStickerLines(text: String, speaker: String = ""): Pair<String, Int> {
        if (text.isEmpty() || !text.contains(LEGACY_MARKER)) return text to 0
        val (full, _) = legacyPatterns(speaker)
        val kept = mutableListOf<Pair<LineSpan, Boolean>>()
        var removedSinceLast = false
        var stripped = 0
        for (span in scanLines(text)) {
            if (!span.fenced && matchLegacyLabel(span.text, full) != null) {
                stripped++
                removedSinceLast = true
            } else {
                kept += span to removedSinceLast
                removedSinceLast = false
            }
        }
        if (stripped == 0) return text to 0
        val trailingRemoval = removedSinceLast
        var startIdx = 0
        if (kept.isNotEmpty()) {
            var sawLeadingRemoval = kept[0].second
            while (startIdx < kept.size) {
                val (span, preceded) = kept[startIdx]
                if (preceded) sawLeadingRemoval = true
                if (sawLeadingRemoval && !span.fenced && span.text.isBlank()) startIdx++
                else break
            }
        }
        var endIdx = kept.size
        if (trailingRemoval) {
            while (endIdx > startIdx) {
                val span = kept[endIdx - 1].first
                if (!span.fenced && span.text.isBlank()) endIdx--
                else break
            }
        }
        val out = mutableListOf<String>()
        var seamBlank = false
        var afterRemoval = false
        for (idx in startIdx until endIdx) {
            val (span, preceded) = kept[idx]
            if (preceded) afterRemoval = true
            if (!span.fenced && span.text.isBlank()) {
                if (afterRemoval || (idx + 1 < endIdx && kept[idx + 1].second)) {
                    seamBlank = true
                    continue
                }
            }
            if (seamBlank) {
                if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
                seamBlank = false
            }
            afterRemoval = false
            out += span.text
        }
        return out.joinToString("\n") to stripped
    }

    /**
     * While streaming, hold plain-text display right before the first matched standalone bracket line
     * or exact legacy `[历史记录]` sticker line/prefix (even when [offer] is null) so raw tags never flash.
     */
    fun streamingPrefix(text: String, offer: StickerCandidates?, speaker: String = ""): String {
        if (text.isEmpty() || !hasBracket(text)) return text
        val labels = offer?.byLabel.orEmpty()
        val legacy = if (text.contains(LEGACY_MARKER)) legacyPatterns(speaker) else null
        if (labels.isEmpty() && legacy == null) return text
        val spans = scanLines(text)
        for ((idx, span) in spans.withIndex()) {
            if (span.fenced) continue
            if (labels.isNotEmpty() && matchLine(span.text, labels) != null) return text.substring(0, span.start)
            if (legacy != null) {
                val (full, prefix) = legacy
                if (matchLegacyLabel(span.text, full) != null) return text.substring(0, span.start)
                if (idx == spans.lastIndex && prefix.containsMatchIn(span.text.trim())) return text.substring(0, span.start)
            }
        }
        return text
    }

    /**
     * Converts the first matched standalone `[label]` or exact legacy `[历史记录]` sticker line into an
     * in-place sticker part and drops any extra matched or unresolvable legacy lines in the same reply.
     * Unknown ordinary `[short]` brackets remain untouched. Returns null if no sticker matches.
     */
    fun parse(text: String, offer: StickerCandidates?, speaker: String = ""): Parsed? {
        if (offer == null || text.isBlank() || !hasBracket(text)) return null
        val labels = offer.byLabel
        if (labels.isEmpty()) return null
        val hasLegacy = text.contains(LEGACY_MARKER)
        val full = if (hasLegacy) legacyPatterns(speaker).first else null
        var chosen: StickerEntry? = null
        var stripped = 0
        val parts = mutableListOf<ReplyPart>()
        val buffer = StringBuilder()
        fun flush() {
            if (buffer.isEmpty()) return
            for (bubble in ChatBubbleSegments.split(buffer.toString())) {
                parts += ReplyPart(bubble, false)
            }
            buffer.setLength(0)
        }
        for (span in scanLines(text)) {
            if (!span.fenced) {
                val legacyLabel = full?.let { matchLegacyLabel(span.text, it) }
                if (legacyLabel != null) {
                    val matched = offer.resolveLabel(legacyLabel)
                    if (matched != null && chosen == null) {
                        flush()
                        chosen = matched
                        parts += ReplyPart("", false, sticker = true)
                    } else {
                        stripped++
                    }
                    continue
                }
                val matched = matchLine(span.text, labels)
                if (matched != null) {
                    if (chosen == null) {
                        flush()
                        chosen = matched
                        parts += ReplyPart("", false, sticker = true)
                    } else {
                        stripped++
                    }
                    continue
                }
            }
            if (buffer.isNotEmpty()) buffer.append('\n')
            buffer.append(span.text)
        }
        val entry = chosen ?: return null
        flush()
        return Parsed(entry, parts, stripped)
    }

    private fun stripBubbles(text: String, labels: Map<String, StickerEntry>, fence: FenceState, full: Regex?): Pair<List<String>, Int> {
        var stripped = 0
        val buffer = StringBuilder()
        for (span in scanLines(text, fence)) {
            val drop = !span.fenced && (
                (labels.isNotEmpty() && matchLine(span.text, labels) != null) ||
                    (full != null && matchLegacyLabel(span.text, full) != null)
                )
            if (drop) {
                stripped++
            } else {
                if (buffer.isNotEmpty()) buffer.append('\n')
                buffer.append(span.text)
            }
        }
        return ChatBubbleSegments.split(buffer.toString()) to stripped
    }

    /** Strips standalone matched `[label]` and exact legacy `[历史记录]` sticker lines from prose. */
    fun stripBubbles(text: String, offer: StickerCandidates?, speaker: String = ""): Pair<List<String>, Int> {
        if (text.isBlank() || !hasBracket(text)) return ChatBubbleSegments.split(text) to 0
        val labels = offer?.byLabel.orEmpty()
        val full = if (text.contains(LEGACY_MARKER)) legacyPatterns(speaker).first else null
        if (labels.isEmpty() && full == null) return ChatBubbleSegments.split(text) to 0
        return stripBubbles(text, labels, FenceState(), full)
    }

    /** Strips standalone matched `[label]` and exact legacy `[历史记录]` sticker lines from ordered segments (including pure legacy voice parts). */
    fun stripOrdered(parts: List<ReplyPart>, offer: StickerCandidates?, speaker: String = ""): Pair<List<ReplyPart>, Int> {
        val labels = offer?.byLabel.orEmpty()
        val hasLegacy = parts.any { !it.sticker && it.text.contains(LEGACY_MARKER) }
        if (labels.isEmpty() && !hasLegacy) return parts to 0
        val full = if (hasLegacy) legacyPatterns(speaker).first else null
        var stripped = 0
        val fence = FenceState()
        val cleaned = buildList {
            for (part in parts) {
                when {
                    part.sticker -> {
                        fence.char = null
                        fence.width = 0
                        add(part)
                    }
                    part.voice -> {
                        fence.char = null
                        fence.width = 0
                        if (full != null && matchLegacyLabel(part.text, full) != null) stripped++
                        else add(part)
                    }
                    else -> {
                        val (bubbles, count) = stripBubbles(part.text, labels, fence, full)
                        stripped += count
                        bubbles.forEachIndexed { idx, bubble ->
                            add(if (idx == 0) part.copy(text = bubble) else ReplyPart(bubble, false))
                        }
                    }
                }
            }
        }
        return cleaned to stripped
    }
}
