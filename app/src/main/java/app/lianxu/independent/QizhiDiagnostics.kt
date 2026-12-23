package app.lianxu.independent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.ArrayDeque

internal data class QizhiDiagnosticRow(
    val at: Long,
    val elapsedMs: Long?,
    val event: String,
    val fields: Map<String, String>,
)

/** Bounded tail reads that only expose [BasicDiagnosticFields] projections; never raw JSONL or paths. */
internal object QizhiDiagnostics {
    const val MAX_ROWS = 30
    private const val TAIL_LINES = 300

    fun readTail(directory: File, limit: Int = 10): List<QizhiDiagnosticRow> =
        readTailUpTo(directory, limit.coerceIn(1, MAX_ROWS))

    private fun readTailUpTo(directory: File, wanted: Int): List<QizhiDiagnosticRow> {
        val lines = ArrayDeque<String>(TAIL_LINES)
        for (index in 4 downTo 0) {
            val file = File(directory, "events-$index.jsonl")
            if (!file.isFile) continue
            runCatching {
                file.bufferedReader(Charsets.UTF_8).useLines { sequence ->
                    sequence.forEach { line ->
                        if (lines.size == TAIL_LINES) lines.removeFirst()
                        lines.addLast(line)
                    }
                }
            }
        }
        val rows = ArrayList<QizhiDiagnosticRow>(wanted)
        for (line in lines) {
            val row = runCatching { project(line) }.getOrNull() ?: continue
            rows += row
        }
        return rows.takeLast(wanted)
    }

    private fun project(line: String): QizhiDiagnosticRow? {
        val obj = JsonParser.parseString(line).asJsonObject
        val rawEvent = obj.get("event")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.length in 1..80 } ?: return null
        val at = obj.get("at")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: return null
        val data = obj.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
        val projected = BasicDiagnosticFields.project(rawEvent, data) ?: return null
        val event = QizhiRedaction.excerpt(rawEvent, 80).take(80)
        val fields = linkedMapOf<String, String>()
        projected.entrySet().forEach { (key, value) ->
            if (key.length > 40 || value.isJsonNull || !value.isJsonPrimitive) return@forEach
            val text = value.asString.takeIf { it.length in 0..80 } ?: return@forEach
            if (text.any { it == '\n' || it == '\r' || it.code < 32 }) return@forEach
            fields[key] = QizhiRedaction.excerpt(text, 80).take(80)
        }
        if (fields.isEmpty()) return null
        val elapsed = obj.get("elapsed_ms")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
            ?.takeIf { it in 0..3_600_000 }
        return QizhiDiagnosticRow(at.coerceAtLeast(0), elapsed, event, fields)
    }

    fun errorCounts(directory: File, limit: Int = TAIL_LINES): Map<String, Int> {
        val counts = sortedMapOf<String, Int>()
        val errorValues = (ChatFailure.entries.map { it.name } + ConfigError.entries.map { it.name }).toSet()
        for (row in readTailUpTo(directory, limit.coerceIn(1, TAIL_LINES))) {
            val code = row.fields["error_type"]?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,60}")) }
                ?: row.fields["reason"]?.takeIf { it in errorValues }
                ?: row.fields["failure"]?.takeIf { it in errorValues }
                ?: if (row.event.endsWith(".failed") || row.event.endsWith(".timeout") || row.event.endsWith(".rejected")) row.event else null
            if (code != null) counts[code] = (counts[code] ?: 0) + 1
        }
        return counts
    }

    fun processSummaries(directory: File): List<QizhiProcessRow> =
        runCatching { ProcessEvidence.rows(File(directory, "process")) }.getOrDefault(emptyList()).mapNotNull { row ->
            runCatching {
                val event = row.get("event")?.asString?.takeIf { it in setOf("process.exit", "process.last_action", "process.uncaught") } ?: return@mapNotNull null
                QizhiProcessRow(
                    at = row.get("at").asLong.coerceAtLeast(0),
                    event = event,
                    reason = row.get("reason")?.asString?.takeIf { it.matches(Regex("[A-Z_]{1,40}")) }?.let { QizhiRedaction.excerpt(it, 40).take(40) },
                    page = row.get("page")?.asString?.takeIf { it.matches(Regex("[a-z0-9-]{1,40}")) && it != "other" }?.let { QizhiRedaction.excerpt(it, 40).take(40) },
                    action = row.get("action")?.asString?.takeIf { it.matches(Regex("[A-Z_]{1,40}")) }?.let { QizhiRedaction.excerpt(it, 40).take(40) },
                    exceptionType = row.get("exception_type")?.asString?.takeIf { it.matches(Regex("[A-Za-z0-9_.$]{1,80}")) }?.let { QizhiRedaction.excerpt(it, 80).take(80) },
                    causeType = row.get("cause_type")?.asString?.takeIf { it.matches(Regex("[A-Za-z0-9_.$]{1,80}")) }?.let { QizhiRedaction.excerpt(it, 80).take(80) },
                )
            }.getOrNull()
        }

    fun processExitCounts(directory: File): Map<String, Int> {
        val counts = sortedMapOf<String, Int>()
        for (row in processSummaries(directory)) {
            val code = when (row.event) {
                "process.exit" -> row.reason
                "process.uncaught" -> row.exceptionType ?: row.causeType
                else -> null
            }?.takeIf { it.length in 1..60 } ?: continue
            counts[code] = (counts[code] ?: 0) + 1
        }
        return counts
    }
}

internal data class QizhiProcessRow(
    val at: Long,
    val event: String,
    val reason: String?,
    val page: String?,
    val action: String?,
    val exceptionType: String?,
    val causeType: String?,
)
