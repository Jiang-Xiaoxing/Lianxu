package app.lianxu.independent

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/** Reuses the existing chat notification channel; silently skips when notifications are disabled. */
internal object ImageGenNotifications {
    const val TAG = "lianxu-image-gen"

    suspend fun post(store: Store, role: String, messageId: Long, reading: ((String) -> Boolean)?) {
        val context = store.applicationContext
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        val channel = CompanionNotifications.CHANNEL
        MessageNotifications.ensureChannel(manager)
        if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val name = withContext(Dispatchers.IO) { store.friends().find { it.id == role }?.name }.orEmpty().ifBlank { "角色" }
        val text = "$name 发来了一张图片"
        val avatar = withContext(Dispatchers.IO) { MessageNotifications.roleAvatar(store, role) }
        val open = Intent(context, MainActivity::class.java).apply {
            data = Uri.Builder().scheme("lianxu").authority("image-gen").appendPath(messageId.toString()).build()
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(CompanionNotifications.ROLE, role)
            putExtra(CompanionNotifications.MESSAGE, messageId)
        }
        val pending = PendingIntent.getActivity(
            context,
            messageId.toInt(),
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val now = System.currentTimeMillis()
        val notification = MessageNotifications.builder(context, role, messageId, name, pending, avatar, text)
            .setWhen(now)
            .setSortKey(MessageNotifications.sortKey(messageId, 0))
            .build()
        val summary = MessageNotifications.builder(context, role, messageId, name, pending, avatar, "角色发来新消息")
            .setGroupSummary(true)
            .setWhen(now)
            .build()
        withContext(Dispatchers.Main.immediate) {
            if (reading?.invoke(role) == true) return@withContext
            val message = Message(messageId, role, "", false, now)
            MessageNotifications.post(manager, TAG, message, MessageNotifications.Batch(listOf(notification), summary))
        }
    }
}

/** App-scoped async image generation runner: never blocks chatting or page switching. */
internal class ImageGenRuntime(
    private val store: Store,
    private val account: ImageGenAccount,
    private val client: ImageGenClient = ImageGenClient(),
    private val changed: suspend () -> Unit = {},
    private val isReadingChat: ((String) -> Boolean)? = null,
    private val appInForeground: (() -> Boolean)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val putImage: (SQLiteDatabase, String, Long, PendingChatImage) -> Unit = ChatImages::put,
) {
    internal data class CancelTarget(
        val jobId: String,
        val service: ImageGenService?,
        val secret: String,
        val pollPath: String,
    )
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val cancelledFlags = ConcurrentHashMap<String, Boolean>()
    private val _jobsByRole = MutableStateFlow<Map<String, List<ImageGenJob>>>(emptyMap())
    val jobsByRole: StateFlow<Map<String, List<ImageGenJob>>> = _jobsByRole.asStateFlow()

    fun recoverOnStart() {
        scope.launch {
            AppMutationGate.read {
                val db = store.writableDatabase
                db.beginTransaction()
                try {
                    ImageGenJobs.recoverInterrupted(db) { txDb, job ->
                        isJobContextAlive(txDb, job)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            refresh()
        }
    }

    fun refresh() {
        val grouped = AppMutationGate.read {
            ImageGenJobs.listAll(store.readableDatabase)
                .filter { !it.isTerminal || it.state == ImageGenJob.STATE_FAILED }
                .sortedBy { it.createdAt }
                .groupBy { it.friendId }
        }
        _jobsByRole.value = grouped
    }

    fun submit(job: ImageGenJob) {
        if (job.isAwaitingConfirm) {
            refresh()
            return
        }
        lateinit var running: Job
        running = scope.launch(start = CoroutineStart.LAZY) {
            try {
                execute(job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.failure("image_gen.job.failed", e)
                failIfUnfinished(job.jobId, "画图失败，请稍后重试")
            } finally {
                activeJobs.remove(job.jobId, running)
                cancelledFlags.remove(job.jobId)
                refresh()
            }
        }
        if (activeJobs.putIfAbsent(job.jobId, running) != null) {
            running.cancel()
            return
        }
        cancelledFlags[job.jobId] = false
        refresh()
        running.start()
    }

    private fun isLowSpace(e: Throwable): Boolean =
        e is android.database.sqlite.SQLiteFullException ||
            e.message.orEmpty().contains("存储空间不足") ||
            e.message.orEmpty().contains("SQLITE_FULL", ignoreCase = true)

    /** Atomically claims one awaiting-confirm job (guards double-tap), validates refs/service/source, then runs async. */
    fun confirmAndStart(
        jobId: String,
        editedPrompt: String,
        size: String,
        count: Int,
        selectedRefIds: List<String>,
        onError: (String) -> Unit = {},
    ) {
        val cleanPrompt = editedPrompt.trim()
        if (cleanPrompt.isEmpty() || cleanPrompt.length > 1500) {
            onError("画面描述长度须在 1～1500 字之间")
            return
        }
        val cleanSize = size.trim().take(40)
        val cleanCount = count.coerceIn(1, 4)
        val cleanRefs = selectedRefIds.filter(ImageGenRefFiles::validId).distinct().take(ImageGenRefFiles.MAX_REFS)

        lateinit var running: Job
        running = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val claimed = AppMutationGate.read {
                    val db = store.writableDatabase
                    db.beginTransaction()
                    try {
                        val cur = ImageGenJobs.read(db, jobId) ?: return@read (null to "画图草稿已不存在")
                        if (!cur.isAwaitingConfirm) return@read (null to "")
                        if (!isSourceAlive(db, cur) || !roleExists(db, cur.friendId)) {
                            ImageGenJobs.delete(db, jobId)
                            db.setTransactionSuccessful()
                            return@read (null to "对应对话已变化，画图已取消")
                        }
                        val svc = matchingReadyService(db, cur)
                        if (svc == null) {
                            ImageGenJobs.delete(db, jobId)
                            db.setTransactionSuccessful()
                            return@read (null to "画图服务已变化或密钥不可用")
                        }
                        val allowedRefs = cur.refImageIds.toSet()
                        if (cleanRefs.any { it !in allowedRefs }) {
                            return@read (null to "所选参考图已变化，请重新确认")
                        }
                        val activeBindingRefs = ImageGenPrefs.readRoleBinding(db, cur.friendId).refImageIds.toSet()
                        if (cleanRefs.any { it !in activeBindingRefs }) {
                            ImageGenJobs.delete(db, jobId)
                            db.setTransactionSuccessful()
                            return@read (null to "参考图已移除，画图已取消")
                        }
                        if (cleanRefs.isNotEmpty() && ImageGenRefFiles.loadInputs(store.applicationContext, cur.friendId, cleanRefs) == null) {
                            return@read (null to "所选参考图文件缺失，请重新勾选")
                        }
                        val queued = cur.copy(
                            state = ImageGenJob.STATE_QUEUED,
                            prompt = cleanPrompt,
                            originalPrompt = cur.originalPrompt.ifBlank { cur.prompt },
                            size = cleanSize,
                            count = cleanCount,
                            refImageIds = cleanRefs,
                            pollPath = "",
                            errorText = "",
                            createdAt = System.currentTimeMillis(),
                        )
                        ImageGenJobs.write(db, queued)
                        db.setTransactionSuccessful()
                        queued to ""
                    } finally {
                        db.endTransaction()
                    }
                }
                val job = claimed.first
                if (job == null) {
                    refresh()
                    if (claimed.second.isNotEmpty()) withContext(Dispatchers.Main.immediate) { onError(claimed.second) }
                    return@launch
                }
                cancelledFlags[jobId] = false
                refresh()
                execute(job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.failure("image_gen.job.failed", e)
                val msg = if (isLowSpace(e)) "手机存储空间不足，无法开始画图" else "画图失败，请稍后重试"
                failIfUnfinished(jobId, msg)
                withContext(Dispatchers.Main.immediate) { onError(msg) }
            } finally {
                activeJobs.remove(jobId, running)
                cancelledFlags.remove(jobId)
                refresh()
            }
        }
        if (activeJobs.putIfAbsent(jobId, running) != null) {
            running.cancel()
            return
        }
        running.start()
    }

    /** Returns a failed job to STATE_AWAITING_CONFIRM so the user reviews before any new POST request. */
    fun retry(jobId: String, onError: (String) -> Unit = {}) {
        scope.launch {
            try {
                AppMutationGate.read {
                    val db = store.writableDatabase
                    db.beginTransaction()
                    try {
                        val cur = ImageGenJobs.read(db, jobId)
                        if (cur == null || cur.state != ImageGenJob.STATE_FAILED) return@read
                        if (!isSourceAlive(db, cur) || !roleExists(db, cur.friendId)) {
                            ImageGenJobs.delete(db, jobId)
                            db.setTransactionSuccessful()
                            return@read
                        }
                        val binding = ImageGenPrefs.readRoleBinding(db, cur.friendId)
                        val svc = ImageGenPrefs.effectiveSelectedService(db)
                        if (!binding.enabled || svc == null || !account.isServiceReady(svc)) {
                            ImageGenJobs.write(
                                db,
                                cur.copy(state = ImageGenJob.STATE_FAILED, errorText = "请先在模型用途中配置画图服务并开启画图"),
                            )
                            db.setTransactionSuccessful()
                            return@read
                        }
                        val activeRefs = binding.refImageIds.toSet()
                        val existingRefs = cur.refImageIds.filter { refId ->
                            refId in activeRefs && ImageGenRefFiles.fileFor(store.applicationContext, cur.friendId, refId)?.isFile == true
                        }
                        val awaiting = cur.copy(
                            state = ImageGenJob.STATE_AWAITING_CONFIRM,
                            serviceId = svc.id,
                            serviceRevision = svc.revision,
                            keyGen = svc.keyGen,
                            refImageIds = existingRefs,
                            pollPath = "",
                            errorText = "",
                            createdAt = System.currentTimeMillis(),
                        )
                        ImageGenJobs.write(db, awaiting)
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.failure("image_gen.retry.failed", e)
                val msg = if (isLowSpace(e)) "手机存储空间不足，暂无法重试" else "重试失败，请稍后重试"
                runCatching {
                    AppMutationGate.read {
                        val db = store.writableDatabase
                        val cur = ImageGenJobs.read(db, jobId)
                        if (cur != null && cur.state == ImageGenJob.STATE_FAILED) {
                            ImageGenJobs.write(db, cur.copy(errorText = msg))
                        }
                    }
                }
                withContext(Dispatchers.Main.immediate) { onError(msg) }
            } finally {
                refresh()
            }
        }
    }

    private suspend fun execute(initial: ImageGenJob) {
        val resolved = resolveExact(initial)
        if (resolved == null) {
            markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "")
            return
        }
        val aliveBeforePost = AppMutationGate.read {
            val db = store.readableDatabase
            isSourceAlive(db, initial) && roleExists(db, initial.friendId)
        }
        if (!aliveBeforePost) {
            markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "")
            return
        }
        val refInputs = if (initial.refImageIds.isEmpty()) {
            emptyList()
        } else {
            ImageGenRefFiles.loadInputs(store.applicationContext, initial.friendId, initial.refImageIds)
                ?: run {
                    markState(initial.jobId, ImageGenJob.STATE_FAILED, "参考图已缺失，请重新确认")
                    return
                }
        }
        // Re-verify binding, burst sources, service version, and selected refs AFTER reading bytes, right before POST.
        val stillValidBeforePost = AppMutationGate.read {
            isJobContextAlive(store.readableDatabase, initial)
        }
        if (!stillValidBeforePost || isCancelled(initial.jobId)) {
            markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "")
            return
        }
        val runningJob = initial.copy(state = ImageGenJob.STATE_RUNNING)
        updateJob(runningJob)
        refresh()

        var sawPollPath = initial.pollPath.isNotBlank()
        val result = client.generate(
            service = resolved.service,
            secret = resolved.secret,
            prompt = initial.prompt,
            size = initial.size,
            count = initial.count,
            refImages = refInputs,
            onJobCreated = { pollPath ->
                sawPollPath = true
                AppMutationGate.read {
                    val db = store.writableDatabase
                    ImageGenJobs.read(db, initial.jobId)?.takeIf { !it.isTerminal }?.let {
                        ImageGenJobs.write(db, it.copy(state = ImageGenJob.STATE_RUNNING, pollPath = pollPath))
                    }
                }
            },
            cancelled = { isCancelled(initial.jobId) },
        )
        when (result) {
            is ImageGenResult.Failure -> {
                if (result.cancelled || isCancelled(initial.jobId)) {
                    markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "", notify = false)
                } else {
                    val secrets = if (resolved.secret.isBlank()) emptyList() else listOf(resolved.secret)
                    Diagnostics.event(
                        "image_gen.failed",
                        mapOf(
                            "phase" to if (sawPollPath) "poll" else "post",
                            "status" to result.status,
                            "message" to result.message,
                        ),
                        secrets = secrets,
                    )
                    markState(initial.jobId, ImageGenJob.STATE_FAILED, result.message, notify = false)
                }
            }
            is ImageGenResult.Success -> {
                try {
                    val committedIds = try {
                        waitAndDeliver(initial, result.images)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Diagnostics.failure("image_gen.deliver.failed", e)
                        val lowSpace = e is android.database.sqlite.SQLiteFullException ||
                            e.message.orEmpty().contains("存储空间不足")
                        val msg = if (lowSpace) "手机存储空间不足，图片保存失败" else "图片保存失败，请稍后重试"
                        markState(initial.jobId, ImageGenJob.STATE_FAILED, msg, notify = false)
                        return
                    }
                    if (!committedIds.isNullOrEmpty()) {
                        AppMutationGate.read {
                            ImageGenJobs.delete(store.writableDatabase, initial.jobId)
                        }
                        refresh()
                        changed()
                        val reading = isReadingChat?.let { fn ->
                            if (appInForeground?.invoke() == false) false else fn(initial.friendId)
                        }
                        if (reading != true) {
                            runCatching { ImageGenNotifications.post(store, initial.friendId, committedIds.last(), isReadingChat) }
                        }
                    } else {
                        markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "")
                    }
                } finally {
                    result.images.forEach { runCatching { it.close() } }
                }
            }
        }
    }

    private fun resolveExact(job: ImageGenJob): ResolvedImageGen? {
        val resolved = account.resolveForRole(job.friendId) ?: return null
        if (resolved.service.id != job.serviceId) return null
        if (resolved.service.revision != job.serviceRevision) return null
        if (resolved.service.keyGen != job.keyGen) return null
        return resolved
    }

    private fun roleExists(db: SQLiteDatabase, friendId: String): Boolean =
        db.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(friendId)).use { it.moveToFirst() }

