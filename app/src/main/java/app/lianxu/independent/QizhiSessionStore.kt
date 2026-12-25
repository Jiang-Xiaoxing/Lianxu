package app.lianxu.independent

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Private completed turn snapshot. Evidence, tools and live state never leave memory. */
internal data class QizhiStoredSession(
    val conversationId: String,
    val nextKey: Long,
    val messages: List<QizhiChatMessage>,
)

/**
 * Qizhi's own private JSON session, isolated per database + vault namespace in noBackupFilesDir.
 * It is deliberately independent from SQLite, model backup archives and Android Auto Backup.
 */
internal class QizhiSessionStore(
    private val file: File,
    private val generationKey: String,
    private val generationReader: suspend () -> String,
) {
    constructor(context: Context, store: Store, vaultNamespace: String = AppServices.vaultNamespace) : this(
        file = fileIn(context.applicationContext.noBackupFilesDir, store.databaseFileName, vaultNamespace),
        generationKey = generationKeyFor(vaultNamespace),
        generationReader = { store.preference(generationKeyFor(vaultNamespace), "") },
    )

    private data class Parsed(val generation: String, val session: QizhiStoredSession)

    suspend fun load(): QizhiStoredSession? {
        if (!file.exists()) return null
        val parsed: Parsed? = withContext(Dispatchers.IO) {
            val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
            if (raw == null || raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
                deleteFiles()
                return@withContext null
            }
            val root = runCatching { JSONObject(raw) }.getOrNull()
            if (root == null || root.optInt("version", -1) != SCHEMA_VERSION) {
                deleteFiles()
                return@withContext null
            }
            val conversationId = root.optString("conversationId", "").trim()
            val array = root.optJSONArray("messages")
            if (conversationId.isEmpty() || conversationId.length > 120 || array == null) {
                deleteFiles()
                return@withContext null
            }
            val messages = ArrayList<QizhiChatMessage>()
            for (index in 0 until minOf(array.length(), MAX_MESSAGES)) {
                val item = array.optJSONObject(index) ?: continue
                val key = item.optLong("key", 0L)
                if (key <= 0L) continue
                val text = limitChars(item.optString("text", ""), MAX_TEXT_CHARS)
                val imageCount = item.optInt("imageCount", 0).coerceIn(0, 3)
                val stickerHash = item.optString("stickerHash", "").trim().take(128)
                val stickerLabel = limitChars(item.optString("stickerLabel", "").trim(), 120)
                if (text.isBlank() && imageCount == 0 && stickerHash.isEmpty()) continue
                when (item.optString("role", "")) {
                    "user" -> messages += QizhiChatMessage.User(key, text, imageCount, stickerHash, stickerLabel)
                    "assistant" -> {
                        if (text.isBlank()) continue
                        val actions = ArrayList<QizhiAction>()
                        item.optJSONArray("actions")?.let { wires ->
                            for (position in 0 until minOf(wires.length(), 3)) {
                                val action = QizhiAction.parseChat(wires.optString(position, "")) ?: continue
                                if (action !in actions) actions += action
                            }
                        }
                        val reasoning = limitChars(item.optString("reasoning", ""), MAX_REASONING_CHARS)
                        messages += QizhiChatMessage.Assistant(
                            key, text, actions = actions,
                            usedPrivateTurns = item.optBoolean("privateTurns", false),
                            memoryUpdated = item.optBoolean("memoryUpdated", false),
                            usedLongTermMemory = item.optBoolean("usedLongTermMemory", false),
                            reasoning = reasoning,
                        )
                    }
                }
            }
            val nextKey = maxOf(
                root.optLong("nextKey", 1L),
                (messages.maxOfOrNull { it.key } ?: 0L) + 1L,
                1L,
            )
            Parsed(
                generation = root.optString("vaultGeneration", ""),
                session = QizhiStoredSession(conversationId, nextKey, messages),
            )
        }
        if (parsed == null) return null
        val currentGeneration = try {
            generationReader()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        if (parsed.generation != currentGeneration) {
            // A full-library restore rotates the vault generation; old private turns are stale.
            withContext(Dispatchers.IO) { deleteFiles() }
            return null
        }
        return parsed.session
    }

    suspend fun save(session: QizhiStoredSession) {
        val currentGeneration = generationReader()
        withContext(Dispatchers.IO) {
            var entries = session.messages
                .takeLast(MAX_MESSAGES)
                .map { message ->
                    when (message) {
                        is QizhiChatMessage.User -> StoredEntry(
                            key = message.key,
                            role = "user",
                            text = limitChars(QizhiRedaction.sanitize(message.text), MAX_TEXT_CHARS),
                            actions = emptyList(),
                            imageCount = message.imageCount.coerceIn(0, 3),
                            stickerHash = message.stickerHash.trim().take(128),
                            stickerLabel = limitChars(QizhiRedaction.sanitize(message.stickerLabel.trim()), 120),
                        )
                        is QizhiChatMessage.Assistant -> StoredEntry(
                            key = message.key,
                            role = "assistant",
                            text = limitChars(QizhiRedaction.sanitize(message.text), MAX_TEXT_CHARS),
                            actions = message.actions.map { it.wire }
                                .filter { wire -> QizhiAction.parseChat(wire) != null }
                                .distinct()
                                .take(3),
                            privateTurns = message.usedPrivateTurns,
                            memoryUpdated = message.memoryUpdated,
                            usedLongTermMemory = message.usedLongTermMemory,
                            reasoning = limitChars(QizhiRedaction.sanitize(message.reasoning).trim(), MAX_REASONING_CHARS),
                        )
                    }
                }
                .filterNot { it.role == "user" && it.text.isBlank() && it.imageCount == 0 && it.stickerHash.isEmpty() }
            var bytes = encode(currentGeneration, session, entries)
            if (bytes.size > MAX_BYTES) {
                // Evict oldest assistant reasoning fields first so completed dialogue turns survive.
                val mutable = entries.toMutableList()
                for (index in mutable.indices) {
                    if (bytes.size <= MAX_BYTES) break
                    val entry = mutable[index]
                    if (entry.role == "assistant" && entry.reasoning.isNotEmpty()) {
                        mutable[index] = entry.copy(reasoning = "")
                        bytes = encode(currentGeneration, session, mutable)
                    }
                }
                entries = mutable
            }
            while (bytes.size > MAX_BYTES && entries.isNotEmpty()) {
                // Drop oldest whole turns first so the surviving transcript stays paired.
                entries = entries.drop(if (entries.size >= 2) 2 else 1)
                bytes = encode(currentGeneration, session, entries)
            }
            if (bytes.size > MAX_BYTES) return@withContext
            writeAtomically(bytes)
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) { deleteFiles() }

    private data class StoredEntry(
        val key: Long,
        val role: String,
        val text: String,
        val actions: List<String>,
        val privateTurns: Boolean = false,
        val imageCount: Int = 0,
        val stickerHash: String = "",
        val stickerLabel: String = "",
        val memoryUpdated: Boolean = false,
        val usedLongTermMemory: Boolean = false,
        val reasoning: String = "",
    )

    private fun encode(generation: String, session: QizhiStoredSession, entries: List<StoredEntry>): ByteArray {
        val root = JSONObject()
        root.put("version", SCHEMA_VERSION)
        root.put("vaultGeneration", generation)
        root.put("conversationId", session.conversationId)
        root.put("nextKey", session.nextKey)
        val array = JSONArray()
        entries.forEach { entry ->
            val item = JSONObject()
            item.put("key", entry.key)
            item.put("role", entry.role)
            item.put("text", entry.text)
            if (entry.role == "assistant") {
                item.put("actions", JSONArray(entry.actions))
                if (entry.privateTurns) item.put("privateTurns", true)
                if (entry.memoryUpdated) item.put("memoryUpdated", true)
                if (entry.usedLongTermMemory) item.put("usedLongTermMemory", true)
                if (entry.reasoning.isNotEmpty()) item.put("reasoning", entry.reasoning)
            } else {
                if (entry.imageCount > 0) item.put("imageCount", entry.imageCount)
                if (entry.stickerHash.isNotEmpty()) {
                    item.put("stickerHash", entry.stickerHash)
                    if (entry.stickerLabel.isNotEmpty()) item.put("stickerLabel", entry.stickerLabel)
                }
            }
            array.put(item)
        }
        root.put("messages", array)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    private fun writeAtomically(bytes: ByteArray) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val temporary = File(parent, file.name + ".tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(
                    temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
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
        const val MAX_MESSAGES = 40
        const val MAX_TEXT_CHARS = 4000
        const val MAX_REASONING_CHARS = 2000
        const val MAX_BYTES = 65_536

        fun generationKeyFor(vaultNamespace: String): String = "model-vault-generation:$vaultNamespace"

        internal fun fileIn(root: File, databaseName: String, vaultNamespace: String): File =
            File(root, "qizhi-session-${safeSegment(databaseName)}-${safeSegment(vaultNamespace)}.json")

        internal fun safeSegment(raw: String): String {
            val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").take(48).trim('_').ifEmpty { "_" }
            return "${cleaned}_${Integer.toHexString(raw.hashCode())}"
        }

        /** Best-effort cleanup for a committed full restore; the namespace is embedded in the file name. */
        fun clearForNamespace(context: Context, databaseName: String, vaultNamespace: String) {
            val file = fileIn(context.applicationContext.noBackupFilesDir, databaseName, vaultNamespace)
            runCatching { file.delete() }
            runCatching { File(file.parentFile, file.name + ".tmp").delete() }
        }
    }
}

private fun limitChars(text: String, max: Int): String {
    if (text.length <= max) return text
    var end = max
    if (end > 0 && text[end - 1].isHighSurrogate()) end--
    return text.substring(0, end)
}
