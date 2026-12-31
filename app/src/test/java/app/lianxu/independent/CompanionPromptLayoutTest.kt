package app.lianxu.independent

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** 动态资料区紧跟首条 system 在历史之前，绝对时间锚点留守历史原前，当前用户消息自带时间前缀。 */
class CompanionPromptLayoutTest {
    private val friend = Friend("a", "合成角色", "合成设定")
    private fun history() = listOf(
        Message(1, "a", "第一句", true, 0),
        Message(2, "a", "第一答", false, 1_000),
        Message(3, "a", "第二句", true, 3_601_000),
        Message(4, "a", "第二答", false, 3_602_000),
    )
    private fun ready(refs: List<PromptReference> = emptyList(), pending: List<String> = emptyList()) =
        CompanionPrompt.build(friend, RolePrompts(), history(), "当前问", refs, pending,
            now = Instant.EPOCH, zone = ZoneId.of("UTC"), adaptive = true) as PromptBuild.Ready

    @Test fun dynamicZoneSitsBeforeHistoryAndHistoryReachesUserWithoutGap() {
        val refs = listOf(PromptReference("记忆", "有效事实", true, "M1"))
        val m = ready(refs, listOf("待确认")).request.messages
        assertEquals("system", m[0].role)
        assertEquals(1, CompanionPrompt.dynamicInsertIndex(m))
        assertTrue(m[1].historyNote);assertEquals("[1970年1月1日 星期四 00:00]", m[1].content)
        assertEquals("第一句", m[2].content)
        val gap = m.single { it.content == "[1970年1月1日 星期四 01:00]" }
        assertTrue(gap.historyNote)
        assertEquals("第二句", m[m.indexOf(gap) + 1].content)
        val userIdx = m.indexOfLast { it.role == "user" }
        assertEquals("第二答", m[userIdx - 5].content)
        assertTrue(m[userIdx - 4].turnContext && m[userIdx - 4].content.contains("有效事实"))
        assertTrue(m[userIdx - 3].turnContext && m[userIdx - 3].content.contains("待确认"))
        assertTrue(m[userIdx - 2].tailSlot)
        assertTrue(m[userIdx - 1].role == "system" && m[userIdx - 1].historyNote && m[userIdx - 1].turnContext && m[userIdx - 1].content == "[当前时间] 1970年1月1日 星期四 00:00")
        assertEquals("当前问", m[userIdx].content);assertEquals(0, m[userIdx].sourcePrefix)
        assertEquals(1, m.count { it.turnContext && it.tailSlot })
    }

    @Test fun firstHistoryMessageAlwaysGetsAnAbsoluteAnchor() {
        val m = ready().request.messages
        val history = m.dropWhile { it.role != "user" || it.content.contains("当前问") }.drop(1)
        assertTrue(m.any { it.historyNote && it.content == "[1970年1月1日 星期四 00:00]" })
        assertEquals("第一句", m[m.indexOfFirst { it.historyNote } + 1].content)
        assertTrue(history.isNotEmpty())
    }

    @Test fun emptyRecallSitsRightAfterHeadWhenNothingRemembered() {
        val m = ready().request.messages
        assertFalse(m.any { CompanionPrompt.REMEMBERING_EMPTY in it.content })
        assertEquals("[1970年1月1日 星期四 00:00]", m[1].content)
        assertTrue(m[1].historyNote)
    }