    private fun matchingReadyService(db: SQLiteDatabase, job: ImageGenJob): ImageGenService? {
        val binding = ImageGenPrefs.readRoleBinding(db, job.friendId)
        val selectedId = ImageGenPrefs.effectiveSelectedServiceId(db)
        if (!binding.enabled || selectedId != job.serviceId) return null
        val svc = ImageGenPrefs.readServices(db).firstOrNull { it.id == job.serviceId } ?: return null
        if (svc.revision != job.serviceRevision || svc.keyGen != job.keyGen) return null
        if (!account.isServiceReady(svc)) return null
        return svc
    }

    private fun isJobContextAlive(db: SQLiteDatabase, job: ImageGenJob): Boolean {
        if (!roleExists(db, job.friendId) || !isSourceAlive(db, job) || matchingReadyService(db, job) == null) return false
        if (job.refImageIds.isEmpty()) return true
        val activeRefs = ImageGenPrefs.readRoleBinding(db, job.friendId).refImageIds.toSet()
        return job.refImageIds.all { refId ->
            refId in activeRefs && ImageGenRefFiles.fileFor(store.applicationContext, job.friendId, refId)?.isFile == true
        }
    }

    private fun isCancelled(jobId: String): Boolean {
        if (cancelledFlags[jobId] == true) return true
        val stored = AppMutationGate.read { ImageGenJobs.read(store.readableDatabase, jobId) }
        return stored == null || stored.isTerminal || stored.state == ImageGenJob.STATE_CANCELLING
    }

