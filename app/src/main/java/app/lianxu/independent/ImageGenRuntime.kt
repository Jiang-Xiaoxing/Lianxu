package app.lianxu.independent

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Intent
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
    private val putImage: (android.database.sqlite.SQLiteDatabase, String, Long, PendingChatImage) -> Unit = ChatImages::put,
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
                    ImageGenJobs.recoverInterrupted(db)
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

    fun retry(jobId: String) {
        lateinit var running: Job
        running = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val targetFriend = AppMutationGate.read {
                    ImageGenJobs.read(store.readableDatabase, jobId)
                        ?.takeIf { it.state == ImageGenJob.STATE_FAILED }
                        ?.friendId
                } ?: return@launch
                val resolved = account.resolveForRole(targetFriend)
                val retried = AppMutationGate.read {
                    val db = store.writableDatabase
                    db.beginTransaction()
                    try {
                        val cur = ImageGenJobs.read(db, jobId)
                        if (cur == null || cur.state != ImageGenJob.STATE_FAILED || cur.friendId != targetFriend) {
                            return@read null
                        }
                        val sourceOk = isSourceAlive(db, cur)
                        if (!sourceOk) {
                            ImageGenJobs.delete(db, jobId)
                            db.setTransactionSuccessful()
                            return@read null
                        }
                        val binding = ImageGenPrefs.readRoleBinding(db, cur.friendId)
                        val selectedId = ImageGenPrefs.effectiveSelectedServiceId(db)
                        val svc = resolved?.let { r -> ImageGenPrefs.readServices(db).firstOrNull { it.id == r.service.id } }
                        if (resolved == null || !binding.enabled || selectedId != resolved.service.id ||
                            svc == null || svc.revision != resolved.service.revision || svc.keyGen != resolved.service.keyGen
                        ) {
                            ImageGenJobs.write(db, cur.copy(state = ImageGenJob.STATE_FAILED, errorText = "请先在模型用途中配置画图服务并开启画图"))
                            db.setTransactionSuccessful()
                            return@read null
                        }
                        val next = cur.copy(
                            state = ImageGenJob.STATE_QUEUED,
                            serviceId = resolved.service.id,
                            serviceRevision = resolved.service.revision,
                            keyGen = resolved.service.keyGen,
                            pollPath = "",
                            errorText = "",
                            createdAt = System.currentTimeMillis(),
                        )
                        ImageGenJobs.write(db, next)
                        db.setTransactionSuccessful()
                        next
                    } finally {
                        db.endTransaction()
                    }
                }
                if (retried == null) return@launch
                cancelledFlags[jobId] = false
                refresh()
                execute(retried)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.failure("image_gen.job.failed", e)
                failIfUnfinished(jobId, "画图失败，请稍后重试")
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

    private suspend fun execute(initial: ImageGenJob) {
        val resolved = resolveExact(initial)
        if (resolved == null) {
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
            aspect = initial.aspect,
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
                    Diagnostics.event(
                        "image_gen.failed",
                        mapOf(
                            "phase" to if (sawPollPath) "poll" else "post",
                            "status" to result.status,
                            "message" to result.message,
                        ),
                        secrets = listOf(resolved.secret),
                    )
                    markState(initial.jobId, ImageGenJob.STATE_FAILED, result.message, notify = false)
                }
            }
            is ImageGenResult.Success -> {
                result.image.use { img ->
                    val committedId = try {
                        waitAndDeliver(initial, img)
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
                    if (committedId != null) {
                        AppMutationGate.read {
                            val db = store.writableDatabase
                            ImageGenJobs.delete(db, initial.jobId)
                        }
                        refresh()
                        changed()
                        val reading = isReadingChat?.let { fn ->
                            if (appInForeground?.invoke() == false) false else fn(initial.friendId)
                        }
                        if (reading != true) {
                            runCatching { ImageGenNotifications.post(store, initial.friendId, committedId, isReadingChat) }
                        }
                    } else if (isCancelled(initial.jobId)) {
                        markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "")
                    } else {
                        markState(initial.jobId, ImageGenJob.STATE_CANCELLED, "")
                    }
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

    private fun isCancelled(jobId: String): Boolean {
        if (cancelledFlags[jobId] == true) return true
        val stored = AppMutationGate.read { ImageGenJobs.read(store.readableDatabase, jobId) }
        return stored == null || stored.isTerminal || stored.state == ImageGenJob.STATE_CANCELLING
    }

    private fun isSourceAlive(db: android.database.sqlite.SQLiteDatabase, job: ImageGenJob): Boolean =
        db.rawQuery(
            """SELECT 1 FROM chat_turns t
                JOIN messages u ON u.id = t.user_message_id
                LEFT JOIN message_state us ON us.message_id = u.id
                WHERE t.id = ? AND t.friend_id = ? AND t.source_revision = ?
                  AND t.state = 'COMPLETED' AND COALESCE(us.deleted, 0) = 0""",
            arrayOf(job.sourceTurnId, job.friendId, job.sourceRevision.toString()),
        ).use { it.moveToFirst() }

    /** Waits until the role has no PENDING chat_turn, then commits atomically without bumping global dataRevision. */
    private suspend fun waitAndDeliver(job: ImageGenJob, image: PendingChatImage): Long? {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (isCancelled(job.jobId)) return null
            val delivered = AppMutationGate.read {
                val db = store.writableDatabase
                db.beginTransaction()
                try {
                    val fresh = ImageGenJobs.read(db, job.jobId)
                    if (fresh == null || fresh.isTerminal || fresh.state == ImageGenJob.STATE_CANCELLING) {
                        return@read -1L
                    }
                    // Verify role exists and global selected service + role switch + keyGen still match exactly.
                    val roleExists = db.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(fresh.friendId)).use { it.moveToFirst() }
                    if (!roleExists) return@read -1L
                    val binding = ImageGenPrefs.readRoleBinding(db, fresh.friendId)
                    val selectedId = ImageGenPrefs.effectiveSelectedServiceId(db)
                    if (!binding.enabled || selectedId != fresh.serviceId) {
                        return@read -1L
                    }
                    val svc = ImageGenPrefs.readServices(db).firstOrNull { it.id == fresh.serviceId }
                    if (svc == null || svc.revision != fresh.serviceRevision || svc.keyGen != fresh.keyGen) {
                        return@read -1L
                    }
                    // Verify source turn & user message are alive and unchanged.
                    if (!isSourceAlive(db, fresh)) return@read -1L

                    // Wait for any active ordinary chat turn before publishing to preserve prompt stamp.
                    val pendingTurn = db.rawQuery(
                        "SELECT 1 FROM chat_turns WHERE friend_id=? AND state='PENDING' LIMIT 1",
                        arrayOf(fresh.friendId),
                    ).use { it.moveToFirst() }
                    if (pendingTurn) return@read 0L

                    val msgId = db.insertOrThrow(
                        "messages",
                        null,
                        ContentValues().apply {
                            put("friend_id", fresh.friendId)
                            put("mine", 0)
                            put("body", "")
                            put("created", System.currentTimeMillis())
                        },
                    )
                    putImage(db, fresh.friendId, msgId, image)
                    ImageGenPrefs.writeDesc(db, msgId, fresh.prompt)
                    ImageGenPrefs.writeSource(db, msgId, fresh.sourceUserMessageId, fresh.sourceRevision)
                    ImageGenJobs.write(db, fresh.copy(state = ImageGenJob.STATE_COMPLETED, pollPath = ""))
                    db.setTransactionSuccessful()
                    msgId
                } finally {
                    db.endTransaction()
                }
            }
            if (delivered > 0L) return delivered
            if (delivered < 0L) return null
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
        if (notify) refresh()
    }

    fun cancel(jobId: String) {
        cancelledFlags[jobId] = true
        val snapshot = AppMutationGate.read {
            val db = store.writableDatabase
            val job = ImageGenJobs.read(db, jobId) ?: return@read null
            if (!job.isTerminal) {
                ImageGenJobs.write(db, job.copy(state = ImageGenJob.STATE_CANCELLING))
            }
            job
        }
        activeJobs[jobId]?.cancel()
        if (snapshot != null && snapshot.pollPath.isNotBlank()) {
            scope.launch {
                val svc = account.service(snapshot.serviceId)
                val key = account.secret(snapshot.serviceId)
                if (svc != null && key.isNotBlank()) {
                    client.cancelPollPath(svc, key, snapshot.pollPath)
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
        if (ids.isEmpty()) return
        val cancelledIds = AppMutationGate.read {
            val db = store.readableDatabase
            ids.filter { id ->
                val job = ImageGenJobs.read(db, id)
                job == null || job.state == ImageGenJob.STATE_CANCELLED || job.state == ImageGenJob.STATE_CANCELLING
            }
        }
        if (cancelledIds.isNotEmpty()) {
            cancelledIds.forEach(::cancel)
            refresh()
        }
    }

    fun captureActiveTargets(friendId: String? = null): List<CancelTarget> {
        val snapshot = AppMutationGate.read {
            val db = store.readableDatabase
            val services = ImageGenPrefs.readServices(db).associateBy { it.id }
            ImageGenJobs.listAll(db)
                .filter { !it.isTerminal && (friendId == null || it.friendId == friendId) }
                .map { it to services[it.serviceId] }
        }
        return snapshot.map { (job, svc) ->
            val key = if (svc != null) account.secret(svc.id) else ""
            CancelTarget(job.jobId, svc, key, job.pollPath)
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
            if (storedPoll.isNotBlank() && t.service != null && t.secret.isNotBlank()) {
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
