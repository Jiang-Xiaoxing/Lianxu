package app.lianxu.independent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V250Beta6UnitTest {
    private val wireTool = "lx_p_a1b2c3d4_add_note"
    private val wireTool2 = "lx_p_deadbeef_list_items"

    private fun skillAct(
        id: String = "s1",
        state: String = "success",
        title: String = if (state == "success") "已查阅技能" else "正在查阅技能",
        detail: String = "水彩分镜指南",
    ) = ChatToolActivity(
        id = id,
        attempt = 1,
        title = title,
        state = state,
        detail = detail,
        kind = ChatToolActivity.READ,
        tool = PluginHopDispatcher.READ_SKILL_TOOL,
    )

    private fun pluginAct(
        id: String = "p1",
        tool: String? = wireTool,
        state: String = "success",
        title: String = "已调用 · 共享便签本",
        detail: String = "新增 1 条",
    ) = ChatToolActivity(
        id = id,
        attempt = 1,
        title = title,
        state = state,
        detail = detail,
        kind = ChatToolActivity.READ,
        tool = tool,
    )

    @Test fun isPluginToolMatchesReadSkillAndWireRegexWithoutInstallTable() {
        assertTrue(skillAct().isPluginTool())
        assertTrue(pluginAct(tool = wireTool).isPluginTool())
        assertTrue(pluginAct(tool = "lx_p_00112233_a1").isPluginTool())
        assertFalse(pluginAct(tool = "lx_p_UPPER123_foo").isPluginTool())
        assertFalse(pluginAct(tool = "lx_p_1234567_foo").isPluginTool())
        assertFalse(pluginAct(tool = "lx_p_a1b2c3d4_1bad").isPluginTool())
        assertFalse(pluginAct(tool = "lx_p_a1b2c3d4_").isPluginTool())
        assertFalse(pluginAct(tool = "agent_memory_read").isPluginTool())
        assertFalse(pluginAct(tool = "agent_memory_update").isPluginTool())
        assertFalse(pluginAct(tool = ResearchRuntime.TOOL).isPluginTool())
        assertFalse(pluginAct(tool = null).isPluginTool())
    }

    @Test fun topSlotEligibleAndBelowReplyHonorPluginLifecycle() {
        assertTrue(skillAct(state = "running").topSlotEligible())
        assertTrue(skillAct(state = "staged").topSlotEligible())
        assertTrue(pluginAct(state = "running").topSlotEligible())
        assertTrue(pluginAct(state = "success").topSlotEligible())
        assertTrue(pluginAct(state = "failed").topSlotEligible())
        assertTrue(pluginAct(state = "unknown").topSlotEligible())
        assertFalse(pluginAct(state = ChatToolActivity.SUPERSEDED).topSlotEligible())

        assertFalse(skillAct(state = "running").belowReply())
        assertFalse(skillAct(state = "staged").belowReply())
        assertFalse(pluginAct(state = ChatToolActivity.SUPERSEDED).belowReply())
        assertTrue(skillAct(state = "success").belowReply())
        assertTrue(skillAct(state = "failed").belowReply())
        assertTrue(skillAct(state = "unknown").belowReply())
        assertTrue(pluginAct(state = ChatToolActivity.STOPPED).belowReply())
        assertTrue(pluginAct(state = ChatToolActivity.SKIPPED).belowReply())
    }

    @Test fun replyReceiptSummarizesSingleMultipleMixedFailedAndUnknownPlugins() {
        val singleSkill = ReplyReceipt(emptyList(), emptyList(), emptyList(), emptyList(), plugins = listOf(skillAct()))
        assertTrue(singleSkill.hasPlugins)
        assertTrue(singleSkill.hasDetails)
        assertFalse(singleSkill.isEmpty)
        assertEquals("已查阅技能", singleSkill.summary)

        val multiOk = ReplyReceipt(
            emptyList(), emptyList(), emptyList(), emptyList(),
            plugins = listOf(skillAct(), pluginAct(tool = wireTool2)),
        )
        assertEquals("已使用 2 项扩展", multiOk.summary)

        val multiFailed = ReplyReceipt(
            emptyList(), emptyList(), emptyList(), emptyList(),
            plugins = listOf(skillAct(), pluginAct(state = "failed", title = "调用失败 · 共享便签本")),
        )
        assertEquals("扩展记录", multiFailed.summary)

        val multiUnknown = ReplyReceipt(
            emptyList(), emptyList(), emptyList(), emptyList(),
            plugins = listOf(skillAct(), pluginAct(state = "unknown", title = "调用插件")),
        )
        assertEquals("扩展记录", multiUnknown.summary)

        val read = ChatToolActivity(
            "r1", 1, "想起来了", "success",
            kind = ChatToolActivity.READ,
            tool = "agent_memory_read",
            recallRefs = listOf(RecallContentRef("memory", "m1", 1, "full", "d1", 0, 1)),
        )
        val mixed = ReplyReceipt(
            recalls = listOf(read),
            writes = emptyList(),
            batches = emptyList(),
            sources = emptyList(),
            plugins = listOf(skillAct()),
        )
        assertEquals("回忆 · 扩展（2）", mixed.summary)

        val mixedUnknown = ReplyReceipt(
            recalls = listOf(read),
            writes = emptyList(),
            batches = emptyList(),
            sources = emptyList(),
            plugins = listOf(pluginAct(state = "unknown")),
        )
        assertEquals("回忆 · 扩展", mixedUnknown.summary)
    }

    @Test fun visibleInMemoryUiHidesOnlyLegacyInvalidRetractedGhosts() {
        val base = StoredMemory("m1", "r", MemoryCategory.STATE_FACT, "内容", about = MemoryAbout.USER)
        assertTrue(base.copy(valid = true, life = MemoryLife.ACTIVE).visibleInMemoryUi())
        assertTrue(base.copy(valid = true, life = MemoryLife.RETRACTED).visibleInMemoryUi())
        assertTrue(base.copy(valid = false, life = MemoryLife.ACTIVE).visibleInMemoryUi())
        assertTrue(base.copy(valid = false, life = MemoryLife.COMPLETED).visibleInMemoryUi())
        assertTrue(base.copy(valid = false, life = MemoryLife.CANCELLED).visibleInMemoryUi())
        assertFalse(base.copy(valid = false, life = MemoryLife.RETRACTED).visibleInMemoryUi())
    }
}
