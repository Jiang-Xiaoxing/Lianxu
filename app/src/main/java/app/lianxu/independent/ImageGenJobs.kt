package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.util.UUID

/** Parsed intent emitted by the generate_image non-final chat tool. */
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
) {
    val isTerminal get() = state in setOf(STATE_COMPLETED, STATE_FAILED, STATE_CANCELLED)

    fun json(): JSONObject = JSONObject()
        .put("jobId", jobId)
        .put("friendId", friendId)
        .put("sourceTurnId", sourceTurnId)
        .put("sourceUserMessageId", sourceUserMessageId)
        .put("sourceRevision", sourceRevision)
        .put("serviceId", serviceId)
        .put("serviceRevision", serviceRevision)
        .put("keyGen", keyGen)
        .put("prompt", prompt)
        .put("aspect", aspect)
        .put("state", state)
        .put("pollPath", pollPath)
        .put("createdAt", createdAt)
        .put("errorText", errorText)

    companion object {
        const val STATE_QUEUED = "queued"
        const val STATE_RUNNING = "running"
        const val STATE_CANCELLING = "cancelling"
        const val STATE_COMPLETED = "completed"
        const val STATE_FAILED = "failed"
        const val STATE_CANCELLED = "cancelled"

        fun from(o: JSONObject): ImageGenJob? {
            val id = o.optString("jobId", "").takeIf { it.isNotBlank() } ?: return null
            val friend = o.optString("friendId", "").takeIf { it.isNotBlank() } ?: return null
            return ImageGenJob(
                jobId = id,
                friendId = friend,
                sourceTurnId = o.optString("sourceTurnId", ""),
                sourceUserMessageId = o.optLong("sourceUserMessageId", 0L),
                sourceRevision = o.optLong("sourceRevision", 1L),
                serviceId = o.optString("serviceId", ""),
                serviceRevision = o.optString("serviceRevision", ""),
                keyGen = o.optString("keyGen", ""),
                prompt = o.optString("prompt", ""),
                aspect = o.optString("aspect", "portrait"),
                state = o.optString("state", STATE_FAILED),
                pollPath = o.optString("pollPath", ""),
                createdAt = o.optLong("createdAt", 0L),
                errorText = o.optString("errorText", ""),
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
            "description" to "需要给对方画一张图或发一张场景照时，先发起本次工具调用（prompt 写清画面场景与细节，aspect 可选 portrait、square 或 landscape）；收到已排队的工具结果后，再正常回复文字，图片会在后台生成完成后自动发到聊天里。",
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

    /** Enqueues one job strictly inside the committed reply SQLite transaction. */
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
            serviceId = resolved.service.id,
            serviceRevision = resolved.service.revision,
            keyGen = resolved.service.keyGen,
            prompt = intent.prompt,
            aspect = intent.aspect,
            state = ImageGenJob.STATE_QUEUED,
            createdAt = now,
        )
        write(db, job)
        return job
    }

    /** Cold-start recovery: fail all unfinished jobs; never re-send paid POST requests. */
    fun recoverInterrupted(db: SQLiteDatabase): List<ImageGenJob> {
        val jobs = listAll(db)
        val interrupted = mutableListOf<ImageGenJob>()
        for (job in jobs) {
            if (!job.isTerminal) {
                val failed = job.copy(state = ImageGenJob.STATE_FAILED, errorText = "画图已中断")
                write(db, failed)
                interrupted += failed
            }
        }
        return interrupted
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
        else cancelMatching(db) { it.friendId == friendId && it.sourceUserMessageId in userMessageIds }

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
