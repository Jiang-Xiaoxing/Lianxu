package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantReadWriteLock

internal class PluginRegistryCorruptException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal data class PluginLlmModelOverride(val modelId: String, val recordStamp: String)
internal data class PluginLlmQuotaLedger(
    val days: Map<String, Int> = emptyMap(),
    val date: String? = null,
    val used: Int? = null,
)
internal data class PluginScheduleRunRecord(
    val targetDate: String,
    val status: String,
    val updatedAt: Long,
    val storageVersion: Long? = null,
    val note: String = "",
)

/** Process-wide locks serializing per-plugin install/uninstall and full orphan GC without deadlocks. */
internal object PluginInstallLocks {
    private val gcLock = ReentrantReadWriteLock()
    private val perPlugin = ConcurrentHashMap<String, Any>()

    private fun lockFor(pluginId: String): Any =
        perPlugin.computeIfAbsent(PluginFileIO.safeDirName(pluginId)) { Any() }

    fun <T> withPluginLock(pluginId: String, block: () -> T): T {
        val read = gcLock.readLock()
        read.lock()
        try {
            return synchronized(lockFor(pluginId)) { block() }
        } finally {
            read.unlock()
        }
    }

    fun <T> withGlobalGcLock(block: () -> T): T {
        val write = gcLock.writeLock()
        write.lock()
        try {
            return block()
        } finally {
            write.unlock()
        }
    }
}

internal data class InstalledPlugin(
    val id: String,
    val sourceKind: PluginSourceKind,
    val installGen: Long,
    val enabled: Boolean,
    val digestSha256: String,
    val manifest: PluginManifest,
    val approvedPermissions: PluginPermissions,
    val nonSecretConfig: Map<String, String> = emptyMap(),
    val skillModeOverrides: Map<String, SkillActivationMode> = emptyMap(),
    val installedAt: Long = 0L,
    val packageDirName: String = "v_$installGen",
    val secretGen: Long = 1L,
    val secretSlot: String = "",
) {
    fun secretScope(): String = when {
        secretSlot.isNotBlank() -> "$id#$secretSlot"
        secretGen <= 1L -> id
        else -> "$id#s$secretGen"
    }

    fun effectiveSkillMode(skill: PluginSkillSpec): SkillActivationMode =
        skillModeOverrides[skill.id] ?: skill.defaultMode

    fun versionDir(rootDir: File): File =
        File(rootDir, "${PluginFileIO.safeDirName(id)}/$packageDirName")
}

internal data class RolePluginBindings(
    val roleBindingGen: Long = 0L,
    val enabledPluginIds: Set<String> = emptySet(),
    val skillModeOverrides: Map<String, SkillActivationMode> = emptyMap(), // key = "<pluginId>:<skillId>"
) {
    fun skillKey(pluginId: String, skillId: String): String = "$pluginId:$skillId"
}

/** Process-local revocation bus so M2 runtimes cancel in-flight jobs on plugin/role changes. */
internal object PluginLifecycleBus {
    interface Listener {
        fun onPluginRevoked(pluginId: String) {}
        fun onRoleRevoked(friendId: String) {}
        fun onAllRolesRevoked() {}
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun register(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun unregister(listener: Listener) {
        listeners.remove(listener)
    }

    fun onPluginRevoked(pluginId: String) {
        listeners.forEach { runCatching { it.onPluginRevoked(pluginId) } }
    }

    fun onRoleRevoked(friendId: String) {
        listeners.forEach { runCatching { it.onRoleRevoked(friendId) } }
    }

    fun onAllRolesRevoked() {
        listeners.forEach { runCatching { it.onAllRolesRevoked() } }
    }
}

/** Narrow persistence abstraction so PluginRegistry runs on SQLite in production and in-memory in JVM unit tests. */
internal interface PluginPrefsBackend {
    fun <T> read(block: (get: (String) -> String?, listKeysWithPrefix: (String) -> List<String>) -> T): T
    fun <T> tx(
        block: (
            get: (String) -> String?,
            put: (String, String) -> Unit,
            delete: (String) -> Unit,
            listKeysWithPrefix: (String) -> List<String>,
        ) -> T,
    ): T
}

internal class SqlitePluginPrefsBackend(private val repo: ProcessingRepository) : PluginPrefsBackend {
    private fun query(db: SQLiteDatabase, key: String): String? = preferenceText(db, key)

