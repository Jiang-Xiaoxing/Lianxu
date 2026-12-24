package app.lianxu.independent

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

internal data class QizhiMemorySnapshot(
    val content: String = "",
    val version: Long = 0L,
    val vaultGeneration: String = "",
)

internal sealed interface QizhiMemorySaveResult {
    data class Saved(val snapshot: QizhiMemorySnapshot) : QizhiMemorySaveResult
    data class Invalid(val message: String) : QizhiMemorySaveResult
    object Conflict : QizhiMemorySaveResult
    object Failed : QizhiMemorySaveResult
}

internal interface QizhiMemoryAccess {
    suspend fun load(): QizhiMemorySnapshot
    suspend fun commitIfCurrent(
        content: String,
        expectedVersion: Long,
        expectedGeneration: String,
        finalCheck: () -> Boolean = { true },
    ): QizhiMemorySaveResult
}

internal object QizhiMemoryRules {
    const val MAX_CODE_POINTS = 2000
    const val MAX_BYTES = 8192

    private val googleKey = Regex("""\bAIza[A-Za-z0-9_-]{20,}""")
    private val sensitiveAssignment = Regex(
        """(?i)(?<![A-Za-z0-9_-])(?:\\*["'])?(?:SESSDATA|api[_-]?key|access[_-]?token|refresh[_-]?token|token|cookie|set-cookie|password|secret|authorization|x-api-key)(?:\\*["'])?\s*[:=：＝]""",
    )
    private val stackTrace = Regex("""(?im)(?:FATAL EXCEPTION|Exception in thread\s|^\s*Caused by:|^\s*at\s+[A-Za-z0-9_.$]+\([^)\r\n]*:\d+\))""")
    private val clearIntentKeywords = listOf("忘", "清", "删", "去掉", "不用记", "别记", "移除", "抹掉")
    private val writeIntentKeywords = listOf("记住", "记下", "帮我记", "写进", "长期记忆", "以后", "偏好", "习惯") + clearIntentKeywords

    fun normalize(raw: String): String = raw.replace("\r\n", "\n").replace('\r', '\n').trim()

    fun codePoints(raw: String): Int {
        val text = raw.replace("\r\n", "\n").replace('\r', '\n')
        return text.codePointCount(0, text.length)
    }

    fun hasExplicitMemoryClearIntent(raw: String): Boolean = clearIntentKeywords.any { it in raw }

    fun hasExplicitMemoryWriteIntent(raw: String): Boolean = writeIntentKeywords.any { it in raw }

    /** Validates plain-text long-term memory without echoing any rejected content. */
    fun validate(raw: String): String? {
        val normalized = normalize(raw)
        if (normalized.isEmpty()) return null
        if (normalized.codePointCount(0, normalized.length) > MAX_CODE_POINTS) {
            return "长期记忆最多 $MAX_CODE_POINTS 字，请精简后再保存。"
        }
        if (normalized.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return "长期记忆体积超过 8 KB 上限，请精简后再保存。"
        }
        if ("[已脱敏]" in normalized || "[路径已省略]" in normalized) {
            return "不能写入含脱敏占位符的内容，请改为普通偏好描述。"
        }
        if (sensitiveAssignment.containsMatchIn(normalized) ||
            QizhiRedaction.sanitize(normalized) != normalized ||
            googleKey.containsMatchIn(normalized)
        ) {
            return "检测到疑似密钥、令牌或本机路径，已拒绝保存。"
        }
        if (stackTrace.containsMatchIn(normalized)) {
            return "检测到报错堆栈或日志片段，请只记录简短习惯与偏好。"
        }
        return null
    }
}

/**
 * Qizhi's private plain-text long-term memory, isolated per database + vault namespace in noBackupFilesDir.
 * Deliberately kept outside SQLite, backups and Android Auto Backup; wiped only on full-library replace restore.
 */
