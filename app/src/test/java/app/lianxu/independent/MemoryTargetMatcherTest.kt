package app.lianxu.independent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class MemoryTargetMatcherTest {
    @Test fun shortQueryRequiresExactWholeBodyWhileFourPlusAllowsSubstring() {
        val list = listOf(
            VisibleMemoryTarget("id-1", 1, null, "偏好与边界：喜欢喝咖啡\n主题：咖啡", 95.0),
            VisibleMemoryTarget("id-2", 1, null, "现状与事实：养猫", 95.0),
            VisibleMemoryTarget("id-3", 1, null, "现状与事实：周末喜欢去旧书店", 95.0),
        )
        assertTrue(MemoryTargetMatcher.match("咖啡", list).isEmpty())
        assertTrue(MemoryTargetMatcher.match("猫", list).isEmpty())
        assertEquals(listOf("id-2"), MemoryTargetMatcher.match("养猫", list).map { it.id })
        assertEquals(listOf("id-1"), MemoryTargetMatcher.match("喜欢喝咖啡", list).map { it.id })
        assertEquals(listOf("id-3"), MemoryTargetMatcher.match("去旧书店", list).map { it.id })
        assertEquals(listOf("id-3"), MemoryTargetMatcher.match("  去旧书店  ", list).map { it.id })
    }

    @Test fun matchesOnlyProvidedShownTextAndDeduplicatesSameEntity() {
        val duplicate = listOf(
            VisibleMemoryTarget("id-1", 2, null, "模糊大意：爱喝热拿铁", 40.0),
            VisibleMemoryTarget("id-1", 2, null, "模糊大意：爱喝热拿铁", 40.0),
        )
        assertEquals(1, MemoryTargetMatcher.match("爱喝热拿铁", duplicate).size)
        assertTrue(MemoryTargetMatcher.match("未展示的原始全文", duplicate).isEmpty())
        assertTrue(MemoryTargetMatcher.snippet("字".repeat(200)).length <= 120)
    }

    @Test fun diagnosisAcceptsTargetTextAndPreservesAmbiguousPayload() {
        val okText = ToolArgumentDiagnosis.diagnoseMemoryUpdate(
            JSONObject("""{"op":"retract","target_text":"喜欢喝冰美式"}"""),
            "我改喝热茶了",
            emptySet(),
        )
        assertTrue(okText.isEmpty())

        val missingBoth = ToolArgumentDiagnosis.diagnoseMemoryUpdate(
            JSONObject("""{"op":"retract"}"""),
            "忘了吧",
            emptySet(),
        )
        assertTrue(missingBoth.any { it.field == "target_text" })

        val addWithText = ToolArgumentDiagnosis.diagnoseMemoryUpdate(
            JSONObject("""{"op":"add","target_text":"旧记忆","content":"新记忆","category":"STATE_FACT","about":"USER"}"""),
            "新记忆",
            emptySet(),
        )
        assertTrue(addWithText.any { it.field == "target_text" })

        val ambiguous = mapOf<String, Any>(
            "success" to false,
            "error" to "AMBIGUOUS_TARGET",
            "note" to "匹配到多条回忆，请用下列对应的 target 编号重试",
            "candidates" to listOf(mapOf("target" to "M1", "text" to "条目一")),
        )
        assertEquals(
            ambiguous,
            ToolArgumentDiagnosis.writeFailure("agent_memory_update", "{}", "", emptySet(), ambiguous, ProcessingRejected("AMBIGUOUS_TARGET")),
        )
    }

    @Test fun companionPromptTracksTrimmedCandidateIdsAndMergesThemInForSend() {
        val friend = Friend("r", "晚星", "温和")
        val c1 = "待确认印象（核对）：${"很长的一段旧印象内容".repeat(4)}"
        val c2 = "待确认印象（核对）：第二条旧印象"
        val c3 = "待确认印象（核对）：${"超长第三条应该被裁剪掉".repeat(80)}"
        val built = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(),
            recent = emptyList(),
            input = "聊聊近况",
            references = listOf(PromptReference("核心记忆", "偏好与边界：喜欢桂花乌龙", mandatory = true, memoryId = "mem-1")),
            pending = listOf(c1, c2, c3),
            pendingIds = listOf("cand-1", "cand-2", "cand-3"),
            now = Instant.ofEpochMilli(1_700_000_000_000L),
            zone = ZoneId.of("UTC"),
            capacity = 8192,
        ) as PromptBuild.Ready
        val sent = CompanionPrompt.forSend(
            built.request,
            listOf(mapOf("type" to "function", "function" to mapOf("name" to "agent_memory_update"))),
        )
        val candIds = sent.messages.flatMap { it.candidateIds }.toSet()
        assertEquals(setOf("cand-1", "cand-2"), candIds)
        val wireText = sent.messages.joinToString("\n") { it.content }
        assertFalse(wireText.contains("mem-1"))
        assertFalse(wireText.contains("cand-1"))
        assertFalse(wireText.contains("@1"))
        assertFalse(wireText.contains("[已有记忆编号]"))
    }

    @Test fun multiLineFirstLineIsNotMatchedAsShortExactWholeBody() {
        val multi = listOf(
            VisibleMemoryTarget("id-ml-1", 1, null, "现状与事实：养猫\n补充：每周买猫粮", 95.0),
            VisibleMemoryTarget("id-ml-2", 1, null, "现状与事实 · 用户：养犬\n备注：周末遛狗", 95.0),
            VisibleMemoryTarget("id-single-facet", 1, null, "现状与事实 · 用户：喝茶", 95.0),
        )
        assertTrue(MemoryTargetMatcher.match("养猫", multi).isEmpty())
        assertTrue(MemoryTargetMatcher.match("养犬", multi).isEmpty())
        assertEquals(listOf("id-ml-1"), MemoryTargetMatcher.match("养猫\n补充：每周买猫粮", multi).map { it.id })
        assertEquals(listOf("id-ml-2"), MemoryTargetMatcher.match("养犬\n备注：周末遛狗", multi).map { it.id })
        assertEquals(listOf("id-single-facet"), MemoryTargetMatcher.match("喝茶", multi).map { it.id })
    }

    @Test fun replyNotesOmitsAllIdsWhenRecordDisabledAndSkipsEmptyMessage() {
        val now = Instant.parse("2027-01-01T00:05:00Z").toEpochMilli()
        val src = SourceRef("a", 12, 7)
        val cur = SourceRef("a", 99, 2)
        val emptyView = RoleContext("a", cur, mapOf(12L to src, 99L to cur), emptyList(), emptyList(), emptyList(), emptyList())
        val client = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = error("unused")
        }
        val planner = RolePlanner(client)
        assertEquals("", planner.replyNotes(ExperienceProposal(), emptyView, UserPersona(), now, recordEnabled = false))

        val config = ModelConfig("fake", "fake", "custom", "https://example.invalid", "fake", 64000, 2048)
        val base = CompanionPrompt.build(Friend("a", "甲", "角色简介"), RolePrompts(), emptyList(), "早安", capacity = 64000, outputLimit = 2048) as PromptBuild.Ready
        val preparedEmpty = planner.prepareReply(base, config, "早安", ExperienceProposal(), emptyView, now, false, emptyMap(), 0, recordEnabled = false) as PromptBuild.Ready
        assertTrue(preparedEmpty.request.messages.none { it.content.startsWith("[这一轮的笔记") })
        val headText = preparedEmpty.request.messages.first().content
        assertFalse(headText.contains("消息编号"))

        val action = RoleActualAction(src, "listen", "chat", 56, "你慢慢说", emptyList(), emptyList(), "current_request", now - 1000, null)
        val richView = RoleContext(
            "a", cur, mapOf(12L to src, 99L to cur), emptyList(), listOf(action),
            listOf(RoleLearningState("habit-xyz", "habit", "累的时候", "先听完再建议", "active", src, 3)),
            listOf(CompanionExperience(src, "那天聊到加班", "有点累")),
            relationRecent = listOf(mapOf("消息" to 12L, "时间" to "昨天", "内容" to "说好下次散步", "未兑现约定" to true)),
        )
        val richNotes = planner.replyNotes(ExperienceProposal(memory = "聊到天气"), richView, UserPersona(), now, recordEnabled = false)
        assertFalse("普通聊天省略你之前的回应", richNotes.contains("你之前的回应"))
        assertFalse("普通聊天省略旧回复内容", richNotes.contains("你慢慢说"))
        assertTrue(richNotes.contains("先听完再建议"))
        assertFalse("普通聊天 active 学习省略机械状态尾缀", richNotes.contains("已经确定"))
        assertTrue(richNotes.contains("那天聊到加班"))
        assertFalse("普通聊天省略最近的关系变化", richNotes.contains("最近的关系变化"))
        assertFalse("普通聊天省略旧关系变化内容", richNotes.contains("说好下次散步"))
        for (forbidden in listOf("编号是 99", "还能引用的消息编号", "回复 56", "变化 habit-xyz", "消息 12", "版本 7", "版本 3", "[经历；", "[关系变化；")) {
            assertFalse("recordEnabled=false notes leaked '$forbidden': $richNotes", forbidden in richNotes)
        }
    }
}