    private fun keysWithPrefix(db: SQLiteDatabase, prefix: String): List<String> =
        db.rawQuery("SELECT key FROM preferences WHERE key GLOB ?", arrayOf("$prefix*")).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    override fun <T> read(block: (get: (String) -> String?, listKeysWithPrefix: (String) -> List<String>) -> T): T =
        AppMutationGate.read {
            val db = repo.store.readableDatabase
            block({ k -> query(db, k) }, { p -> keysWithPrefix(db, p) })
        }

    override fun <T> tx(
        block: (
            get: (String) -> String?,
            put: (String, String) -> Unit,
            delete: (String) -> Unit,
            listKeysWithPrefix: (String) -> List<String>,
        ) -> T,
    ): T = AppMutationGate.read {
        val db = repo.store.writableDatabase
        db.beginTransaction()
        try {
            val result = block(
                { k -> query(db, k) },
                { k, v ->
                    val rowId = db.insertWithOnConflict("preferences", null, ContentValues().apply {
                        put("key", k)
                        put("value", v)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    if (rowId == -1L) error("插件偏好写入失败：$k")
                },
                { k -> db.delete("preferences", "key=?", arrayOf(k)) },
                { p -> keysWithPrefix(db, p) },
            )
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }
}

internal class PluginRegistry(
    private val backend: PluginPrefsBackend,
    private val rootDir: File? = null,
    private val vault: PluginVault? = null,
    private val lifecycle: PluginLifecycleBus = PluginLifecycleBus,
) {
    constructor(
        repo: ProcessingRepository,
        rootDir: File? = null,
        vault: PluginVault? = null,
    ) : this(SqlitePluginPrefsBackend(repo), rootDir, vault, PluginLifecycleBus)

    companion object {
        const val PREF = "plugin-registry-local-v1"
        const val ROLE_PREFIX = "plugin-role-v1:"
        const val LLM_MODEL_PREFIX = "plugin-llm-model-v1:"
        const val SCHEDULE_ENABLED_PREFIX = "plugin-schedule-enabled-v1:"
        const val LLM_QUOTA_PREFIX = "plugin-llm-quota-v1:"
        const val SCHEDULE_RUN_PREFIX = "plugin-schedule-run-v1:"
        const val DEFAULT_DAILY_LLM_QUOTA = 3
        const val MAX_PLUGINS = 64
        const val MAX_CONFIG_VALUE_LEN = 2048
        const val MAX_PLUGIN_CONFIG_BYTES = 8 * 1024
        const val MAX_CATALOG_BYTES = 1024 * 1024
        private val gson = Gson()

        fun roleKey(friendId: String): String = "$ROLE_PREFIX$friendId"
        fun llmModelKey(pluginId: String): String = "$LLM_MODEL_PREFIX$pluginId"
        fun scheduleEnabledKey(pluginId: String): String = "$SCHEDULE_ENABLED_PREFIX$pluginId"
        fun llmQuotaKey(pluginId: String, roleId: String): String = "$LLM_QUOTA_PREFIX$pluginId:$roleId"
        fun scheduleRunKey(pluginId: String, roleId: String, scheduleId: String): String =
            "$SCHEDULE_RUN_PREFIX$pluginId:$roleId:$scheduleId"

        fun clearRoleBindingsInTx(db: SQLiteDatabase, friendId: String) {
            db.delete("preferences", "key=?", arrayOf(roleKey(friendId)))
        }

        /** Remove only schedule run records for a deleted role; daily LLM quota stays to prevent delete/recreate bypass. */
        fun clearRoleScheduleRunsInTx(db: SQLiteDatabase, friendId: String) {
            val token = ":$friendId:"
            val keys = db.rawQuery("SELECT key FROM preferences WHERE key GLOB ?", arrayOf("$SCHEDULE_RUN_PREFIX*")).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            keys.filter { it.startsWith(SCHEDULE_RUN_PREFIX) && token in it.removePrefix(SCHEDULE_RUN_PREFIX) }
                .forEach { db.delete("preferences", "key=?", arrayOf(it)) }
        }
    }

    private fun normalizeInstalled(p: InstalledPlugin): InstalledPlugin {
        @Suppress("SENSELESS_COMPARISON")
        val pkgDir = if (p.packageDirName == null || p.packageDirName.isBlank()) "v_${p.installGen}" else p.packageDirName
        val sGen = if (p.secretGen <= 0L) 1L else p.secretGen
        @Suppress("SENSELESS_COMPARISON")
        val sSlot = if (p.secretSlot == null) "" else p.secretSlot
        @Suppress("SENSELESS_COMPARISON")
        val manifest = p.manifest ?: throw PluginRegistryCorruptException("插件清单记录缺失")
        @Suppress("SENSELESS_COMPARISON")
        val normPerms = if (p.approvedPermissions == null) PluginPermissions() else p.approvedPermissions
        @Suppress("SENSELESS_COMPARISON")
        val normConfig = if (p.nonSecretConfig == null) emptyMap() else p.nonSecretConfig
        @Suppress("SENSELESS_COMPARISON")
        val normOverrides = if (p.skillModeOverrides == null) emptyMap() else p.skillModeOverrides
        @Suppress("SENSELESS_COMPARISON")
        val normUi = manifest.ui?.let { ui ->
            val slots = if (ui.slots == null || ui.slots.isEmpty()) listOf("chatTools") else ui.slots
            val openMode = if (ui.openMode == null || ui.openMode.isBlank()) "sheet" else ui.openMode
            ui.copy(slots = slots, openMode = openMode)
        }
        @Suppress("SENSELESS_COMPARISON")
        val normSkills = if (manifest.skills == null) emptyList() else manifest.skills.map { sk ->
            if (manifest.schemaVersion < PluginManifest.SCHEMA_VERSION_V2) {
                sk.copy(catalog = true, keywordExpand = true)
            } else {
                sk.copy(catalog = sk.catalog ?: true, keywordExpand = sk.keywordExpand ?: true)
            }
        }
        @Suppress("SENSELESS_COMPARISON")
        val normSchedules = if (manifest.schedules == null) emptyList() else manifest.schedules
        val normManifest = manifest.copy(ui = normUi, skills = normSkills, schedules = normSchedules)
        return InstalledPlugin(
            id = p.id,
            sourceKind = p.sourceKind,
            installGen = p.installGen,
            enabled = p.enabled,
            digestSha256 = p.digestSha256,
            manifest = normManifest,
            approvedPermissions = normPerms,
            nonSecretConfig = normConfig,
            skillModeOverrides = normOverrides,
            installedAt = p.installedAt,
            packageDirName = pkgDir,
            secretGen = sGen,
            secretSlot = sSlot,
        )
    }

    private fun decodeList(raw: String?): List<InstalledPlugin> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = try {
            JsonParser.parseString(raw).asJsonArray
        } catch (e: Exception) {
            throw PluginRegistryCorruptException("插件注册表数据已损坏，已暂停自动清理", e)
        }
        return arr.map { el ->
            try {
                val p = gson.fromJson(el, InstalledPlugin::class.java)
                    ?: throw PluginRegistryCorruptException("插件注册表包含空条目")
                normalizeInstalled(p)
            } catch (e: PluginRegistryCorruptException) {
                throw e
            } catch (e: Exception) {
                throw PluginRegistryCorruptException("插件注册表条目解码失败", e)
            }
        }
    }

    private fun decodeRole(raw: String?): RolePluginBindings {
        if (raw.isNullOrBlank()) return RolePluginBindings()
        return runCatching {
            gson.fromJson(raw, RolePluginBindings::class.java) ?: RolePluginBindings()
        }.getOrDefault(RolePluginBindings())
    }

    fun list(): List<InstalledPlugin> = backend.read { get, _ -> decodeList(get(PREF)) }

    fun get(pluginId: String): InstalledPlugin? = list().firstOrNull { it.id == pluginId }

    internal fun upsertInstalled(
        plugin: InstalledPlugin,
        expectedPrevGen: Long?,
        revokeBindingsOnExpand: Boolean = false,
        beforeCommit: (() -> Unit)? = null,
    ): List<String> {
        val revokedRoles = mutableListOf<String>()
        backend.tx { get, put, _, listKeysWithPrefix ->
            val current = decodeList(get(PREF)).toMutableList()
            val idx = current.indexOfFirst { it.id == plugin.id }
            val actualPrevGen = if (idx >= 0) current[idx].installGen else null
            check(actualPrevGen == expectedPrevGen) { "插件安装代次已变化，请重试" }
            if (idx >= 0) {
                current[idx] = plugin
            } else {
                require(current.size < MAX_PLUGINS) { "最多安装 $MAX_PLUGINS 个插件" }
                current.add(plugin)
            }
            if (idx >= 0 && revokeBindingsOnExpand) {
                val skillPrefix = "${plugin.id}:"
                for (k in listKeysWithPrefix(ROLE_PREFIX)) {
                    val old = decodeRole(get(k))
                    val nextIds = old.enabledPluginIds - plugin.id
                    val nextSkills = old.skillModeOverrides.filterKeys { !it.startsWith(skillPrefix) }
                    if (nextIds != old.enabledPluginIds || nextSkills != old.skillModeOverrides) {
                        put(k, gson.toJson(old.copy(
                            roleBindingGen = old.roleBindingGen + 1L,
                            enabledPluginIds = nextIds,
                            skillModeOverrides = nextSkills,
                        )))
                        revokedRoles += k.removePrefix(ROLE_PREFIX)
                    }
                }
            }
            beforeCommit?.invoke()
            val encoded = gson.toJson(current)
            require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_CATALOG_BYTES) { "插件目录已达体积上限，请先卸载部分插件" }
            put(PREF, encoded)
        }
        revokedRoles.forEach { lifecycle.onRoleRevoked(it) }
        return revokedRoles
    }

    fun setEnabled(pluginId: String, enabled: Boolean): InstalledPlugin {
        val updated = backend.tx { get, put, _, _ ->
            val current = decodeList(get(PREF)).toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
            require(idx >= 0) { "插件不存在：$pluginId" }
            val next = current[idx].copy(enabled = enabled, installGen = current[idx].installGen + 1L, packageDirName = current[idx].packageDirName)
            current[idx] = next
            put(PREF, gson.toJson(current))
            next
        }
        lifecycle.onPluginRevoked(pluginId)
        return updated
    }

    fun updateConfig(pluginId: String, nonSecretValues: Map<String, String>): InstalledPlugin {
        val updated = backend.tx { get, put, _, _ ->
            val current = decodeList(get(PREF)).toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
            require(idx >= 0) { "插件不存在：$pluginId" }
            val item = current[idx]
            val fieldMap = item.manifest.configFields.associateBy { it.key }
            val merged = item.nonSecretConfig.toMutableMap()
            for ((k, v) in nonSecretValues) {
                val field = fieldMap[k] ?: error("未声明的配置项：$k")
                require(!field.secret) { "密钥字段请使用 PluginVault 存储：$k" }
                require(v.length <= MAX_CONFIG_VALUE_LEN && '\u0000' !in v) { "配置项值超长或含非法字符：$k" }
                merged[k] = v
            }
            val configBytes = gson.toJson(merged).toByteArray(Charsets.UTF_8).size
            require(configBytes <= MAX_PLUGIN_CONFIG_BYTES) { "单插件配置内容超过 8 KiB 上限" }
            val next = item.copy(nonSecretConfig = merged, installGen = item.installGen + 1L, packageDirName = item.packageDirName)
            current[idx] = next
            val encoded = gson.toJson(current)
            require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_CATALOG_BYTES) { "插件目录已达体积上限，请精简配置或卸载部分插件" }
            put(PREF, encoded)
            next
        }
        lifecycle.onPluginRevoked(pluginId)
        return updated
    }

