package app.lianxu.independent

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class MemoryCoreLimitUpgradeTest {
    @Test fun defaultPolicyIs1500AndMemoryRulesCoreGoalOmitsZeroForOldBackups() {
        assertEquals(1500, ProcessingPolicy().coreGoal)
        assertEquals(1500, ProcessingPolicy.from(JSONObject()).coreGoal)

        val defaultRules = MemoryRules()
        assertEquals(0, defaultRules.coreGoal)
        assertTrue(defaultRules.valid())
        assertFalse(defaultRules.json().has("coreGoal"))
        assertEquals(0, MemoryRules.from(defaultRules.json()).coreGoal)

        val explicit = defaultRules.copy(coreGoal = 5000)
        assertTrue(explicit.valid())
        assertEquals(5000, explicit.json().getInt("coreGoal"))
        assertEquals(5000, MemoryRules.from(explicit.json()).coreGoal)

        assertFalse(defaultRules.copy(coreGoal = 99).valid())
        assertFalse(defaultRules.copy(coreGoal = 10001).valid())
    }

    @Test fun selectCoreRemovesSixKbByteCapAndFollowsTokenGoal() {
        val textA = "晚".repeat(1300) // ~3900 UTF-8 bytes
        val textB = "星".repeat(1300) // ~3900 UTF-8 bytes -> combined ~7800 bytes (> 6 KB)
        val rows = listOf(
            StoredMemory("m1", "r", MemoryCategory.STATE_FACT, textA),
            StoredMemory("m2", "r", MemoryCategory.STATE_FACT, textB),
        )
        val clarity = mapOf("m1" to 95.0, "m2" to 90.0)
        val selected = MemoryForgetting.selectCore(rows, clarity, emptySet(), goal = 4000) { it.text }
        assertEquals(listOf("m1", "m2"), selected.map { it.id })
        assertTrue(selected.sumOf { it.text.toByteArray(Charsets.UTF_8).size } > 6 * 1024)
    }

    @Test fun small4kContextDropsAutoCoreFirstAndPreservesManualPinnedCoreAndRecentDialogue() {
        val friend = Friend("r", "晚星", "测试角色")
        val pinned = PromptReference(
            label = "核心记忆 manual@1",
            text = "用户叫阿星，最喜欢热拿铁。",
            mandatory = true,
            memoryId = "manual",
            related = false,
            priority = 3.0,
        )
        val autoBig1 = PromptReference(
            label = "核心记忆 auto1@1",
            text = "自动晋升核心内容".repeat(220),
            mandatory = false,
            memoryId = "auto1",
            related = false,
            priority = 2.0,
        )
        val autoBig2 = PromptReference(
            label = "核心记忆 auto2@1",
            text = "第二条自动核心内容".repeat(220),
            mandatory = false,
            memoryId = "auto2",
            related = false,
            priority = 2.0,
        )
        val recent = listOf(
            Message(1L, "r", "今晚好冷啊", true, 1_000L),
            Message(2L, "r", "要不要来杯热的？", false, 2_000L),
        )
        for (adaptive in listOf(false, true)) {
            val result = CompanionPrompt.build(
                friend = friend,
                prompts = RolePrompts(characterDefinition = "简短测试角色"),
                recent = recent,
                input = "帮我推荐喝什么",
                references = listOf(pinned, autoBig1, autoBig2),
                now = Instant.ofEpochMilli(3_000L),
                zone = ZoneId.of("UTC"),
                capacity = 4096,
                outputLimit = 512,
                adaptive = adaptive,
            )
            assertTrue("adaptive=$adaptive must not block on auto core, got $result", result is PromptBuild.Ready)
            val ready = result as PromptBuild.Ready
            assertTrue("manual pinned core must survive", ready.selectedReferences.any { it.memoryId == "manual" })
            assertTrue("auto core must be trimmed to fit 4K", ready.selectedReferences.none { it.memoryId == "auto2" })
            assertTrue(ready.request.messages.any { "今晚好冷啊" in it.content })
        }
    }

    @Test fun adaptiveAutoCoreDoesNotStealRelatedRecallSlotsOr4kCap() {
        val friend = Friend("r", "晚星", "测试角色")
        val autoCores = (1..16).map { i ->
            PromptReference(
                label = "核心记忆 auto$i@1",
                text = "偏好记录第${i}条：" + "安静看书散步喝茶写日记".repeat(15),
                mandatory = false,
                memoryId = "auto-$i",
                related = false,
                priority = 2.0,
            )
        }
        val autoCoreCost = autoCores.sumOf(AdaptiveContext::cost)
        assertTrue("expected 16 auto cores > 4000 and <= 5000 tokens, got $autoCoreCost", autoCoreCost in 4001..5000)

        val related = (1..5).map { i ->
            PromptReference(
                label = "关键词记忆 rel$i@1",
                text = "雨天热拿铁推荐偏好$i",
                mandatory = false,
                memoryId = "rel-$i",
                related = true,
                priority = 0.6,
            )
        }
        val recent = listOf(
            Message(1L, "r", "今天下雨了", true, 1_000L),
            Message(2L, "r", "记得带上伞", false, 2_000L),
        )
        val largeResult = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(characterDefinition = "简短测试角色"),
            recent = recent,
            input = "帮我推荐热拿铁",
            references = autoCores + related,
            now = Instant.ofEpochMilli(3_000L),
            zone = ZoneId.of("UTC"),
            capacity = 131_072,
            outputLimit = 4_096,
            adaptive = true,
        )
        assertTrue("128K adaptive must succeed, got $largeResult", largeResult is PromptBuild.Ready)
        val selectedIds = (largeResult as PromptBuild.Ready).selectedReferences.map { it.memoryId }.toSet()
        autoCores.forEach { assertTrue("auto core ${it.memoryId} must stay selected", it.memoryId in selectedIds) }
        related.forEach { assertTrue("related memory ${it.memoryId} must not be crowded out", it.memoryId in selectedIds) }

        val pinned = PromptReference(
            label = "核心记忆 manual@1",
            text = "用户叫阿星，最喜欢热拿铁。",
            mandatory = true,
            memoryId = "manual",
            related = false,
            priority = 3.0,
        )
        val smallResult = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(characterDefinition = "简短测试角色"),
            recent = recent,
            input = "帮我推荐热拿铁",
            references = listOf(pinned) + autoCores + related,
            now = Instant.ofEpochMilli(3_000L),
            zone = ZoneId.of("UTC"),
            capacity = 4_096,
            outputLimit = 512,
            adaptive = true,
        )
        assertTrue("4K adaptive must trim auto core without blocking, got $smallResult", smallResult is PromptBuild.Ready)
        val smallIds = (smallResult as PromptBuild.Ready).selectedReferences.map { it.memoryId }.toSet()
        assertTrue("manual pinned core must survive in 4K", "manual" in smallIds)
        assertTrue("4K must trim part of the 16 auto cores", autoCores.count { it.memoryId in smallIds } < autoCores.size)
    }
}
