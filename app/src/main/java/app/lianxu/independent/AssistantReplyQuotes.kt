package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import com.google.gson.JsonElement
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class QuotableUserMessage(
    val messageId: Long,
    val visibleText: String,
    val mediaKind: String = "text",
)

internal object AssistantReplyQuotes {
    const val TOOL_NAME = "reply_with_quote"
    const val PREFIX = "chat-assistant-quotes:"
    const val MAX_QUOTE_CHARS = 4000
    private const val MAX_ARG_CHARS = 32000

    fun key(turnId: String): String = PREFIX + turnId

    fun definition(withStickers: Boolean = false, withVoice: Boolean = false): Map<String, Any> {
        val mixedGuide = if (withStickers || withVoice) {
            "本轮若一并发表情或语音，直接在已提供的表情或语音工具对应 segment 里填 quote 即可。"
        } else ""
        return mapOf(
            "type" to "function",
            "function" to mapOf(
                "name" to TOOL_NAME,
                "description" to ("想引用对方发过的某条消息再回复时使用，按发送顺序列出每条气泡；普通纯文字回复（含设短时追问）直接按正文发出即可。" +
                    "某条气泡要引用对方某句话时，在 quote 里填对方那条原话里的连续原文片段，不引用留空。" +
                    mixedGuide +
                    "本轮确实需要引用对方消息且开启短时追问时，可一并填 followup_minutes。"),
                "parameters" to mapOf(
                    "type" to "object",
                    "additionalProperties" to false,
                    "required" to listOf("segments"),
                    "properties" to mapOf(
                        "segments" to mapOf(
                            "type" to "array",
                            "minItems" to 1,
                            "maxItems" to 128,
                            "items" to mapOf(
                                "type" to "object",
                                "additionalProperties" to false,
                                "required" to listOf("text"),
                                "properties" to mapOf(
                                    "text" to mapOf("type" to "string"),
                                    "quote" to mapOf(
                                        "type" to "string",
                                        "description" to "可选，引用对方发过的某条原话里的连续原文片段",
                                    ),
                                ),
                            ),
                        ),
                        FollowupTail.TOOL_PARAM_NAME to FollowupTail.TOOL_PARAM,
                    ),
                ),
            ),
        )
    }

    internal fun sanitizeOrgJsonQuote(raw: Any?): String? = when {
        raw == null || raw === JSONObject.NULL -> null
        raw is String -> raw.trim().takeIf { it.isNotEmpty() }
        else -> throw IllegalArgumentException("quote must be a string")
    }

    internal fun sanitizeGsonQuote(raw: JsonElement?): String? = when {
        raw == null || raw.isJsonNull -> null
        raw.isJsonPrimitive && raw.asJsonPrimitive.isString -> raw.asString.trim().takeIf { it.isNotEmpty() }
        else -> throw IllegalArgumentException("quote must be a string")
    }