    private fun isSourceAlive(db: SQLiteDatabase, job: ImageGenJob): Boolean {
        val turnOk = db.rawQuery(
            """SELECT 1 FROM chat_turns t
                JOIN messages u ON u.id = t.user_message_id
                LEFT JOIN message_state us ON us.message_id = u.id
                WHERE t.id = ? AND t.friend_id = ? AND t.source_revision = ?
                  AND t.state = 'COMPLETED' AND COALESCE(us.deleted, 0) = 0""",
            arrayOf(job.sourceTurnId, job.friendId, job.sourceRevision.toString()),
        ).use { it.moveToFirst() }
        if (!turnOk) return false
        for ((msgId, expectedRev) in job.effectiveSourceRefs()) {
            val rowOk = db.rawQuery(
                """SELECT 1 FROM chat_turns t
                    JOIN messages m ON m.id = t.user_message_id
                    LEFT JOIN message_state s ON s.message_id = m.id
                    WHERE t.friend_id = ? AND t.user_message_id = ?
                      AND t.source_revision = ? AND m.mine = 1
                      AND COALESCE(s.deleted, 0) = 0""",
                arrayOf(job.friendId, msgId.toString(), expectedRev.toString()),
            ).use { it.moveToFirst() }
            if (!rowOk) return false
        }
        return true
    }