    @Test fun trimmingOldestOrphanRebuildsHistoryAnchors(){
        val orphan="孤".repeat(4000)
        val history=listOf(
            Message(1,"a",orphan,false,0),
            Message(2,"a","保留下来的用户",true,3_600_000),
            Message(3,"a","保留下来的回复",false,3_600_001),
        )
        for(adaptive in listOf(false,true)){
            val built=CompanionPrompt.build(friend,RolePrompts(),history,"短消息",now=Instant.ofEpochMilli(3_700_000),zone=ZoneId.of("UTC"),
                capacity=4096,outputLimit=512,adaptive=adaptive,orphanAssistantIds=setOf(1L))
            assertTrue("adaptive=$adaptive result=$built",built is PromptBuild.Ready)
            built as PromptBuild.Ready
            assertFalse(built.request.messages.any{it.content==orphan})
            assertEquals(listOf("2","3"),built.request.messages.filter{it.sourceMessageId.isNotBlank()}.map{it.sourceMessageId})
            assertEquals(listOf("[1970年1月1日 星期四 01:00]"),
                built.request.messages.filter{it.historyNote&&Regex("\\[\\d{4}年.*\\]").matches(it.content)}.map{it.content})
        }
    }
    @Test fun currentMessageWithoutIdAndPureMediaKeepPrefixInvariant(){
        val now=Instant.parse("2027-01-02T03:04:00Z");val zone=ZoneId.of("UTC")
        val plain=CompanionPrompt.build(friend,RolePrompts(),emptyList(),"没有编号的原话",now=now,zone=zone,currentMessageId=null) as PromptBuild.Ready
        val user=plain.request.messages.last{it.role=="user"}
        assertEquals("",user.sourceMessageId);assertEquals("没有编号的原话",user.content);assertEquals(0,user.sourcePrefix)
        assertEquals("[当前时间] 2027年1月2日 星期六 03:04",plain.request.messages[plain.request.messages.indexOf(user)-1].content)
        val proof=MemoryEvidence(SourceRef("a",1,1),"user","没有编号的原话","没有编号的原话",now.toEpochMilli(),"UTC")
        assertTrue(ImmediateMemoryEvidence.visible(proof,plain.request.messages,true))
        assertFalse(ImmediateMemoryEvidence.visible(proof,plain.request.copy(messages=plain.request.messages.dropLast(1)).messages,true))
        val media=ChatImageRef("a",9,"/tmp/synthetic.png","image/png","synthetic-hash",64,64)
        val picture=CompanionPrompt.build(friend,RolePrompts(),emptyList(),"",inputImage=media,now=now,zone=zone,currentMessageId=null) as PromptBuild.Ready
        val visual=picture.request.messages.last{it.role=="user"}
        assertEquals("",visual.content);assertEquals(0,visual.sourcePrefix)
        assertTrue(picture.request.messages[picture.request.messages.indexOf(visual)-1].let{it.role=="system"&&it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")})
        assertEquals("",visual.sourceMessageId);assertEquals(listOf(media),visual.imageRefs)
        assertEquals(1,picture.request.messages.count{it.turnContext&&it.tailSlot})
        assertTrue(picture.request.messages.none{it.thinkingContext})
    }
    @Test fun insertionHelperSkipsOnlyTheHeadAdjacentDynamicZone() {
        val head = WireMessage("system", "人设")
        val dynamic = WireMessage("system", "动态")
        val user = WireMessage("user", "嗨")
        val note = WireMessage("system", "间隔", historyNote = true)
        val tail = WireMessage("system", "时间", turnContext = true)
        assertEquals(1, CompanionPrompt.dynamicInsertIndex(listOf(head, user)))
        assertEquals(2, CompanionPrompt.dynamicInsertIndex(listOf(head, dynamic, user)))
        assertEquals(1, CompanionPrompt.dynamicInsertIndex(listOf(head, note, user)))
        assertEquals(2, CompanionPrompt.dynamicInsertIndex(listOf(head, dynamic, note, user, tail)))
    }

    @Test fun forSendMergesDynamicZoneAndKeepsHistoryAndToolPairs() {
        val call = ChatToolCall("c1", "agent_history_search", "{}")
        val refs = listOf(PromptReference("记忆", "有效事实", true, "M1"))
        val base = ready(refs, listOf("待确认")).request
        val sent = CompanionPrompt.forSend(
            base.copy(messages = base.messages + WireMessage("assistant", "", listOf(call)) +
                WireMessage("tool", "结果", toolCallId = call.id, name = call.name)), emptyList()).messages
        val dyn = sent.single { it.turnContext && "有效事实" in it.content }
        val pending = sent.single { it.turnContext && "待确认" in it.content }
        assertEquals("system", dyn.role)
        assertEquals("system", pending.role)
        assertEquals(listOf("M1"), dyn.memoryIds)
        assertTrue(sent.indexOf(dyn) > sent.indexOfLast { it.sourceMessageId == "4" })
        assertTrue(sent.indexOf(pending) > sent.indexOf(dyn))
        assertEquals(listOf("第一句", "第一答", "第二句", "第二答"),
            sent.filter { it.sourceMessageId.isNotBlank() }.map { it.content })
        assertEquals("当前问", sent.last { it.role == "user" }.content.substring(sent.last { it.role == "user" }.sourcePrefix))
        val toolIdx = sent.indexOfFirst { it.role == "assistant" && it.toolCalls.isNotEmpty() }
        assertEquals("tool", sent[toolIdx + 1].role)
        assertEquals(call.id, sent[toolIdx + 1].toolCallId)
        assertEquals("tool", sent.last().role)
        assertEquals(1, sent.count { it.turnContext && it.tailSlot })
    }
}