    fun parse(raw: String): OrderedChatReply.Parsed? = runCatching {
        require(raw.length <= MAX_ARG_CHARS && Charsets.UTF_8.newEncoder().canEncode(raw))
        val obj = JSONObject(raw)
        val allowed = setOf("segments", FollowupTail.TOOL_PARAM_NAME)
        require(obj.keys().asSequence().all { it in allowed } && obj.has("segments"))
        val explicitFollowMinutes = FollowupTail.parseToolMinutes(obj.opt(FollowupTail.TOOL_PARAM_NAME))
        val array = obj.getJSONArray("segments")
        require(array.length() in 1..128)
        var followMinutes: Int? = null
        val bubbles = mutableListOf<ReplyPart>()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            require(item.keys().asSequence().all { it == "text" || it == "quote" })
            val rawText = item.get("text") as String
            val quoteText = if (item.has("quote")) sanitizeOrgJsonQuote(item.opt("quote")) else null
            val (text, minutes) = FollowupTail.read(rawText)
            followMinutes = minutes
            require(text.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(text) &&
                text.none { it.isISOControl() && it != '\n' && it != '\t' })
            val split = ChatBubbleSegments.split(text)
            require(split.isNotEmpty())
            split.forEachIndexed { idx, segment ->
                bubbles += ReplyPart(segment, voice = false, quoteText = if (idx == 0) quoteText else null)
            }
        }
        require(bubbles.isNotEmpty())
        require(OrderedChatReply.body(bubbles).length <= 16_000)
        OrderedChatReply.Parsed(bubbles, explicitFollowMinutes ?: followMinutes)
    }.getOrNull()

    fun resolve(rawQuote: String?, candidates: List<QuotableUserMessage>): Long? {
        val q = rawQuote?.trim().orEmpty()
        if (q.isEmpty() || q.length > MAX_QUOTE_CHARS) return null
        val matches = candidates.filter { it.visibleText.isNotEmpty() && q in it.visibleText }
        return if (matches.size == 1) matches[0].messageId else null
    }

    fun resolveParts(parts: List<ReplyPart>, candidates: List<QuotableUserMessage>): List<ReplyPart> =
        parts.map { part ->
            val resolvedId = if (part.quoteText != null) resolve(part.quoteText, candidates) else part.quoteMessageId
            part.copy(quoteText = null, quoteMessageId = resolvedId)
        }

    fun fromParts(parts: List<ReplyPart>): Map<Int, Long> = buildMap {
        parts.forEachIndexed { index, part ->
            val id = part.quoteMessageId
            if (id != null && id > 0L) put(index, id)
        }
    }

    fun encode(quotes: Map<Int, Long>): String? {
        val filtered = quotes.filter { (index, messageId) -> index >= 0 && messageId > 0L }
        if (filtered.isEmpty()) return null
        val obj = JSONObject()
        filtered.toSortedMap().forEach { (index, messageId) -> obj.put(index.toString(), messageId) }
        return obj.toString()
    }

    fun decode(raw: String?): Map<Int, Long> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val index = k.toIntOrNull()
                    require(index != null && index >= 0 && k == index.toString())
                    val value = obj.opt(k)
                    val messageId = when (value) {
                        is Long -> value
                        is Int -> value.toLong()
                        else -> throw IllegalArgumentException("invalid quote message id")
                    }
                    require(messageId > 0L)
                    put(index, messageId)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun validRaw(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        return runCatching {
            val obj = JSONObject(raw)
            if (obj.length() == 0) return@runCatching false
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val index = k.toIntOrNull()
                if (index == null || index < 0 || k != index.toString()) return@runCatching false
                val value = obj.opt(k)
                val messageId = when (value) {
                    is Long -> value
                    is Int -> value.toLong()
                    else -> return@runCatching false
                }
                if (messageId <= 0L) return@runCatching false
            }
            true
        }.getOrDefault(false)
    }

    fun read(db: SQLiteDatabase, turnId: String): Map<Int, Long> =
        db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(key(turnId))).use { c ->
            if (c.moveToFirst()) decode(c.getString(0)) else emptyMap()
        }

    fun readAllForFriend(db: SQLiteDatabase, friendId: String): Map<String, Map<Int, Long>> =
        db.rawQuery(
            """SELECT p.key, p.value FROM preferences p JOIN chat_turns t
                ON p.key = ? || t.id WHERE t.friend_id = ?""",
            arrayOf(PREFIX, friendId),
        ).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val decoded = decode(c.getString(1))
                    if (decoded.isNotEmpty()) put(c.getString(0).removePrefix(PREFIX), decoded)
                }
            }
        }

    fun save(db: SQLiteDatabase, turnId: String, quotes: Map<Int, Long>) {
        val encoded = encode(quotes)
        if (encoded == null) delete(db, turnId)
        else db.replaceOrThrow("preferences", null, ContentValues().apply {
            put("key", key(turnId))
            put("value", encoded)
        })
    }

    fun delete(db: SQLiteDatabase, turnId: String) {
        db.delete("preferences", "key=?", arrayOf(key(turnId)))
    }

    fun remapAfterDelete(quotes: Map<Int, Long>, keptOldIndices: List<Int>): Map<Int, Long> {
        if (quotes.isEmpty() || keptOldIndices.isEmpty()) return emptyMap()
        return buildMap {
            keptOldIndices.forEachIndexed { newIndex, oldIndex ->
                quotes[oldIndex]?.let { if (it > 0L) put(newIndex, it) }
            }
        }
    }

    fun remapBackupValue(raw: String, messageIds: Map<Long, Long>): String? {
        if (!validRaw(raw)) return null
        val mapped = buildMap {
            decode(raw).forEach { (index, oldMsgId) ->
                val newMsgId = messageIds[oldMsgId]
                if (newMsgId != null && newMsgId > 0L) put(index, newMsgId)
            }
        }
        return encode(mapped)
    }

    /** Intersects user messages actually sent in [outgoing] with undeleted, unblocked DB user messages. */
    fun collectQuotableCandidates(
        repo: ProcessingRepository,
        friendId: String,
        outgoing: List<WireMessage>,
    ): List<QuotableUserMessage> {
        val sentById = linkedMapOf<Long, String>()
        for (m in outgoing) {
            if (m.role != "user" || m.sourceMessageId.isEmpty()) continue
            val id = m.sourceMessageId.toLongOrNull() ?: continue
            if (id <= 0L || m.sourcePrefix !in 0..m.content.length) continue
            val raw = m.content.substring(m.sourcePrefix)
                .removeSuffix("\n\n" + CompanionPrompt.THINKING_REMINDER)
            if (raw.isNotEmpty()) sentById[id] = raw
        }
        if (sentById.isEmpty()) return emptyList()
        val db = repo.store.readableDatabase
        val ids = sentById.keys.toList()
        val out = mutableListOf<QuotableUserMessage>()
        ids.chunked(400).forEach { part ->
            val marks = part.joinToString(",") { "?" }
            val args = arrayOf(friendId) + part.map { it.toString() }.toTypedArray()
            db.rawQuery(
                """SELECT m.id, m.body FROM messages m
                    LEFT JOIN message_state s ON s.message_id = m.id
                    WHERE m.friend_id = ? AND m.mine = 1 AND m.id IN ($marks)
                      AND COALESCE(s.deleted, 0) = 0
                      AND NOT EXISTS(SELECT 1 FROM companion_blocks b WHERE b.role = m.friend_id AND b.source_id = m.id)""",
                args,
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val body = c.getString(1).orEmpty()
                    val sent = sentById[id]
                    if (sent != null && body.isNotEmpty() && sent == body) {
                        out += QuotableUserMessage(id, body)
                    }
                }
            }
        }
        return out
    }
}

