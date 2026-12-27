package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

/** Ephemeral native reasoning_content payload carried in memory only; never serialized, backed up or logged. */
class HistoryReasoningCarry internal constructor(@Transient private val reasoning: String) {
    internal val tokenCost get() = ConservativeTokens.tokens(reasoning)
    internal fun wireValue() = reasoning
    override fun toString() = "HistoryReasoningCarry([omitted])"
}

/** Lightweight span pointing inside message_reasoning.display_reasoning without duplicating reasoning text. */
internal data class HistoryReasoningSpan(val start: Int, val end: Int, val digest: String)

internal object HistoryReasoningIndex {
    const val PREFIX = "history-reasoning-index:"
    const val MAX_ENTRIES = 100
    const val MAX_SINGLE_TOKENS = 4096
    const val MAX_TOTAL_TOKENS = 16384
    private const val ECHO_PLACEHOLDER = "[历史思考已省略]"

    fun key(friendId: String) = PREFIX + friendId

    private data class Entry(
        val messageId: Long,
        val start: Int,
        val end: Int,
        val digest: String,
        val messageVersion: Int,
        val originStamp: String,
    )

    private fun readEntries(db: SQLiteDatabase, friendId: String): List<Entry> {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(key(friendId)))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optLong("m", -1L)
                    val s = o.optInt("s", -1)
                    val e = o.optInt("e", -1)
                    val d = o.optString("d", "")
                    val v = o.optInt("v", -1)
                    val st = o.optString("o", "")
                    if (id > 0L && s >= 0 && e > s && d.isNotEmpty() && v > 0 && st.isNotEmpty()) {
                        add(Entry(id, s, e, d, v, st))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeEntries(db: SQLiteDatabase, friendId: String, entries: List<Entry>) {
        if (entries.isEmpty()) {
            db.delete("preferences", "key=?", arrayOf(key(friendId)))
            return
        }
        val arr = JSONArray()
        entries.sortedByDescending { it.messageId }.take(MAX_ENTRIES).forEach { e ->
            arr.put(
                JSONObject()
                    .put("m", e.messageId)
                    .put("s", e.start)
                    .put("e", e.end)
                    .put("d", e.digest)
                    .put("v", e.messageVersion)
                    .put("o", e.originStamp),
            )
        }
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", key(friendId))
                put("value", arr.toString())
            },
        )
    }

    /** Records a verified native reasoning_content span inside the same SQLite transaction as message_reasoning. */
    fun record(
        db: SQLiteDatabase,
        friendId: String,
        messageId: Long,
        displayReasoning: String,
        span: HistoryReasoningSpan?,
        originStamp: String,
    ) {
        if (span == null || originStamp.isEmpty() || displayReasoning.isEmpty()) return
        if (span.start < 0 || span.end <= span.start || span.end > displayReasoning.length) return
        val slice = displayReasoning.substring(span.start, span.end)
        if (slice.isBlank() || stableDigest(slice) != span.digest) return
        val version = db.rawQuery(
            """SELECT COALESCE(ms.revision, 1), m.body
                FROM messages m LEFT JOIN message_state ms ON ms.message_id = m.id
                WHERE m.id = ? AND m.friend_id = ? AND m.mine = 0 AND COALESCE(ms.deleted, 0) = 0""",
            arrayOf(messageId.toString(), friendId),
        ).use { c ->
            if (!c.moveToFirst() || c.getString(1).isNullOrBlank()) null else c.getInt(0)
        } ?: return
        val next = readEntries(db, friendId).filterNot { it.messageId == messageId } +
            Entry(messageId, span.start, span.end, span.digest, version, originStamp)
        writeEntries(db, friendId, next)
    }

    fun invalidateMessages(db: SQLiteDatabase, friendId: String, messageIds: Collection<Long>) {
        if (messageIds.isEmpty()) return
        val drop = messageIds.toSet()
        val current = readEntries(db, friendId)
        if (current.none { it.messageId in drop }) return
        writeEntries(db, friendId, current.filterNot { it.messageId in drop })
    }

    fun clearRole(db: SQLiteDatabase, friendId: String) {
        db.delete("preferences", "key=?", arrayOf(key(friendId)))
    }

    /** Computes candidate token headroom and picks intact entries from newest to oldest within all caps. */
    internal fun pickWithinBudget(
        candidates: List<Pair<Int, String>>,
        rounds: Int,
        contextTokens: Int,
        netHeadroom: Long,
    ): Map<Int, HistoryReasoningCarry> {
        if (candidates.isEmpty()) return emptyMap()
        // If rounds in 1..99, only consider the newest N qualified candidates; never backfill older ones.
        val window = if (rounds in 1..99) candidates.takeLast(rounds) else candidates
        val budget = minOf(MAX_TOTAL_TOKENS.toLong(), contextTokens.toLong() / 4L, netHeadroom.coerceAtLeast(0L))
        if (budget <= 0L) return emptyMap()
        var used = 0L
        val picked = linkedMapOf<Int, HistoryReasoningCarry>()
        for ((index, text) in window.asReversed()) {
            val tokens = ConservativeTokens.tokens(text).toLong()
            if (tokens <= 0L || tokens > MAX_SINGLE_TOKENS.toLong()) continue
            if (used + tokens > budget) break
            picked[index] = HistoryReasoningCarry(text)
            used += tokens
        }
        return picked
    }

    private fun baseMessageTokens(m: WireMessage): Long =
        ConservativeTokens.tokens(m.content).toLong() +
            m.toolCalls.sumOf { ConservativeTokens.tokens(it.name).toLong() + ConservativeTokens.tokens(it.arguments).toLong() } +
            m.images.sumOf { img ->
                ConservativeTokens.tokens(img.description).toLong() +
                    (if (img.videoFrame) VideoPolicy.FRAME_TOKENS else 2048L)
            } +
            m.videos.sumOf { v -> ConservativeTokens.tokens(v.description).toLong() + 2048L } +
            (m.continuation?.tokenCost ?: 0) + 8L

    private fun requestToolTokens(request: TextChatRequest): Long =
        if (request.tools.isEmpty()) 0L else ConservativeTokens.tokens(JSONArray(request.tools).toString()).toLong()

    internal fun estimateBaseTokens(request: TextChatRequest): Long =
        request.messages.sumOf(::baseMessageTokens) + requestToolTokens(request) + request.outputLimit.toLong()

    internal fun capacityWithReasoning(config: ModelConfig, request: TextChatRequest): Boolean =
        request.messages.sumOf { m -> baseMessageTokens(m) + (m.historyReasoning?.tokenCost ?: 0) } +
            requestToolTokens(request) + request.outputLimit.toLong() <= config.contextTokens

    /** Attaches verified historical reasoning_content to eligible messages; drops entire batch if any limit fails. */
    fun attachIfFits(
        store: Store,
        friendId: String,
        chat: ModelConfig,
        request: TextChatRequest,
        originStamp: String,
        priorAllowedIds: Set<Long>?,
    ): Pair<TextChatRequest, Set<Long>> {
        if (!StructuredResponsePolicy.shouldSendHistoryReasoning(chat) || originStamp.isEmpty()) {
            return request to emptySet()
        }
        val eligible = request.messages.mapIndexedNotNull { index, msg ->
            if (msg.role != "assistant" || msg.toolCalls.isNotEmpty() || msg.content.isBlank() || msg.sourceMessageId.isBlank()) null
            else msg.sourceMessageId.toLongOrNull()?.takeIf { it > 0L && (priorAllowedIds == null || it in priorAllowedIds) }
                ?.let { index to it }
        }
        if (eligible.isEmpty()) return request to emptySet()
        val db = store.readableDatabase
        val indexById = readEntries(db, friendId)
            .filter { it.originStamp == originStamp }
            .associateBy { it.messageId }
        if (indexById.isEmpty()) return request to emptySet()
        val candidates = eligible.mapNotNull { (index, msgId) ->
            val entry = indexById[msgId] ?: return@mapNotNull null
            index to (msgId to entry)
        }
        if (candidates.isEmpty()) return request to emptySet()
        val verified = mutableListOf<Triple<Int, Long, String>>()
        candidates.chunked(400).forEach { chunk ->
            val marks = chunk.joinToString(",") { "?" }
            val args = arrayOf(friendId) + chunk.map { it.second.first.toString() }.toTypedArray()
            val rows = db.rawQuery(
                """SELECT m.id, mr.display_reasoning, COALESCE(ms.revision, 1)
                    FROM messages m
                    JOIN message_reasoning mr ON mr.message_id = m.id
                    LEFT JOIN message_state ms ON ms.message_id = m.id
                    LEFT JOIN chat_turns t ON t.assistant_message_id = m.id
                    WHERE m.friend_id = ? AND m.mine = 0 AND m.id IN ($marks)
                      AND COALESCE(ms.deleted, 0) = 0
                      AND (t.user_message_id IS NULL OR EXISTS(
                          SELECT 1 FROM messages u LEFT JOIN message_state us ON us.message_id = u.id
                          WHERE u.id = t.user_message_id AND COALESCE(us.deleted, 0) = 0
                      ))
                      AND (t.user_message_id IS NULL OR NOT EXISTS(
                          SELECT 1 FROM companion_blocks b WHERE b.role = m.friend_id AND b.source_id = t.user_message_id
                      ))""",
                args,
            ).use { c ->
                buildMap<Long, Pair<String, Int>> {
                    while (c.moveToNext()) put(c.getLong(0), c.getString(1).orEmpty() to c.getInt(2))
                }
            }
            for ((index, pair) in chunk) {
                val (msgId, entry) = pair
                val (full, version) = rows[msgId] ?: continue
                if (version != entry.messageVersion) continue
                if (entry.start < 0 || entry.end <= entry.start || entry.end > full.length) continue
                val slice = full.substring(entry.start, entry.end)
                if (slice.isBlank() || stableDigest(slice) != entry.digest) continue
                verified += Triple(index, msgId, slice)
            }
        }
        if (verified.isEmpty()) return request to emptySet()
        val netHeadroom = chat.contextTokens.toLong() - estimateBaseTokens(request)
        val picked = pickWithinBudget(
            verified.map { it.first to it.third },
            chat.historyReasoningRounds,
            chat.contextTokens,
            netHeadroom,
        )
        if (picked.isEmpty()) return request to emptySet()
        val messages = request.messages.mapIndexed { idx, msg ->
            picked[idx]?.let { msg.copy(historyReasoning = it) } ?: msg
        }
        val attached = request.copy(messages = messages)
        val fits = runCatching {
            ChatWire.requestSize(chat, attached, chat.streamReplies) <= ImageWire.requestLimit(attached) &&
                capacityWithReasoning(chat, attached)
        }.getOrDefault(false)
        if (!fits) return request to emptySet()
        val chosenIds = verified.mapNotNull { (idx, msgId, _) -> if (idx in picked) msgId else null }.toSet()
        return attached to chosenIds
    }

    private val CLAUSE_SPLIT = Regex("""[。！？；，、,.!?;:\r\n]+""")
    private val QUOTED_PATTERNS = listOf(
        Regex("""(\\")((?:(?!\\").){8,})\\""""),
        Regex("""(')((?:(?!').){8,})'"""),
        Regex("""(")((?:\\.|[^"\\]){8,})""""),
    )

    private fun unescapeQuoted(inner: String, quote: String): String =
        runCatching {
            val normalized = if (quote == "'") inner.replace("\\'", "'").replace("\"", "\\\"") else inner
            JSONObject("""{"v":"$normalized"}""").getString("v")
        }.getOrDefault(inner)

    /** Strips echoed historical reasoning or continuation text from provider HTTP error bodies. */
    fun redactErrorEcho(text: String, request: TextChatRequest): String {
        if (text.isEmpty()) return text
        val payloads = buildList {
            for (m in request.messages) {
                m.historyReasoning?.wireValue()?.takeIf { it.isNotEmpty() }?.let(::add)
                m.continuation?.wireValue()?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        if (payloads.isEmpty()) return text
        var out = text
        if (out.contains("\"reasoning_content\"")) {
            out = out.replace(Regex(""""reasoning_content"\s*:\s*"(?:\\.|[^"\\])*""""), """"reasoning_content":"$ECHO_PLACEHOLDER"""")
        }
        for (raw in payloads) {
            if (raw.length >= 6) {
                if (out.contains(raw)) out = out.replace(raw, ECHO_PLACEHOLDER)
                val escaped = JSONObject.quote(raw).removeSurrounding("\"")
                if (escaped.isNotEmpty() && out.contains(escaped)) out = out.replace(escaped, ECHO_PLACEHOLDER)
            }
            for (line in raw.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.length >= 12 && out.contains(trimmed)) {
                    out = out.replace(trimmed, ECHO_PLACEHOLDER)
                }
            }
            for (clause in CLAUSE_SPLIT.split(raw)) {
                val trimmed = clause.trim()
                if (trimmed.length >= 8 && out.contains(trimmed)) {
                    out = out.replace(trimmed, ECHO_PLACEHOLDER)
                }
            }
        }
        for (pattern in QUOTED_PATTERNS) {
            out = pattern.replace(out) { m ->
                val q = m.groupValues[1]
                val inner = m.groupValues[2]
                val unescaped = if (inner.contains('\\')) unescapeQuoted(inner, q) else inner
                val hit = inner != ECHO_PLACEHOLDER && payloads.any { raw ->
                    raw.contains(inner) || (unescaped.length >= 8 && raw.contains(unescaped))
                }
                if (hit) "$q$ECHO_PLACEHOLDER$q" else m.value
            }
        }
        return out
    }
}
