package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class BilibiliAuthFlowTest {
    private data class Hit(val method: String, val url: String, val cookie: String?)

    private val server = MockWebServer()
    private val hits = CopyOnWriteArrayList<Hit>()
    private lateinit var adapter: BilibiliAdapter
    private val id = "BV1KNNSeHEwb"
    private val page = "https://www.bilibili.com/video/$id/"
    private val imgKey = "7cd084941338484aae1ad9425b84077c"
    private val subKey = "4932caff0ff746eab6f01bf08b70ac45"
    private val secret = "SESS_SECRET_0123456789abcdef"

    @Before fun setUp() {
        BilibiliWbiCache.clear()
        server.start()
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            hits += Hit(request.method, request.url.toString(), request.header("Cookie"))
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
        adapter = BilibiliAdapter(PublicWebTransport(client))
    }

    @After fun close() {
        server.shutdown()
        BilibiliWbiCache.clear()
    }

    private fun response(body: String) = MockResponse().setBody(body)

    private fun entry(cid: Long = 123456L) = JSONObject().put("bvid", id).put("title", "一棵树的年轮")
        .put("desc", "公开简介讲年轮。").put("cid", cid)
        .put("owner", JSONObject().put("name", "植物观察员")).put("duration", 95)
        .put("pubdate", 1700000000).put("tname", "自然")
        .put("stat", JSONObject().put("view", 1200).put("reply", 5).put("like", 30).put("danmaku", 8).put("coin", 7).put("favorite", 6))

    private fun html(cid: Long = 123456L, vararg tracks: JSONObject): String {
        val video = entry(cid).put("pages", JSONArray().put(JSONObject().put("cid", cid)))
            .put("subtitle", JSONObject().put("list", JSONArray(tracks.toList())))
        return "<html><head><meta property='video:tag' content='树木'></head><body><script>window.__INITIAL_STATE__=" +
            JSONObject().put("videoData", video) + ";</script></body></html>"
    }

    private fun navJson(name: String = "小号测试") = JSONObject().put("code", 0).put(
        "data",
        JSONObject().put("isLogin", 1).put("uname", name).put(
            "wbi_img",
            JSONObject().put("img_url", "https://i0.hdslb.com/bfs/wbi/$imgKey.png")
                .put("sub_url", "https://i0.hdslb.com/bfs/wbi/$subKey.png"),
        ),
    ).toString()

    private fun track(lan: String, url: String, doc: String = "") =
        JSONObject().put("lan", lan).put("lan_doc", doc).put("subtitle_url", url)

    private fun wbiJson(vararg tracks: JSONObject) = JSONObject().put("code", 0).put(
        "data",
        JSONObject().put("subtitle", JSONObject().put("subtitles", JSONArray(tracks.toList()))),
    ).toString()

    private fun auth(store: String = "store-${System.nanoTime()}", onExpire: () -> Boolean = { true }) =
        BilibiliAuthContext(storeKey = store, sessdata = secret, state = "active", authGen = "gen-1", expire = { onExpire() })

    @Test fun loggedInWbiReadsCaptionAndOnlyExactApiPathsCarrySessdata() = runBlocking {
        val store = "store-a"
        server.enqueue(response(html()))
        server.enqueue(response(navJson()))
        server.enqueue(response(wbiJson(track("zh-CN", "https://i0.hdslb.com/bfs/subtitle/manual.json", "中文（简体）"))))
        server.enqueue(response("""{"body":[{"content":"第一句讲年轮。"},{"content":"第二句讲生长。"}]}"""))
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store)).single()
        assertEquals("已读视频字幕", row.layer)
        assertTrue(row.excerpt.startsWith("已读视频字幕："))
        assertTrue(row.excerpt.contains("第二句讲生长"))
        assertTrue(row.excerpt.contains("UP 主 植物观察员"))
        assertTrue(row.excerpt.contains("未观看视频画面"))
        assertEquals(4, hits.size)
        assertEquals(listOf(page, "https://api.bilibili.com/x/web-interface/nav", "https://api.bilibili.com/x/player/wbi/v2", "https://i0.hdslb.com/bfs/subtitle/manual.json"),
            hits.map { it.url.substringBefore('?') })
        assertTrue(hits.all { it.method == "GET" })
        assertNull("video page anonymous", hits[0].cookie)
        assertEquals("SESSDATA=$secret", hits[1].cookie)
        assertEquals("SESSDATA=$secret", hits[2].cookie)
        assertNull("subtitle CDN anonymous", hits[3].cookie)
        val wbiUrl = hits[2].url.toHttpUrl()
        assertEquals("api.bilibili.com", wbiUrl.host)
        assertEquals(443, wbiUrl.port)
        assertEquals("/x/player/wbi/v2", wbiUrl.encodedPath)
        assertEquals(id, wbiUrl.queryParameter("bvid"))
        assertEquals("123456", wbiUrl.queryParameter("cid"))
        val wts = wbiUrl.queryParameter("wts")!!
        val expected = BilibiliWbi.signQuery(mapOf("bvid" to id, "cid" to "123456"), imgKey, subKey, wts.toLong())
        assertEquals(expected, wbiUrl.encodedQuery)
        assertTrue(wbiUrl.encodedQuery!!.contains("w_rid="))
    }

    @Test fun trackPriorityPrefersChineseManualThenAiZhThenEnglish() = runBlocking {
        // Manual Chinese wins over AI Chinese and English even when listed last.
        val store1 = "store-priority-1"
        server.enqueue(response(html()))
        server.enqueue(response(navJson()))
        server.enqueue(response(wbiJson(
            track("en", "https://i0.hdslb.com/bfs/subtitle/en.json"),
            track("ai-zh", "https://aisubtitle.hdslb.com/bfs/ai_subtitle/ai.json"),
            track("zh-Hans", "https://i0.hdslb.com/bfs/subtitle/zh.json"),
        )))
        server.enqueue(response("""{"body":[{"content":"人工中文字幕"}]}"""))
        val row1 = adapter.query("bilibili_get_video_subtitles", id, auth(store1)).single()
        assertEquals("已读视频字幕", row1.layer)
        assertTrue(row1.excerpt.contains("人工中文字幕"))
        assertTrue(hits.last().url.endsWith("/bfs/subtitle/zh.json"))

        // AI Chinese wins over English, and is marked as Bilibili AI subtitles.
        BilibiliWbiCache.put(store1, imgKey, subKey)
        server.enqueue(response(html()))
        server.enqueue(response(wbiJson(
            track("en", "https://i0.hdslb.com/bfs/subtitle/en.json"),
            track("ai-zh", "https://aisubtitle.hdslb.com/bfs/ai_subtitle/ai.json"),
        )))
        server.enqueue(response("""{"body":[{"content":"AI中文字幕"}]}"""))
        val row2 = adapter.query("bilibili_get_video_subtitles", id, auth(store1)).single()
        assertEquals("已读 B 站 AI 字幕", row2.layer)
        assertTrue(row2.excerpt.startsWith("已读 B 站 AI 字幕："))
        assertTrue(row2.excerpt.contains("AI中文字幕"))
        assertTrue(hits.last().url.endsWith("/bfs/ai_subtitle/ai.json"))

        // English is the fallback among non-empty tracks.
        server.enqueue(response(html()))
        server.enqueue(response(wbiJson(track("en", "https://i0.hdslb.com/bfs/subtitle/en.json"))))
        server.enqueue(response("""{"body":[{"content":"English caption"}]}"""))
        val row3 = adapter.query("bilibili_get_video_subtitles", id, auth(store1)).single()
        assertEquals("已读视频字幕", row3.layer)
        assertTrue(row3.excerpt.contains("English caption"))
    }

    @Test fun expired101CallsAtomicExpireOnceAndStillReturnsTitleAndIntro() = runBlocking {
        val store = "store-expired"
        BilibiliWbiCache.put(store, imgKey, subKey)
        server.enqueue(response(html()))
        server.enqueue(response("""{"code":-101,"message":"账号未登录"}"""))
        var expired = 0
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store) { expired++; true }).single()
        assertEquals(1, expired)
        assertEquals("仅标题与简介（本次未读到字幕）", row.layer)
        assertTrue(row.excerpt.contains("B 站小号登录已过期"))
        assertTrue(row.excerpt.contains("工具包 → 哔哩哔哩重新扫码登录"))
        assertTrue(row.excerpt.contains("公开简介讲年轮"))
        assertTrue(row.excerpt.contains("UP 主 植物观察员"))
        assertEquals(2, hits.size)
        assertEquals(page, hits[0].url)
        assertTrue(hits[1].url.startsWith("https://api.bilibili.com/x/player/wbi/v2?"))
    }

    @Test fun risk352WithFreshKeysStopsFurtherAuthRequestsAndKeepsIntro() = runBlocking {
        val store = "store-risk"
        server.enqueue(response(html()))
        server.enqueue(response(navJson()))
        server.enqueue(response("""{"code":-352,"message":"风控校验失败"}"""))
        var expired = 0
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store) { expired++; true }).single()
        assertEquals(0, expired)
        assertEquals("仅标题与简介（本次未读到字幕）", row.layer)
        assertTrue(row.excerpt.contains("风控"))
        assertTrue(row.excerpt.contains("本次仅读到标题与简介"))
        assertTrue(row.excerpt.contains("公开简介讲年轮"))
        assertEquals("no further auth request after risk", 3, hits.size)
        assertEquals("https://api.bilibili.com/x/web-interface/nav", hits[1].url)
        assertTrue(hits[2].url.startsWith("https://api.bilibili.com/x/player/wbi/v2?"))
    }

    @Test fun risk412WithCachedKeysStopsImmediately() = runBlocking {
        val store = "store-risk-412"
        BilibiliWbiCache.put(store, imgKey, subKey)
        server.enqueue(response(html()))
        server.enqueue(response("""{"code":-412,"message":"request blocked"}"""))
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store)).single()
        assertTrue(row.excerpt.contains("风控"))
        assertTrue(row.excerpt.contains("公开简介讲年轮"))
        assertEquals(2, hits.size)
    }

    @Test fun signatureRejected403RefreshesKeysAndSignatureOnlyOnce() = runBlocking {
        val store = "store-refresh"
        val oldImg = "a".repeat(32)
        val oldSub = "b".repeat(32)
        BilibiliWbiCache.put(store, oldImg, oldSub)
        server.enqueue(response(html()))
        server.enqueue(response("""{"code":-403,"message":"signature invalid"}"""))
        server.enqueue(response(navJson()))
        server.enqueue(response(wbiJson(track("zh-CN", "https://i0.hdslb.com/bfs/subtitle/refresh.json"))))
        server.enqueue(response("""{"body":[{"content":"刷新后读到字幕"}]}"""))
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store)).single()
        assertEquals("已读视频字幕", row.layer)
        assertTrue(row.excerpt.contains("刷新后读到字幕"))
        assertEquals(5, hits.size)
        assertTrue(hits[1].url.startsWith("https://api.bilibili.com/x/player/wbi/v2?"))
        assertEquals("https://api.bilibili.com/x/web-interface/nav", hits[2].url)
        val refreshedUrl = hits[3].url.toHttpUrl()
        val wts = refreshedUrl.queryParameter("wts")!!
        assertEquals(
            BilibiliWbi.signQuery(mapOf("bvid" to id, "cid" to "123456"), imgKey, subKey, wts.toLong()),
            refreshedUrl.encodedQuery,
        )
        assertEquals(imgKey to subKey, BilibiliWbiCache.get(store))
        assertTrue(hits.last().url.endsWith("/bfs/subtitle/refresh.json"))
    }

    @Test fun authRedirectIsRejectedWithoutFollowingOrLeakingCookie() = runBlocking {
        val store = "store-redirect"
        BilibiliWbiCache.put(store, imgKey, subKey)
        server.enqueue(response(html()))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/steal"))
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store)).single()
        assertTrue(row.excerpt.startsWith("仅标题与简介（本次未读到字幕）"))
        assertEquals("redirect target must never be requested", 2, hits.size)
        assertTrue(hits.none { it.url.contains("evil.example") })
        assertNull("CDN/page never cookies", hits[0].cookie)
        assertEquals("SESSDATA=$secret", hits[1].cookie)
    }

    @Test fun shareTextExtractsUniqueB23LinkOrStandaloneBvAndRejectsConflicts() = runBlocking {
        // 1) Share text with one b23.tv link.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", page))
        server.enqueue(response(html()))
        val r1 = adapter.query("bilibili_get_video_info", "【一棵树的年轮】 https://b23.tv/abc1234").single()
        assertEquals(page, r1.url)
        assertEquals(listOf("https://b23.tv/abc1234", page), hits.map { it.url })
        assertTrue(hits.all { it.cookie == null })

        // 2) Standalone BV inside text with no link.
        hits.clear()
        server.enqueue(response(html()))
        val r2 = adapter.query("bilibili_get_video_info", "分享一个视频 $id 很好看").single()
        assertEquals(page, r2.url)
        assertEquals(listOf(page), hits.map { it.url })

        // 3) Unique Bilibili video link surrounded by text and duplicate same BV.
        hits.clear()
        server.enqueue(response(html()))
        val r3 = adapter.query("bilibili_get_video_info", "看这个 https://www.bilibili.com/video/$id/?from=share $id").single()
        assertEquals(page, r3.url)
        assertEquals(listOf(page), hits.map { it.url })

        // 4) Conflicting BVs, conflicting link/BV, external URL and p=2 are rejected before network.
        hits.clear()
        val invalid = listOf(
            "两个视频 BV1KNNSeHEwb BV1xx411c7mD",
            "看 https://www.bilibili.com/video/BV1KNNSeHEwb 和 BV1xx411c7mD",
            "看 https://www.bilibili.com/video/$id 和 https://example.com/x",
            "看 https://example.com/x 和 $id",
            "看 https://www.bilibili.com/video/$id/?p=2",
            "没有链接也没有编号的普通文字",
        )
        for (text in invalid) {
            assertThrows(IOException::class.java) { runBlocking { adapter.query("bilibili_get_video_info", text) } }
        }
        assertEquals("ambiguous/invalid share text must not hit network", 0, hits.size)

        // 5) b23 short link redirecting off Bilibili is rejected without following external.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/video/$id"))
        assertThrows(IOException::class.java) {
            runBlocking { adapter.query("bilibili_get_video_info", "分享 https://b23.tv/short1") }
        }
        assertEquals(listOf("https://b23.tv/short1"), hits.map { it.url })
    }

    @Test fun anonymousCaptionRiskCodesStopBeforeAnyAuthenticatedWbiCall() = runBlocking {
        val track = track("zh-CN", "https://i0.hdslb.com/bfs/subtitle/risk.json")
        val bodies = listOf(
            MockResponse().setResponseCode(412).setBody("blocked"),
            MockResponse().setResponseCode(429).setBody("limited"),
            MockResponse().setBody("""{"code":-352,"message":"risk"}"""),
            MockResponse().setBody("""{"code":-412}"""),
        )
        for ((index, risk) in bodies.withIndex()) {
            hits.clear()
            BilibiliWbiCache.clear()
            server.enqueue(response(html(123456L, track)))
            server.enqueue(risk)
            var expired = 0
            val row = adapter.query("bilibili_get_video_subtitles", id, auth("store-caption-risk-$index") { expired++; true }).single()
            assertEquals("risk caption must degrade to title/intro", "仅标题与简介（本次未读到字幕）", row.layer)
            assertTrue(row.excerpt.contains("风控"))
            assertTrue(row.excerpt.contains("公开简介讲年轮"))
            assertEquals("must not continue to nav/wbi after anonymous caption risk", 2, hits.size)
            assertEquals(page, hits[0].url.substringBefore('?'))
            assertNull("anonymous page has no cookie", hits[0].cookie)
            assertNull("subtitle CDN has no cookie", hits[1].cookie)
            assertTrue(hits.none { it.url.startsWith("https://api.bilibili.com") })
            assertEquals(0, expired)
        }
    }

    @Test fun wbiEmptyMessage352WithPreheatedCacheIsRiskAndDoesNotRefreshNav() = runBlocking {
        val store = "store-wbi-352-empty"
        BilibiliWbiCache.put(store, imgKey, subKey)
        server.enqueue(response(html()))
        server.enqueue(response("""{"code":-352,"message":""}"""))
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store)).single()
        assertEquals("仅标题与简介（本次未读到字幕）", row.layer)
        assertTrue(row.excerpt.contains("风控"))
        assertTrue(row.excerpt.contains("公开简介讲年轮"))
        assertEquals("no nav refresh retry on empty -352 risk", 2, hits.size)
        assertTrue(hits[1].url.startsWith("https://api.bilibili.com/x/player/wbi/v2?"))
    }

    @Test fun wbiExplicitSignature352RefreshesOnceOnlyWhenCacheWasNotFreshThisRound() = runBlocking {
        val store = "store-wbi-352-sign"
        val oldImg = "a".repeat(32)
        val oldSub = "b".repeat(32)
        BilibiliWbiCache.put(store, oldImg, oldSub)
        server.enqueue(response(html()))
        server.enqueue(response("""{"code":-352,"message":"签名校验失败"}"""))
        server.enqueue(response(navJson()))
        server.enqueue(response(wbiJson(track("zh-CN", "https://i0.hdslb.com/bfs/subtitle/signature-ok.json"))))
        server.enqueue(response("""{"body":[{"content":"签名刷新后读到字幕"}]}"""))
        val row = adapter.query("bilibili_get_video_subtitles", id, auth(store)).single()
        assertEquals("已读视频字幕", row.layer)
        assertTrue(row.excerpt.contains("签名刷新后读到字幕"))
        assertEquals(5, hits.size)
        assertEquals("https://api.bilibili.com/x/web-interface/nav", hits[2].url)
        assertTrue(hits[4].url.endsWith("/bfs/subtitle/signature-ok.json"))
    }

    @Test fun httpSubtitleCdnIsUpgradedToHttpsAndFetchedAnonymously() = runBlocking {
        val src = track("zh-CN", "http://i0.hdslb.com/bfs/subtitle/upgrade.json")
        server.enqueue(response(html(123456L, src)))
        server.enqueue(response("""{"body":[{"content":"升级后的字幕"}]}"""))
        val row = adapter.query("bilibili_get_video_subtitles", id).single()
        assertEquals("已读公开字幕", row.layer)
        assertTrue(row.excerpt.contains("升级后的字幕"))
        assertEquals(listOf(page, "https://i0.hdslb.com/bfs/subtitle/upgrade.json"), hits.map { it.url })
        assertTrue(hits.all { it.cookie == null })
    }

    @Test fun publicRequestsRemainFullyAnonymous() = runBlocking {
        server.enqueue(response(html()))
        adapter.query("bilibili_get_video_info", id)
        assertTrue(hits.isNotEmpty())
        assertTrue(hits.all { it.cookie == null })
        assertTrue(hits.all { !it.url.contains("SESSDATA") })
    }
}
