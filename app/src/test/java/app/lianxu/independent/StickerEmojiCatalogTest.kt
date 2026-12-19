package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

/** 扩充后的 Emoji 目录：8 个分类、单类无重复、全量去重 >= 400，常用 24 枚原样打头。 */
class StickerEmojiCatalogTest {
    private val curatedCommon=listOf(
        "😊","😂","🤭","😌","😴","🥺","😭","😳","🤔","😅","😉","🙂",
        "😋","🤗","😢","😍","😘","😄","😃","😆","🥰","😎","🙈","🙏"
    )

    @Test fun curatedCommonKeepsExact24Headliners(){
        assertEquals(curatedCommon,EmojiCuratedCommon)
        assertEquals(24,EmojiCuratedCommon.size)
        assertEquals("常用",EmojiCategories.first().first)
        assertEquals(EmojiCuratedCommon,EmojiCategories.first().second)
    }

    @Test fun eightCategoriesKeepStableOrderAndHaveNoDuplicatesInsideEachCategory(){
        assertEquals(listOf("常用","情绪","亲密","日常","手势","萌宠","美食","符号"),EmojiCategories.map{it.first})
        for((name,items) in EmojiCategories){
            assertTrue("$name must not be empty",items.isNotEmpty())
            assertEquals("$name contains duplicates",items.size,items.distinct().size)
            assertTrue("$name should be expanded",items.all{it.isNotBlank()&&it.none{c->c.isWhitespace()||c.isISOControl()}})
        }
    }

    @Test fun deduplicatedCatalogReachesAtLeastFourHundredEmoji(){
        val unique=EmojiCategories.flatMap{it.second}.toSet()
        assertTrue("total deduplicated emoji must be >= 400, was ${unique.size}",unique.size>=400)
        // Top five categories stay first; the three new daily categories follow in order.
        assertTrue(EmojiCategories[5].second.size>=60)
        assertTrue(EmojiCategories[6].second.size>=60)
        assertTrue(EmojiCategories[7].second.size>=60)
    }
}