    fun setSkillMode(pluginId: String, skillId: String, mode: SkillActivationMode): InstalledPlugin {
        val updated = backend.tx { get, put, _, _ ->
            val current = decodeList(get(PREF)).toMutableList()
            val idx = current.indexOfFirst { it.id == pluginId }
            require(idx >= 0) { "插件不存在：$pluginId" }
            val item = current[idx]
            require(item.manifest.skills.any { it.id == skillId }) { "技能不存在：$skillId" }
            val nextOverrides = item.skillModeOverrides + (skillId to mode)
            val next = item.copy(skillModeOverrides = nextOverrides, installGen = item.installGen + 1L, packageDirName = item.packageDirName)
            current[idx] = next
            put(PREF, gson.toJson(current))
            next
        }
        lifecycle.onPluginRevoked(pluginId)
        return updated
    }

    fun roleBindings(friendId: String): RolePluginBindings =
        backend.read { get, _ -> decodeRole(get(roleKey(friendId))) }

    fun setRolePluginEnabled(friendId: String, pluginId: String, enabled: Boolean): RolePluginBindings {
        val next = backend.tx { get, put, _, _ ->
            require(decodeList(get(PREF)).any { it.id == pluginId }) { "插件不存在：$pluginId" }
            val old = decodeRole(get(roleKey(friendId)))
            val enabledIds = if (enabled) old.enabledPluginIds + pluginId else old.enabledPluginIds - pluginId
            val updated = old.copy(
                roleBindingGen = old.roleBindingGen + 1L,
                enabledPluginIds = enabledIds,
            )
            put(roleKey(friendId), gson.toJson(updated))
            updated
        }
        lifecycle.onRoleRevoked(friendId)
        return next
    }

