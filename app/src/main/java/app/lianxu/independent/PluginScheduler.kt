package app.lianxu.independent

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

internal interface PluginDailyScheduleData {
    fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long): Boolean
}

internal class SqlitePluginDailyScheduleData(private val store: Store) : PluginDailyScheduleData {
    override fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long): Boolean =
        AppMutationGate.read {
            val rows = ChatLedger(store).completedWithOrphans(store.readableDatabase, roleId).first
            rows.any { it.created >= startMs && it.created < endMs && (it.text.isNotBlank() || it.sticker != null || it.image != null) }
        }
}

internal data class PluginDailyWindow(
    val targetDate: String,
    val startMs: Long,
    val endMs: Long,
    val zoneId: String,
)

internal data class PluginScheduleRunOutcome(
    val pluginId: String,
    val roleId: String,
    val scheduleId: String,
    val targetDate: String,
    val status: String, // "done" | "skipped_empty" | "skipped_duplicate" | "reconciled" | "disabled" | "failed"
    val error: String = "",
)

/**
 * Pure JVM-testable daily schedule runner:
 * - DST-safe previous local day window via two atStartOfDay(zone) calls;
 * - skips empty chat days without invoking JS/LLM or spending quota;
 * - deduplicates by (pluginId, roleId, scheduleId, targetDate);
 * - reconciles PluginStore completion marker <-> SQLite run ledger on cold start/entry.
 */
