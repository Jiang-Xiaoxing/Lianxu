package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Availability of the two controlled public-web targets allowed for the steward. */
internal data class QizhiWebTools(
    val searchRevision: String? = null,
    val readRevision: String? = null,
) {
    val searchAvailable: Boolean get() = searchRevision != null
    val readAvailable: Boolean get() = readRevision != null
    val any: Boolean get() = searchAvailable || readAvailable
}

internal sealed interface QizhiWebOutcome {
    data class Success(val items: List<ResearchEvidence>) : QizhiWebOutcome
    object Revoked : QizhiWebOutcome
    data class Failed(val code: String = "failed") : QizhiWebOutcome
}

/** Narrow boundary over ToolRegistry's raw search/read targets; never accepts a browser renderer. */
internal interface QizhiWebGateway {
    suspend fun targets(): List<ResearchTarget>
    suspend fun read(target: ResearchTarget, question: String): List<ResearchEvidence>
}

internal class ToolRegistryWebGateway(private val registry: ToolRegistry) : QizhiWebGateway {
    override suspend fun targets(): List<ResearchTarget> = withContext(Dispatchers.IO) { registry.targets() }

    override suspend fun read(target: ResearchTarget, question: String): List<ResearchEvidence> =
        // Renderer is deliberately null: no ResearchRuntime, browser rendering, Bilibili state or MCP path is reachable.
        registry.read(target, question, render = null)
}

/** In-flight steward web calls keyed by exact tool target id/revision so ToolRegistry revocation cancels them immediately. */
internal object QizhiWebRevocationRegistry {
    internal class Registration internal constructor(val target: ResearchTarget, val job: Job) {
        private val revoked = AtomicBoolean(false)
        internal fun revoke() {
            revoked.set(true)
            job.cancel()
        }
        fun wasRevoked(): Boolean = revoked.get()
    }
    private val lock = Any()
    private val active = mutableSetOf<Registration>()
    fun register(target: ResearchTarget, job: Job): Registration {
        val registration = Registration(target, job)
        synchronized(lock) { active += registration }
        return registration
    }
    fun unregister(registration: Registration) {
        synchronized(lock) { active -= registration }
    }
    fun revoke(targets: Collection<ResearchTarget>) {
        if (targets.isEmpty()) return
        val revoked = targets.mapTo(hashSetOf()) { it.id to it.revision }
        val hits = synchronized(lock) { active.filter { (it.target.id to it.target.revision) in revoked } }
        hits.forEach { it.revoke() }
    }
}

/** Revalidates the exact target revision before and after each ToolRegistry call. */
internal class QizhiWebTargetRunner(private val gateway: QizhiWebGateway) {
    suspend fun tools(): QizhiWebTools {
        val targets = runCatching { gateway.targets() }.getOrDefault(emptyList())
        return QizhiWebTools(
            searchRevision = targets.firstOrNull { it.id == "search" }?.revision,
            readRevision = targets.firstOrNull { it.id == "read" }?.revision,
        )
    }

    suspend fun search(query: String, revision: String): QizhiWebOutcome {
        val target = currentTarget("search", revision) ?: return QizhiWebOutcome.Revoked
        return execute(target) { gateway.read(target, query) }
    }

    suspend fun read(url: String, revision: String): QizhiWebOutcome {
        val target = currentTarget("read", revision) ?: return QizhiWebOutcome.Revoked
        return execute(target) { gateway.read(target, url) }
    }

    private suspend fun currentTarget(id: String, revision: String): ResearchTarget? =
        runCatching { gateway.targets().firstOrNull { it.id == id && it.revision == revision } }.getOrNull()