    fun setRoleSkillMode(friendId: String, pluginId: String, skillId: String, mode: SkillActivationMode?): RolePluginBindings {
        val next = backend.tx { get, put, _, _ ->
            val plugin = decodeList(get(PREF)).firstOrNull { it.id == pluginId }
                ?: error("插件不存在：$pluginId")
            require(plugin.manifest.skills.any { it.id == skillId }) { "技能不存在：$skillId" }
            val old = decodeRole(get(roleKey(friendId)))
            val k = old.skillKey(pluginId, skillId)
            val overrides = if (mode == null) old.skillModeOverrides - k else old.skillModeOverrides + (k to mode)
            val updated = old.copy(
                roleBindingGen = old.roleBindingGen + 1L,
                skillModeOverrides = overrides,
            )
            put(roleKey(friendId), gson.toJson(updated))
            updated
        }
        lifecycle.onRoleRevoked(friendId)
        return next
    }

    fun clearRoleBindings(friendId: String) {
        backend.tx { _, _, delete, _ -> delete(roleKey(friendId)) }
        lifecycle.onRoleRevoked(friendId)
    }

    fun uninstall(pluginId: String): Boolean = PluginInstallLocks.withPluginLock(pluginId) {
        var removedScope: String? = null
        val removed = backend.tx { get, put, _, listKeysWithPrefix ->
            val current = decodeList(get(PREF)).toMutableList()
            val target = current.firstOrNull { it.id == pluginId } ?: return@tx false
            removedScope = target.secretScope()
            current.removeAll { it.id == pluginId }
            put(PREF, gson.toJson(current))
            val skillPrefix = "$pluginId:"
            for (k in listKeysWithPrefix(ROLE_PREFIX)) {
                val old = decodeRole(get(k))
                val nextIds = old.enabledPluginIds - pluginId
                val nextSkills = old.skillModeOverrides.filterKeys { !it.startsWith(skillPrefix) }
                if (nextIds != old.enabledPluginIds || nextSkills != old.skillModeOverrides) {
                    put(k, gson.toJson(old.copy(
                        roleBindingGen = old.roleBindingGen + 1L,
                        enabledPluginIds = nextIds,
                        skillModeOverrides = nextSkills,
                    )))
                }
            }
            true
        }
        if (removed) {
            rootDir?.let { root ->
                runCatching { PluginStore.clearPluginData(root, pluginId) }
                runCatching { File(root, PluginFileIO.safeDirName(pluginId)).deleteRecursively() }
            }
            vault?.let { v ->
                removedScope?.let { s -> runCatching { v.deletePluginSecrets(s) } }
                runCatching { v.deletePluginSecrets(pluginId) }
            }
            lifecycle.onPluginRevoked(pluginId)
        }
        removed
    }

