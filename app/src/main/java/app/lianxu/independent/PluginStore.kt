package app.lianxu.independent

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Isolated, bounded, per-role CAS KV storage for plugins. */
internal object PluginStore {
    const val MAX_SCOPE_BYTES = 512 * 1024
    const val MAX_KEYS = 256
    const val MAX_KEY_LEN = 80
    const val MAX_VALUE_BYTES = 64 * 1024

    private val pluginLocks = ConcurrentHashMap<String, Any>()
    private val gson = Gson()

    data class Snapshot(val version: Long, val entries: Map<String, JsonElement>)
    sealed interface WriteResult {
        data class Ok(val version: Long) : WriteResult
        data class Conflict(val currentVersion: Long) : WriteResult
        data class Denied(val reason: String) : WriteResult
        data class QuotaExceeded(val reason: String) : WriteResult
    }

    private fun lockForDir(safeDirName: String): Any = pluginLocks.computeIfAbsent(safeDirName) { Any() }
    private fun lockFor(pluginId: String): Any = lockForDir(PluginFileIO.safeDirName(pluginId))

    fun rootDir(context: Context): File = File(context.filesDir, "lianxu-plugins")

    fun scopeFile(root: File, pluginId: String, roleId: String?): File {
        val dir = File(root, "${PluginFileIO.safeDirName(pluginId)}/data")
        val name = if (roleId == null) "global.json" else "role_${stableDigest(roleId).take(24)}.json"
        return File(dir, name)
    }

    private fun readSnapshotLocked(file: File): Snapshot {
        if (!file.exists()) return Snapshot(0L, emptyMap())
        val raw = file.readText(Charsets.UTF_8)
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
            ?: return Snapshot(0L, emptyMap())
        val version = root["version"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: 0L
        val entriesObj = root["entries"]?.takeIf { it.isJsonObject }?.asJsonObject
        val map = linkedMapOf<String, JsonElement>()
        entriesObj?.entrySet()?.forEach { (k, v) -> map[k] = v.deepCopy() }
        return Snapshot(version, map)
    }

    fun read(root: File, pluginId: String, roleId: String?): Snapshot = AppMutationGate.read {
        synchronized(lockFor(pluginId)) {
            readSnapshotLocked(scopeFile(root, pluginId, roleId))
        }
    }

    fun read(context: Context, pluginId: String, roleId: String?): Snapshot =
        read(rootDir(context), pluginId, roleId)

    /** Atomic CAS write with pre-write authorization guard; null valueJson deletes the key. */
    fun write(
        root: File,
        pluginId: String,
        roleId: String?,
        key: String,
        valueJson: String?,
        expectedVersion: Long,
        guard: () -> Boolean,
    ): WriteResult = AppMutationGate.read {
        synchronized(lockFor(pluginId)) {
            if (key.isEmpty() || key.length > MAX_KEY_LEN || '\u0000' in key) {
                return@synchronized WriteResult.Denied("键名无效或超过 $MAX_KEY_LEN 字符")
            }
            if (!guard()) return@synchronized WriteResult.Denied("插件状态或角色授权已变化")
            val file = scopeFile(root, pluginId, roleId)
            val current = readSnapshotLocked(file)
            if (current.version != expectedVersion) return@synchronized WriteResult.Conflict(current.version)

            val next = current.entries.toMutableMap()
            if (valueJson == null) {
                next.remove(key)
            } else {
                if (valueJson.toByteArray(Charsets.UTF_8).size > MAX_VALUE_BYTES) {
                    return@synchronized WriteResult.QuotaExceeded("单条数据超过 64 KiB 上限")
                }
                val parsed = runCatching { JsonParser.parseString(valueJson) }.getOrNull()
                    ?: return@synchronized WriteResult.Denied("数据须为有效 JSON")
                if (key !in next && next.size >= MAX_KEYS) {
                    return@synchronized WriteResult.QuotaExceeded("单作用域键数超过 $MAX_KEYS 上限")
                }
                next[key] = parsed
            }
            val nextVersion = current.version + 1L
            val obj = JsonObject().apply {
                addProperty("version", nextVersion)
                add("entries", JsonObject().apply { next.forEach { (k, v) -> add(k, v) } })
            }
            val bytes = gson.toJson(obj).toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_SCOPE_BYTES) {
                return@synchronized WriteResult.QuotaExceeded("单作用域数据超过 512 KiB 上限")
            }
            // Final authorization check immediately before atomic disk commit.
            if (!guard()) return@synchronized WriteResult.Denied("插件状态或角色授权已变化")
            PluginFileIO.writeAtomic(file, bytes)
            WriteResult.Ok(nextVersion)
        }
    }

    fun write(
        context: Context,
        pluginId: String,
        roleId: String?,
        key: String,
        valueJson: String?,
        expectedVersion: Long,
        guard: () -> Boolean,
    ): WriteResult = write(rootDir(context), pluginId, roleId, key, valueJson, expectedVersion, guard)

    fun clearPluginData(root: File, pluginId: String) = AppMutationGate.read {
        synchronized(lockFor(pluginId)) {
            File(root, "${PluginFileIO.safeDirName(pluginId)}/data").deleteRecursively()
            Unit
        }
    }

    fun clearPluginData(context: Context, pluginId: String) = clearPluginData(rootDir(context), pluginId)

    fun clearRoleData(root: File, roleId: String) = AppMutationGate.read {
        if (!root.exists()) return@read
        val fileName = "role_${stableDigest(roleId).take(24)}.json"
        root.listFiles()?.forEach { pluginDir ->
            if (pluginDir.isDirectory && pluginDir.name != "_staging") {
                val target = File(pluginDir, "data/$fileName")
                if (target.exists()) synchronized(lockForDir(pluginDir.name)) { target.delete() }
            }
        }
    }

    fun clearRoleData(context: Context, roleId: String) = clearRoleData(rootDir(context), roleId)

    fun clearAllRoleData(root: File) = AppMutationGate.read {
        if (!root.exists()) return@read
        root.listFiles()?.forEach { pluginDir ->
            if (pluginDir.isDirectory && pluginDir.name != "_staging") {
                val dataDir = File(pluginDir, "data")
                if (dataDir.exists()) synchronized(lockForDir(pluginDir.name)) {
                    dataDir.listFiles()?.forEach { f ->
                        if (f.isFile && f.name.startsWith("role_") && f.name.endsWith(".json")) f.delete()
                    }
                }
            }
        }
    }

    fun clearAllRoleData(context: Context) = clearAllRoleData(rootDir(context))
}
