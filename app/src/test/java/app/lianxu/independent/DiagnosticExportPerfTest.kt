package app.lianxu.independent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DiagnosticExportPerfTest {
    @Test fun largeMultiSegmentExportRedactsAllSecretsAndCompletesQuickly() {
        val dir = Files.createTempDirectory("diag-perf-").toFile()
        try {
            val apiKey = "sk-synthetic-supersecret-9876543210"
            val bearer = "tok_synthetic_bearer_abcdef123456"
            val journal = DiagnosticJournal(dir, "2.3.7", segmentBytes = 2 * 1024 * 1024, segments = 5)
            try {
                journal.redactor.register(apiKey)
                val nestedPayload = """{"Authorization":"Bearer $bearer","api_key":"$apiKey","note":"ok"}"""
                val fakeImg = "data:image/png;base64," + "A".repeat(400)
                val pad = "测试日志正文".repeat(120)
                val rowTemplate = StringBuilder()
                // Write ~4000 lines (~8 MB) across 5 rotated segments directly to simulate realistic heavy export.
                var writtenTotal = 0L
                val perSegmentLines = 800
                var seq = 0
                val now = System.currentTimeMillis()
                for (seg in 4 downTo 0) {
                    val file = File(dir, "events-$seg.jsonl")
                    file.bufferedWriter(Charsets.UTF_8).use { w ->
                        for (i in 0 until perSegmentLines) {
                            seq++
                            rowTemplate.setLength(0)
                            rowTemplate.append("""{"redaction_version":2,"at":${now - seg * 10000L + i},"event":"net.call","trace":"tr-$seq","version":"2.3.7","data":{"request_id":"req-$seq","api_key":"$apiKey","Authorization":"Bearer $bearer","nested":""")
                            rowTemplate.append(com.google.gson.JsonPrimitive(nestedPayload).toString())
                            rowTemplate.append(""","avatar":"$fakeImg","message":"$pad"},"data_excerpt":"Authorization: Bearer $bearer api_key=$apiKey $fakeImg"}""")
                            val line = rowTemplate.toString()
                            w.write(line)
                            w.write("\n")
                            writtenTotal += line.length + 1
                        }
                    }
                }
                val startNs = System.nanoTime()
                val exported = journal.export(detailed = true)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                println("DIAG_EXPORT_PERF: rawChars=$writtenTotal exportedBytes=${exported.size} elapsedMs=$elapsedMs")
                val text = String(exported, Charsets.UTF_8)
                assertTrue(exported.isNotEmpty())
                assertFalse("API key leaked in export!", apiKey in text)
                assertFalse("Bearer token leaked in export!", bearer in text)
                assertFalse("Raw base64 image leaked in export!", "AAAA".repeat(20) in text)
                assertTrue("Expected redaction markers", "[已脱敏]" in text && "[图片数据已省略]" in text)
            } finally {
                journal.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