    fun llmModelOverride(pluginId: String): PluginLlmModelOverride? = backend.read { get, _ ->
        val raw = get(llmModelKey(pluginId))?.takeIf { it.isNotBlank() } ?: return@read null
        runCatching {
            val obj = gson.fromJson(raw, PluginLlmModelOverride::class.java) ?: return@runCatching null
            obj.takeIf { it.modelId.isNotBlank() && it.recordStamp.isNotBlank() }
        }.getOrNull()
    }

    fun setLlmModelOverride(pluginId: String, override: PluginLlmModelOverride?) {
        backend.tx { _, put, delete, _ ->
            if (override == null) delete(llmModelKey(pluginId))
            else {
                require(override.modelId.isNotBlank() && override.recordStamp.isNotBlank()) { "专属模型快照无效" }
                put(llmModelKey(pluginId), gson.toJson(override))
            }
        }
        lifecycle.onPluginRevoked(pluginId)
    }

    fun isScheduleEnabled(pluginId: String): Boolean = backend.read { get, _ ->
        when (get(scheduleEnabledKey(pluginId))?.trim()?.lowercase()) {
            "false", "0" -> false
            else -> true
        }
    }

    fun setScheduleEnabled(pluginId: String, enabled: Boolean) {
        backend.tx { _, put, _, _ -> put(scheduleEnabledKey(pluginId), if (enabled) "true" else "false") }
        if (!enabled) lifecycle.onPluginRevoked(pluginId)
    }

