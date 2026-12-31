package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Parsed intent emitted by the generate_image non-final chat tool (zero secrets). */
internal data class ImageGenIntent(
    val callId: String,
    val prompt: String,
    val aspect: String,
)

/** Local-only async image generation task record stored in preferences (never backed up). */
internal data class ImageGenJob(
    val jobId: String,
    val friendId: String,
    val sourceTurnId: String,
    val sourceUserMessageId: Long,
    val sourceRevision: Long,
    val serviceId: String,
    val serviceRevision: String,
    val keyGen: String,
    val prompt: String,
    val aspect: String,
    val state: String,
    val pollPath: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val errorText: String = "",
    val size: String = "",
    val count: Int = 1,
    val refImageIds: List<String> = emptyList(),
    val originalPrompt: String = prompt,
    /** Frozen batch source pairs (userMessageId to sourceRevision) for merged/burst replies. */
    val sourceRefs: List<Pair<Long, Long>> = emptyList(),
) {
    val isTerminal get() = state in setOf(STATE_COMPLETED, STATE_FAILED, STATE_CANCELLED)
    val isAwaitingConfirm get() = state == STATE_AWAITING_CONFIRM

    fun effectiveSourceRefs(): List<Pair<Long, Long>> =
        sourceRefs.ifEmpty { listOf(sourceUserMessageId to sourceRevision) }

    fun json(): JSONObject = JSONObject()
        .put("jobId", jobId)
        .put("friendId", friendId)
        .put("sourceTurnId", sourceTurnId)
        .put("sourceUserMessageId", sourceUserMessageId)
        .put("sourceRevision", sourceRevision)
        .put(
            "sourceRefs",
            JSONArray().apply {
                effectiveSourceRefs().forEach { (id, rev) ->
                    put(JSONObject().put("id", id).put("rev", rev))
                }
            },
        )
        .put("serviceId", serviceId)
        .put("serviceRevision", serviceRevision)
        .put("keyGen", keyGen)
        .put("prompt", prompt)
        .put("originalPrompt", originalPrompt.ifBlank { prompt })
        .put("aspect", aspect)
        .put("size", size)
        .put("count", count.coerceIn(1, 4))
        .put("refImageIds", JSONArray(refImageIds))
        .put("state", state)
        .put("pollPath", pollPath)
        .put("createdAt", createdAt)
        .put("errorText", errorText)

    companion object {
        const val STATE_AWAITING_CONFIRM = "awaiting_confirm"
        const val STATE_QUEUED = "queued"
        const val STATE_RUNNING = "running"
        const val STATE_CANCELLING = "cancelling"
        const val STATE_COMPLETED = "completed"
        const val STATE_FAILED = "failed"
        const val STATE_CANCELLED = "cancelled"

        fun from(o: JSONObject): ImageGenJob? {
            val id = o.optString("jobId", "").takeIf { it.isNotBlank() } ?: return null
            val friend = o.optString("friendId", "").takeIf { it.isNotBlank() } ?: return null
            val prompt = o.optString("prompt", "")
            val original = o.optString("originalPrompt", "").ifBlank { prompt }
            val refsArr = o.optJSONArray("refImageIds")
            val refs = buildList {
                if (refsArr != null) {
                    for (i in 0 until refsArr.length()) {
                        val refId = refsArr.optString(i, "").trim()
                        if (ImageGenRefFiles.validId(refId) && refId !in this) add(refId)
                        if (size >= ImageGenRefFiles.MAX_REFS) break
                    }
                }
            }
            val srcUserId = o.optLong("sourceUserMessageId", 0L)
            val srcRev = o.optLong("sourceRevision", 1L)
            val refsSourceArr = o.optJSONArray("sourceRefs")
            val parsedSourceRefs = buildList {
                if (refsSourceArr != null) {
                    for (i in 0 until refsSourceArr.length()) {
                        val entry = refsSourceArr.optJSONObject(i) ?: continue
                        val mid = entry.optLong("id", 0L)
                        val rev = entry.optLong("rev", 0L)
                        if (mid > 0L && rev > 0L) add(mid to rev)
                    }
                }
            }.distinct()
            return ImageGenJob(
                jobId = id,
                friendId = friend,
                sourceTurnId = o.optString("sourceTurnId", ""),
                sourceUserMessageId = srcUserId,
                sourceRevision = srcRev,
                serviceId = o.optString("serviceId", ""),
                serviceRevision = o.optString("serviceRevision", ""),
                keyGen = o.optString("keyGen", ""),
                prompt = prompt,
                aspect = o.optString("aspect", "portrait"),
                state = o.optString("state", STATE_FAILED),
                pollPath = o.optString("pollPath", ""),
                createdAt = o.optLong("createdAt", 0L),
                errorText = o.optString("errorText", ""),
                size = o.optString("size", "").trim().take(40),
                count = o.optInt("count", 1).coerceIn(1, 4),
                refImageIds = refs,
                originalPrompt = original,
                sourceRefs = parsedSourceRefs,
            )
        }
    }
}

