package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.nio.file.Files
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

/** Qizhi's omitPayloadLogs flag must keep prompts, tool results, replies and provider error bodies out of the journal. */
class QizhiLoggingTest {
    @After fun cleanup() {
        Diagnostics.installForTest(null)
        Diagnostics.detailed = false
    }

    private class Reply(
        url: URL,
        private val status: Int,
        private val body: String,
        private val mime: String = "application/json",
    ) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun setRequestProperty(key: String, value: String?) {}
        override fun getOutputStream(): OutputStream = sent
        override fun getResponseCode(): Int = status
        override fun getResponseMessage(): String? = if (status == 200) "OK" else "ERROR"
        override fun getContentType(): String = mime
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }

    private val config = ModelConfig("qizhi-log", "合成栖枝", "custom", "https://example.invalid/v1", "synthetic-model", 64000, 4096)
    private val key = "synthetic-qizhi-secret-key"

    private fun request() = TextChatRequest(
        messages = listOf(
            WireMessage("system", "SYSTEM_PROMPT_SENTINEL"),
            WireMessage("user", "USER_PROMPT_SENTINEL"),
        ),
        outputLimit = 512,
        omitPayloadLogs = true,
    )

    private fun withJournal(block: (DiagnosticJournal) -> Unit) {
        val dir = Files.createTempDirectory("qizhi-log-test").toFile()
        val journal = DiagnosticJournal(dir, "test")
        Diagnostics.installForTest(journal)
        Diagnostics.detailed = true
        try { block(journal) } finally {
            Diagnostics.installForTest(null)
            Diagnostics.detailed = false
            journal.close()
            dir.deleteRecursively()
        }
    }

    @Test fun completeReplyAndRequestBodiesNeverEnterDetailedJournalWhenOmitted() = withJournal { journal ->
        val answer = """{"choices":[{"message":{"content":"REPLY_SENTINEL"},"finish_reason":"stop"}]}"""
        val connection = Reply(URL("${config.baseUrl}/chat/completions"), 200, answer)
        val client = LoggedTextChatClient(HttpsTextChatClient(HttpsConnectionFactory { connection }))
        val result = runBlocking { client.complete(config, key, request()) }
        assertEquals("REPLY_SENTINEL", (result as TextChatResult.Success).text)
        val detailed = journal.export(true).decodeToString()
        for (sentinel in listOf("SYSTEM_PROMPT_SENTINEL", "USER_PROMPT_SENTINEL", "REPLY_SENTINEL", key)) {
            assertFalse(sentinel, detailed.contains(sentinel))
        }
        assertTrue(detailed.contains("http.request.body"))
        assertTrue(detailed.contains("planned_body_bytes"))
        assertTrue(detailed.contains("payload_omitted"))
        val basic = journal.export(false).decodeToString()
        assertFalse(basic.contains("SYSTEM_PROMPT_SENTINEL"))
        assertFalse(basic.contains("REPLY_SENTINEL"))
    }

    @Test fun providerErrorBodyNeverEnterJournalWhenOmitted() = withJournal { journal ->
        val connection = Reply(URL("${config.baseUrl}/chat/completions"), 500, "ERROR_BODY_SENTINEL")
        val client = LoggedTextChatClient(HttpsTextChatClient(HttpsConnectionFactory { connection }))
        val result = runBlocking { client.complete(config, key, request()) }
        assertTrue(result is TextChatResult.Failure)
        assertEquals(ChatFailure.SERVER, (result as TextChatResult.Failure).reason)
        val detailed = journal.export(true).decodeToString()
        for (sentinel in listOf("SYSTEM_PROMPT_SENTINEL", "USER_PROMPT_SENTINEL", "ERROR_BODY_SENTINEL", key)) {
            assertFalse(sentinel, detailed.contains(sentinel))
        }
        assertTrue(detailed.contains("http.error_body"))
        assertTrue(detailed.contains("body_bytes"))
        assertTrue(detailed.contains("payload_omitted"))
    }

    @Test fun streamRejectedDetailIsOmittedFromJournalWhenPayloadLogsAreOmitted() = withJournal { journal ->
        val sse = "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"RAW_FINISH_FREE_TEXT_SENTINEL\"}]}\n\ndata: [DONE]\n\n"
        val connection = Reply(URL("${config.baseUrl}/chat/completions"), 200, sse, "text/event-stream")
        val client = HttpsTextChatClient(HttpsConnectionFactory { connection })
        val result = runBlocking { client.streamEvents(config, key, request()) { } }
        assertTrue(result is TextChatResult.Failure)
        val detailed = journal.export(true).decodeToString()
        assertFalse("RAW_FINISH_FREE_TEXT_SENTINEL" in detailed)
        assertTrue(detailed.contains("http.stream_rejected"))
        assertTrue(detailed.contains("\"detail\":\"[已省略]\"") || detailed.contains("\\\"[已省略]\\\"") || detailed.contains("detail") && detailed.contains("已省略"))
    }
}
