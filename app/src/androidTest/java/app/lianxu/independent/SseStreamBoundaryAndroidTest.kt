package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Exercise the protocol parsers with a local connection and a synthetic marker. */
class SseStreamBoundaryAndroidTest {
    private val marker = "fixture-split-marker"
    private val pieces = listOf("开头 fi", "xture-spl", "it-mark", "er 结尾")
    private val chat = ModelConfig("local", "合成", "custom", "https://example.invalid/v1", "fake", 64000, 2048)
    private fun event(data: JSONObject) = "data: $data\n\n"
    private fun chatEvent(delta: JSONObject) = event(JSONObject().put("choices", JSONArray().put(
        JSONObject().put("index", 0).put("delta", delta))))

    private suspend fun checkRejected(config: ModelConfig, body: String, continuation: Boolean = false) {
        val client = HttpsTextChatClient(HttpsConnectionFactory { url ->
            ProviderMockConnection(url, body, "text/event-stream")
        }, 5000)
        val request = TextChatRequest(listOf(WireMessage("user", "合成测试")), 256,
            tools = if (continuation) listOf(SendSticker.definition(false)) else emptyList())
        val visible = StringBuilder()
        val result = client.streamEvents(config, marker, request) { visible.append(it.text) }
        assertTrue(result is TextChatResult.Failure)
        val failure = result as TextChatResult.Failure
        assertEquals(ChatFailure.FORMAT, failure.reason)
        assertTrue("Expected the split marker check to reject the stream", "secret_leak" in failure.detail)
        assertFalse(marker in visible)
        assertFalse(marker in failure.detail)
    }

    @Test fun chatChecksTextAndReasoningAcrossMultipleDeltas() = runBlocking {
        for (field in listOf("content", "reasoning_content")) {
            checkRejected(chat, pieces.joinToString("") { chatEvent(JSONObject().put(field, it)) })
        }
    }

    @Test fun providerContinuationChecksItsOwnStreamWhenVisibleReasoningUsesAnotherField() = runBlocking {
        val cfg = chat.copy(baseUrl = "https://api.deepseek.com/v1", modelId = "deepseek-chat")
        assertTrue(StructuredResponsePolicy.supportsReasoningContinuation(cfg))
        val body = chatEvent(JSONObject().put("thinking_content", "合成")) +
            pieces.joinToString("") { chatEvent(JSONObject().put("reasoning_content", it)) }
        checkRejected(cfg, body, continuation = true)
    }

    @Test fun anthropicChecksBothKindsOfContentBlocks() = runBlocking {
        for (field in listOf("text", "thinking")) {
            val start = event(JSONObject().put("type", "content_block_start").put("index", 0)
                .put("content_block", JSONObject().put("type", field).put(field, pieces.first())))
            val deltas = pieces.drop(1).joinToString("") {
                event(JSONObject().put("type", "content_block_delta").put("index", 0)
                    .put("delta", JSONObject().put("type", field + "_delta").put(field, it)))
            }
            checkRejected(chat.copy(providerId = "custom-anthropic"), start + deltas)
        }
    }

    @Test fun responsesChecksOutputReasoningAndRefusalDeltas() = runBlocking {
        for (field in listOf("output_text", "reasoning_summary_text", "reasoning_text", "refusal")) {
            val body = pieces.joinToString("") {
                event(JSONObject().put("type", "response.$field.delta").put("delta", it))
            }
            checkRejected(chat.copy(providerId = "custom-responses"), body)
        }
    }
}
