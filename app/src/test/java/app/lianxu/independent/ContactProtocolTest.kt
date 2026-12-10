package app.lianxu.independent

import com.google.gson.Gson
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class ContactProtocolTest {
    @Test fun everyBoundaryIncludingCrlfYieldsOnlyDialogue(){
        val body="第一条。\n\n第二条 [链接](地址)"
        for(sep in listOf("\n","\r\n")){
            val wire=body+sep+"[[lx-followup:25]]"
            for(i in 0..wire.length){
                val tail=FollowupTail()
                val first=tail.append(wire.take(i))
                assertTrue(body.startsWith(first))
                assertEquals(body,first+tail.append(wire.drop(i))+tail.finish())
                assertEquals(25,tail.minutes)
            }
        }
    }
    @Test fun literalAndControlLinesSplitIntoSingleCharacters(){
        val tail=FollowupTail()
        val body="第一句。\n\n第二句。"
        val wire=body+"\r\n[[lx-followup:30]]\r\n"
        assertEquals(body,wire.map{tail.append(it.toString())}.joinToString("")+tail.finish())
        assertEquals(30,tail.minutes)
    }
    @Test fun whitespaceInTailWorksAcrossSingleCharacterChunks(){
        for(tag in listOf("[[lx-followup: 25]]","[[lx-followup:25]] ","[[lx-followup: 25 ]]  ")){
            val tail=FollowupTail()
            assertEquals("你好",("你好\n"+tag).map{tail.append(it.toString())}.joinToString("")+tail.finish())
            assertEquals(25,tail.minutes)
        }
    }
    @Test fun markdownAndOrdinaryBracketsRemainLiteral(){
        for(body in listOf("[链接](abc)","只说 [[甲]] 就好","\u0060\u0060\u0060\n[[lx-followup:25]]\n\u0060\u0060\u0060","还在等 [","~~~txt\n[[lx-followup:5]]\n~~~")){
            assertEquals(body to 0,FollowupTail.parse(body))
        }
    }
    @Test fun malformedDuplicateAndEmptyDoNotSchedule(){
        for(tag in listOf("[[lx-followup:4]]","[[lx-followup:181]]","[[lx-followup=25]]","[[lx-followup 25]]","[[lx-followup:x]]","[[lx-followup:25","[[lx-","[[lx-followup:25]]\n[[lx-followup:25]]")){
            assertEquals("你好" to 0,FollowupTail.parse("你好\n"+tag))
        }
        assertEquals("" to 0,FollowupTail.parse("[[lx-followup:25]]"))
        assertEquals("你好\n继续" to 0,FollowupTail.parse("你好\n[[lx-followup:25]]\n继续"))
    }
    @Test fun inlineTextAndTrailingDialogueSurviveEveryChunkBoundary(){
        val long="还有件事".repeat(40)
        for((wire,body) in listOf(
            "[lx-followup:30]" to "[lx-followup:30]",
            "早点睡 [[lx-followup:30]]" to "早点睡 [[lx-followup:30]]",
            "之前\n[[lx-followup:0]] 还有一件事" to "之前\n 还有一件事",
            "[[lx-followup:30]]"+" ".repeat(50)+long to " ".repeat(50)+long,
            "[[lx-followup:30" to "", "[[lx-followup:30]]" to ""
        )){
            for(i in 0..wire.length){
                val tail=FollowupTail()
                assertEquals(body,tail.append(wire.take(i))+tail.append(wire.drop(i))+tail.finish())
            }
            assertEquals(body to 0,FollowupTail.parse(wire))
        }
    }
    @Test fun toolSchemaIsIdenticalAcrossZonesAndOffersOnlyAppointmentActions(){
        val original=TimeZone.getDefault()
        try{
            fun schema(zone:String):String {TimeZone.setDefault(TimeZone.getTimeZone(zone));return Gson().toJson(AppointmentTool.definition)}
            val a=schema("Asia/Shanghai");assertEquals(a,schema("UTC"))
            for(key in listOf("set","list","update","cancel","memory_id","remind","say","daily"))assertTrue(key in a)
            assertFalse("evidence" in a);assertFalse("Asia/Shanghai" in a)
        }finally{TimeZone.setDefault(original)}
    }
    @Test fun dailyOccurrenceUsesLocalCivilDayAcrossDaylightSaving(){
        val zone=ZoneId.of("America/New_York")
        val at=Instant.parse("2026-03-07T14:00:00Z").toEpochMilli()
        assertEquals(Instant.parse("2026-03-08T13:00:00Z").toEpochMilli(),ContactSchedule.nextOccurrence(540,at,zone))
    }
    @Test fun followupInstructionCoversAllReplyModesAndLeavesChoiceToCharacter(){
        val instruction=FollowupTail.INSTRUCTION
        for(token in listOf("[[lx-followup:N]]","send_sticker","send_short_voice","followup_minutes","情绪、性格和两人语境","自动取消","空间","赌气","睡觉","标记会自动剥离，用户不可见")) {
            assertTrue("instruction should mention $token",token in instruction)
        }
    }
}