internal class PluginDailySchedulerEngine(
    private val rootDir: File,
    private val registry: PluginRegistry,
    private val data: PluginDailyScheduleData,
    private val jsExecutor: PluginJsExecutor,
    private val roleIdsProvider: () -> List<String>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    companion object {
        private val gson = Gson()
        fun completionKey(scheduleId: String): String =
            "schedule_done:$scheduleId".take(PluginStore.MAX_KEY_LEN)

        fun legacyCompletionKey(scheduleId: String, targetDate: String): String =
            "schedule_done:$scheduleId:$targetDate".take(PluginStore.MAX_KEY_LEN)

        fun legacyCompletionPrefix(scheduleId: String): String =
            "schedule_done:$scheduleId:"

        /** DST-safe delay (ms) until next local calendar day 06:05. */
        fun nextMorningDelayMillis(nowMs: Long, zone: ZoneId): Long {
            val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zone)
            val nextMorning = nowZdt.toLocalDate().plusDays(1).atTime(6, 5).atZone(zone)
            return (nextMorning.toInstant().toEpochMilli() - nowMs).coerceAtLeast(60_000L)
        }

        /** DST-safe local previous-day range [yesterdayStart, todayStart). */
        fun previousDayWindow(nowMs: Long, zoneId: ZoneId): PluginDailyWindow {
            val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
            val yesterday = today.minusDays(1)
            val startMs = yesterday.atStartOfDay(zoneId).toInstant().toEpochMilli()
            val endMs = today.atStartOfDay(zoneId).toInstant().toEpochMilli()
            return PluginDailyWindow(
                targetDate = yesterday.toString(),
                startMs = startMs,
                endMs = endMs,
                zoneId = zoneId.id,
            )
        }
    }

    private fun storeHasCompletion(snap: PluginStore.Snapshot, scheduleId: String, targetDate: String): Boolean {
        if (snap.corrupt) return false
        val rolling = snap.entries[completionKey(scheduleId)]
        if (rolling != null && rolling.isJsonObject) {
            val obj = rolling.asJsonObject
            val lastDate = obj["lastDate"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            if (lastDate == targetDate) return true
            val recent = obj["recent"]?.takeIf { it.isJsonArray }?.asJsonArray
            if (recent != null && recent.any { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == targetDate }) {
                return true
            }
        }
        val legacy = snap.entries[legacyCompletionKey(scheduleId, targetDate)] ?: return false
        return when {
            legacy.isJsonPrimitive && legacy.asJsonPrimitive.isBoolean -> legacy.asBoolean
            legacy.isJsonPrimitive && legacy.asJsonPrimitive.isString -> legacy.asString.isNotBlank()
            legacy.isJsonObject -> {
                val d = legacy.asJsonObject["done"]
                if (d != null) d.isJsonPrimitive && d.asJsonPrimitive.isBoolean && d.asBoolean
                else legacy.asJsonObject["date"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString == targetDate
            }
            else -> false
        }
    }

    /** Reconcile PluginStore completion markers (rolling & legacy) against SQLite run records. */
    fun reconcileRoleSchedule(pluginId: String, roleId: String, scheduleId: String, targetDate: String): Boolean {
        val snap = PluginStore.read(rootDir, pluginId, roleId)
        if (!storeHasCompletion(snap, scheduleId, targetDate)) return false
        val existing = registry.scheduleRun(pluginId, roleId, scheduleId)
        if (existing?.targetDate != targetDate || existing.status != "done") {
            registry.saveScheduleRun(
                pluginId,
                roleId,
                scheduleId,
                PluginScheduleRunRecord(
                    targetDate = targetDate,
                    status = "done",
                    updatedAt = clock(),
                    storageVersion = snap.version,
                    note = "reconciled_from_store",
                ),
            )
        }
        return true
    }

    suspend fun runDueSchedules(onlyPluginId: String? = null, onlyRoleId: String? = null): List<PluginScheduleRunOutcome> =
        withContext(Dispatchers.IO) {
            val window = previousDayWindow(clock(), zone())
            val outcomes = mutableListOf<PluginScheduleRunOutcome>()
            val plugins = runCatching { registry.list() }.getOrElse { return@withContext emptyList() }
                .filter { it.enabled && it.approvedPermissions.schedules && it.manifest.schedules.isNotEmpty() }
                .filter { onlyPluginId == null || it.id == onlyPluginId }
            val roles = roleIdsProvider().filter { onlyRoleId == null || it == onlyRoleId }.distinct()

            for (plugin in plugins) {
                if (!registry.isScheduleEnabled(plugin.id)) {
                    for (roleId in roles) {
                        val binding = registry.roleBindings(roleId)
                        if (plugin.id !in binding.enabledPluginIds) continue
                        for (sched in plugin.manifest.schedules) {
                            outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, "disabled")
                        }
                    }
                    continue
                }
                for (roleId in roles) {
                    val binding = registry.roleBindings(roleId)
                    if (plugin.id !in binding.enabledPluginIds) continue
                    val frozenGen = plugin.installGen
                    val frozenRoleGen = binding.roleBindingGen
                    val guard: () -> Boolean = {
                        val live = runCatching { registry.get(plugin.id) }.getOrNull()
                        val liveRole = runCatching { registry.roleBindings(roleId) }.getOrNull()
                        live != null && live.enabled && live.installGen == frozenGen &&
                            live.approvedPermissions.schedules && registry.isScheduleEnabled(plugin.id) &&
                            liveRole != null && liveRole.roleBindingGen == frozenRoleGen &&
                            plugin.id in liveRole.enabledPluginIds
                    }
                    for (sched in plugin.manifest.schedules) {
                        if (!guard()) break
                        try {
                            val prior = registry.scheduleRun(plugin.id, roleId, sched.id)
                            if (prior?.targetDate == window.targetDate && prior.status in setOf("done", "skipped_empty", "unknown_outcome")) {
                                outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, "skipped_duplicate")
                                continue
                            }
                            if (reconcileRoleSchedule(plugin.id, roleId, sched.id, window.targetDate)) {
                                outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, "reconciled")
                                continue
                            }
                            // Only inspect chat activity when the plugin both holds data.chat and explicitly declares requireChatActivity.
                            if (plugin.approvedPermissions.dataChat && sched.requireChatActivity &&
                                !data.hasVisibleMessages(roleId, window.startMs, window.endMs)
                            ) {
                                registry.saveScheduleRun(
                                    plugin.id,
                                    roleId,
                                    sched.id,
                                    PluginScheduleRunRecord(
                                        targetDate = window.targetDate,
                                        status = "skipped_empty",
                                        updatedAt = clock(),
                                        note = "no_visible_messages",
                                    ),
                                )
                                outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, "skipped_empty")
                                continue
                            }
                            val argsJson = gson.toJson(
                                mapOf(
                                    "scheduleId" to sched.id,
                                    "kind" to sched.kind,
                                    "targetDate" to window.targetDate,
                                    "startMs" to window.startMs,
                                    "endMs" to window.endMs,
                                    "zoneId" to window.zoneId,
                                    "completionKey" to completionKey(sched.id),
                                    "legacyCompletionPrefix" to legacyCompletionPrefix(sched.id),
                                )
                            )
                            val res = runCatching {
                                jsExecutor.execute(plugin, sched.script, sched.exportName, argsJson, roleId, guard)
                            }.getOrElse { Result.failure(it) }
                            val postPrior = registry.scheduleRun(plugin.id, roleId, sched.id)
                            val dispatchedUnknown = postPrior?.targetDate == window.targetDate && postPrior.status == "unknown_outcome"
                            if (res.isSuccess) {
                                val snap = PluginStore.read(rootDir, plugin.id, roleId)
                                val markedDone = storeHasCompletion(snap, sched.id, window.targetDate)
                                val parsedObj = runCatching {
                                    JsonParser.parseString(res.getOrThrow()).asJsonObject
                                }.getOrNull()
                                val parsedStatus = parsedObj?.get("status")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                                val parsedNote = parsedObj?.get("error")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                                    ?: parsedObj?.get("note")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                                val finalStatus = when {
                                    parsedStatus == "unknown_outcome" -> "unknown_outcome"
                                    parsedStatus == "skipped_empty" && !dispatchedUnknown -> "skipped_empty"
                                    markedDone || parsedStatus == "done" || parsedStatus == "ok" -> "done"
                                    dispatchedUnknown -> "unknown_outcome"
                                    else -> "failed"
                                }
                                val finalNote = if (finalStatus == "failed") {
                                    Diagnostics.redact(parsedNote.orEmpty()).ifBlank { parsedStatus ?: "missing_completion_status" }.take(160)
                                } else {
                                    Diagnostics.redact(parsedNote.orEmpty()).take(160)
                                }
                                registry.saveScheduleRun(
                                    plugin.id,
                                    roleId,
                                    sched.id,
                                    PluginScheduleRunRecord(
                                        targetDate = window.targetDate,
                                        status = finalStatus,
                                        updatedAt = clock(),
                                        storageVersion = snap.version.takeIf { !snap.corrupt },
                                        note = finalNote,
                                    ),
                                )
                                outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, finalStatus, finalNote)
                            } else {
                                val errMsg = Diagnostics.redact(res.exceptionOrNull()?.message.orEmpty()).take(160)
                                // Never downgrade a pre-persisted dispatched unknown_outcome to failed (which would auto-retry).
                                val failStatus = if (dispatchedUnknown || errMsg.contains("unknown_outcome", ignoreCase = true)) {
                                    "unknown_outcome"
                                } else {
                                    "failed"
                                }
                                registry.saveScheduleRun(
                                    plugin.id,
                                    roleId,
                                    sched.id,
                                    PluginScheduleRunRecord(
                                        targetDate = window.targetDate,
                                        status = failStatus,
                                        updatedAt = clock(),
                                        note = errMsg,
                                    ),
                                )
                                outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, failStatus, errMsg)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val errMsg = Diagnostics.redact(e.message.orEmpty()).ifBlank { "schedule_error" }.take(160)
                            runCatching {
                                val postPrior = registry.scheduleRun(plugin.id, roleId, sched.id)
                                val st = if (postPrior?.targetDate == window.targetDate && postPrior.status == "unknown_outcome") "unknown_outcome" else "failed"
                                registry.saveScheduleRun(
                                    plugin.id,
                                    roleId,
                                    sched.id,
                                    PluginScheduleRunRecord(window.targetDate, st, clock(), note = errMsg),
                                )
                                outcomes += PluginScheduleRunOutcome(plugin.id, roleId, sched.id, window.targetDate, st, errMsg)
                            }
                        }
                    }
                }
            }
            outcomes
        }
}