    private suspend fun execute(
        target: ResearchTarget,
        action: suspend () -> List<ResearchEvidence>,
    ): QizhiWebOutcome {
        val parent = currentCoroutineContext()
        val childJob = kotlinx.coroutines.SupervisorJob(parent[Job])
        val registration = QizhiWebRevocationRegistry.register(target, childJob)
        val childScope = CoroutineScope(parent + childJob)
        val deferred = childScope.async(start = CoroutineStart.DEFAULT) { action() }
        try {
            val items = try {
                deferred.await()
            } catch (e: CancellationException) {
                parent.ensureActive()
                if (registration.wasRevoked()) return QizhiWebOutcome.Revoked
                throw e
            }
            if (registration.wasRevoked() || !stillCurrent(target)) return QizhiWebOutcome.Revoked
            return QizhiWebOutcome.Success(items)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return if (registration.wasRevoked() || !stillCurrent(target)) QizhiWebOutcome.Revoked
            else QizhiWebOutcome.Failed(if (e is BrowserReadUnavailable) "needs_browser" else "failed")
        } finally {
            QizhiWebRevocationRegistry.unregister(registration)
            childJob.cancel()
        }
    }

    private suspend fun stillCurrent(target: ResearchTarget): Boolean =
        runCatching { gateway.targets().any { it == target } }.getOrDefault(false)
}

/** Narrow read-only boundary used by the steward runtime; implementations never write user data. */
internal interface QizhiToolSource {
    suspend fun readHelpTopic(topicId: String): String
    suspend fun readHealthReport(): String
    suspend fun readRecentDiagnostics(limit: Int): String
    suspend fun readRecentTurns(roleQuery: String?, limit: Int): String
    /** Clears turn snapshots at the beginning of one steward ask(). */
    fun resetReadSnapshots() {}
    /** Re-checks every turn snapshot read during this ask against the live local database. */
    suspend fun verifyReadSnapshots(): Boolean = true
    /** Currently enabled public-web targets (search needs key; read needs switch); disabled by default. */
    suspend fun webTools(): QizhiWebTools = QizhiWebTools()
    suspend fun webSearch(query: String, revision: String): QizhiWebOutcome = QizhiWebOutcome.Failed("unavailable")
    suspend fun readPublicPage(url: String, revision: String): QizhiWebOutcome = QizhiWebOutcome.Failed("unavailable")
}

