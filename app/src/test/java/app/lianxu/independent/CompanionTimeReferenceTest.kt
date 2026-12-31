package app.lianxu.independent

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CompanionTimeReferenceTest {
    private val friend=Friend("a","合成角色","纯虚构设定")
    private val now=Instant.parse("2026-11-14T10:00:00Z")
    private val zone=ZoneId.of("Asia/Shanghai")
    private fun ready(history:List<Message>,input:String="今天过得怎样？",adaptive:Boolean=false)=CompanionPrompt.build(friend,RolePrompts(),history,input,now=now,zone=zone,adaptive=adaptive,capacity=64000) as PromptBuild.Ready
    private fun userText(m:WireMessage)=m.content.substring(m.sourcePrefix)
    @Test fun fortyRoundsKeepEveryOriginalBodyRoleIdAndOrderInBothModes(){
        val history=(1..40).flatMap{n->listOf(Message(n*2L,"a","合成用户第$n 轮",true,now.minusSeconds((81-n*2)*60L).toEpochMilli()),Message(n*2L+1,"a","合成回复第$n 轮",false,now.minusSeconds((80-n*2)*60L).toEpochMilli()))}
        for(adaptive in listOf(false,true)){
            val result=ready(history,adaptive=adaptive);val sent=CompanionPrompt.forSend(result.request,emptyList())
            val wire=sent.messages.filter{it.sourceMessageId.isNotBlank()}
            assertEquals(80,wire.size);assertEquals(history.map{it.text},wire.map{it.content});assertEquals(history.map{it.id.toString()},wire.map{it.sourceMessageId})
            assertEquals(history.map{if(it.mine)"user"else"assistant"},wire.map{it.role});assertTrue(wire.all{it.sourcePrefix==0})
            val current=sent.messages.last{it.role=="user"}
            val clock=sent.messages[sent.messages.indexOf(current)-1]
            assertEquals("今天过得怎样？",userText(current));assertEquals(0,current.sourcePrefix)
            assertTrue(clock.role=="system"&&clock.historyNote&&clock.turnContext&&clock.content.startsWith("[当前时间] 2026年11月14日 星期六 18:00"))
            assertEquals(1,sent.messages.count{it.turnContext&&it.tailSlot})
            assertTrue(sent.messages.none{it.thinkingContext})
            val systems=sent.messages.filter{it.role=="system"}
            assertEquals(2,systems.count{!it.historyNote})
            assertTrue(systems.filter{it.historyNote&&!it.turnContext}.all{Regex("\\[\\d{4}年.*\\]").matches(it.content)})
            assertTrue(result.boundaryReached)
        }
    }
    @Test fun longGapsAndShortMidnightCrossingsSitBetweenVerbatimMessages(){
        val times=listOf("2026-11-13T15:55:00Z","2026-11-13T16:05:00Z","2026-11-13T16:06:00Z","2026-11-13T19:06:00Z")
        val history=times.mapIndexed{i,time->Message(i+1L,"a","原话$i",i%2==0,Instant.parse(time).toEpochMilli())}
        val rows=ready(history).request.messages.filter{it.sourceMessageId.isNotBlank() || it.historyNote}
        assertEquals(listOf("原话0","原话1","原话2","原话3"),rows.filter{it.sourceMessageId.isNotBlank()}.map{it.content})
        val anchors=rows.filter{it.historyNote&&!it.turnContext}
        assertEquals(3,anchors.size)
        assertTrue(anchors.all{it.role=="system"&&it.sourceMessageId.isEmpty()&&Regex("\\[\\d{4}年.*\\]").matches(it.content)})
        assertEquals(listOf("原话0","原话1","原话2","原话3"),rows.filterNot{it.historyNote}.map{it.content})
        val anchorIndices=rows.withIndex().filter{it.value.historyNote&&!it.value.turnContext}.map{it.index}
        assertEquals(listOf(0,2,5),anchorIndices)
    }
    @Test fun userRequestedBracketsAndAuthoredTimesAreNeverFiltered(){
        val history=listOf(Message(1,"a","[17:29] 请保留这段引用，明天下午三点见。",true,now.minusSeconds(120).toEpochMilli()),Message(2,"a","[17:29] [引用] 明天下午三点，我会把茶准备好。",false,now.minusSeconds(60).toEpochMilli()))
        val input="这一条请原样写出 [17:29]，不要删除方括号；再说周五下午三点。"
        val sent=CompanionPrompt.forSend(ready(history,input).request,emptyList())
        assertEquals(history.map{it.text},sent.messages.filter{it.sourceMessageId.isNotBlank()}.map{it.content})
        val user=sent.messages.last{it.role=="user"}
        assertEquals(input,userText(user));assertEquals(0,user.sourcePrefix)
        assertTrue(sent.messages[sent.messages.indexOf(user)-1].let{it.role=="system"&&it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")})
        assertEquals(1,sent.messages.count{it.turnContext&&it.tailSlot})
        assertEquals(1,sent.messages.sumOf{m->Regex.fromLiteral("[内心独白]").findAll(m.content).count()})
        assertFalse(sent.messages.first().content.contains("不要自行给正文加时间标签"))
        assertEquals("[17:29] [引用] 明天下午三点，我会把茶准备好。",history[1].text)
    }
    @Test fun futureClockWarningAndHistoricalTimeStaySeparateFromBody(){
        val history=listOf(Message(1,"a","原话里写着昨天晚上九点。",true,now.plusSeconds(60).toEpochMilli()))
        val sent=ready(history).request.messages;assertEquals(history.single().text,sent.single{it.sourceMessageId=="1"}.content)
        val user=sent.last{it.role=="user"};assertEquals("今天过得怎样？",user.content)
        val clock=sent[sent.indexOf(user)-1]
        assertFalse(clock.content.contains("距上条消息"));assertFalse(clock.content.contains("原话里写着"));assertFalse(clock.content.contains("第1条"))
        assertTrue(clock.historyNote&&clock.turnContext&&clock.content.startsWith("[当前时间] 2026年11月14日 星期六 18:00"))
        assertEquals(1,sent.count{it.turnContext&&it.tailSlot})
    }
    @Test fun toolContinuationKeepsOneReferenceAndRawHistory(){
        val history=listOf(Message(1,"a","在吗",true,now.minusSeconds(120).toEpochMilli()),Message(2,"a","在，刚泡好茶。",false,now.minusSeconds(60).toEpochMilli()))
        val first=CompanionPrompt.forSend(ready(history).request,emptyList());val header=first.messages.first()
        val call=ChatToolCall("synthetic-call","agent_history_search","{}")
        val continued=CompanionPrompt.forSend(first.copy(messages=first.messages+WireMessage("assistant","",toolCalls=listOf(call))+WireMessage("tool","纯虚构工具结果",toolCallId=call.id,name=call.name)),emptyList())
        assertEquals(first.messages.filter{it.sourceMessageId.isNotBlank()},continued.messages.filter{it.sourceMessageId.isNotBlank()})
        assertEquals(1,continued.messages.count{it.turnContext&&it.tailSlot})
        assertTrue(continued.messages.none{it.thinkingContext})
        assertEquals(header,continued.messages.first())
        assertEquals("纯虚构工具结果",continued.messages.single{it.role=="tool"}.content)
        assertEquals(continued.messages.indexOfFirst{it.role=="assistant"&&it.toolCalls.isNotEmpty()}+1,continued.messages.indexOfFirst{it.role=="tool"})
        assertEquals(first.messages.last{it.role=="user"},continued.messages.last{it.role=="user"})
        assertEquals(1,continued.messages.sumOf{m->Regex.fromLiteral("[内心独白]").findAll(m.content).count()})
        assertTrue(continued.messages.first().content.contains("[内心独白]"))
        assertFalse(header.content.contains(CompanionPrompt.DEFAULT_THINKING_BODY))
        val explicit=CompanionPrompt.build(friend,RolePrompts(),history,"继续聊",now=now,zone=zone) as PromptBuild.Ready
        assertTrue(explicit.request.messages.first().content.contains(CompanionPrompt.DEFAULT_THINKING_BODY.replace("{{user}}","旅人")))
    }
    @Test fun blankRowsRemainUnmodifiedWithoutInventingSpokenTextOrBreakingNumbering(){
        val history=listOf(Message(1,"a","早",true,now.minusSeconds(120).toEpochMilli()),Message(2,"a"," \n ",false,now.minusSeconds(90).toEpochMilli()),Message(3,"a","再聊一句",true,now.minusSeconds(60).toEpochMilli()))
        val sent=ready(history).request.messages;val wire=sent.filter{it.sourceMessageId.isNotBlank()}
        assertEquals(listOf("1","3"),wire.map{it.sourceMessageId});assertEquals(listOf("早","再聊一句"),wire.map{it.content});assertEquals(" \n ",history[1].text)
        val user=sent.last{it.role=="user"};assertEquals(0,user.sourcePrefix)
        val clock=sent.single{it.role=="system"&&it.historyNote&&it.turnContext}
        assertFalse(clock.content.contains("第2条"));assertFalse(clock.content.contains("第3条（"));assertTrue(clock.content.startsWith("[当前时间] "))
        assertTrue(sent.indexOf(clock)<sent.indexOf(sent.single{it.sourceMessageId=="1"}))
    }
    @Test fun adaptiveSummaryCanReleaseTheTimeRowsTogetherWithOldRounds(){
        fun build(history:List<Message>)=CompanionPrompt.build(friend,RolePrompts(),history,"继续聊",now=now,zone=zone,adaptive=true,capacity=4096,outputLimit=1024)
        assertTrue(build(emptyList()) is PromptBuild.Ready)
        val history=(1..300).flatMap{n->listOf(Message(n*2L,"a","甲",true,now.minusSeconds((601-n*2)*60L).toEpochMilli()),Message(n*2L+1,"a","乙",false,now.minusSeconds((600-n*2)*60L).toEpochMilli()))}
        assertEquals(ChatFailure.CONTEXT_NEEDS_MEMORY,(build(history) as PromptBuild.Blocked).reason)
    }
    @Test fun denseChatGetsHalfHourAnchorsWithoutRelativeGapWording(){
        val start=Instant.parse("2026-11-14T02:00:00Z") // Asia/Shanghai 10:00
        val history=(0..18).map{i->Message(i+1L,"a","密聊$i",true,start.plusSeconds((i*5*60L)).toEpochMilli())}
        val sent=CompanionPrompt.build(friend,RolePrompts(),history,"接着聊",now=start.plusSeconds(19*5*60L),zone=zone,capacity=128000) as PromptBuild.Ready
        val anchors=sent.request.messages.filter{it.historyNote&&Regex("\\[\\d{4}年.*\\]").matches(it.content)}.map{it.content}
        assertEquals(listOf(
            "[2026年11月14日 星期六 10:00]",
        ),anchors)
        assertTrue(sent.request.messages.none{it.content.startsWith("距离上一条消息")})
        assertEquals(history.map{it.text},sent.request.messages.filter{it.sourceMessageId.isNotBlank()}.map{it.content})
    }
    @Test fun longWindowKeepsAllVerbatimHistoryAndAnchors(){
        val history=(1..260).map{i->Message(i.toLong(),"a","原话$i",true,now.minusSeconds((300-i)*10L).toEpochMilli())}
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=now,zone=zone,capacity=256000,outputLimit=2048,recentLimit=40) as PromptBuild.Ready
        val wire=ready.request.messages.filter{it.sourceMessageId.isNotBlank()}
        assertEquals(260,wire.size)
        assertEquals(history.map{it.text},wire.map{it.content})
        assertEquals(history.map{it.id.toString()},wire.map{it.sourceMessageId})
        assertTrue(ready.request.messages.filter{it.historyNote&&!it.turnContext}.all{Regex("\\[\\d{4}年.*\\]").matches(it.content)})
        assertEquals(1,ready.request.messages.count{it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")})
        assertEquals(1,ready.request.messages.count{it.turnContext&&it.tailSlot})
        assertTrue(ready.request.messages.none{it.thinkingContext})
    }
    @Test fun explicitClockQuestionStillHasCurrentTimeAndNoUserSuffix(){
        val input="现在几点？请自然告诉我时分。";val sent=CompanionPrompt.forSend(ready(emptyList(),input).request,emptyList())
        val user=sent.messages.single{it.role=="user"}
        assertEquals(input,userText(user));assertEquals(0,user.sourcePrefix)
        val clock=sent.messages[sent.messages.indexOf(user)-1]
        assertTrue(clock.role=="system"&&clock.historyNote&&clock.turnContext)
        assertEquals("[当前时间] 2026年11月14日 星期六 18:00",clock.content)
        assertTrue(sent.messages.first().content.contains(CompanionPrompt.thinkingLanguage(friend.name,"旅人")))
        assertEquals(1,sent.messages.count{it.turnContext&&it.tailSlot})
        assertTrue(sent.messages.none{it.thinkingContext})
        assertEquals(1,sent.messages.sumOf{m->Regex.fromLiteral("[内心独白]").findAll(m.content).count()})
    }
}
