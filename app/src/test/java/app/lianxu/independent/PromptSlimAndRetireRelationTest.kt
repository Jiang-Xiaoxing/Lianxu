package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId

class PromptSlimAndRetireRelationTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val f = Friend("r1", "林间", "成年设定")
    private val cfg = ModelConfig("m", "m", "custom", "https://example.invalid", "m", 64000, 2048)
    private val noopClient = object : TextChatClient {
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) =
            error("Must not call transport")
    }

    @Test fun timeAnchorThresholdsCover15MinGap5MinAssistantGapAndDayBoundary() {
        val t0 = Instant.parse("2026-12-30T02:00:00Z").toEpochMilli() // 10:00 CST
        fun buildWith(recent: List<Message>, nowMs: Long): List<WireMessage> =
            (CompanionPrompt.build(
                f, RolePrompts(), recent, "此刻",
                now = Instant.ofEpochMilli(nowMs), zone = zone,
            ) as PromptBuild.Ready).request.messages

        // User -> User: 14m59s (no 2nd anchor) vs 15m00s (2nd anchor).
        val uuShort = buildWith(listOf(Message(1, "r1", "甲", true, t0), Message(2, "r1", "乙", true, t0 + 899_999L)), t0 + 910_000L)
        assertEquals(1, uuShort.count { it.historyNote && !it.turnContext })
        val uuLong = buildWith(listOf(Message(1, "r1", "甲", true, t0), Message(2, "r1", "乙", true, t0 + 900_000L)), t0 + 910_000L)
        assertEquals(1, uuLong.count { it.historyNote && !it.turnContext })
        assertEquals(1, uuLong.count { it.historyNote && it.turnContext && it.content.startsWith("[当前时间] ") })
        // When current turn is far later (>= 5m after 乙), 乙 keeps its own standalone 2nd historical anchor.
        val uuLongSeparated = buildWith(listOf(Message(1, "r1", "甲", true, t0), Message(2, "r1", "乙", true, t0 + 900_000L)), t0 + 900_000L + 300_000L)
        assertEquals(2, uuLongSeparated.count { it.historyNote && !it.turnContext })

        // Assistant -> Assistant: 4m59s (no 2nd anchor) vs 5m00s (2nd anchor).
        val aaShort = buildWith(listOf(Message(1, "r1", "答一", false, t0), Message(2, "r1", "答二", false, t0 + 299_999L)), t0 + 400_000L)
        assertEquals(1, aaShort.count { it.historyNote && !it.turnContext })
        val aaLong = buildWith(listOf(Message(1, "r1", "答一", false, t0), Message(2, "r1", "答二", false, t0 + 300_000L)), t0 + 400_000L)
        assertEquals(2, aaLong.count { it.historyNote && !it.turnContext })

        // Cross-day even within 15 minutes still emits an anchor.
        val late = Instant.parse("2026-12-30T15:58:00Z").toEpochMilli() // 23:58 CST
        val nextDay = Instant.parse("2026-12-30T16:02:00Z").toEpochMilli() // 00:02 CST next day
        val cross = buildWith(listOf(Message(1, "r1", "晚安", true, late), Message(2, "r1", "早安", false, nextDay)), nextDay + 10_000L)
        assertEquals(2, cross.count { it.historyNote && !it.turnContext })
    }

    @Test fun postHistoryInsertKeepsTimeAnchorGluedToTrailingUserBurst() {
        val messages = listOf(
            WireMessage("system", "[角色定义]\n林间"),
            WireMessage("assistant", "上一条回复"),
            WireMessage("system", "[历史记录] 林间上条回复为语音", historyNote = true),
            WireMessage("system", "[2026-12-30 10:20]", historyNote = true),
            WireMessage("user", "连发1"),
            WireMessage("system", "[2026-12-30 10:40]", historyNote = true),
            WireMessage("user", "连发2"),
            WireMessage("system", "尾槽", turnContext = true, tailSlot = true),
            WireMessage("user", "[当前时间] 2026-12-30 10:45\n最后一句"),
        )
        val idx = CompanionPrompt.postHistoryInsertIndex(messages)
        // Must sit right after the voice note belonging to assistant, and BEFORE [2026-12-30 10:20] glued to 连发1.
        assertEquals("[2026-12-30 10:20]", messages[idx].content)
        assertEquals("[历史记录] 林间上条回复为语音", messages[idx - 1].content)
    }

    @Test fun withCapabilitiesRemovesExclusiveTimeAnchorWhenStickerOnlyMessageDropped() {
        val t0 = Instant.parse("2026-12-30T02:00:00Z").toEpochMilli()
        val t1 = t0 + 1_200_000L // +20m
        val t2 = t1 + 1_200_000L // +40m
        val sticker = StickerSnapshot("h1", "比心", "user")
        val offer = requireNotNull(StickerCandidates.select(listOf(StickerEntry("s1", "h1", StickerInfo("image/png", 10, 10, 1), "比心", "user", 1L))))
        val recent = listOf(
            Message(1, "r1", "嗨", true, t0),
            Message(2, "r1", "", false, t1, sticker = sticker),
            Message(3, "r1", "你在嘛", true, t2),
        )
        val ready = CompanionPrompt.build(
            f, RolePrompts(), recent, "继续",
            now = Instant.ofEpochMilli(t2 + 60_000L), zone = zone, stickerOffer = offer,
        ) as PromptBuild.Ready
        // message 3 (10:40) is within 5m of now (10:41), so its anchor merges into the [当前时间] clock line.
        assertEquals(2, ready.request.messages.count { it.historyNote && !it.turnContext })
        assertEquals(1, ready.request.messages.count { it.historyNote && it.turnContext && it.content.startsWith("[当前时间] ") })
        val withoutSticker = CompanionPrompt.withCapabilities(ready.request, emptyList())
        assertTrue(withoutSticker.messages.none { it.content == "[比心]" })
        // Exclusive anchor for message 2 (10:20) must be removed along with the sticker-only bubble.
        assertEquals(1, withoutSticker.messages.count { it.historyNote && !it.turnContext })
        assertTrue(withoutSticker.messages.none { "10:20" in it.content })

        // Also when sticker-only is the last history message before [当前时间].
        val recentEnd = listOf(
            Message(1, "r1", "嗨", true, t0),
            Message(2, "r1", "", false, t1, sticker = sticker),
        )
        val readyEnd = CompanionPrompt.build(
            f, RolePrompts(), recentEnd, "继续",
            now = Instant.ofEpochMilli(t2), zone = zone, stickerOffer = offer,
        ) as PromptBuild.Ready
        val endDropped = CompanionPrompt.withCapabilities(readyEnd.request, emptyList())
        assertEquals(1, endDropped.messages.count { it.historyNote && !it.turnContext })
        assertEquals(1, endDropped.messages.count { it.historyNote && it.turnContext && it.content.startsWith("[当前时间] ") })
        assertTrue(endDropped.messages.none { "10:20" in it.content })
    }

    @Test fun currentTimeGapUsesLastVisibleHistoryMessageInsteadOfHiddenTail() {
        val t0 = Instant.parse("2026-12-30T00:00:00Z").toEpochMilli()
        val tHidden = t0 + 3 * 3_600_000L
        val now = t0 + 4 * 3_600_000L
        val recent = listOf(
            Message(1, "r1", "早上好", true, t0),
            // Empty/legacy-sticker-only assistant row that yields no visible WireMessage (no stickerOffer).
            Message(2, "r1", "", false, tHidden, sticker = StickerSnapshot("h0", "旧图", "user")),
        )
        val ready = CompanionPrompt.build(
            f, RolePrompts(), recent, "下午好",
            now = Instant.ofEpochMilli(now), zone = zone,
        ) as PromptBuild.Ready
        val clock = ready.request.messages.single { it.role == "system" && it.historyNote && it.turnContext }
        assertTrue("Expected ~4 hours gap from message 1, got: ${clock.content}", "距上条消息约 4 小时" in clock.content)
    }

    @Test fun replyReferencesAndRoleContextPromptStripDeprecatedMeta() {
        val refs = listOf(
            PromptReference(CompanionPrompt.TONE_LABEL, "模板语气", true),
            PromptReference(ExperiencePresentation.MESSAGE_STATE_LABEL, "已读", true),
            PromptReference("当前权限与交流边界", "许可", true),
            PromptReference("boundary", "用户划边界", true),
        )
        assertEquals(listOf("boundary"), CompanionPrompt.replyReferences(refs).map { it.label })

        val src = SourceRef("r1", 1, 1)
        val cur = SourceRef("r1", 2, 1)
        val action = RoleActualAction(src, "share", "proactive_interest_share", 11, "主动发过的话", emptyList(), emptyList(), "proactive_interest_share", 1000L, null)
        val learning = RoleLearningState("l1", "habit", "聊天", "说话利落", "active", src, 1, heat = 80.0, evidenceDays = setOf("2026-12-20", "2026-12-21"))
        val rc = RoleContext("r1", cur, mapOf(1L to src, 2L to cur), emptyList(), listOf(action), listOf(learning), emptyList())
        val prompt = rc.prompt()
        assertTrue(prompt.contains("[相处中留下的看法与习惯]"))
        assertTrue(prompt.contains("说话利落"))
        assertFalse("旧无日期主动交流段应已移除", prompt.contains("主动交流1"))
        assertFalse(prompt.contains("主动发过的话"))
    }

    @Test fun adaptiveRoleViewSkipsActionsAndEntriesWhenDisabledToProtectLearningBudget() {
        val src1 = SourceRef("r1", 1, 1)
        val cur = SourceRef("r1", 2, 1)
        val flow = RoleUnderstanding(
            appraisal = RoleAppraisal("大事件".repeat(120), "长意义".repeat(120), "reported", "r", "user_report", "c", "new_event", emptyList(), listOf(RoleEvidence(src1))),
            feelings = emptyList(), goal = null, choices = emptyList(), selected = "", judgment = null,
            feedback = emptyList(), learning = null, usedLearningIds = emptyList(), consideredLearningIds = emptyList(), future = null, dependencies = emptyList(),
        )
        val longEntry = RoleEntry(src1, flow, null)
        val longAction = RoleActualAction(src1, "listen", "chat", 10, "很长的旧回应".repeat(100), emptyList(), emptyList(), "current_request", 1000L, null)
        val learning = RoleLearningState("l1", "habit", "聊天", "先听再答", "active", src1, 1, evidenceDays = setOf("2026-12-20", "2026-12-21"))
        val full = RoleContext("r1", cur, mapOf(1L to src1, 2L to cur), listOf(longEntry), listOf(longAction), listOf(learning), emptyList())

        val pruned = AdaptiveContext.roleView(full, "聊天", 700, includeActions = false, includeEntries = false)
        assertTrue(pruned.actions.isEmpty())
        assertTrue(pruned.entries.isEmpty())
        assertEquals(listOf("l1"), pruned.learning.map { it.id })

        val kept = AdaptiveContext.roleView(full, "聊天", 4000)
        assertEquals(1, kept.actions.size)
        assertEquals(1, kept.entries.size)
    }

    @Test fun replyNotesKeepDevelopingTagButDropActiveFamiliarityWhenRecordDisabled() {
        val src = SourceRef("r1", 1, 1)
        val cur = SourceRef("r1", 2, 1)
        val days = setOf("2026-12-20", "2026-12-21")
        val view = RoleContext(
            "r1", cur, mapOf(1L to src, 2L to cur), emptyList(), emptyList(),
            listOf(
                RoleLearningState("l1", "habit", "聊天", "已确定的偏好", "active", src, 1, heat = 80.0, evidenceDays = days),
                RoleLearningState("l2", "interest", "电影", "最近看老片", "developing", src, 1, heat = 35.0, evidenceDays = days),
            ),
            emptyList(),
        )
        val notes = RolePlanner(noopClient).replyNotes(ExperienceProposal(), view, UserPersona(), 1_700_000_000_000L, recordEnabled = false)
        assertTrue(notes.contains("习惯：已确定的偏好（适用：聊天）"))
        assertFalse(notes.contains("已记牢"))
        assertFalse(notes.contains("已经确定"))
        assertTrue(notes.contains("兴趣：最近看老片（适用：电影）（还在尝试）"))
        assertFalse(notes.contains("刚了解"))

        // replyFixedTokens excludes contract when recordEnabled=false.
        val fixedOff = RolePlanner(noopClient).replyFixedTokens(ExperienceProposal(), view, 0L, readAllowed = true, recordEnabled = false)
        val fixedOn = RolePlanner(noopClient).replyFixedTokens(ExperienceProposal(), view, 0L, readAllowed = true, recordEnabled = true)
        assertEquals(0, fixedOff)
        assertTrue(fixedOn > 0)
    }

    @Test fun mergedInnerReferencesStaySingleBlockAcrossAllThreeWireProtocols() = runBlocking {
        val now = Instant.parse("2026-12-30T10:00:00Z").toEpochMilli()
        val e1 = InnerEvent("e1", "e1", 0, "atmosphere", "atmosphere", "set", null, null, "assistant", null, "空气有点安静", now - 3_600_000L, now, emptyList())
        val e2 = InnerEvent("e2", "e2", 0, "thought", "movie", "set", null, null, "assistant", null, "惦记那场老电影", now - 10_000_000L, now, emptyList())
        val base = CompanionPrompt.build(f, RolePrompts(), listOf(Message(1, "r1", "嗨", true, now - 60_000L)), "聊聊", now = Instant.ofEpochMilli(now), zone = zone) as PromptBuild.Ready
        val candidates = listOf(e1 to InnerEvents.material(e1, now), e2 to InnerEvents.material(e2, now))
        val (ready, used) = CompanionPrompt.withInnerReferences(base, candidates, { true }, now = now)
        assertEquals(listOf("e1", "e2"), used)
        assertEquals(1, ready.request.messages.count { it.content.startsWith("[段后回味") })
        val innerMsg = ready.request.messages.single { it.content.startsWith("[段后回味") }.content
        assertTrue(innerMsg.contains("空气有点安静"))
        assertTrue(innerMsg.contains("惦记那场老电影"))
        assertEquals(2, Regex("- 截至").findAll(innerMsg).count())

        // Proactive contact single material format stays intact.
        assertTrue(InnerEvents.material(e1, now).startsWith("[段后回味 · 截至"))

        // Small budget fits only first entry and records only e1 in innerVersions.
        val (tight, tightUsed) = CompanionPrompt.withInnerReferences(base, candidates, { req -> req.messages.none { "惦记那场老电影" in it.content } }, now = now)
        assertEquals(listOf("e1"), tightUsed)
        assertEquals(1, tight.request.messages.count { it.content.startsWith("[段后回味") })

        // All 3 wire protocols carry the clean prompt cleanly.
        val out = CompanionPrompt.forSend(ready.request, emptyList())
        assertTrue(ChatWire.body(cfg, out, false).toString().contains("惦记那场老电影"))
        assertTrue(AnthropicWire.body(cfg, out, false).toString().contains("惦记那场老电影"))
        assertTrue(ResponsesWire.body(cfg, out, false).toString().contains("惦记那场老电影"))
    }

    @Test fun estimatedToolReserveDropsQueryRulesAndCrossYearRecallTimeIncludesYear() {
        val base = estimatedToolReserve("{\"type\":\"object\"}", recall = false, stickerGuide = null)
        val withRecall = estimatedToolReserve("{\"type\":\"object\"}", recall = true, stickerGuide = null)
        assertEquals(base, withRecall)

        val t2025 = Instant.parse("2025-03-04T05:06:00Z").toEpochMilli()
        val t2026 = Instant.parse("2026-03-04T05:06:00Z").toEpochMilli()
        val s2025 = RelationshipRecall.time(t2025)
        val s2026 = RelationshipRecall.time(t2026)
        assertTrue(s2025.startsWith("2025-"))
        assertTrue(s2026.startsWith("2026-"))
        assertNotEquals(s2025, s2026)

        // Confirm WorldBookEngine.fitIntoRequest no longer double-counts jointReserve() in ConversationRunner.
        val runnerSrc = File("src/main/java/app/lianxu/independent/ConversationRunner.kt").readText(Charsets.UTF_8)
        assertTrue(runnerSrc.contains("relationEnabled=needsPlan&&accountRecord"))
        assertTrue(runnerSrc.contains("toolReserve=if(rules.adaptiveContext)toolReserve()else 0"))
        assertFalse(runnerSrc.contains("companionState.replyPrompt.ifBlank{companionState.prompt}"))

        val cardSrc = File("src/main/java/app/lianxu/independent/RelationshipParameterCard.kt").readText(Charsets.UTF_8)
        assertTrue(cardSrc.contains("vm.companion.relationshipParameters(role)"))
        assertFalse(cardSrc.contains("vm.companion.relationship(role)"))
    }
}