internal class QizhiReadTools(
    private val store: Store,
    private val repo: ProcessingRepository,
    private val diagnosticsDirectory: File,
    private val epoch: () -> Long,
    private val health: suspend () -> QizhiHealthReport,
    webGateway: QizhiWebGateway = ToolRegistryWebGateway(ToolRegistry(store)),
) : QizhiToolSource {
    private val web = QizhiWebTargetRunner(webGateway)
    private val snapshotLock = Any()
    private val snapshots = ArrayList<TurnReadSnapshot>()
    private var epochInvalidated = false

    override suspend fun webTools(): QizhiWebTools = web.tools()
    override suspend fun webSearch(query: String, revision: String): QizhiWebOutcome = web.search(query, revision)
    override suspend fun readPublicPage(url: String, revision: String): QizhiWebOutcome = web.read(url, revision)

    override fun resetReadSnapshots() {
        synchronized(snapshotLock) {
            snapshots.clear()
            epochInvalidated = false
        }
    }

    override suspend fun verifyReadSnapshots(): Boolean {
        val (copy, invalidated) = synchronized(snapshotLock) { snapshots.toList() to epochInvalidated }
        if (invalidated) return false
        if (copy.isEmpty()) return true
        val currentEpoch = AppMutationGate.dataEpoch()
        if (copy.any { it.epoch != currentEpoch }) return false
        return repo.read { db -> copy.all { verifyTurnSnapshot(db, it) } }
    }
    override suspend fun readHelpTopic(topicId: String): String {
        val id = topicId.trim().lowercase()
        QizhiManual.read(id)?.let { return it }
        return JSONObject().put("error", "unknown_topic").put("topics", JSONArray(QizhiManual.topics.map { it.id })).toString()
    }

    override suspend fun readHealthReport(): String = health().toToolJson()

    override suspend fun readRecentDiagnostics(limit: Int): String {
        val wanted = limit.coerceIn(1, QizhiDiagnostics.MAX_ROWS)
        val directory = diagnosticsDirectory
        val recent = withContext(Dispatchers.IO) {
            val journal = QizhiDiagnostics.readTail(directory, QizhiDiagnostics.MAX_ROWS)
            val process = QizhiDiagnostics.processSummaries(directory)
            val combined = buildList<Pair<Long, JSONObject>> {
                journal.forEach { row ->
                    val data = JSONObject()
                    row.fields.toSortedMap().forEach { (key, value) -> data.put(key, value) }
                    val item = JSONObject().put("source", "journal").put("at", row.at).put("event", row.event)
                    row.elapsedMs?.let { item.put("elapsed_ms", it) }
                    item.put("data", data)
                    add(row.at to item)
                }
                process.forEach { row ->
                    val item = JSONObject().put("source", "process").put("at", row.at).put("event", row.event)
                    row.reason?.let { item.put("reason", it) }
                    row.page?.let { item.put("page", it) }
                    row.action?.let { item.put("action", it) }
                    row.exceptionType?.let { item.put("exception_type", it) }
                    row.causeType?.let { item.put("cause_type", it) }
                    add(row.at to item)
                }
            }
            combined.sortedWith(compareBy<Pair<Long, JSONObject>> { it.first }.thenBy { it.second.optString("event") })
                .takeLast(wanted).map { it.second }
        }
        return JSONObject().put("limit", wanted).put("items", JSONArray(recent)).toString()
    }

    override suspend fun readRecentTurns(roleQuery: String?, limit: Int): String {
        val wanted = limit.coerceIn(1, 3)
        val query = roleQuery?.trim()?.take(60).orEmpty()
        val safeQuery = QizhiRedaction.excerpt(query, 60)
        val outcome = repo.read { db ->
            val startEpoch = epoch()
            val roles = db.rawQuery("SELECT id,name FROM friends ORDER BY rowid", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) }
            }
            val selected = if (query.isBlank()) {
                db.rawQuery(
                    "SELECT f.id,f.name FROM friends f LEFT JOIN messages m ON m.friend_id=f.id GROUP BY f.id " +
                        "ORDER BY COALESCE(MAX(m.created),0) DESC, f.rowid DESC LIMIT 1", null,
                ).use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }
            } else {
                val exact = roles.firstOrNull { it.second.equals(query, ignoreCase = true) }
                exact ?: roles.firstOrNull { it.second.contains(query, ignoreCase = true) }
            }
            if (selected == null) {
                TurnReadOutcome(
                    JSONObject().put("status", if (query.isBlank()) "no_role" else "not_found")
                        .put("query", safeQuery).put("data_epoch", startEpoch).put("turns", JSONArray()).toString(),
                    startEpoch, emptyList(),
                )
            } else {
                val (roleId, roleName) = selected
                val turns = JSONArray()
                val readSnapshots = ArrayList<TurnReadSnapshot>()
                db.rawQuery(
                    """SELECT t.id,t.user_message_id,t.assistant_message_id,t.attempt,
                        CASE WHEN COALESCE(su.deleted,0)=1 THEN NULL ELSE u.body END,
                        CASE WHEN COALESCE(sa.deleted,0)=1 THEN NULL ELSE a.body END,
                        u.created,a.created,
                        (SELECT length(mr.display_reasoning) FROM message_reasoning mr WHERE mr.message_id=t.assistant_message_id),
                        CASE WHEN u.id IS NULL THEN 0 ELSE 1 END,
                        CASE WHEN a.id IS NULL THEN 0 ELSE 1 END,
                        t.state,t.error_code,COALESCE(su.revision,1),COALESCE(sa.revision,1)
                        FROM chat_turns t
                        LEFT JOIN messages u ON u.id=t.user_message_id
                        LEFT JOIN messages a ON a.id=t.assistant_message_id
                        LEFT JOIN message_state su ON su.message_id=t.user_message_id
                        LEFT JOIN message_state sa ON sa.message_id=t.assistant_message_id
                        WHERE t.friend_id=? AND t.state IN ('COMPLETED','FAILED','INTERRUPTED')
                        ORDER BY t.user_message_id DESC LIMIT ?""",
                    arrayOf(roleId, (wanted + 8).toString()),
                ).use { c ->
                    while (c.moveToNext() && turns.length() < wanted) {
                        val turnId = c.getString(0)
                        val userMessageId = c.getLong(1)
                        val assistantMessageId = if (c.isNull(2)) null else c.getLong(2)
                        val attempt = c.getInt(3)
                        val userBody = if (c.isNull(4)) null else c.getString(4)
                        val assistantBody = if (c.isNull(5)) null else c.getString(5)
                        val userExists = c.getInt(9) == 1
                        val assistantExists = c.getInt(10) == 1
                        val assistantLinked = assistantMessageId != null
                        val turnState = c.getString(11) ?: ""
                        val rawError = if (c.isNull(12)) "" else c.getString(12)
                        val userRevision = if (userExists) c.getLong(13) else 0L
                        val assistantRevision = if (assistantExists) c.getLong(14) else 0L
                        // Deleted/withdrawn rows exist but hide their body: exclude them entirely.
                        if (userExists && userBody == null) continue
                        if (assistantExists && assistantBody == null) continue
                        if (userBody != null && isPlaceholder(userBody)) continue
                        if (assistantBody != null && isPlaceholder(assistantBody)) continue
                        if (userBody.orEmpty().isBlank() && assistantBody.orEmpty().isBlank()) continue
                        val assistantNotLanded = !assistantLinked && !assistantExists && turnState != "COMPLETED"
                        val missing = !userExists || (assistantLinked && !assistantExists) || (!assistantExists && !assistantNotLanded)
                        val reasoningChars = if (c.isNull(8)) 0 else c.getInt(8).coerceAtLeast(0)
                        val tools = JSONArray()
                        ChatToolJournal.read(db, turnId).filter { it.attempt == attempt && it.state != ChatToolActivity.SUPERSEDED }.forEach { tool ->
                            tools.put(JSONObject()
                                .put("name", QizhiRedaction.excerpt((tool.tool ?: tool.title).take(40), 40))
                                .put("state", QizhiRedaction.excerpt(tool.state, 40)))
                        }
                        val errorCode = rawError.trim().takeIf { it.isNotEmpty() }?.let { QizhiRedaction.excerpt(it, 60) }.orEmpty()
                        turns.put(JSONObject()
                            .put("turn_id", QizhiRedaction.excerpt(turnId, 80))
                            .put("attempt", attempt)
                            .put("turn_state", turnState)
                            .put("evidence", if (missing) "unknown" else "ok")
                            .put("user_text", userBody?.let(QizhiRedaction::excerpt) ?: "unknown")
                            .put("assistant_text", when {
                                assistantBody != null -> QizhiRedaction.excerpt(assistantBody)
                                assistantNotLanded -> ""
                                else -> "unknown"
                            })
                            .put("reasoning_status", when {
                                missing -> "unknown"
                                assistantNotLanded -> "absent"
                                reasoningChars > 0 -> "returned"
                                else -> "absent"
                            })
                            .put("reasoning_chars", when {
                                missing -> -1
                                assistantNotLanded -> 0
                                else -> reasoningChars
                            })
                            .put("error_code", errorCode)
                            .put("tools", tools))
                        readSnapshots += TurnReadSnapshot(
                            epoch = startEpoch, roleId = roleId, roleName = roleName,
                            turnId = turnId, attempt = attempt, turnState = turnState,
                            userMessageId = userMessageId, userExists = userExists, userRevision = userRevision, userBody = userBody,
                            assistantMessageId = assistantMessageId, assistantExists = assistantExists,
                            assistantRevision = assistantRevision, assistantBody = assistantBody,
                        )
                    }
                }
                TurnReadOutcome(
                    JSONObject().put("status", "ok")
                        .put("role", QizhiRedaction.excerpt(roleName, 80))
                        .put("role_id", QizhiRedaction.excerpt(roleId, 80))
                        .put("data_epoch", startEpoch)
                        .put("epoch_stable", true)
                        .put("limit", wanted)
                        .put("turns", turns).toString(),
                    startEpoch, readSnapshots,
                )
            }
        }
        val endEpoch = epoch()
        if (endEpoch != outcome.epoch) {
            synchronized(snapshotLock) {
                snapshots.clear()
                epochInvalidated = true
            }
            return JSONObject().put("status", "epoch_changed")
                .put("query", safeQuery)
                .put("data_epoch", outcome.epoch)
                .put("epoch_stable", false)
                .put("limit", wanted)
                .put("turns", JSONArray()).toString()
        }
        if (outcome.snapshots.isNotEmpty()) synchronized(snapshotLock) { snapshots += outcome.snapshots }
        return outcome.json
    }

    private fun readSnapshotMessage(db: android.database.sqlite.SQLiteDatabase, id: Long): SnapshotMessage? =
        db.rawQuery(
            "SELECT m.friend_id,m.body,m.mine,COALESCE(s.deleted,0),COALESCE(s.revision,1) " +
                "FROM messages m LEFT JOIN message_state s ON s.message_id=m.id WHERE m.id=?",
            arrayOf(id.toString()),
        ).use { c ->
            if (!c.moveToFirst()) null
            else SnapshotMessage(c.getString(0), c.getString(1), c.getInt(2) != 0, c.getInt(3) != 0, c.getLong(4))
        }

    private fun verifyTurnSnapshot(db: android.database.sqlite.SQLiteDatabase, s: TurnReadSnapshot): Boolean {
        val roleName = db.rawQuery("SELECT name FROM friends WHERE id=?", arrayOf(s.roleId)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: return false
        if (roleName != s.roleName) return false
        var turnFound = false
        var turnFriend = ""
        var turnUser = -1L
        var turnAssistant: Long? = null
        var turnAttempt = -1
        var turnState = ""
        db.rawQuery(
            "SELECT friend_id,user_message_id,assistant_message_id,attempt,state FROM chat_turns WHERE id=?",
            arrayOf(s.turnId),
        ).use { c ->
            if (c.moveToFirst()) {
                turnFound = true
                turnFriend = c.getString(0)
                turnUser = c.getLong(1)
                turnAssistant = if (c.isNull(2)) null else c.getLong(2)
                turnAttempt = c.getInt(3)
                turnState = c.getString(4)
            }
        }
        if (!turnFound || turnFriend != s.roleId || turnUser != s.userMessageId ||
            turnAssistant != s.assistantMessageId || turnAttempt != s.attempt || turnState != s.turnState) return false
        val user = readSnapshotMessage(db, s.userMessageId)
        if (s.userExists != (user != null)) return false
        if (user != null) {
            if (user.friendId != s.roleId || !user.mine || user.deleted || user.revision != s.userRevision || user.body != s.userBody) return false
        }
        if (s.assistantMessageId == null) {
            if (s.assistantExists) return false
        } else {
            val assistant = readSnapshotMessage(db, s.assistantMessageId)
            if (s.assistantExists != (assistant != null)) return false
            if (assistant != null) {
                if (assistant.friendId != s.roleId || assistant.mine || assistant.deleted ||
                    assistant.revision != s.assistantRevision || assistant.body != s.assistantBody) return false
            }
        }
        return true
    }

    private fun isPlaceholder(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        return trimmed in setOf("【已撤回】", "【已屏蔽】", "[已撤回]", "[已屏蔽]", "[已删除]", "【已删除】") ||
            trimmed.startsWith("【合并占位】")
    }
}

