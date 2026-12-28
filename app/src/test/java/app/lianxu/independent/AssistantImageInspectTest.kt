package app.lianxu.independent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantImageInspectTest {
    private val tinyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 1)

    @Test fun explicitImageUnsupportedMatchesOnlyTrueTextOnlyRejections() {
        assertTrue(AssistantImageInspect.isExplicitImageUnsupported(400, "This model does not support image input"))
        assertTrue(AssistantImageInspect.isExplicitImageUnsupported(415, "Unsupported content type: image_url"))
        assertTrue(AssistantImageInspect.isExplicitImageUnsupported(422, "input_image is not supported by this deployment"))
        assertTrue(AssistantImageInspect.isExplicitImageUnsupported(400, "该模型不支持图片输入"))
        assertTrue(AssistantImageInspect.isExplicitImageUnsupported(400, "当前模型不支持多模态"))
        assertTrue(AssistantImageInspect.isExplicitImageUnsupported(400, "model cannot process vision inputs"))

        // Must never misclassify auth, billing, rate limit, server, or safety rejections.
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(401, "model does not support image"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(402, "insufficient quota, image not supported"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(403, "forbidden: image not allowed"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(429, "rate limit exceeded"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(500, "internal server error: image_url"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(400, "content_filter triggered on image_url"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(400, "safety policy rejected image"))
        assertFalse(AssistantImageInspect.isExplicitImageUnsupported(400, "invalid JSON syntax near messages"))
    }

    @Test fun shouldRetryWithoutInspectRequiresOptionalOnlyAndZeroStreamOutput() {
        val rejection = TextChatResult.Failure(ChatFailure.REJECTED, 400, "model does not support image input")
        val rateLimit = TextChatResult.Failure(ChatFailure.RATE_LIMIT, 429, "too many requests")
        assertTrue(AssistantImageInspect.shouldRetryWithoutInspect(true, false, false, rejection))
        assertFalse(AssistantImageInspect.shouldRetryWithoutInspect(false, false, false, rejection))
        assertFalse(AssistantImageInspect.shouldRetryWithoutInspect(true, true, false, rejection))
        assertFalse(AssistantImageInspect.shouldRetryWithoutInspect(true, false, true, rejection))
        assertFalse(AssistantImageInspect.shouldRetryWithoutInspect(true, false, false, rateLimit))
    }

    @Test fun attachDirectWireImageAndAuxObservationTargetLastUserAndPreserveSourcePrefix() {
        val base = TextChatRequest(
            messages = listOf(
                WireMessage("system", "sys"),
                WireMessage("user", "画一只橘猫", sourceMessageId = "10"),
                WireMessage("assistant", "[发送了图片：橘猫]", sourceMessageId = "11"),
                WireMessage("user", "[系统前缀]\n好看吗？", sourcePrefix = 7, sourceMessageId = "12"),
            ),
            outputLimit = 512,
        )
        val wire = WireImage("image/png", tinyPng, AssistantImageInspect.DIRECT_IMAGE_DESC)
        val withDirect = AssistantImageInspect.attachDirectWireImage(base, wire)
        assertTrue(withDirect.messages[1].images.isEmpty())
        assertTrue(withDirect.messages[2].images.isEmpty())
        assertEquals(1, withDirect.messages[3].images.size)
        assertEquals(AssistantImageInspect.DIRECT_IMAGE_DESC, withDirect.messages[3].images.single().description)

        val withAux = AssistantImageInspect.attachAuxObservation(base, "一只暖黄台灯下的橘猫。")
        val userMsg = withAux.messages[3]
        assertTrue(userMsg.content.startsWith(AssistantImageInspect.AUX_OBS_PREFIX))
        assertTrue(userMsg.content.contains("一只暖黄台灯下的橘猫。"))
        assertEquals("好看吗？", userMsg.content.drop(userMsg.sourcePrefix))
    }

    @Test fun fitsDirectBudgetChecksImageCountCapacityAndAllThreeProtocols() {
        val wire = WireImage("image/png", tinyPng, AssistantImageInspect.DIRECT_IMAGE_DESC)
        val req = TextChatRequest(listOf(WireMessage("user", "看看", images = listOf(wire))), outputLimit = 512)
        val configs = listOf(
            ModelConfig("oai", "OpenAI", "openai", "https://api.openai.com/v1", "gpt-4o", 32768, 1024),
            ModelConfig("ant", "Claude", "anthropic", "https://api.anthropic.com", "claude-3-7-sonnet", 32768, 1024),
            ModelConfig("rsp", "Responses", "openai-responses", "https://api.openai.com/v1", "gpt-4.1", 32768, 1024),
        )
        for (cfg in configs) {
            assertTrue("expected fits for ${cfg.id}", AssistantImageInspect.fitsDirectBudget(cfg, req) { true })
            assertFalse("expected reject on capacity for ${cfg.id}", AssistantImageInspect.fitsDirectBudget(cfg, req) { false })
        }
        val tooMany = TextChatRequest(
            listOf(WireMessage("user", "好多图", images = List(ImagePolicy.MAX_IMAGES + 1) { wire })),
            outputLimit = 512,
        )
        assertFalse(AssistantImageInspect.fitsDirectBudget(configs[0], tooMany) { true })
    }
}