    /** Waits until the role has no PENDING chat_turn, then commits all images atomically using originalPrompt only. */
    private suspend fun waitAndDeliver(job: ImageGenJob, images: List<PendingChatImage>): List<Long>? {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (isCancelled(job.jobId)) return null
            val delivered = AppMutationGate.read {
                val db = store.writableDatabase
                db.beginTransaction()
                try {
                    val fresh = ImageGenJobs.read(db, job.jobId)
                    if (fresh == null || fresh.isTerminal || fresh.state == ImageGenJob.STATE_CANCELLING) {
                        return@read emptyList<Long>()
                    }
                    if (!isJobContextAlive(db, fresh)) return@read emptyList<Long>()

                    val pendingTurn = db.rawQuery(
                        "SELECT 1 FROM chat_turns WHERE friend_id=? AND state='PENDING' LIMIT 1",
                        arrayOf(fresh.friendId),
                    ).use { it.moveToFirst() }
                    if (pendingTurn) return@read null

                    val modelFacingDesc = fresh.originalPrompt.ifBlank { fresh.prompt }
                    val now = System.currentTimeMillis()
                    val msgIds = mutableListOf<Long>()
                    images.forEachIndexed { idx, image ->
                        val msgId = db.insertOrThrow(
                            "messages",
                            null,
                            ContentValues().apply {
                                put("friend_id", fresh.friendId)
                                put("mine", 0)
                                put("body", "")
                                put("created", now + idx)
                            },
                        )
                        putImage(db, fresh.friendId, msgId, image)
                        // Strictly persist originalPrompt so user edits in the confirm dialog never leak into context/backup.
                        ImageGenPrefs.writeDesc(db, msgId, modelFacingDesc)
                        ImageGenPrefs.writeSource(db, msgId, fresh.sourceUserMessageId, fresh.sourceRevision)
                        msgIds += msgId
                    }
                    ImageGenJobs.write(db, fresh.copy(state = ImageGenJob.STATE_COMPLETED, pollPath = ""))
                    db.setTransactionSuccessful()
                    msgIds
                } finally {
                    db.endTransaction()
                }
            }
            if (delivered != null) return delivered.takeIf { it.isNotEmpty() }
            delay(150L)
        }
    }

    private fun updateJob(job: ImageGenJob) {
        AppMutationGate.read {
            val db = store.writableDatabase
            val cur = ImageGenJobs.read(db, job.jobId)
            if (cur != null && !cur.isTerminal && cur.state != ImageGenJob.STATE_CANCELLING) {
                ImageGenJobs.write(db, job)
            }
        }
    }

    private fun failIfUnfinished(jobId: String, message: String) {
        runCatching {
            AppMutationGate.read {
                val db = store.writableDatabase
                val cur = ImageGenJobs.read(db, jobId) ?: return@read
                if (!cur.isTerminal && cur.state != ImageGenJob.STATE_CANCELLING) {
                    ImageGenJobs.write(db, cur.copy(state = ImageGenJob.STATE_FAILED, errorText = message))
                }
            }
        }
    }

    private fun markState(jobId: String, state: String, errorText: String, notify: Boolean = true) {
        runCatching {
            AppMutationGate.read {
                val db = store.writableDatabase
                val cur = ImageGenJobs.read(db, jobId) ?: return@read
                if (cur.state == ImageGenJob.STATE_COMPLETED) return@read
                if (state == ImageGenJob.STATE_CANCELLED) {
                    ImageGenJobs.delete(db, jobId)
                } else {
                    ImageGenJobs.write(db, cur.copy(state = state, errorText = errorText))
                }
            }
        }
        if (notify) refresh()
    }

    fun cancel(jobId: String) {
        cancelledFlags[jobId] = true
        val snapshot = AppMutationGate.read {
            val db = store.writableDatabase
            val job = ImageGenJobs.read(db, jobId) ?: return@read null
            if (!job.isTerminal) {
                runCatching { ImageGenJobs.write(db, job.copy(state = ImageGenJob.STATE_CANCELLING)) }
            }
            val exactCred = if (job.pollPath.isNotBlank()) {
                account.secretForExact(job.serviceId, job.serviceRevision, job.keyGen)
            } else null
            job to exactCred
        }
        activeJobs[jobId]?.cancel()
        if (snapshot != null && snapshot.first.pollPath.isNotBlank()) {
            val pollPath = snapshot.first.pollPath
            val exact = snapshot.second
            scope.launch {
                if (exact != null && (!exact.first.hasKey || exact.second.isNotBlank())) {
                    client.cancelPollPath(exact.first, exact.second, pollPath)
                }
                markState(jobId, ImageGenJob.STATE_CANCELLED, "")
            }
        } else {
            markState(jobId, ImageGenJob.STATE_CANCELLED, "")
        }
    }

    fun dismissFailed(jobId: String) {
        AppMutationGate.read { ImageGenJobs.delete(store.writableDatabase, jobId) }
        refresh()
    }

    fun cancelForRole(friendId: String) {
        val jobs = AppMutationGate.read { ImageGenJobs.invalidateByRole(store.writableDatabase, friendId) }
        jobs.forEach { cancel(it.jobId) }
        refresh()
    }

    fun cancelForService(serviceId: String) {
        val jobs = AppMutationGate.read { ImageGenJobs.invalidateByService(store.writableDatabase, serviceId) }
        jobs.forEach { cancel(it.jobId) }
        refresh()
    }

    fun cancelBySource(friendId: String, userMessageIds: Set<Long>) {
        val jobs = AppMutationGate.read { ImageGenJobs.invalidateBySource(store.writableDatabase, friendId, userMessageIds) }
        jobs.forEach { cancel(it.jobId) }
        refresh()
    }

    fun syncCancelled() {
        val ids = activeJobs.keys.toList()
        val cancelledIds = if (ids.isEmpty()) emptyList() else AppMutationGate.read {
            val db = store.readableDatabase
            ids.filter { id ->
                val job = ImageGenJobs.read(db, id)
                job == null || job.state == ImageGenJob.STATE_CANCELLED || job.state == ImageGenJob.STATE_CANCELLING
            }
        }
        if (cancelledIds.isNotEmpty()) {
            cancelledIds.forEach(::cancel)
        }
        refresh()
    }

    fun captureActiveTargetsForService(serviceId: String): List<CancelTarget> = AppMutationGate.read {
        val db = store.readableDatabase
        ImageGenJobs.listAll(db)
            .filter { !it.isTerminal && it.serviceId == serviceId }
            .map { job ->
                val exact = account.secretForExact(job.serviceId, job.serviceRevision, job.keyGen)
                CancelTarget(job.jobId, exact?.first, exact?.second.orEmpty(), job.pollPath)
            }
    }

    fun captureActiveTargets(friendId: String? = null): List<CancelTarget> = AppMutationGate.read {
        val db = store.readableDatabase
        ImageGenJobs.listAll(db)
            .filter { !it.isTerminal && (friendId == null || it.friendId == friendId) }
            .map { job ->
                val exact = account.secretForExact(job.serviceId, job.serviceRevision, job.keyGen)
                CancelTarget(job.jobId, exact?.first, exact?.second.orEmpty(), job.pollPath)
            }
    }

    fun cancelCapturedAfterCommit(targets: List<CancelTarget>) {
        targets.forEach { t ->
            cancelledFlags[t.jobId] = true
            activeJobs[t.jobId]?.cancel()
            val storedPoll = AppMutationGate.read {
                val db = store.writableDatabase
                val cur = ImageGenJobs.read(db, t.jobId)
                val poll = t.pollPath.ifBlank { cur?.pollPath.orEmpty() }
                if (cur != null) ImageGenJobs.delete(db, t.jobId)
                poll
            }
            if (storedPoll.isNotBlank() && t.service != null && (!t.service.hasKey || t.secret.isNotBlank())) {
                scope.launch {
                    client.cancelPollPath(t.service, t.secret, storedPoll)
                }
            }
        }
        refresh()
    }

    fun cancelAll() {
        val jobs = AppMutationGate.read {
            ImageGenJobs.listAll(store.readableDatabase).filter { !it.isTerminal }
        }
        jobs.forEach { cancel(it.jobId) }
        refresh()
    }

    fun stop() {
        activeJobs.values.forEach { it.cancel() }
        activeJobs.clear()
    }
}
