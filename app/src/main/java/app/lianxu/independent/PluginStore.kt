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
    const val MAX_SCOPE_BYTES = 2 * 1024 * 1024
    const val MAX_KEYS = 256
    const val MAX_KEY_LEN = 80
    const val MAX_VALUE_BYTES = 64 * 1024
    const val MAX_SUMMARY_BYTES = 1024

    private val pluginLocks = ConcurrentHashMap<String, Any>()
    private val gson = Gson()

    class CorruptStoreException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

    data class Snapshot(val version: Long, val entries: Map<String, JsonElement>, val corrupt: Boolean = false)
    data class RoleSummary(val version: Long, val key: String, val value: JsonElement)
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

    fun summaryFile(root: File, pluginId: String, roleId: String): File {
        val dir = File(root, "${PluginFileIO.safeDirName(pluginId)}/data")
        return File(dir, "summary_${stableDigest(roleId).take(24)}.json")
    }

    private fun readSnapshotStrict(file: File): Snapshot {
        if (!file.exists()) return Snapshot(0L, emptyMap())
        val raw = file.readText(Charsets.UTF_8)
        val root = try {
            JsonParser.parseString(raw).asJsonObject
        } catch (e: Exception) {
            throw CorruptStoreException("插件存储文件已损坏", e)
        }
        val verEl = root["version"]
        if (verEl != null && (!verEl.isJsonPrimitive || !verEl.asJsonPrimitive.isNumber)) {
            throw CorruptStoreException("插件存储版本号无效")
        }
        val version = verEl?.asLong ?: 0L
        val entriesEl = root["entries"]
        if (entriesEl != null && !entriesEl.isJsonObject) {
            throw CorruptStoreException("插件存储条目结构无效")
        }
        val map = linkedMapOf<String, JsonElement>()
        entriesEl?.asJsonObject?.entrySet()?.forEach { (k, v) -> map[k] = v.deepCopy() }
        return Snapshot(version, map)
    }

    fun read(root: File, pluginId: String, roleId: String?): Snapshot = AppMutationGate.read {
        synchronized(lockFor(pluginId)) {
            try {
                readSnapshotStrict(scopeFile(root, pluginId, roleId))
            } catch (_: CorruptStoreException) {
                Snapshot(0L, emptyMap(), corrupt = true)
            }
        }
    }

    fun read(context: Context, pluginId: String, roleId: String?): Snapshot =
        read(rootDir(context), pluginId, roleId)

    /** O(1) read of the lightweight role summary sidecar (< 1 KiB) without parsing the 2 MiB scope file. */
    fun readSummary(root: File, pluginId: String, roleId: String): RoleSummary? = AppMutationGate.read {
        val file = summaryFile(root, pluginId, roleId)
        if (!file.exists() || !file.isFile || file.length() > MAX_SUMMARY_BYTES * 2L) return@read null
        synchronized(lockFor(pluginId)) {
            if (!file.exists() || !file.isFile || file.length() > MAX_SUMMARY_BYTES * 2L) return@synchronized null
            runCatching {
                val obj = JsonParser.parseString(file.readText(Charsets.UTF_8)).asJsonObject
                val version = obj["version"]?.asLong ?: return@runCatching null
                val key = obj["key"]?.asString ?: return@runCatching null
                val value = obj["value"] ?: return@runCatching null
                RoleSummary(version, key, value.deepCopy())
            }.getOrNull()
        }
    }

    fun readSummary(context: Context, pluginId: String, roleId: String): RoleSummary? =
        readSummary(rootDir(context), pluginId, roleId)

    private fun parseIncomingBatch(updates: Map<String, String?>): Result<Map<String, JsonElement?>> {
        if (updates.isEmpty()) return Result.failure(IllegalArgumentException("更新内容不能为空"))
        val parsed = linkedMapOf<String, JsonElement?>()
        for ((key, valueJson) in updates) {
            if (key.isEmpty() || key.length > MAX_KEY_LEN || '\u0000' in key) {
                return Result.failure(IllegalArgumentException("键名无效或超过 $MAX_KEY_LEN 字符"))
            }
            if (valueJson == null) {
                parsed[key] = null
            } else {
                if (valueJson.toByteArray(Charsets.UTF_8).size > MAX_VALUE_BYTES) {
                    return Result.failure(IndexOutOfBoundsException("单条数据超过 64 KiB 上限"))
                }
                val el = runCatching { JsonParser.parseString(valueJson) }.getOrNull()
                    ?: return Result.failure(IllegalArgumentException("数据须为有效 JSON"))
                parsed[key] = el
            }
        }
        return Result.success(parsed)
    }

    /** Atomic CAS batch write updating multiple keys in one file move; optionally refreshes lightweight summary sidecar. */
    fun writeBatch(
        root: File,
        pluginId: String,
        roleId: String?,
        updates: Map<String, String?>,
        expectedVersion: Long,
        guard: () -> Boolean,
        summaryKey: String? = null,
    ): WriteResult {
        // Parse and validate incoming payloads outside the per-plugin lock.
        val parsedResult = parseIncomingBatch(updates)
        if (parsedResult.isFailure) {
            val ex = parsedResult.exceptionOrNull()
            return if (ex is IndexOutOfBoundsException) WriteResult.QuotaExceeded(ex.message.orEmpty())
            else WriteResult.Denied(ex?.message.orEmpty())
        }
        val parsedUpdates = parsedResult.getOrThrow()

        return AppMutationGate.read {
            if (!guard()) return@read WriteResult.Denied("插件状态或角色授权已变化")
            synchronized(lockFor(pluginId)) {
                val targetFile = scopeFile(root, pluginId, roleId)
                val current = try {
                    readSnapshotStrict(targetFile)
                } catch (_: CorruptStoreException) {
                    return@synchronized WriteResult.Denied("插件存储文件已损坏，已拒绝覆盖以保护现有数据")
                }
                if (current.version != expectedVersion) {
                    return@synchronized WriteResult.Conflict(current.version)
                }
                val next = current.entries.toMutableMap()
                for ((k, el) in parsedUpdates) {
                    if (el == null) {
                        next.remove(k)
                    } else {
                        if (k !in next && next.size >= MAX_KEYS) {
                            return@synchronized WriteResult.QuotaExceeded("单作用域键数超过 $MAX_KEYS 上限")
                        }
                        next[k] = el
                    }
                }
                val nextVersion = current.version + 1L
                val obj = JsonObject().apply {
                    addProperty("version", nextVersion)
                    add("entries", JsonObject().apply { next.forEach { (k, v) -> add(k, v) } })
                }
                val outBytes = gson.toJson(obj).toByteArray(Charsets.UTF_8)
                if (outBytes.size > MAX_SCOPE_BYTES) {
                    return@synchronized WriteResult.QuotaExceeded("单作用域数据超过 2 MiB 上限")
                }
                val summaryBytes: ByteArray? = if (roleId != null && summaryKey != null && summaryKey in parsedUpdates) {
                    val valueEl = parsedUpdates[summaryKey]
                    if (valueEl == null) {
                        ByteArray(0) // sentinel: delete sidecar
                    } else {
                        val sJson = JsonObject().apply {
                            addProperty("version", nextVersion)
                            addProperty("key", summaryKey)
                            add("value", valueEl)
                        }
                        val sb = gson.toJson(sJson).toByteArray(Charsets.UTF_8)
                        if (sb.size <= MAX_SUMMARY_BYTES) sb else null
                    }
                } else null
                // Final authorization check immediately before atomic disk commit.
                if (!guard()) {
                    return@synchronized WriteResult.Denied("插件状态或角色授权已变化")
                }
                PluginFileIO.writeAtomic(targetFile, outBytes)
                if (roleId != null && summaryKey != null && summaryBytes != null) {
                    val sf = summaryFile(root, pluginId, roleId)
                    if (summaryBytes.isEmpty()) sf.delete()
                    else runCatching { PluginFileIO.writeAtomic(sf, summaryBytes) }
                }
                WriteResult.Ok(nextVersion)
            }
        }
    }

    /** Atomic CAS write with pre-write authorization guard; null valueJson deletes the key. */
    fun write(
        root: File,
        pluginId: String,
        roleId: String?,
        key: String,
        valueJson: String?,
        expectedVersion: Long,
        guard: () -> Boolean,
    ): WriteResult = writeBatch(root, pluginId, roleId, mapOf(key to valueJson), expectedVersion, guard)

    fun write(
        context: Context,
        pluginId: String,
        roleId: String?,
        key: String,
        valueJson: String?,
        expectedVersion: Long,
        guard: () -> Boolean,
    ): WriteResult = write(rootDir(context), pluginId, roleId, key, valueJson, expectedVersion, guard)

    fun writeBatch(
        context: Context,
        pluginId: String,
        roleId: String?,
        updates: Map<String, String?>,
        expectedVersion: Long,
        guard: () -> Boolean,
        summaryKey: String? = null,
    ): WriteResult = writeBatch(rootDir(context), pluginId, roleId, updates, expectedVersion, guard, summaryKey)

    fun clearPluginData(root: File, pluginId: String) = AppMutationGate.read {
        synchronized(lockFor(pluginId)) {
            File(root, "${PluginFileIO.safeDirName(pluginId)}/data").deleteRecursively()
            Unit
        }
    }

    fun clearPluginData(context: Context, pluginId: String) = clearPluginData(rootDir(context), pluginId)

    fun clearRoleData(root: File, roleId: String) = AppMutationGate.read {
        if (!root.exists()) return@read
        val digest = stableDigest(roleId).take(24)
        val dataName = "role_$digest.json"
        val summaryName = "summary_$digest.json"
        root.listFiles()?.forEach { pluginDir ->
            if (pluginDir.isDirectory && pluginDir.name != "_staging") {
                synchronized(lockForDir(pluginDir.name)) {
                    File(pluginDir, "data/$dataName").takeIf { it.exists() }?.delete()
                    File(pluginDir, "data/$summaryName").takeIf { it.exists() }?.delete()
                }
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
                        if (f.isFile && (f.name.startsWith("role_") || f.name.startsWith("summary_")) && f.name.endsWith(".json")) {
                            f.delete()
                        }
                    }
                }
            }
        }
    }

    fun clearAllRoleData(context: Context) = clearAllRoleData(rootDir(context))
}