internal fun resolveAssistantQuote(
    messageId: Long,
    messageById: Map<Long, Message>,
    deletedIds: Set<Long>,
): ChatReplyQuote {
    if (messageId in deletedIds) return ChatReplyQuote(messageId, true, "原消息已删除", "text")
    val msg = messageById[messageId] ?: return ChatReplyQuote(messageId, true, "原消息已删除", "text")
    val kind = when {
        msg.image != null -> if (VideoPolicy.isVideo(msg.image.mime)) "video" else "image"
        msg.sticker != null -> "sticker"
        else -> "text"
    }
    val snippet = ChatReplyQuote.shorten(
        if (msg.text.isNotBlank()) msg.text else msg.sticker?.summary.orEmpty(),
    )
    return ChatReplyQuote(msg.id, msg.mine, snippet, kind)
}

internal fun jumpToQuotedMessage(
    quoteMessageId: Long,
    timeline: List<ChatRow>,
    deletedIds: Set<Long>,
    list: LazyListState,
    scope: CoroutineScope,
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    currentJob: Job?,
    setJob: (Job?) -> Unit,
    setHighlight: (Long?) -> Unit,
    onDeleted: () -> Unit,
) {
    val index = timeline.indexOfFirst { it is ChatRow.Group && it.value.messages.any { m -> m.id == quoteMessageId } }
    if (index >= 0) {
        focusManager.clearFocus()
        keyboardController?.hide()
        currentJob?.cancel()
        setJob(
            scope.launch {
                setHighlight(null)
                list.animateScrollToItem(index)
                setHighlight(quoteMessageId)
                delay(1500)
                setHighlight(null)
            },
        )
    } else if (quoteMessageId in deletedIds) {
        onDeleted()
    }
}