private data class TurnReadOutcome(
    val json: String,
    val epoch: Long,
    val snapshots: List<TurnReadSnapshot>,
)

private data class TurnReadSnapshot(
    val epoch: Long,
    val roleId: String,
    val roleName: String,
    val turnId: String,
    val attempt: Int,
    val turnState: String,
    val userMessageId: Long,
    val userExists: Boolean,
    val userRevision: Long,
    val userBody: String?,
    val assistantMessageId: Long?,
    val assistantExists: Boolean,
    val assistantRevision: Long,
    val assistantBody: String?,
)

private data class SnapshotMessage(
    val friendId: String,
    val body: String,
    val mine: Boolean,
    val deleted: Boolean,
    val revision: Long,
)

internal object QizhiRedaction {
    private val assignedKey = Regex("""(?i)(?<![A-Za-z0-9_-])(?:\\*["'])?(SESSDATA|api[_-]?key|access[_-]?token|refresh[_-]?token|token|password|secret)(?:\\*["'])?\s*[:=：＝]\s*""")
    private val headerKey = Regex("""(?i)(?<![A-Za-z0-9_-])(?:\\*["'])?(authorization|proxy-authorization|cookie|set-cookie|x-api-key)(?:\\*["'])?\s*[:=：＝]\s*""")
    private val bearer = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9+/=._~-]+""")
    private val token = Regex("""(?i)\b(?:sk|sess|ghp|gho|github_pat)[-_][A-Za-z0-9_-]+""")
    private val path = Regex("""(?i)(?:[A-Za-z]:\\|/data/|/storage/|/sdcard/)[^\s"'<>]+""")

    private data class RedactionSpan(val start: Int, val end: Int, val replacement: String)

    private fun scanValue(text: String, start: Int, header: Boolean, matchStart: Int): RedactionSpan? {
        if (start >= text.length) return null
        if (text.startsWith("[已脱敏]", start)) return null
        val first = text[start]
        if (first == '\\') {
            var slashes = 0
            var p = start
            while (p < text.length && text[p] == '\\') {
                slashes++
                p++
            }
            if (slashes >= 2 && p < text.length && (text[p] == '"' || text[p] == '\'')) {
                // Multi-layer JSON escaping has ambiguous closing boundaries; mask the remainder of the line.
                var e = matchStart
                while (e < text.length && text[e] != '\n' && text[e] != '\r') e++
                return RedactionSpan(matchStart, e, "[已脱敏]")
            }
        }
        val escapedOuter = first == '\\' && start + 1 < text.length && (text[start + 1] == '"' || text[start + 1] == '\'')
        val quote: Char
        val contentStart: Int
        if (escapedOuter) {
            quote = text[start + 1]
            contentStart = start + 2
        } else if (first == '"' || first == '\'') {
            quote = first
            contentStart = start + 1
        } else {
            if (header) {
                var e = start
                while (e < text.length && text[e] != '\n' && text[e] != '\r') e++
                if (e <= start) return null
                return RedactionSpan(start, e, "[已脱敏]")
            }
            var e = start
            while (e < text.length) {
                val ch = text[e]
                if (ch.isWhitespace() || ch in ",;)]}\"'") break
                e++
            }
            if (e <= start) return null
            return RedactionSpan(start, e, "[已脱敏]")
        }
        var i = contentStart
        var closedAt = -1
        var afterClose = -1
        while (i < text.length) {
            val ch = text[i]
            if (escapedOuter) {
                if (ch == '\\' && i + 1 < text.length && text[i + 1] == quote) {
                    closedAt = i
                    afterClose = i + 2
                    break
                }
                if (ch == '\\' && i + 1 < text.length) {
                    i += 2
                    continue
                }
                if (ch == '\n' || ch == '\r') break
                i++
            } else {
                if (ch == '\\' && i + 1 < text.length) {
                    i += 2
                    continue
                }
                if (ch == quote) {
                    closedAt = i
                    afterClose = i + 1
                    break
                }
                if (ch == '\n' || ch == '\r') break
                i++
            }
        }
        if (escapedOuter) {
            // Escaped credential fragments are removed together with their key so no raw
            // "\\\"name\\\"" fragment survives for later log redactors to discard unrelated text.
            val end = if (closedAt >= 0) afterClose else {
                var e = contentStart
                while (e < text.length && text[e] != '\n' && text[e] != '\r') e++
                e
            }
            return RedactionSpan(matchStart, end, "[已脱敏]")
        }
        val prefix = text.substring(start, contentStart)
        if (closedAt >= 0) {
            val suffix = text.substring(closedAt, afterClose)
            return RedactionSpan(start, afterClose, prefix + "[已脱敏]" + suffix)
        }
        var e = contentStart
        while (e < text.length && text[e] != '\n' && text[e] != '\r') e++
        return RedactionSpan(start, e, prefix + "[已脱敏]")
    }

    private fun redactKeyValues(text: String, keyRegex: Regex, header: Boolean): String {
        var out: StringBuilder? = null
        var last = 0
        for (match in keyRegex.findAll(text)) {
            if (match.range.first < last) continue
            val span = scanValue(text, match.range.last + 1, header, match.range.first) ?: continue
            if (span.start < last) continue
            if (out == null) out = StringBuilder(text.length + 16)
            out.append(text, last, span.start)
            out.append(span.replacement)
            last = span.end
        }
        if (out == null) return text
        out.append(text, last, text.length)
        return out.toString()
    }

    fun sanitize(raw: String): String {
        var text = raw.replace("\r\n", "\n").replace('\r', '\n')
        text = redactKeyValues(text, headerKey, header = true)
        text = redactKeyValues(text, assignedKey, header = false)
        text = Diagnostics.redact(text)
        text = bearer.replace(text) { "${it.groupValues[1]} [已脱敏]" }
        text = token.replace(text, "[已脱敏]")
        text = path.replace(text, "[路径已省略]")
        return text
    }

    fun excerpt(raw: String, limit: Int = 400): String {
        val text = sanitize(raw)
        return if (text.length > limit) text.take(limit - 1) + "…" else text
    }
}

