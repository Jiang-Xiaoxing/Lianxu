package app.lianxu.independent

import org.junit.Test
import org.junit.Assert.*

class PurposeOptionsTest {
    private val vector = ModelConfig("vector", "已核对向量", "openai", ProviderPresets.get("openai").base, "text-embedding-3-small")
    private val chat = ModelConfig("chat", "自定义聊天", "custom", "https://example.invalid/v1", "synthetic-model")
    private val relay = chat.copy(id = "relay", embedding = true)

    private fun vectors(configs: List<ModelConfig>, current: String = "") =
        purposeOptions(configs, ModelPurpose.EMBEDDING, current).visible

    @Test fun unclassifiedChatDoesNotFillEmptyVectorList() {
        assertTrue(vectors(listOf(chat)).isEmpty())
    }

    @Test fun catalogAndExplicitVectorsAreListedTogetherAndDeduplicated() {
        assertEquals(listOf(relay, vector), vectors(listOf(relay, relay, vector, chat, vector)))
    }

    @Test fun selectedLegacyUnknownCanStillBeCleared() {
        assertEquals(listOf(chat, vector), vectors(listOf(chat, vector), chat.id))
        assertEquals(listOf(vector), vectors(listOf(chat, vector)))
    }

    @Test fun flagCannotAdvertiseOtherProtocol() {
        val other = ModelConfig("other", "其他协议", "custom", ProviderPresets.get("ark-cn").base,
            "doubao-embedding-vision", embedding = true)
        assertEquals(ProviderModelKind.OTHER_PROTOCOL, ProviderCatalog.modelKind(other))
        assertTrue(vectors(listOf(other)).isEmpty())
        assertTrue(purposeOptions(listOf(other), ModelPurpose.MEMORY, "").visible.isEmpty())
        assertEquals(listOf(other), vectors(listOf(other), other.id))
    }
}
