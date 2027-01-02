package app.lianxu.independent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantReplyQuotesTest {
    private val stickerOffer = requireNotNull(
        StickerCandidates.select(
            listOf(StickerEntry("s1", "a".repeat(64), StickerInfo("image/png", 1, 1, 1), "笑嘻嘻", "user", 1L)),
        ),
    )

    @Test fun uniqueMatchSucceedsWhileAmbiguousMissingOrOverlongSilentlyDrop() {
        val candidates = listOf(
            QuotableUserMessage(10L, "周六一起去海边看日落"),
            QuotableUserMessage(11L, "记得带上外套和相机"),
            QuotableUserMessage(12L, "谢谢你"),
            QuotableUserMessage(13L, "谢谢你啦"),
        )
        assertEquals(10L, AssistantReplyQuotes.resolve("海边看日落", candidates))
        assertEquals(11L, AssistantReplyQuotes.resolve("  外套和相机  ", candidates))
        // Ambiguous match ("谢谢你" hits both 12 and 13).
        assertNull(AssistantReplyQuotes.resolve("谢谢你", candidates))
        // Missing / blank / overlong quotes drop cleanly.
        assertNull(AssistantReplyQuotes.resolve("不存在的原话", candidates))
        assertNull(AssistantReplyQuotes.resolve("   ", candidates))
        assertNull(AssistantReplyQuotes.resolve(null, candidates))
        assertNull(AssistantReplyQuotes.resolve("x".repeat(AssistantReplyQuotes.MAX_QUOTE_CHARS + 1), candidates))

        val bound = AssistantReplyQuotes.resolveParts(
            listOf(
                ReplyPart("好呀", false, quoteText = "海边看日落"),
                ReplyPart("嗯嗯", false, quoteText = "谢谢你"),
                ReplyPart("没问题", false, quoteText = "不存在的话"),
            ),
            candidates,
        )
        assertEquals(listOf(10L, null, null), bound.map { it.quoteMessageId })
        assertTrue(bound.all { it.quoteText == null })
        assertEquals(listOf("好呀", "嗯嗯", "没问题"), bound.map { it.text })
    }

    @Test fun definitionIsNeutralAndRespectsMixedFlags() {
        val standalone = AssistantReplyQuotes.definition()
        val fn = standalone["function"] as Map<*, *>
        val desc = fn["description"] as String
        assertEquals(AssistantReplyQuotes.TOOL_NAME, fn["name"])
        assertFalse(desc.contains("不要"))
        assertFalse(desc.contains("严禁"))
        assertFalse(desc.contains("最多"))
        assertFalse(desc.contains("平时别"))
        assertFalse(desc.contains("禁止"))
        assertFalse(desc.contains("对应 segment 里填 quote"))
        assertTrue(desc.contains("普通纯文字回复"))
        assertTrue(desc.contains("确实需要引用对方消息"))

        val mixed = AssistantReplyQuotes.definition(withStickers = true, withVoice = true)
        val mixedDesc = ((mixed["function"] as Map<*, *>)["description"] as String)
        assertTrue(mixedDesc.contains("对应 segment 里填 quote"))
    }

    @Test fun parseSplitsBlankLinesKeepingQuoteOnlyOnFirstBubbleAndRejectsBadTypes() {
        val raw = JSONObject()
            .put(
                "segments",
                JSONArray()
                    .put(JSONObject().put("text", "第一句\n\n第二句").put("quote", "周六去海边"))
                    .put(JSONObject().put("text", "第三句").put("quote", JSONObject.NULL))
                    .put(JSONObject().put("text", "第四句").put("quote", "")),
            )
            .put("followup_minutes", 5)
            .toString()
        val parsed = requireNotNull(AssistantReplyQuotes.parse(raw))
        assertEquals(5, parsed.followMinutes)
        assertEquals(listOf("第一句", "第二句", "第三句", "第四句"), parsed.parts.map { it.text })
        assertEquals(listOf("周六去海边", null, null, null), parsed.parts.map { it.quoteText })
        assertTrue(parsed.parts.none { it.voice || it.sticker })

        // Non-string quote must be rejected.
        val bad = JSONObject()
            .put("segments", JSONArray().put(JSONObject().put("text", "嗨").put("quote", 123)))
            .toString()
        assertNull(AssistantReplyQuotes.parse(bad))

        // Extra unknown property rejected.
        val extra = JSONObject()
            .put("segments", JSONArray().put(JSONObject().put("text", "嗨").put("extra", "x")))
            .toString()
        assertNull(AssistantReplyQuotes.parse(extra))
    }

    @Test fun presentationMergesQuoteVoiceAndStickerInOrderPreservingQuotes() {
        val quoteCall = ChatToolCall(
            "q1",
            AssistantReplyQuotes.TOOL_NAME,
            JSONObject()
                .put("segments", JSONArray().put(JSONObject().put("text", "好呀\n\n走吧").put("quote", "去海边")))
                .toString(),
        )
        val voiceCall = ChatToolCall(
            "v1",
            OrderedChatReply.TOOL_NAME,
            JSONObject()
                .put("segments", JSONArray().put(JSONObject().put("type", "voice").put("text", "我带外套").put("quote", "带外套")))
                .toString(),
        )
        val stickerCall = ChatToolCall(
            "st1",
            SendSticker.NAME,
            JSONObject()
                .put("segments", JSONArray().put(JSONObject().put("type", "sticker").put("label", "笑嘻嘻").put("quote", "拍合照")))
                .toString(),
        )

        // All 3 merged in order -> SendSticker.NAME
        val all = requireNotNull(SendSticker.presentation(listOf(quoteCall, voiceCall, stickerCall), stickers = true, voice = true, quotes = true))
        assertEquals(SendSticker.NAME, all.name)
        val parsedAll = requireNotNull(SendSticker.parse(all.arguments, stickerOffer, allowVoice = true) { StickerSnapshot(it.hash, it.label, it.origin) })
        assertEquals(listOf("好呀", "走吧", "我带外套", ""), parsedAll.parts.map { it.text })
        assertEquals(listOf("去海边", null, "带外套", "拍合照"), parsedAll.parts.map { it.quoteText })
        assertEquals(listOf(false, false, true, false), parsedAll.parts.map { it.voice })
        assertEquals(listOf(false, false, false, true), parsedAll.parts.map { it.sticker })

        // Quote + voice (reversed order) -> OrderedChatReply.TOOL_NAME
        val qv = requireNotNull(SendSticker.presentation(listOf(voiceCall, quoteCall), stickers = false, voice = true, quotes = true))
        assertEquals(OrderedChatReply.TOOL_NAME, qv.name)
        val parsedQv = requireNotNull(OrderedChatReply.parse(qv.arguments))
        assertEquals(listOf("我带外套", "好呀\n\n走吧"), parsedQv.parts.map { it.text })
        assertEquals(listOf("带外套", "去海边"), parsedQv.parts.map { it.quoteText })

        // Two quote calls merged -> AssistantReplyQuotes.TOOL_NAME
        val q2 = ChatToolCall(
            "q2",
            AssistantReplyQuotes.TOOL_NAME,
            JSONObject().put("segments", JSONArray().put(JSONObject().put("text", "晚安"))).toString(),
        )
        val qq = requireNotNull(SendSticker.presentation(listOf(quoteCall, q2), stickers = false, voice = false, quotes = true))
        assertEquals(AssistantReplyQuotes.TOOL_NAME, qq.name)
        val parsedQq = requireNotNull(AssistantReplyQuotes.parse(qq.arguments))
        assertEquals(listOf("好呀", "走吧", "晚安"), parsedQq.parts.map { it.text })
        assertEquals(listOf("去海边", null, null), parsedQq.parts.map { it.quoteText })

        // Disallowed when quotes=false
        assertNull(SendSticker.presentation(listOf(quoteCall, stickerCall), stickers = true, voice = true, quotes = false))
    }

    @Test fun encodeDecodeRemapAndBackupRespectValidityAndDropMissingTargets() {
        val original = mapOf(0 to 101L, 2 to 202L, -1 to 300L, 3 to 0L)
        val encoded = requireNotNull(AssistantReplyQuotes.encode(original))
        assertEquals("""{"0":101,"2":202}""", encoded)
        assertTrue(AssistantReplyQuotes.validRaw(encoded))
        assertEquals(mapOf(0 to 101L, 2 to 202L), AssistantReplyQuotes.decode(encoded))

        assertNull(AssistantReplyQuotes.encode(emptyMap()))
        assertFalse(AssistantReplyQuotes.validRaw("{}"))
        assertFalse(AssistantReplyQuotes.validRaw("""{"-1":10}"""))
        assertFalse(AssistantReplyQuotes.validRaw("""{"0":0}"""))
        assertFalse(AssistantReplyQuotes.validRaw("""{"0":"10"}"""))
        assertFalse(AssistantReplyQuotes.validRaw("""{"01":10}"""))
        assertTrue(AssistantReplyQuotes.decode("""{"0":"bad"}""").isEmpty())

        // Delete index 1 -> indices [0, 2] become [0, 1].
        assertEquals(mapOf(0 to 101L, 1 to 202L), AssistantReplyQuotes.remapAfterDelete(mapOf(0 to 101L, 2 to 202L), listOf(0, 2)))
        // Delete index 0 -> [1, 2] become [0, 1], index 0 quote dropped.
        assertEquals(mapOf(1 to 202L), AssistantReplyQuotes.remapAfterDelete(mapOf(0 to 101L, 2 to 202L), listOf(1, 2)))
        assertTrue(AssistantReplyQuotes.remapAfterDelete(mapOf(0 to 101L), listOf(1, 2)).isEmpty())

        // Backup remapping drops missing target and returns null when none remain.
        assertEquals("""{"0":901}""", AssistantReplyQuotes.remapBackupValue(encoded, mapOf(101L to 901L)))
        assertNull(AssistantReplyQuotes.remapBackupValue(encoded, mapOf(999L to 1000L)))
    }

    @Test fun researchDeliveryDoesNotExposeQuotePropertiesByDefault() {
        val request = TextChatRequest(listOf(WireMessage("system", "sys"), WireMessage("user", "查一下")), outputLimit = 512)
        val cfg = ModelConfig("m", "Synthetic", "custom", "https://example.invalid/v1", "fake", 64000, 4096)
        val voice = VoiceTarget("acct", "voice", 1L)
        val offer = ResearchDelivery.offer(request, cfg, stickerOffer, voice)
        assertNotNull(offer)
        val toolDefs = offer.request.tools
        assertTrue(toolDefs.none { toolNameOf(it) == AssistantReplyQuotes.TOOL_NAME })
        for (tool in toolDefs) {
            val fn = tool["function"] as Map<*, *>
            val params = fn["parameters"] as Map<*, *>
            val props = params["properties"] as Map<*, *>
            val segs = props["segments"] as Map<*, *>
            val items = segs["items"] as Map<*, *>
            val segProps = items["properties"] as Map<*, *>
            assertFalse("ResearchDelivery should not expose quote on ${fn["name"]}", segProps.containsKey("quote"))
        }
    }

    @Test fun replyDeliveryFinishOrderedPreservesQuotesAcrossPrefixDedupAndDeferredSticker() {
        val delivery = ReplyDelivery()
        val planned = listOf(
            ReplyPart("第一句", false, quoteMessageId = 10L),
            ReplyPart("第二句", false, quoteMessageId = 11L),
            ReplyPart("第三句", false),
        )
        val result = requireNotNull(delivery.finishOrdered(planned))
        assertEquals(listOf(10L, 11L, null), result.map { it.quoteMessageId })
        assertNotNull(delivery.orderedParts)
        assertEquals(listOf(10L, 11L, null), delivery.orderedParts!!.map { it.quoteMessageId })

        // Same-response prefix + deferred sticker preserves quote on shown prefix.
        val delivery2 = ReplyDelivery()
        delivery2.update("先说这句\n\n", final = false)
        delivery2.acknowledge(1)
        val res2 = requireNotNull(
            delivery2.finishOrdered(
                listOf(
                    ReplyPart("先说这句", false, quoteMessageId = 20L),
                    ReplyPart("", false, sticker = true, quoteMessageId = 21L),
                ),
                sameResponseSpoken = listOf("先说这句"),
                fromSameResponse = true,
            ),
        )
        assertEquals(listOf(20L, 21L), res2.map { it.quoteMessageId })
        assertEquals(listOf(false, true), res2.map { it.sticker })
    }

    @Test fun fourSegmentZeroQuoteReplyParsesAndKeepsTextOnlyPacingEligibility() {
        val raw = JSONObject()
            .put(
                "segments",
                JSONArray()
                    .put(JSONObject().put("text", "第一句"))
                    .put(JSONObject().put("text", "第二句"))
                    .put(JSONObject().put("text", "第三句"))
                    .put(JSONObject().put("text", "第四句")),
            )
            .toString()
        val parsed = requireNotNull(AssistantReplyQuotes.parse(raw))
        assertEquals(4, parsed.parts.size)
        assertTrue(parsed.parts.none { it.voice || it.sticker || it.quoteText != null || it.quoteMessageId != null })
        val delivery = ReplyDelivery()
        val finalParts = requireNotNull(delivery.finishOrdered(parsed.parts))
        assertEquals(4, finalParts.size)
        assertTrue(finalParts.none { it.voice })
        assertEquals(listOf("第一句", "第二句", "第三句", "第四句"), delivery.bubbles)
        assertNull(delivery.orderedParts)
    }
}