    private fun decodeQuotaDays(raw: String?): MutableMap<String, Int> {
        val out = linkedMapOf<String, Int>()
        if (raw.isNullOrBlank()) return out
        val ledger = runCatching { gson.fromJson(raw, PluginLlmQuotaLedger::class.java) }.getOrNull() ?: return out
        @Suppress("SENSELESS_COMPARISON")
        if (ledger.days != null) {
            ledger.days.forEach { (k, v) ->
                if (!k.isNullOrBlank() && v >= 0) out[k] = v
            }
        }
        if (!ledger.date.isNullOrBlank() && ledger.used != null && ledger.used >= 0) {
            out[ledger.date] = maxOf(out[ledger.date] ?: 0, ledger.used)
        }
        return out
    }

    private fun pruneQuotaDays(days: MutableMap<String, Int>) {
        val parsed = days.keys.mapNotNull { key -> runCatching { java.time.LocalDate.parse(key) to key }.getOrNull() }
        val latest = parsed.maxOfOrNull { it.first } ?: return
        val cutoff = latest.minusDays(7)
        parsed.filter { it.first.isBefore(cutoff) }.forEach { days.remove(it.second) }
    }

    fun llmQuotaUsed(pluginId: String, roleId: String, localDate: String): Int = backend.read { get, _ ->
        val days = decodeQuotaDays(get(llmQuotaKey(pluginId, roleId)))
        (days[localDate] ?: 0).coerceAtLeast(0)
    }

    /** Short transaction pre-reservation with date-bucketed ledger; switching D -> D+1 -> D keeps D's count. */
    fun tryReserveLlmQuota(
        pluginId: String,
        roleId: String,
        localDate: String,
        maxPerDay: Int = DEFAULT_DAILY_LLM_QUOTA,
    ): Boolean = backend.tx { get, put, _, _ ->
        require(maxPerDay >= 0)
        val key = llmQuotaKey(pluginId, roleId)
        val days = decodeQuotaDays(get(key))
        val usedToday = (days[localDate] ?: 0).coerceAtLeast(0)
        if (usedToday >= maxPerDay) return@tx false
        days[localDate] = usedToday + 1
        pruneQuotaDays(days)
        put(key, gson.toJson(PluginLlmQuotaLedger(days = days)))
        true
    }

    /**
     * Atomically reserves daily LLM quota AND persists schedule status=unknown_outcome in one SQLite transaction
     * before the HTTP dispatch, so a renderer crash or process kill can never double-bill on next wake.
     */
    fun tryReserveLlmQuotaAndMarkScheduleDispatched(
        pluginId: String,
        roleId: String,
        localDate: String,
        maxPerDay: Int,
        scheduleId: String,
        targetDate: String,
        updatedAt: Long,
    ): Boolean = backend.tx { get, put, _, _ ->
        require(maxPerDay >= 0)
        val quotaKey = llmQuotaKey(pluginId, roleId)
        val days = decodeQuotaDays(get(quotaKey))
        val usedToday = (days[localDate] ?: 0).coerceAtLeast(0)
        if (usedToday >= maxPerDay) return@tx false
        days[localDate] = usedToday + 1
        pruneQuotaDays(days)
        put(quotaKey, gson.toJson(PluginLlmQuotaLedger(days = days)))
        put(
            scheduleRunKey(pluginId, roleId, scheduleId),
            gson.toJson(
                PluginScheduleRunRecord(
                    targetDate = targetDate,
                    status = "unknown_outcome",
                    updatedAt = updatedAt,
                    note = "dispatched",
                )
            ),
        )
        true
    }

    fun scheduleRun(pluginId: String, roleId: String, scheduleId: String): PluginScheduleRunRecord? =
        backend.read { get, _ ->
            val raw = get(scheduleRunKey(pluginId, roleId, scheduleId)) ?: return@read null
            runCatching { gson.fromJson(raw, PluginScheduleRunRecord::class.java) }.getOrNull()
        }

    fun saveScheduleRun(pluginId: String, roleId: String, scheduleId: String, record: PluginScheduleRunRecord) {
        backend.tx { _, put, _, _ ->
            put(scheduleRunKey(pluginId, roleId, scheduleId), gson.toJson(record))
        }
    }

    fun listScheduleRunKeys(): List<String> = backend.read { _, listKeysWithPrefix ->
        listKeysWithPrefix(SCHEDULE_RUN_PREFIX)
    }
}