/** WorkManager scheduler waking daily plugin jobs with CONNECTED constraint; never blocks main chat. */
internal object PluginScheduler {
    private const val UNIQUE_WORK = "plugin-daily-schedules"
    private val scheduling = Mutex()

    suspend fun enqueue(
        context: Context,
        store: Store,
        delayMillis: Long = 0L,
        policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
    ) {
        if (store.databaseName != AppServices.databaseName) return
        scheduling.withLock {
            val root = PluginStore.rootDir(context)
            val registry = PluginRegistry(ProcessingRepository(store), root, PluginVault(context, store.databaseName))
            val hasAny = runCatching {
                registry.list().any { it.enabled && it.approvedPermissions.schedules && it.manifest.schedules.isNotEmpty() && registry.isScheduleEnabled(it.id) }
            }.getOrDefault(false)
            val work = WorkManager.getInstance(context.applicationContext)
            if (!hasAny) {
                work.cancelUniqueWork(UNIQUE_WORK).await()
                return@withLock
            }
            val request = OneTimeWorkRequestBuilder<PluginDailyWorker>()
                .setInitialDelay(delayMillis.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
                .build()
            work.enqueueUniqueWork(UNIQUE_WORK, policy, request).await()
        }
    }

    suspend fun enqueueNextMorning(context: Context, store: Store) {
        val delayMs = PluginDailySchedulerEngine.nextMorningDelayMillis(AppServices.companionClock(), ZoneId.systemDefault())
        enqueue(context, store, delayMillis = delayMs, policy = ExistingWorkPolicy.REPLACE)
    }

    suspend fun recover(context: Context, store: Store) {
        enqueue(context, store, delayMillis = 0L, policy = ExistingWorkPolicy.KEEP)
    }

    suspend fun runNow(context: Context, store: Store, onlyPluginId: String? = null, onlyRoleId: String? = null): List<PluginScheduleRunOutcome> {
        val root = PluginStore.rootDir(context)
        val vault = PluginVault(context, store.databaseName)
        val registry = PluginRegistry(ProcessingRepository(store), root, vault)
        val dataBridge = PluginDataBridge(SqlitePluginDataSource(store))
        val llmProxy = PluginLlmProxy(registry, VaultPluginLlmCredentialProvider(ModelVault(context, AppServices.vaultNamespace, store), registry))
        val runner = PluginHeadlessRunner(
            context = context,
            rootDir = root,
            vault = vault,
            dataBridge = dataBridge,
            llmProxy = llmProxy,
            mode = PluginRunMode.SCHEDULE,
            timeoutMs = PluginLlmProxy.TOTAL_TIMEOUT_MS,
        )
        val engine = PluginDailySchedulerEngine(
            rootDir = root,
            registry = registry,
            data = SqlitePluginDailyScheduleData(store),
            jsExecutor = runner,
            roleIdsProvider = { AppMutationGate.read { store.readableDatabase.rawQuery("SELECT id FROM friends", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } } } },
            clock = AppServices.companionClock,
        )
        return engine.runDueSchedules(onlyPluginId, onlyRoleId)
    }
}

class PluginDailyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = Store(applicationContext, AppServices.databaseName)
        var shouldRetry = false
        return try {
            val outcomes = PluginScheduler.runNow(applicationContext, store)
            val hasUnknown = outcomes.any { it.status == "unknown_outcome" }
            val hasRetryableFail = outcomes.any { it.status == "failed" }
            if (hasRetryableFail && !hasUnknown && runAttemptCount < 1) {
                shouldRetry = true
                Result.retry()
            } else {
                Result.success()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.success()
        } finally {
            if (!shouldRetry) {
                runCatching { PluginScheduler.enqueueNextMorning(applicationContext, store) }
            }
            store.close()
        }
    }
}