internal fun QizhiHealthReport.toToolJson(): String {
    val root = JSONObject()
    root.put("readiness", readiness.name)
    root.put("config_count", configCount)
    root.put("chat_capable_count", chatCapableCount)
    root.put("embedding_count", embeddingCount)
    root.put("chat_purpose_selected", chatPurposeSelected)
    root.put("chat_key_present", chatKeyPresent)
    root.put("vault_read_error", vaultReadError)
    root.put("protocols", JSONArray(protocols))
    root.put("thinking_modes", JSONArray(thinkingModes))
    root.put("purposes", JSONObject().apply { purposes.forEach { (purpose, selected) -> put(purpose.key, selected) } })
    root.put("background", JSONObject().apply {
        put("ignoring_battery_optimizations", background.ignoringBatteryOptimizations)
        put("power_save_mode", background.powerSaveMode)
        put("background_restricted", background.backgroundRestricted)
        put("notifications_enabled", background.notificationsEnabled)
        put("chat_channel_blocked", background.chatChannelBlocked)
    })
    root.put("message_channel_blocked", messageChannelBlocked)
    root.put("roles", roles)
    root.put("active_memories", activeMemories)
    root.put("indexed_vectors", indexedVectors)
    root.put("memory_recall", memoryRecall)
    root.put("immediate_write", immediateWrite)
    root.put("search_enabled", searchEnabled)
    root.put("read_enabled", readEnabled)
    root.put("browser_enabled", browserEnabled)
    root.put("voice_configured", voiceConfigured)
    root.put("bilibili_logged_in", bilibiliLoggedIn)
    root.put("recent_errors", JSONObject().apply { recentErrors.forEach { (key, value) -> put(key, value) } })
    root.put("process_exits", JSONObject().apply { processExits.forEach { (key, value) -> put(key, value) } })
    root.put("items", JSONArray(items.map { item ->
        JSONObject().put("id", item.id).put("label", item.label).put("summary", item.summary)
            .put("tone", item.tone.name).put("action", item.action?.wire ?: "").put("action_label", item.actionLabel)
    }))
    return root.toString()
}
