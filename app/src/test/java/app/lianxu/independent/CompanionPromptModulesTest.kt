package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class CompanionPromptModulesTest {
    private val friend = Friend("role-m", "晚星", "爱拍雨夜街景的伙伴")
    private val persona = UserPersona(name = "阿禾", address = "阿禾")
    private val now = Instant.parse("2026-12-28T12:00:00Z")
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun defaultsPositiveFramingAndRoundTripPersistence() {
        val defaults = listOf(
            CompanionPrompt.DEFAULT_LIVING_BODY,
            CompanionPrompt.DEFAULT_WECHAT_BODY,
            CompanionPrompt.DEFAULT_THINKING_BODY,
            CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY,
            CompanionPrompt.FOREGROUND_GUIDELINE,
        )
        for (bad in listOf("不要", "禁止", "严禁", "切勿", "不得", "粉红大象", "不敢打包票", "我没读原文", "作息", "饥饱", "刚忙完", "刚拿起手机", "拿着手机")) {
            for (text in defaults) {
                assertFalse("Default prompt should stay positive and avoid '$bad'", bad in text)
            }
        }
        val legacy = RolePrompts(
            expression = "温柔口吻",
            extra = "老约定",
            cardStyleMode = "card",
            cardSystemPrompt = "原卡引导",
            livingEnabled = false,
            livingOverride = "",
            wechatEnabled = true,
            wechatOverride = "古风短句，{{user}}在前",
            thinkingEnabled = true,
            thinkingCleared = true,
            tailAnchorEnabled = false,
            tailAnchorOverride = "自定义的临门提醒",
            customTail = "synth-tail-sentinel-9472",
        )
        val roundTripped = RolePromptStore.decode(RolePromptStore.encode(legacy))
        assertEquals(legacy, roundTripped)
        val oldMinimal = RolePromptStore.decode("""{"expression":"旧表达","extra":"旧附加"}""")
        assertTrue(oldMinimal.livingEnabled)
        assertNull(oldMinimal.livingOverride)
        assertTrue(oldMinimal.wechatEnabled)
        assertNull(oldMinimal.wechatOverride)
        assertTrue(oldMinimal.thinkingEnabled)
        assertFalse(oldMinimal.thinkingCleared)
        assertTrue(oldMinimal.tailAnchorEnabled)
        assertNull(oldMinimal.tailAnchorOverride)
        assertEquals("", oldMinimal.customTail)
        assertEquals(
            "此刻你正看着{{user}}刚发来的这条消息：顺着眼前的语境与此刻真实的心情，用你自己的声音直接回应。",
            CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY,
        )
        assertFalse("Default tail anchor should stay genre-neutral", "微信" in CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY)
    }

    @Test fun importedCardStyleControlsWechatDefaultToggle() {
        val parsed = ParsedCharacterCard(
            name = "青梧",
            characterDefinition = "古风琴师",
            cardSystemPrompt = "原卡引导",
        )
        val original = importedCardPrompts(parsed, "古风琴师", "", "", cardStyle = true, "原卡引导", "", "")
        assertEquals("card", original.cardStyleMode)
        assertFalse(original.wechatEnabled)

        val daily = importedCardPrompts(parsed, "古风琴师", "", "", cardStyle = false, "原卡引导", "", "")
        assertEquals("daily", daily.cardStyleMode)
        assertTrue(daily.wechatEnabled)
    }

    @Test fun headModulesSwitchOverrideClearAndThinkingActiveGate() {
        val base = CompanionPrompt.build(friend, RolePrompts(), emptyList(), "在吗", persona = persona) as PromptBuild.Ready
        val head = base.request.messages.first().content
        assertTrue("[活人感]" in head)
        assertTrue("[微信口吻]" in head)
        assertTrue("[内心独白]" in head)
        assertTrue(CompanionPrompt.FOREGROUND_GUIDELINE in head)
        assertFalse(CompanionPrompt.REMEMBERING_EMPTY in base.request.messages.joinToString("\n") { it.content })

        val thinkingOff = CompanionPrompt.build(
            friend, RolePrompts(), emptyList(), "在吗", persona = persona, thinkingActive = false,
        ) as PromptBuild.Ready
        assertFalse("[内心独白]" in thinkingOff.request.messages.first().content)

        val customPrompts = RolePrompts(
            livingEnabled = false,
            wechatOverride = "",
            thinkingCleared = true,
        )
        val stripped = CompanionPrompt.build(friend, customPrompts, emptyList(), "在吗", persona = persona) as PromptBuild.Ready
        val strippedHead = stripped.request.messages.first().content
        assertFalse("[活人感]" in strippedHead)
        assertFalse("[微信口吻]" in strippedHead)
        assertFalse("[内心独白]" in strippedHead)
    }

    @Test fun thinkingActiveDetectsExplicitOffModesAndCustomDisable() {
        val offPreset = ModelConfig("m1", "m1", "deepseek", "https://api.deepseek.com", "deepseek-flash", 64000, 4096, thinkingMode = "off")
        val highPreset = offPreset.copy(thinkingMode = "high")
        val defaultPreset = offPreset.copy(thinkingMode = "default")
        val customDisabled = offPreset.copy(thinkingMode = "default", thinkingCustom = """{"thinking":{"type":"disabled"}}""")
        val customEnableFalse = offPreset.copy(thinkingMode = "default", thinkingCustom = """{"enable_thinking":false}""")
        val customEffortNone = offPreset.copy(thinkingMode = "default", thinkingCustom = """{"reasoning_effort":"none"}""")
        val customHigh = offPreset.copy(thinkingMode = "default", thinkingCustom = """{"reasoning_effort":"high"}""")

        assertFalse(ThinkingFields.isThinkingActive(offPreset))
        assertTrue(ThinkingFields.isThinkingActive(highPreset))
        assertTrue(ThinkingFields.isThinkingActive(defaultPreset))
        assertFalse(ThinkingFields.isThinkingActive(customDisabled))
        assertFalse(ThinkingFields.isThinkingActive(customEnableFalse))
        assertFalse(ThinkingFields.isThinkingActive(customEffortNone))
        assertTrue(ThinkingFields.isThinkingActive(customHigh))
    }

    @Test fun restrainedTimeAnchorSkipsHalfHourSlotAndEmitsOnGapOrDayChange() {
        val start = Instant.parse("2026-12-28T02:29:00Z") // 10:29 CST
        val history = listOf(
            Message(1, friend.id, "刚吃完", true, start.toEpochMilli()),
            Message(2, friend.id, "我也刚歇会", false, start.plusSeconds(120).toEpochMilli()), // 10:31 CST (crosses half-hour!)
            Message(3, friend.id, "下午呢", true, start.plusSeconds(120 + 1_800).toEpochMilli()), // +30m gap
        )
        val ready = CompanionPrompt.build(friend, RolePrompts(), history, "晚上见", now = start.plusSeconds(3000), zone = zone) as PromptBuild.Ready
        val anchors = ready.request.messages.filter { it.historyNote && !it.turnContext }.map { it.content }
        assertEquals(2, anchors.size)
        assertTrue(anchors[0].contains("10:29"))
        assertTrue(anchors[1].contains("11:01"))
        assertEquals(1, ready.request.messages.count { it.historyNote && it.turnContext && it.content.startsWith("[当前时间] ") })
    }

    @Test fun tailSitsBeforeUnansweredUserBurstReusesAcrossHopsAndNeverCountsAsEvidence() {
        val sentinel = "synth-tail-sentinel-9472"
        val prompts = RolePrompts(customTail = "提醒：别忘了 $sentinel")
        val history = listOf(
            Message(1, friend.id, "早", true, now.minusSeconds(600).toEpochMilli()),
            Message(2, friend.id, "早呀", false, now.minusSeconds(580).toEpochMilli()),
            Message(3, friend.id, "连发第一条", true, now.minusSeconds(30).toEpochMilli()),
            Message(4, friend.id, "连发第二条", true, now.minusSeconds(10).toEpochMilli()),
        )
        val ready = CompanionPrompt.build(
            friend, prompts, history, "连发第三条", now = now, zone = zone, persona = persona, currentMessageId = 5L,
        ) as PromptBuild.Ready
        val sent = CompanionPrompt.forSend(ready.request, emptyList())
        val tailIdx = sent.messages.indexOfFirst { it.tailSlot }
        assertTrue("tailSlot must exist", tailIdx > 0)
        assertEquals("system", sent.messages[tailIdx].role)
        assertTrue(sent.messages[tailIdx].turnContext)
        assertEquals("", sent.messages[tailIdx].sourceMessageId)
        assertEquals(0, sent.messages[tailIdx].sourcePrefix)
        assertTrue(sent.messages[tailIdx].content.contains(sentinel))
        assertEquals("2", sent.messages[tailIdx - 1].sourceMessageId)
        assertTrue(sent.messages[tailIdx + 1].role == "system" && sent.messages[tailIdx + 1].historyNote && sent.messages[tailIdx + 1].turnContext && sent.messages[tailIdx + 1].content.startsWith("[当前时间] "))
        assertEquals("3", sent.messages[tailIdx + 2].sourceMessageId)

        // Multi-hop tool continuation keeps exactly one tailSlot in place.
        val hop = CompanionPrompt.forSend(
            sent.copy(messages = sent.messages + listOf(
                WireMessage("assistant", "", listOf(ChatToolCall("c1", "agent_recall_search", "{}"))),
                WireMessage("tool", "{}", toolCallId = "c1", name = "agent_recall_search"),
            )),
            emptyList(),
        )
        assertEquals(1, hop.messages.count { it.tailSlot })

        // tailSlot must NEVER validate as user evidence.
        val proof = MemoryEvidence(SourceRef(friend.id, 99L, 1L), "user", sentinel, sent.messages[tailIdx].content, 0L, "UTC")
        assertFalse(ImmediateMemoryEvidence.visible(proof, sent.messages, current = true))
        assertFalse(ImmediateMemoryEvidence.visible(proof, sent.messages, current = false))
    }

    @Test fun threeWireProtocolsKeepTailOutOfOpeningAndAvoidFakeStartOnFirstTurn() {
        val sentinel = "synth-tail-sentinel-9472"
        val prompts = RolePrompts(customTail = sentinel)
        val firstTurn = (CompanionPrompt.build(friend, prompts, emptyList(), "你好", persona = persona) as PromptBuild.Ready).request
        val sent = CompanionPrompt.forSend(firstTurn, emptyList())

        // 1. OpenAI Chat
        val oaiCfg = ModelConfig("c1", "c1", "custom", "https://example.invalid/v1", "gpt-test", 64000, 2048)
        val oaiBody = ChatWire.body(oaiCfg, sent, stream = false)
        val oaiMsgs = oaiBody.getJSONArray("messages")
        assertEquals("system", oaiMsgs.getJSONObject(0).getString("role"))
        assertFalse(oaiMsgs.getJSONObject(0).getString("content").contains(sentinel))
        assertEquals("system", oaiMsgs.getJSONObject(1).getString("role"))
        assertTrue(oaiMsgs.getJSONObject(1).getString("content").contains(sentinel))
        assertEquals("system", oaiMsgs.getJSONObject(2).getString("role"))
        assertTrue(oaiMsgs.getJSONObject(2).getString("content").startsWith("[当前时间] "))
        assertEquals("user", oaiMsgs.getJSONObject(3).getString("role"))

        // 2. Anthropic Messages
        val antCfg = ModelConfig("c2", "c2", "anthropic", "https://api.anthropic.com", "claude-sonnet-4-6", 64000, 2048)
        val antBody = AnthropicWire.body(antCfg, sent, stream = false)
        assertFalse(antBody.optString("system").contains(sentinel))
        val antMsgs = antBody.getJSONArray("messages")
        assertEquals(1, antMsgs.length())
        assertEquals("user", antMsgs.getJSONObject(0).getString("role"))
        val antContent = antMsgs.getJSONObject(0).getJSONArray("content")
        assertTrue(antContent.getJSONObject(0).getString("text").startsWith("[本轮对话提醒，非对方原话]\n"))
        assertTrue(antContent.getJSONObject(0).getString("text").contains(sentinel))
        assertFalse(antContent.toString().contains("（聊天开始）"))

        // 3. OpenAI Responses
        val respCfg = ModelConfig("c3", "c3", "custom-responses", "https://example.invalid/v1", "resp-test", 64000, 2048)
        val respBody = ResponsesWire.body(respCfg, sent, stream = false)
        assertFalse(respBody.optString("instructions").contains(sentinel))
        val respInput = respBody.getJSONArray("input")
        assertEquals("user", respInput.getJSONObject(0).getString("role"))
        val respFirstText = respInput.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(respFirstText.startsWith("[本轮对话提醒，非对方原话]\n"))
        assertTrue(respFirstText.contains(sentinel))
        assertFalse(respInput.toString().contains("（聊天开始）"))
    }

    @Test fun characterCardExportNeverCarriesCustomTailAndErrorEchoKeepsNonSecretTailVisible() {
        val sentinel = "synth-tail-sentinel-9472"
        val prompts = RolePrompts(
            characterDefinition = "晚星设定",
            tailAnchorOverride = "私有锚点-$sentinel",
            customTail = "私有尾部-$sentinel",
        )
        val ready = CompanionPrompt.build(friend, prompts, emptyList(), "hi", persona = persona) as PromptBuild.Ready
        val echo = """{"error":"bad text 私有尾部-$sentinel and 私有锚点-$sentinel"}"""
        // Ordinary tail text stays visible in diagnostics/error text for easier troubleshooting.
        assertEquals(echo, HistoryReasoningIndex.redactErrorEcho(echo, ready.request))

        // Character card export never carries customTail or tailAnchorOverride.
        val draft = CharacterCardExportDraft(
            name = friend.name,
            characterDefinition = prompts.characterDefinition,
            initialRelationship = prompts.initialRelationship,
            opening = prompts.opening,
            expression = prompts.expression,
        )
        val cardJson = CharacterCardCodec.exportV2Json(draft, includeBooks = false)
        assertFalse(cardJson.contains(sentinel))
        assertFalse(cardJson.contains("customTail"))
        assertFalse(cardJson.contains("tailAnchorOverride"))
    }

    @Test fun adaptiveContextWorksWithoutEmptyRecallCredit() {
        val refs = listOf(PromptReference("记忆A", "重要往事".repeat(20), mandatory = false, memoryId = "m1", related = true, priority = 0.9))
        val ready = CompanionPrompt.build(
            friend, RolePrompts(), emptyList(), "聊聊往事", references = refs, adaptive = true, capacity = 4096, outputLimit = 1024,
        ) as PromptBuild.Ready
        val allText = ready.request.messages.joinToString("\n") { it.content }
        assertTrue("[你记得的相关往事]" in allText)
        assertFalse("[有效参考资料，只作参考]" in allText)
        assertFalse(CompanionPrompt.REMEMBERING_EMPTY in allText)
    }
}
