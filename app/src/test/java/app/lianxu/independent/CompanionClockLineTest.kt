package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** Regression tests for v2.5.0-beta.4 standalone [当前时间] clock line, 5-minute burst grouping, and 3-wire prefix stability. */
class CompanionClockLineTest {
    private val friend = Friend("r", "林间", "温柔沉稳的合成伙伴")
    private val zone = ZoneId.of("Asia/Shanghai")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0, ms: Int = 0): Instant =
        LocalDateTime.of(y, mo, d, h, mi, s, ms * 1_000_000).atZone(zone).toInstant()

    @Test fun emptyHistoryWithoutTailSlotKeepsClockOutOfLeadingSystemAcrossAllThreeWires() {
        val now = at(2026, 12, 31, 15, 0)
        val prompts = RolePrompts(tailAnchorEnabled = false, customTail = "")
        val ready = CompanionPrompt.build(friend, prompts, emptyList(), "你在吗", now = now, zone = zone, inputCreated = now.toEpochMilli()) as PromptBuild.Ready
        val sent = CompanionPrompt.forSend(ready.request, emptyList())
        assertEquals(0, sent.messages.count { it.tailSlot })
        val user = sent.messages.single { it.role == "user" }
        assertEquals("你在吗", user.content)
        assertEquals(0, user.sourcePrefix)
        val clock = sent.messages[sent.messages.indexOf(user) - 1]
        assertTrue(clock.role == "system" && clock.historyNote && clock.turnContext)
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00", clock.content)

        // OpenAI keeps standalone system clock right before pure user.
        val oaiCfg = ModelConfig("oai", "OpenAI", "custom", "https://example.invalid/v1", "gpt-5", 64000, 2048)
        val oaiMsgs = ImageWire.body(oaiCfg, sent, false).getJSONArray("messages")
        assertFalse(oaiMsgs.getJSONObject(0).getString("content").contains("[当前时间]"))
        assertEquals("system", oaiMsgs.getJSONObject(1).getString("role"))
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00", oaiMsgs.getJSONObject(1).getString("content"))
        assertEquals("user", oaiMsgs.getJSONObject(2).getString("role"))
        assertEquals("你在吗", oaiMsgs.getJSONObject(2).getString("content"))

        // Anthropic keeps system header free of [当前时间] AND does not wrap clock with [本轮参考资料，非对方原话].
        val anthCfg = ModelConfig("anth", "Anthropic", "custom-anthropic", "https://example.invalid", "claude", 64000, 2048)
        val anthBody = AnthropicWire.body(anthCfg, sent, false)
        assertFalse(anthBody.getString("system").contains("[当前时间]"))
        val anthMsgs = anthBody.getJSONArray("messages")
        assertEquals(1, anthMsgs.length())
        val blocks = anthMsgs.getJSONObject(0).getJSONArray("content")
        assertEquals(2, blocks.length())
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00", blocks.getJSONObject(0).getString("text"))
        assertFalse(blocks.getJSONObject(0).getString("text").contains("[本轮参考资料"))
        assertEquals("你在吗", blocks.getJSONObject(1).getString("text"))

        // Responses keeps instructions free of [当前时间] AND emits unwrapped user input_text item.
        val respCfg = ModelConfig("resp", "Responses", "custom-responses", "https://example.invalid", "resp-model", 64000, 2048)
        val respBody = ResponsesWire.body(respCfg, sent, false)
        assertFalse(respBody.getString("instructions").contains("[当前时间]"))
        val input = respBody.getJSONArray("input")
        assertEquals(2, input.length())
        val clockItem = input.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00", clockItem)
        assertFalse(clockItem.contains("[本轮参考资料"))
        assertEquals("你在吗", input.getJSONObject(1).getJSONArray("content").getJSONObject(0).getString("text"))

        // Multi-hop tool continuation never duplicates the clock line.
        val call = ChatToolCall("c1", "agent_history_search", "{}")
        val hop = CompanionPrompt.forSend(sent.copy(messages = sent.messages + WireMessage("assistant", "", listOf(call)) + WireMessage("tool", "结果", toolCallId = "c1", name = call.name)), emptyList())
        assertEquals(1, hop.messages.count { it.content.startsWith("[当前时间]") })
        assertEquals(sent.messages.first(), hop.messages.first())
    }

    @Test fun sameMinuteBurstReplacesHistoricalAnchorWithoutDuplication() {
        val t1 = at(2026, 12, 31, 15, 0, 10)
        val t2 = at(2026, 12, 31, 15, 0, 45)
        val history = listOf(Message(1, "r", "第一句", true, t1.toEpochMilli()))
        val refs = listOf(PromptReference("动态记忆", "喜欢热可可", memoryId = "M1", related = true, priority = 0.9))
        val ready = CompanionPrompt.build(friend, RolePrompts(), history, "第二句", refs, now = t2, zone = zone, inputCreated = t2.toEpochMilli()) as PromptBuild.Ready
        val msgs = ready.request.messages
        assertEquals(1, msgs.count { it.historyNote })
        val clockIdx = msgs.indexOfFirst { it.content.startsWith("[当前时间]") }
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00", msgs[clockIdx].content)
        assertTrue(msgs[clockIdx].historyNote && msgs[clockIdx].turnContext)
        assertEquals("第一句", msgs[clockIdx + 1].content)
        assertEquals("第二句", msgs[clockIdx + 2].content)
        assertTrue(msgs.indexOfFirst { "喜欢热可可" in it.content } < clockIdx)
        assertTrue(msgs.indexOfFirst { it.tailSlot } < clockIdx)
    }

    @Test fun gap299999MergesRangeAndGap300000AndCrossDaySplitCleanly() {
        val t1 = at(2026, 12, 31, 15, 0, 0, 0)
        val t2Merge = t1.plusMillis(299_999L) // 15:04:59.999
        val history = listOf(Message(1, "r", "第一句", true, t1.toEpochMilli()))
        val refs = listOf(PromptReference("动态记忆", "喜欢热可可", memoryId = "M1", related = true, priority = 0.9))
        val merged = (CompanionPrompt.build(friend, RolePrompts(), history, "第二句", refs, now = t2Merge, zone = zone, inputCreated = t2Merge.toEpochMilli()) as PromptBuild.Ready).request.messages
        assertEquals(1, merged.count { it.historyNote })
        val mergedClock = merged.single { it.content.startsWith("[当前时间]") }
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00 → 2026年12月31日 星期四 15:04", mergedClock.content)
        assertTrue(merged.indexOfFirst { "喜欢热可可" in it.content } < merged.indexOf(mergedClock))
        assertTrue(merged.indexOfFirst { it.tailSlot } < merged.indexOf(mergedClock))

        // Exactly 300_000 ms (5 minutes) MUST split and preserve the historical anchor.
        val t2Split = t1.plusMillis(300_000L) // 15:05:00.000
        val split = (CompanionPrompt.build(friend, RolePrompts(), history, "第二句", refs, now = t2Split, zone = zone, inputCreated = t2Split.toEpochMilli()) as PromptBuild.Ready).request.messages
        assertEquals(2, split.count { it.historyNote })
        val oldAnchorIdx = split.indexOfFirst { it.content == "[2026年12月31日 星期四 15:00]" }
        val newClockIdx = split.indexOfFirst { it.content == "[当前时间] 2026年12月31日 星期四 15:05" }
        assertTrue(oldAnchorIdx in 0 until newClockIdx)
        assertEquals("第一句", split[oldAnchorIdx + 1].content)
        assertEquals("第二句", split[newClockIdx + 1].content)
        assertTrue(split.indexOfFirst { "喜欢热可可" in it.content } < oldAnchorIdx)
        assertTrue(split.indexOfFirst { it.tailSlot } < oldAnchorIdx)

        // Cross-day gap < 5 min MUST still split.
        val night = at(2026, 12, 31, 23, 58, 0)
        val nextDay = at(2027, 1, 1, 0, 1, 0)
        val crossDay = (CompanionPrompt.build(friend, RolePrompts(), listOf(Message(1, "r", "睡前一句", true, night.toEpochMilli())), "跨年一句", now = nextDay, zone = zone, inputCreated = nextDay.toEpochMilli()) as PromptBuild.Ready).request.messages
        assertEquals(2, crossDay.count { it.historyNote })
        assertTrue(crossDay.any { it.content == "[2026年12月31日 星期四 23:58]" })
        assertTrue(crossDay.any { it.content == "[当前时间] 2027年1月1日 星期五 00:01" })
    }

    @Test fun delayedRetryUsesInputCreatedAndKeepsDynamicBlocksAheadOfWholeUnansweredBurst() {
        val u1At = at(2026, 12, 31, 15, 0)
        val u2SentAt = at(2026, 12, 31, 15, 31)
        val retryNow = at(2026, 12, 31, 15, 33)
        val history = listOf(Message(1, "r", "早先未答", true, u1At.toEpochMilli()))
        val refs = listOf(PromptReference("动态记忆", "偏好安静", memoryId = "M1", related = true, priority = 0.9))
        val msgs = (CompanionPrompt.build(friend, RolePrompts(), history, "补发的话", refs, now = retryNow, zone = zone, inputCreated = u2SentAt.toEpochMilli()) as PromptBuild.Ready).request.messages
        val memIdx = msgs.indexOfFirst { "偏好安静" in it.content }
        val tailIdx = msgs.indexOfFirst { it.tailSlot }
        val oldIdx = msgs.indexOfFirst { it.content == "[2026年12月31日 星期四 15:00]" }
        val u1Idx = msgs.indexOfFirst { it.content == "早先未答" }
        val clockIdx = msgs.indexOfFirst { it.content == "[当前时间] 2026年12月31日 星期四 15:33" }
        val u2Idx = msgs.indexOfFirst { it.content == "补发的话" }
        assertTrue("Expected mem < tail < old < u1 < clock < u2", memIdx < tailIdx && tailIdx < oldIdx && oldIdx < u1Idx && u1Idx < clockIdx && clockIdx < u2Idx)

        // When u2 was sent 2 min after u1 and retried at 15:04, inputCreated groups u1+u2 into one range clock.
        val u2BurstAt = at(2026, 12, 31, 15, 2)
        val retryBurstNow = at(2026, 12, 31, 15, 4)
        val burstMsgs = (CompanionPrompt.build(friend, RolePrompts(), history, "连发补发", refs, now = retryBurstNow, zone = zone, inputCreated = u2BurstAt.toEpochMilli()) as PromptBuild.Ready).request.messages
        assertEquals(1, burstMsgs.count { it.historyNote })
        val bClock = burstMsgs.single { it.historyNote }
        assertEquals("[当前时间] 2026年12月31日 星期四 15:00 → 2026年12月31日 星期四 15:04", bClock.content)
        assertTrue(burstMsgs.indexOfFirst { it.tailSlot } < burstMsgs.indexOf(bClock))
    }

    @Test fun stickerQuoteAndMemoryEvidencePreserveExactSourcePrefix() {
        val now = at(2026, 12, 31, 15, 0)
        val sticker = StickerSnapshot("h1", "拥抱", "微笑张开手臂", textOnly = true)
        val quote = ChatReplyQuote(5L, mine = true, snippet = "你好呀", mediaKind = "text")
        val ready = CompanionPrompt.build(friend, RolePrompts(), emptyList(), "晚安", now = now, zone = zone, inputSticker = sticker, quote = quote, currentMessageId = 9L, inputCreated = now.toEpochMilli()) as PromptBuild.Ready
        val user = ready.request.messages.single { it.role == "user" }
        assertFalse(user.content.contains("[当前时间]"))
        assertEquals("晚安", user.content.substring(user.sourcePrefix))
        assertTrue(user.content.substring(0, user.sourcePrefix).contains("表情资料"))
        assertTrue(user.content.substring(0, user.sourcePrefix).contains("你好呀"))
        val proof = MemoryEvidence(SourceRef("r", 9, 1), "user", "晚安", "晚安", now.toEpochMilli(), "UTC")
        assertTrue(ImmediateMemoryEvidence.visible(proof, ready.request.messages, true))
    }
}