internal object ImageGenJobs {
    const val TOOL_NAME = "generate_image"
    private const val MAX_PROMPT_CHARS = 1500
    private val VALID_ASPECTS = setOf("portrait", "square", "landscape")

    /** Purely positive tool description obeying companion-prompt-craft. */
    val definition: Map<String, Any> = mapOf(
        "type" to "function",
        "function" to mapOf(
            "name" to TOOL_NAME,
            "description" to "需要给对方画一张图或发一张场景照时，先发起本次工具调用（prompt 写清画面场景与细节，aspect 可选 portrait、square 或 landscape）；收到待确认的工具结果后，再正常回复文字，对方确认后会生成并发到聊天里。",
            "parameters" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "prompt" to mapOf(
                        "type" to "string",
                        "description" to "画面内容与场景细节描述（1～1500 字）",
                    ),
                    "aspect" to mapOf(
                        "type" to "string",
                        "enum" to listOf("portrait", "square", "landscape"),
                        "description" to "画幅比例，默认 portrait",
                    ),
                ),
                "required" to listOf("prompt"),
            ),
        ),
    )

    fun parseIntent(callId: String, rawArgs: String): ImageGenIntent? = runCatching {
        val o = JSONObject(rawArgs)
        val prompt = o.optString("prompt", "").trim()
        if (prompt.isEmpty() || prompt.length > MAX_PROMPT_CHARS) return null
        val aspect = if (o.has("aspect") && !o.isNull("aspect")) o.optString("aspect", "").trim() else "portrait"
        if (aspect !in VALID_ASPECTS) return null
        ImageGenIntent(callId, prompt, aspect)
    }.getOrNull()

    fun assistantImagePlaceholder(desc: String?): String {
        val clean = desc?.trim().orEmpty().take(80)
        return if (clean.isNotEmpty()) "[发送了图片：$clean]" else "[发送了图片]"
    }

    fun read(db: SQLiteDatabase, jobId: String): ImageGenJob? {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(ImageGenPrefs.jobKey(jobId)))
            .use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        return runCatching { ImageGenJob.from(JSONObject(raw)) }.getOrNull()
    }

    fun listAll(db: SQLiteDatabase): List<ImageGenJob> =
        db.rawQuery("SELECT value FROM preferences WHERE key LIKE ?", arrayOf("${ImageGenPrefs.JOB_PREFIX}%"))
            .use { c ->
                buildList {
                    while (c.moveToNext()) {
                        runCatching { ImageGenJob.from(JSONObject(c.getString(0))) }.getOrNull()?.let(::add)
                    }
                }
            }

    fun write(db: SQLiteDatabase, job: ImageGenJob) {
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", ImageGenPrefs.jobKey(job.jobId))
                put("value", job.json().toString())
            },
        )
    }

    fun delete(db: SQLiteDatabase, jobId: String) {
        db.delete("preferences", "key=?", arrayOf(ImageGenPrefs.jobKey(jobId)))
    }

    /** Captures all living user messages and source revisions belonging to a turn's burst/merged batch. */
    fun batchSourceRefs(db: SQLiteDatabase, turn: ChatTurn, fallbackRevision: Long): List<Pair<Long, Long>> {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(ReplyDelay.BATCH_PREFIX + turn.id))
            .use { if (it.moveToFirst()) it.getString(0)?.trim()?.toLongOrNull() else null }
        val start = raw?.takeIf { it in 1L..turn.userMessageId } ?: turn.userMessageId
        val rows = db.rawQuery(
            """SELECT t.user_message_id, t.source_revision FROM chat_turns t
                JOIN messages m ON m.id = t.user_message_id
                LEFT JOIN message_state s ON s.message_id = m.id
                WHERE t.friend_id = ? AND t.user_message_id >= ? AND t.user_message_id <= ?
                  AND m.mine = 1 AND COALESCE(s.deleted, 0) = 0
                ORDER BY t.user_message_id""",
            arrayOf(turn.friendId, start.toString(), turn.userMessageId.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(c.getLong(0) to c.getLong(1))
            }
        }
        if (rows.isEmpty()) return listOf(turn.userMessageId to fallbackRevision)
        return rows.map { (id, rev) -> if (id == turn.userMessageId) id to fallbackRevision else id to rev }
    }

    /** Enqueues a draft awaiting explicit user confirmation inside the committed reply transaction. */
    fun enqueueAwaitingConfirmInTx(
        db: SQLiteDatabase,
        turn: ChatTurn,
        sourceRevision: Long,
        resolved: ResolvedImageGen,
        intent: ImageGenIntent,
        now: Long = System.currentTimeMillis(),
    ): ImageGenJob {
        val job = ImageGenJob(
            jobId = UUID.randomUUID().toString(),
            friendId = turn.friendId,
            sourceTurnId = turn.id,
            sourceUserMessageId = turn.userMessageId,
            sourceRevision = sourceRevision,
            sourceRefs = batchSourceRefs(db, turn, sourceRevision),
            serviceId = resolved.service.id,
            serviceRevision = resolved.service.revision,
            keyGen = resolved.service.keyGen,
            prompt = intent.prompt,
            originalPrompt = intent.prompt,
            aspect = intent.aspect,
            state = ImageGenJob.STATE_AWAITING_CONFIRM,
            createdAt = now,
            size = resolved.binding.size,
            count = resolved.binding.count.coerceIn(1, 4),
            refImageIds = resolved.binding.refImageIds,
        )
        write(db, job)
        return job
    }

    /** Enqueues one queued job inside a transaction (kept for unit/integration helpers). */
    fun enqueueInTx(
        db: SQLiteDatabase,
        turn: ChatTurn,
        sourceRevision: Long,
        resolved: ResolvedImageGen,
        intent: ImageGenIntent,
        now: Long = System.currentTimeMillis(),
    ): ImageGenJob {
        val job = ImageGenJob(
            jobId = UUID.randomUUID().toString(),
            friendId = turn.friendId,
            sourceTurnId = turn.id,
            sourceUserMessageId = turn.userMessageId,
            sourceRevision = sourceRevision,
            sourceRefs = batchSourceRefs(db, turn, sourceRevision),
            serviceId = resolved.service.id,
            serviceRevision = resolved.service.revision,
            keyGen = resolved.service.keyGen,
            prompt = intent.prompt,
            originalPrompt = intent.prompt,
            aspect = intent.aspect,
            state = ImageGenJob.STATE_QUEUED,
            createdAt = now,
            size = resolved.binding.size,
            count = resolved.binding.count.coerceIn(1, 4),
            refImageIds = resolved.binding.refImageIds,
        )
        write(db, job)
        return job
    }

    /**
     * Cold-start recovery:
     * - Valid STATE_AWAITING_CONFIRM jobs stay awaiting confirmation; invalid ones are deleted.
     * - Interrupted QUEUED/RUNNING/CANCELLING jobs become STATE_FAILED (never auto-resend POST).
     */
    fun recoverInterrupted(
        db: SQLiteDatabase,
        isAwaitingValid: (SQLiteDatabase, ImageGenJob) -> Boolean = { _, _ -> false },
    ): List<ImageGenJob> {
        val jobs = listAll(db)
        val affected = mutableListOf<ImageGenJob>()
        for (job in jobs) {
            if (job.isTerminal) continue
            if (job.isAwaitingConfirm) {
                if (!isAwaitingValid(db, job)) {
                    delete(db, job.jobId)
                    affected += job
                }
            } else {
                val failed = job.copy(state = ImageGenJob.STATE_FAILED, errorText = "画图已中断")
                write(db, failed)
                affected += failed
            }
        }
        return affected
    }

    private fun cancelMatching(db: SQLiteDatabase, match: (ImageGenJob) -> Boolean): List<ImageGenJob> {
        val cancelled = mutableListOf<ImageGenJob>()
        for (job in listAll(db)) {
            if (!job.isTerminal && match(job)) {
                val updated = job.copy(state = ImageGenJob.STATE_CANCELLED, errorText = "")
                write(db, updated)
                cancelled += updated
            }
        }
        return cancelled
    }

    fun deleteByRole(db: SQLiteDatabase, friendId: String) {
        listAll(db).filter { it.friendId == friendId }.forEach { delete(db, it.jobId) }
    }

    fun invalidateByRole(db: SQLiteDatabase, friendId: String): List<ImageGenJob> =
        cancelMatching(db) { it.friendId == friendId }

    fun invalidateByService(db: SQLiteDatabase, serviceId: String): List<ImageGenJob> =
        cancelMatching(db) { it.serviceId == serviceId }

    fun invalidateByTurn(db: SQLiteDatabase, turnId: String): List<ImageGenJob> =
        cancelMatching(db) { it.sourceTurnId == turnId }

    fun invalidateBySource(db: SQLiteDatabase, friendId: String, userMessageIds: Set<Long>): List<ImageGenJob> =
        if (userMessageIds.isEmpty()) emptyList()
        else cancelMatching(db) { job ->
            job.friendId == friendId && job.effectiveSourceRefs().any { it.first in userMessageIds }
        }

    fun invalidateByRefIds(db: SQLiteDatabase, friendId: String, removedRefIds: Set<String>): List<ImageGenJob> =
        if (removedRefIds.isEmpty()) emptyList()
        else cancelMatching(db) { job ->
            job.friendId == friendId && job.refImageIds.any { it in removedRefIds }
        }

    fun invalidateAll(db: SQLiteDatabase): List<ImageGenJob> = cancelMatching(db) { true }

    /** Clears model-facing desc & source-link prefs for standalone assistant images tied to removed/edited user messages. */
    fun clearDescAndSourceByUserMessages(db: SQLiteDatabase, friendId: String, userMessageIds: Set<Long>) {
        if (userMessageIds.isEmpty()) return
        val hits = db.rawQuery(
            "SELECT key, value FROM preferences WHERE key LIKE ?",
            arrayOf("${ImageGenPrefs.SOURCE_PREFIX}%"),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val key = c.getString(0)
                    val msgId = key.removePrefix(ImageGenPrefs.SOURCE_PREFIX).toLongOrNull() ?: continue
                    val srcUserId = c.getString(1).substringBefore(':').toLongOrNull() ?: continue
                    if (srcUserId in userMessageIds) add(msgId)
                }
            }
        }
        for (msgId in hits) {
            val belongs = db.rawQuery(
                "SELECT 1 FROM messages WHERE id=? AND friend_id=? AND mine=0",
                arrayOf(msgId.toString(), friendId),
            ).use { it.moveToFirst() }
            if (belongs) {
                db.delete("preferences", "key IN (?,?)", arrayOf(ImageGenPrefs.descKey(msgId), ImageGenPrefs.sourceKey(msgId)))
            }
        }
    }

    /** Removes assistant image rows, role_assets blob, description pref, and cached preview file. */
    fun cleanupAssistantImage(db: SQLiteDatabase, friendId: String, messageId: Long) {
        val isStandaloneAssistant = db.rawQuery(
            """SELECT 1 FROM messages m
                WHERE m.id=? AND m.friend_id=? AND m.mine=0
                  AND NOT EXISTS(SELECT 1 FROM chat_turns t WHERE t.assistant_message_id=m.id)
                  AND NOT EXISTS(SELECT 1 FROM companion_receipts r WHERE r.message_id=m.id)
                  AND NOT EXISTS(SELECT 1 FROM research_tasks rt WHERE rt.message_id=m.id)""",
            arrayOf(messageId.toString(), friendId),
        ).use { it.moveToFirst() }
        if (!isStandaloneAssistant) return
        val path = db.rawQuery(
            "SELECT path FROM chat_images WHERE friend_id=? AND message_id=?",
            arrayOf(friendId, messageId.toString()),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        db.delete("chat_images", "friend_id=? AND message_id=?", arrayOf(friendId, messageId.toString()))
        if (!path.isNullOrEmpty()) {
            db.delete("role_assets", "friend_id=? AND path=?", arrayOf(friendId, path))
            if (path.startsWith("chat-images/") && path.endsWith("/original.json")) {
                val dirPrefix = path.substringBeforeLast('/') + "/part-%"
                db.delete("role_assets", "friend_id=? AND path LIKE ?", arrayOf(friendId, dirPrefix))
            }
        }
        db.delete("preferences", "key IN (?,?)", arrayOf(ImageGenPrefs.descKey(messageId), ImageGenPrefs.sourceKey(messageId)))
        if (!path.isNullOrEmpty()) ImageDisk.clearReadCache()
    }
}
