package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class StickerCandidatesTest {
    private fun entry(i:Int,label:String)=StickerEntry("e$i","h$i",StickerInfo("image/png",10,10,1),label,"manual",1)

    @Test fun allEligibleEntriesKeepLibraryOrderWithoutALimit() {
        val items=(1..512).map { entry(it,"编号$it") }+listOf(entry(513,"抱着"),entry(514,"贴"),entry(515,"  "))
        val offer=requireNotNull(StickerCandidates.select(items){it.id!="e1"})
        val expectedLabels=(2..512).map{"编号$it"}+listOf("抱着","贴")
        assertEquals(expectedLabels,offer.labels)
        assertEquals(expectedLabels,offer.entries.keys.toList())
        assertEquals(items.drop(1).dropLast(1),offer.entries.values.toList())
        assertEquals("抱着",offer.entries.getValue("抱着").label)
        assertEquals("贴",offer.entries.getValue("贴").label)
    }

    @Test fun noLabelledOriginalMeansNoOffer() {
        assertNull(StickerCandidates.select(emptyList()))
        assertNull(StickerCandidates.select(listOf(entry(1," "),entry(2,"贴"))){it.id!="e2"})
    }

    @Test fun deduplicatesByNormalizedDisplayLabelWithoutNumberingAndExcludesLoserFullLabel() {
        val prefix64="图".repeat(64)
        val first=entry(1,"  抱抱\u2028呀  ")
        val dupCase=entry(2,"抱抱 呀")
        val winnerLong=entry(3,prefix64+"甲尾巴")
        val loserLong=entry(4,prefix64+"乙尾巴")
        val offer=requireNotNull(StickerCandidates.select(listOf(first,dupCase,winnerLong,loserLong)))
        assertEquals(listOf("抱抱 呀",prefix64),offer.labels)
        assertTrue(offer.labels.none{"(2)" in it || "#2" in it})
        assertEquals(first,offer.resolveLabel("抱抱 呀"))
        assertEquals(first,offer.resolveLabel("  抱抱\u0085呀 "))
        assertEquals(winnerLong,offer.resolveLabel(prefix64))
        assertEquals(winnerLong,offer.resolveLabel(prefix64+"甲尾巴"))
        // Loser full label and any unknown wrong-tail sharing the first 64 code points must be rejected.
        assertNull(offer.resolveLabel(prefix64+"乙尾巴"))
        assertNull(offer.resolveLabel(prefix64+"别的尾巴"))
    }

    @Test fun emojiLabelsTruncateSafelyBy64CodePointsWithoutLoneSurrogates() {
        val raw="a".repeat(63)+"😄"+"尾"
        val display=StickerCandidates.displayLabel(raw)
        assertEquals(64,display.codePointCount(0,display.length))
        assertEquals("a".repeat(63)+"😄",display)
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(display))
        val offer=requireNotNull(StickerCandidates.select(listOf(entry(1,raw))))
        assertEquals(listOf(display),offer.labels)
        assertEquals(entry(1,raw),offer.resolveLabel(display))
        assertEquals(entry(1,raw),offer.resolveLabel(raw))
        assertNull(offer.resolveLabel("a".repeat(63)+"😄"+"错"))
    }
}
