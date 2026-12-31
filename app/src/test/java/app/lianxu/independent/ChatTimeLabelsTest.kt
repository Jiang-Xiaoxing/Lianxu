package app.lianxu.independent

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** 发送时间放独立参考区，原话与长间隔不丢失。 */
class ChatTimeLabelsTest {
    private val zone=ZoneId.of("Asia/Shanghai")
    private fun at(y:Int,mo:Int,d:Int,h:Int,mi:Int)=LocalDateTime.of(y,mo,d,h,mi).atZone(zone).toInstant()
    private val now=at(2026,11,11,9,0)

    @Test fun todayYesterdayAndOlderLabels(){
        assertEquals("[今天 08:05]",ChatTimeLabels.label(at(2026,11,11,8,5).toEpochMilli(),now,zone))
        assertEquals("[昨天 22:10]",ChatTimeLabels.label(at(2026,11,10,22,10).toEpochMilli(),now,zone))
        assertEquals("[11月8日 22:10]",ChatTimeLabels.label(at(2026,11,8,22,10).toEpochMilli(),now,zone))
        assertEquals("[2025年12月31日 23:59]",ChatTimeLabels.label(at(2025,12,31,23,59).toEpochMilli(),now,zone))
    }

    @Test fun gapOnlyOverHalfADay(){
        val base=at(2026,11,1,10,0).toEpochMilli();val h=3_600_000L
        assertNull(ChatTimeLabels.gap(base,base+12*h))
        assertEquals("（隔了 14 小时）",ChatTimeLabels.gap(base,base+14*h+5))
        assertEquals("（隔了 3 天）",ChatTimeLabels.gap(base,base+3*24*h+7*h))
    }

    @Test fun promptHistoryStaysRawAndSystemReferenceCarriesTime(){
        val friend=Friend("a","合成","合成设定")
        val recent=listOf(Message(1,"a","早",true,at(2026,11,8,22,10).toEpochMilli()),Message(2,"a","晚安",false,at(2026,11,8,22,11).toEpochMilli()),
            Message(3,"a","在吗",true,at(2026,11,11,8,5).toEpochMilli()),Message(4,"a","在",false,at(2026,11,11,8,6).toEpochMilli()))
        val ready=CompanionPrompt.build(friend,RolePrompts(),recent,"现在",now=now,zone=zone) as PromptBuild.Ready
        val history=ready.request.messages.filter{it.sourceMessageId.isNotBlank()}
        assertEquals(recent.map{it.text},history.map{it.content})
        val anchors=ready.request.messages.filter{it.role=="system"&&it.historyNote&&Regex("\\[\\d{4}年.*\\]").matches(it.content)}
        assertEquals(listOf("[2026年11月8日 星期日 22:10]","[2026年11月11日 星期三 08:05]"),anchors.map{it.content})
        assertTrue(ready.request.messages.none{it.content.startsWith("距离上一条消息")})
        assertTrue(history.all{it.sourcePrefix==0})
        assertEquals(recent.map{it.text},history.map{it.content.substring(it.sourcePrefix)})
        assertEquals("早",recent[0].text)
        val current=ready.request.messages.last{it.role=="user"}
        val clock=ready.request.messages[ready.request.messages.indexOf(current)-1]
        assertEquals("现在",current.content);assertEquals(0,current.sourcePrefix)
        assertTrue(clock.role=="system"&&clock.historyNote&&clock.turnContext&&clock.content.startsWith("[当前时间] 2026年11月11日 星期三 09:00"))
        assertFalse("第1条" in current.content)
    }
}
