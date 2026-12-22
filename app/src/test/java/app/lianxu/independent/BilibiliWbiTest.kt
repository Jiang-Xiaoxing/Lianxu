package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class BilibiliWbiTest {
    private val img = "7cd084941338484aae1ad9425b84077c"
    private val sub = "4932caff0ff746eab6f01bf08b70ac45"

    @Test fun mixinKeyMatchesKnownFixedVector() {
        assertEquals("ea1db124af3c7062474693fa704f4ff8", BilibiliWbi.mixinKey(img, sub))
        assertEquals("7cd084941338484aae1ad9425b84077c", BilibiliWbi.extractKey("https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png"))
    }

    @Test fun signSortsParamsAppendsWtsAndMatchesFixedWrid() {
        val signed = BilibiliWbi.sign(
            mapOf("foo" to "114", "bar" to "514", "zab" to "1919810", "wts" to "1", "w_rid" to "stale"),
            img, sub, 1702204169L,
        )
        assertEquals(listOf("bar", "foo", "wts", "zab", "w_rid"), signed.keys.toList())
        assertEquals("1702204169", signed["wts"])
        assertEquals("8f6f2b5b3d485fe1886cec6a0be8c5d4", signed["w_rid"])
        assertEquals(
            "bar=514&foo=114&wts=1702204169&zab=1919810&w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4",
            BilibiliWbi.signQuery(mapOf("foo" to "114", "bar" to "514", "zab" to "1919810"), img, sub, 1702204169L),
        )
    }

    @Test fun signFiltersForbiddenCharactersAndPercentEncodesUtf8() {
        val signed = BilibiliWbi.sign(
            mapOf("a" to "a!'()*b", "space" to "a b", "z" to "a/b"),
            img, sub, 1702204170L,
        )
        assertEquals("ab", signed["a"])
        assertEquals("1702204170", signed["wts"])
        assertEquals("6e5ae5e8a42653f67c3aee80c88ff4ad", signed["w_rid"])
        assertFalse(signed["w_rid"]!!.contains("!"))
    }

    @Test fun cacheIsPerStoreAndPerCalendarDay() {
        BilibiliWbiCache.clear()
        val day1 = BilibiliWbiCache.day(1_700_000_000_000L)
        val day2 = day1 + 1
        BilibiliWbiCache.put("store-a", img, sub, day1)
        assertEquals(img to sub, BilibiliWbiCache.get("store-a", day1))
        assertNull("store isolation", BilibiliWbiCache.get("store-b", day1))
        assertNull("day rollover invalidates", BilibiliWbiCache.get("store-a", day2))
        BilibiliWbiCache.put("store-b", "a".repeat(32), "b".repeat(32), day1)
        assertEquals("a".repeat(32) to "b".repeat(32), BilibiliWbiCache.get("store-b", day1))
        assertEquals(img to sub, BilibiliWbiCache.get("store-a", day1))
        BilibiliWbiCache.clear("store-a")
        assertNull(BilibiliWbiCache.get("store-a", day1))
        assertNotNull(BilibiliWbiCache.get("store-b", day1))
        BilibiliWbiCache.clear()
    }
}