internal class QizhiMemoryStore(
    private val file: File,
    private val generationReader: suspend () -> String,
) : QizhiMemoryAccess {
    constructor(context: Context, store: Store, vaultNamespace: String = AppServices.vaultNamespace) : this(
        file = fileIn(context.applicationContext.noBackupFilesDir, store.databaseFileName, vaultNamespace),
        generationReader = { store.preference(QizhiSessionStore.generationKeyFor(vaultNamespace), "") },
    )

    private val lock: Any get() = fileLock(file)

    override suspend fun load(): QizhiMemorySnapshot {
        val currentGeneration = try {
            generationReader()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return QizhiMemorySnapshot()
        }
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                loadLocked(currentGeneration)
            }
        }
    }

    suspend fun save(content: String): QizhiMemorySaveResult {
        val normalized = QizhiMemoryRules.normalize(content)
        QizhiMemoryRules.validate(normalized)?.let { return QizhiMemorySaveResult.Invalid(it) }
        val currentGeneration = try {
            generationReader()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return QizhiMemorySaveResult.Failed
        }
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                try {
                    val current = loadLocked(currentGeneration)
                    val next = QizhiMemorySnapshot(normalized, current.version + 1L, currentGeneration)
                    writeAtomically(next)
                    QizhiMemorySaveResult.Saved(next)
                } catch (_: Exception) {
                    QizhiMemorySaveResult.Failed
                }
            }
        }
    }

    override suspend fun commitIfCurrent(
        content: String,
        expectedVersion: Long,
        expectedGeneration: String,
        finalCheck: () -> Boolean,
    ): QizhiMemorySaveResult {
        val normalized = QizhiMemoryRules.normalize(content)
        QizhiMemoryRules.validate(normalized)?.let { return QizhiMemorySaveResult.Invalid(it) }
        val currentGeneration = try {
            generationReader()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return QizhiMemorySaveResult.Failed
        }
        if (currentGeneration != expectedGeneration) return QizhiMemorySaveResult.Conflict
        return withContext(Dispatchers.IO) {
            synchronized(lock) {
                try {
                    val current = loadLocked(currentGeneration)
                    if (current.version != expectedVersion || !finalCheck()) {
                        return@synchronized QizhiMemorySaveResult.Conflict
                    }
                    val next = QizhiMemorySnapshot(normalized, current.version + 1L, currentGeneration)
                    val moved = writeAtomically(next) {
                        finalCheck() && loadLocked(currentGeneration).version == expectedVersion
                    }
                    if (moved) QizhiMemorySaveResult.Saved(next) else QizhiMemorySaveResult.Conflict
                } catch (_: Exception) {
                    QizhiMemorySaveResult.Failed
                }
            }
        }
    }

    suspend fun clear(): QizhiMemorySaveResult = save("")

    suspend fun wipeFiles() = withContext(Dispatchers.IO) {
        synchronized(lock) { deleteFiles() }
    }

    private fun loadLocked(currentGeneration: String): QizhiMemorySnapshot {
        if (!file.exists()) return QizhiMemorySnapshot("", 0L, currentGeneration)
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (raw == null || raw.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) {
            deleteFiles()
            return QizhiMemorySnapshot("", 0L, currentGeneration)
        }
        val root = runCatching { JSONObject(raw) }.getOrNull()
        if (root == null || root.optInt("version", -1) != SCHEMA_VERSION) {
            deleteFiles()
            return QizhiMemorySnapshot("", 0L, currentGeneration)
        }
        val savedGeneration = root.optString("vaultGeneration", "")
        if (savedGeneration != currentGeneration) {
            deleteFiles()
            return QizhiMemorySnapshot("", 0L, currentGeneration)
        }
        val content = QizhiMemoryRules.normalize(root.optString("content", ""))
        val safeContent = if (QizhiMemoryRules.validate(content) == null) content else ""
        val memoryVersion = root.optLong("memoryVersion", 0L).coerceAtLeast(0L)
        return QizhiMemorySnapshot(safeContent, memoryVersion, currentGeneration)
    }

    private fun writeAtomically(snapshot: QizhiMemorySnapshot, beforeMove: () -> Boolean = { true }): Boolean {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val payload = JSONObject()
            .put("version", SCHEMA_VERSION)
            .put("vaultGeneration", snapshot.vaultGeneration)
            .put("memoryVersion", snapshot.version)
            .put("content", snapshot.content)
            .toString()
            .toByteArray(Charsets.UTF_8)
        check(payload.size <= MAX_FILE_BYTES)
        val temporary = File(parent, file.name + ".tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            if (!beforeMove()) {
                runCatching { temporary.delete() }
                return false
            }
            try {
                Files.move(
                    temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return true
        } catch (e: Exception) {
            runCatching { temporary.delete() }
            throw e
        }
    }

    private fun deleteFiles() {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.name + ".tmp").delete() }
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_FILE_BYTES = 32_768
        private val fileLocks = ConcurrentHashMap<String, Any>()

        internal fun fileLock(file: File): Any {
            val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
            return fileLocks.computeIfAbsent(key) { Any() }
        }

        internal fun fileIn(root: File, databaseName: String, vaultNamespace: String): File =
            File(
                root,
                "qizhi-memory-${QizhiSessionStore.safeSegment(databaseName)}-${QizhiSessionStore.safeSegment(vaultNamespace)}.json",
            )

        fun clearForNamespace(context: Context, databaseName: String, vaultNamespace: String) {
            val file = fileIn(context.applicationContext.noBackupFilesDir, databaseName, vaultNamespace)
            synchronized(fileLock(file)) {
                runCatching { file.delete() }
                runCatching { File(file.parentFile, file.name + ".tmp").delete() }
            }
        }
    }
}
