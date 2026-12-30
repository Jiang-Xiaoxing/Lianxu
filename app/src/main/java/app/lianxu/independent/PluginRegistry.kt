package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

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
                    db.insertWithOnConflict("preferences", null, ContentValues().apply {
                        put("key", k)
                        put("value", v)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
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
        const val MAX_PLUGINS = 64
        const val MAX_CONFIG_VALUE_LEN = 2048
        const val MAX_PLUGIN_CONFIG_BYTES = 8 * 1024
        const val MAX_CATALOG_BYTES = 1024 * 1024
        private val gson = Gson()

        fun roleKey(friendId: String): String = "$ROLE_PREFIX$friendId"

        fun clearRoleBindingsInTx(db: SQLiteDatabase, friendId: String) {
            db.delete("preferences", "key=?", arrayOf(roleKey(friendId)))
        }
    }

    private fun decodeList(raw: String?): List<InstalledPlugin> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JsonParser.parseString(raw).asJsonArray
            arr.mapNotNull { el ->
                runCatching {
                    val p = gson.fromJson(el, InstalledPlugin::class.java) ?: return@runCatching null
                    @Suppress("SENSELESS_COMPARISON")
                    val withDir = if (p.packageDirName == null || p.packageDirName.isBlank()) p.copy(packageDirName = "v_${p.installGen}") else p
                    val withGen = if (withDir.secretGen <= 0L) withDir.copy(secretGen = 1L) else withDir
                    @Suppress("SENSELESS_COMPARISON")
                    if (withGen.secretSlot == null) withGen.copy(secretSlot = "") else withGen
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    private fun decodeRole(raw: String?): RolePluginBindings {
        if (raw.isNullOrBlank()) return RolePluginBindings()
        return runCatching {
            gson.fromJson(raw, RolePluginBindings::class.java) ?: RolePluginBindings()
        }.getOrDefault(RolePluginBindings())
    }

    fun list(): List<InstalledPlugin> = backend.read { get, _ -> decodeList(get(PREF)) }

    fun get(pluginId: String): InstalledPlugin? = list().firstOrNull { it.id == pluginId }

    internal fun upsertInstalled(plugin: InstalledPlugin, expectedPrevGen: Long?, beforeCommit: (() -> Unit)? = null) {
        backend.tx { get, put, _, _ ->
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
            beforeCommit?.invoke()
            val encoded = gson.toJson(current)
            require(encoded.toByteArray(Charsets.UTF_8).size <= MAX_CATALOG_BYTES) { "插件目录已达体积上限，请先卸载部分插件" }
            put(PREF, encoded)
        }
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

    fun uninstall(pluginId: String): Boolean {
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
        return removed
    }
}
