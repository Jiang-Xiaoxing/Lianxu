package app.lianxu.independent

import com.google.gson.JsonObject
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VoiceStickerFallbackTest {
    private val snap = StickerSnapshot("a".repeat(64), "抱抱", "manual")
    private val offer = requireNotNull(
        StickerCandidates.select(listOf(StickerEntry("s1", snap.hash, StickerInfo("image/png", 8, 8, 1), "抱抱", "manual", 1)))
    )

    @Test fun orderedChatReplyRemainsStrictAgainstSticker() {
        val raw = """{"segments":[{"type":"voice","text":"你好"},{"type":"sticker","label":"抱抱"}]}"""
        assertNull(OrderedChatReply.parse(raw))
    }

    @Test fun singleSplitStickerOnlyAndOfferGatesPreserveOriginalIds() {
        val mixedRaw = """{"segments":[{"type":"voice","text":"抱抱你呀"},{"type":"sticker","label":"抱抱"}]}"""
        val rawCall = ChatToolCall("vc-1", OrderedChatReply.TOOL_NAME, mixedRaw)

        // Rejected when send_sticker or send_short_voice is NOT offered.
        assertNull(SendSticker.presentationPlan(listOf(rawCall), stickers = false, voice = true))
        assertNull(SendSticker.presentationPlan(listOf(rawCall), stickers = true, voice = false))

        // Strictly reject sticker_only inside send_short_voice fallback.
        val illegalStickerOnly = ChatToolCall(
            "vc-so",
            OrderedChatReply.TOOL_NAME,
            """{"sticker_only":true,"segments":[{"type":"sticker","label":"抱抱"}]}""",
        )
        assertNull(SendSticker.presentationPlan(listOf(illegalStickerOnly), stickers = true, voice = true))

        // Accepted when both send_sticker and send_short_voice are offered.
        val plan = requireNotNull(SendSticker.presentationPlan(listOf(rawCall), stickers = true, voice = true))
        assertTrue(plan.voiceStickerFallback)
        assertEquals(setOf("vc-1"), plan.rawCallIds)
        assertEquals(SendSticker.NAME, plan.merged.name)
        assertEquals(OrderedChatReply.TOOL_NAME, rawCall.name)
        assertEquals("vc-1", rawCall.id)

        val peeked = requireNotNull(SendSticker.parse(plan.merged.arguments, offer, allowVoice = true) { StickerSnapshot(it.hash, it.label, it.origin) })
        assertEquals(snap.hash, peeked.snapshot?.hash)
        assertEquals(listOf(true, false), peeked.parts.map { it.voice })
        assertEquals(listOf(false, true), peeked.parts.map { it.sticker })

        // Split calls: voice + sticker-in-voice merge cleanly while keeping both raw call IDs.
        val voiceOnly = ChatToolCall("vc-a", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"voice","text":"先说一句"}]}""")
        val stickerInVoice = ChatToolCall("vc-b", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}""")
        val splitPlan = requireNotNull(SendSticker.presentationPlan(listOf(voiceOnly, stickerInVoice), stickers = true, voice = true))
        assertTrue(splitPlan.voiceStickerFallback)
        assertEquals(setOf("vc-a", "vc-b"), splitPlan.rawCallIds)
        assertEquals(SendSticker.NAME, splitPlan.merged.name)
        assertEquals(OrderedChatReply.TOOL_NAME, stickerInVoice.name)

        // Two voice calls BOTH carrying stickers must be rejected.
        val dupA = ChatToolCall("d1", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}""")
        val dupB = ChatToolCall("d2", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}""")
        assertNull(SendSticker.presentationPlan(listOf(dupA, dupB), stickers = true, voice = true))

        // Pure sticker inside send_short_voice keeps deferred shape (stickerOnly=false, all parts sticker).
        val purePlan = requireNotNull(SendSticker.presentationPlan(listOf(stickerInVoice), stickers = true, voice = true))
        val pureSel = requireNotNull(SendSticker.parse(purePlan.merged.arguments, offer, allowVoice = true) { StickerSnapshot(it.hash, it.label, it.origin) })
        assertFalse(pureSel.stickerOnly)
        assertTrue(pureSel.parts.isNotEmpty() && pureSel.parts.all { it.sticker })
        assertEquals(snap.hash, pureSel.snapshot?.hash)
    }

    @Test fun fallbackDeferredReceiptPairsOriginalNameIdAndContinuationAcrossThreeProtocols() {
        val rawCall = ChatToolCall(
            "call_vs_42",
            OrderedChatReply.TOOL_NAME,
            """{"segments":[{"type":"sticker","label":"抱抱"}]}""",
        )
        val note = """{"success":true,"status":"sticker_ready"}"""
        val base = listOf(
            WireMessage("system", "系统说明"),
            WireMessage("user", "抱抱我"),
        )
        val tools = listOf(SendSticker.definition(voice = true), OrderedChatReply.definition(VoiceDirectorConfig()))

        // OpenAI chat completions
        val oaiCont = ProviderContinuation("想发个抱抱")
        val oaiReq = TextChatRequest(
            base + listOf(
                WireMessage("assistant", "", listOf(rawCall), continuation = oaiCont),
                WireMessage("tool", note, toolCallId = rawCall.id, name = rawCall.name),
            ),
            tools = tools,
        )
        val oaiCfg = ModelConfig("o", "OpenAI-Compat", "deepseek", "https://api.deepseek.com", "deepseek-reasoner")
        val oaiMsgs = ImageWire.body(oaiCfg, oaiReq, false).getJSONArray("messages")
        val oaiAsst = oaiMsgs.getJSONObject(2)
        assertEquals("想发个抱抱", oaiAsst.getString("reasoning_content"))
        val oaiTc = oaiAsst.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals("call_vs_42", oaiTc.getString("id"))
        assertEquals(OrderedChatReply.TOOL_NAME, oaiTc.getJSONObject("function").getString("name"))
        val oaiTool = oaiMsgs.getJSONObject(3)
        assertEquals("call_vs_42", oaiTool.getString("tool_call_id"))
        assertEquals(OrderedChatReply.TOOL_NAME, oaiTool.getString("name"))

        // Anthropic Messages
        val anthRaw = """[{"type":"thinking","thinking":"先想一下","signature":"sig-1"},{"type":"tool_use","id":"call_vs_42","name":"${OrderedChatReply.TOOL_NAME}","input":{"segments":[{"type":"sticker","label":"抱抱"}]}}]"""
        val anthCont = ProviderContinuation(anthRaw)
        val anthReq = TextChatRequest(
            base + listOf(
                WireMessage("assistant", "", listOf(rawCall), continuation = anthCont),
                WireMessage("tool", note, toolCallId = rawCall.id, name = rawCall.name),
            ),
            tools = tools,
        )
        val anthCfg = ModelConfig("a", "Anthropic", "anthropic", "https://example.invalid/v1", "claude-sonnet-4")
        val anthMsgs = AnthropicWire.body(anthCfg, anthReq, false).getJSONArray("messages")
        val anthAsstContent = anthMsgs.getJSONObject(1).getJSONArray("content")
        assertEquals("thinking", anthAsstContent.getJSONObject(0).getString("type"))
        assertEquals("sig-1", anthAsstContent.getJSONObject(0).getString("signature"))
        assertEquals("call_vs_42", anthAsstContent.getJSONObject(1).getString("id"))
        assertEquals(OrderedChatReply.TOOL_NAME, anthAsstContent.getJSONObject(1).getString("name"))
        val anthToolRes = anthMsgs.getJSONObject(2).getJSONArray("content").getJSONObject(0)
        assertEquals("tool_result", anthToolRes.getString("type"))
        assertEquals("call_vs_42", anthToolRes.getString("tool_use_id"))

        // OpenAI Responses
        val respRaw = """[{"type":"reasoning","id":"rs_1","encrypted_content":"enc_1","summary":[{"type":"summary_text","text":"思考"}]},{"type":"function_call","id":"fc_1","call_id":"call_vs_42","name":"${OrderedChatReply.TOOL_NAME}","arguments":"{\"segments\":[{\"type\":\"sticker\",\"label\":\"抱抱\"}]}"}]"""
        val respCont = ProviderContinuation(respRaw)
        val respReq = TextChatRequest(
            base + listOf(
                WireMessage("assistant", "", listOf(rawCall), continuation = respCont),
                WireMessage("tool", note, toolCallId = rawCall.id, name = rawCall.name),
            ),
            tools = tools,
        )
        val respCfg = ModelConfig("r", "Responses", "custom-responses", "https://example.invalid/v1", "gpt-5")
        val respInput = ResponsesWire.body(respCfg, respReq, false).getJSONArray("input")
        val rawInput = (0 until respInput.length()).map { respInput.getJSONObject(it) }
        val respReasoning = rawInput.first { it.optString("type") == "reasoning" }
        assertEquals("rs_1", respReasoning.getString("id"))
        val respFn = rawInput.first { it.optString("type") == "function_call" }
        assertEquals("call_vs_42", respFn.getString("call_id"))
        assertEquals(OrderedChatReply.TOOL_NAME, respFn.getString("name"))
        val respOut = rawInput.first { it.optString("type") == "function_call_output" }
        assertEquals("call_vs_42", respOut.getString("call_id"))
        assertTrue(JSONObject(respOut.getString("output")).getBoolean("success"))
    }

    @Test fun splitVoiceAndStickerParallelWithWritePreserveBothOriginalIdsAcrossThreeProtocols() {
        val voiceCall = ChatToolCall("vc_1", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"voice","text":"晚安呀"}]}""")
        val stickerCall = ChatToolCall("vc_2", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}""")
        val writeCall = ChatToolCall("wm_1", "agent_memory_update", """{"op":"add","category":"PREFERENCE_BOUNDARY","about":"USER","text":"爱喝茶"}""")
        val plan = requireNotNull(SendSticker.presentationPlan(listOf(voiceCall, stickerCall), stickers = true, voice = true))
        assertEquals(setOf("vc_1", "vc_2"), plan.rawCallIds)
        assertEquals(SendSticker.NAME, plan.merged.name)

        val deferred = """{"success":false,"error":"voice_deferred"}"""
        val writeOk = """{"success":true}"""
        val tools = listOf(SendSticker.definition(voice = true), OrderedChatReply.definition(VoiceDirectorConfig()))
        val base = listOf(WireMessage("system", "系统"), WireMessage("user", "晚安抱抱"))
        val tail = listOf(
            WireMessage("tool", deferred, toolCallId = "vc_1", name = OrderedChatReply.TOOL_NAME),
            WireMessage("tool", deferred, toolCallId = "vc_2", name = OrderedChatReply.TOOL_NAME),
            WireMessage("tool", writeOk, toolCallId = "wm_1", name = "agent_memory_update"),
        )

        // OpenAI chat completions
        val oaiReq = TextChatRequest(
            base + listOf(WireMessage("assistant", "", listOf(voiceCall, stickerCall, writeCall), continuation = ProviderContinuation("先记下再抱抱"))) + tail,
            tools = tools,
        )
        val oaiCfg = ModelConfig("o", "OpenAI", "deepseek", "https://api.deepseek.com", "deepseek-reasoner")
        val oaiMsgs = ImageWire.body(oaiCfg, oaiReq, false).getJSONArray("messages")
        assertEquals("先记下再抱抱", oaiMsgs.getJSONObject(2).getString("reasoning_content"))
        assertEquals(listOf("vc_1", "vc_2", "wm_1"), (3..5).map { oaiMsgs.getJSONObject(it).getString("tool_call_id") })
        assertEquals(listOf(OrderedChatReply.TOOL_NAME, OrderedChatReply.TOOL_NAME, "agent_memory_update"), (3..5).map { oaiMsgs.getJSONObject(it).getString("name") })

        // Anthropic Messages
        val anthRaw = """[{"type":"thinking","thinking":"想","signature":"sig-s"},{"type":"tool_use","id":"vc_1","name":"${OrderedChatReply.TOOL_NAME}","input":{"segments":[{"type":"voice","text":"晚安呀"}]}},{"type":"tool_use","id":"vc_2","name":"${OrderedChatReply.TOOL_NAME}","input":{"segments":[{"type":"sticker","label":"抱抱"}]}},{"type":"tool_use","id":"wm_1","name":"agent_memory_update","input":{"op":"add"}}]"""
        val anthReq = TextChatRequest(
            base + listOf(WireMessage("assistant", "", listOf(voiceCall, stickerCall, writeCall), continuation = ProviderContinuation(anthRaw))) + tail,
            tools = tools,
        )
        val anthCfg = ModelConfig("a", "Anthropic", "anthropic", "https://example.invalid/v1", "claude-sonnet-4")
        val anthMsgs = AnthropicWire.body(anthCfg, anthReq, false).getJSONArray("messages")
        val anthResults = anthMsgs.getJSONObject(2).getJSONArray("content")
        assertEquals(listOf("vc_1", "vc_2", "wm_1"), (0..2).map { anthResults.getJSONObject(it).getString("tool_use_id") })

        // OpenAI Responses
        val respRaw = """[{"type":"reasoning","id":"rs_2","encrypted_content":"enc_2","summary":[{"type":"summary_text","text":"想"}]},{"type":"function_call","id":"fc_1","call_id":"vc_1","name":"${OrderedChatReply.TOOL_NAME}","arguments":"{}"},{"type":"function_call","id":"fc_2","call_id":"vc_2","name":"${OrderedChatReply.TOOL_NAME}","arguments":"{}"},{"type":"function_call","id":"fc_3","call_id":"wm_1","name":"agent_memory_update","arguments":"{}"}]"""
        val respReq = TextChatRequest(
            base + listOf(WireMessage("assistant", "", listOf(voiceCall, stickerCall, writeCall), continuation = ProviderContinuation(respRaw))) + tail,
            tools = tools,
        )
        val respCfg = ModelConfig("r", "Responses", "custom-responses", "https://example.invalid/v1", "gpt-5")
        val respInput = ResponsesWire.body(respCfg, respReq, false).getJSONArray("input")
        val raw = (0 until respInput.length()).map { respInput.getJSONObject(it) }
        val outs = raw.filter { it.optString("type") == "function_call_output" }
        assertEquals(listOf("vc_1", "vc_2", "wm_1"), outs.map { it.getString("call_id") })
    }
}
