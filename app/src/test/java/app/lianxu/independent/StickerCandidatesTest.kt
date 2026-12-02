package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class StickerCandidatesTest {
    private fun entry(i:Int,label:String)=StickerEntry("e$i","h$i",StickerInfo("image/png",10,10,1),label,"manual",1)
    @Test fun ranksMatchesAcrossFiveHundredWithoutOfferingTheLibrary() {
        val items=(1..512).map { entry(it,"画面编号$it") } + entry(513,"拥抱、安慰") + entry(514,"  ")
        val start=System.nanoTime()
        repeat(10) {
            val offer=StickerCandidates.select(items,"来个拥抱吧","",emptyList(),emptyList())!!
            assertEquals(listOf("h513"),offer.entries.values.map { it.hash })
        }
        println("512+2 张，10 次本机筛选耗时 ${(System.nanoTime()-start)/1_000_000} ms")
        val broad=StickerCandidates.select(items,"画面编号","",emptyList(),emptyList())!!
        assertEquals(8,broad.entries.size)
    }
    @Test fun explicitRequestBypassesTwoRoundsAndInvalidItemsAreSkipped() {
        val items=listOf(entry(1,"开心"),entry(2,"开心笑"))
        fun choose(input:String,history:List<String?>)=StickerCandidates.select(items,input,"",emptyList(),history){it.id!="e1"}
        assertNull(choose("开心",listOf(null,"h1")))
        assertNotNull(choose("开心",listOf(null,null,"h1")))
        assertEquals("e2",choose("发个表情包",listOf("h1"))!!.entries.getValue("S1").id)
        assertNull(choose("别发表情包",emptyList()))
        assertFalse(StickerCandidates.requested("她发了一个表情包，我觉得好笑"))
        for(request in listOf("再发个表情包吧","发个表情","给我发表情","用表情回我","发张开心的动图")) {
            assertNotNull(request,choose(request,listOf("h1")))
        }
        assertNull(choose("别发张动图",listOf("h1")))
        assertNull(choose("散步",emptyList()))
    }
}
