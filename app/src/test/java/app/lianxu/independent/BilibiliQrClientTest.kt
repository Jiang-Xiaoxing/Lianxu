package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class BilibiliQrClientTest {
    private data class Hit(val url: String, val cookie: String?)

    private val server = MockWebServer()
    private val hits = CopyOnWriteArrayList<Hit>()
    private lateinit var client: BilibiliQrClient
    private val qrKey = "qrkey_secret_0123456789"
    private val qrUrl = "https://account.bilibili.com/h5/account-h5/auth/scan-web?qrcode_key=$qrKey&navhide=1"

    @Before fun setUp() {
        server.start()
        val ok = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            hits += Hit(request.url.toString(), request.header("Cookie"))
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
        client = BilibiliQrClient(PublicWebTransport(ok), pollIntervalMs = 1, maxPolls = 3)
    }

    @After fun close() { server.shutdown() }

    private fun generateJson(url: String = qrUrl, key: String = qrKey) =
        JSONObject().put("code", 0).put("data", JSONObject().put("url", url).put("qrcode_key", key)).toString()

    @Test fun generateValidatesWhitelistAndUsesAnonymousGetOnExactUrl() = runBlocking {
        server.enqueue(MockResponse().setBody(generateJson()))
        val code = client.generate()
        assertEquals(qrUrl, code.url)
        assertEquals(qrKey, code.qrcodeKey)
        assertEquals(1, hits.size)
        assertEquals("https://passport.bilibili.com/x/passport-login/web/qrcode/generate", hits[0].url)
        assertNull(hits[0].cookie)

        val bad = listOf(
            "https://evil.example/h5/account-h5/auth/scan-web?qrcode_key=$qrKey",
            "http://account.bilibili.com/h5/account-h5/auth/scan-web?qrcode_key=$qrKey",
            "https://account.bilibili.com/account/security?qrcode_key=$qrKey",
            "https://account.bilibili.com:9443/h5/account-h5/auth/scan-web?qrcode_key=$qrKey",
            "https://user@passport.bilibili.com/h5-app/passport/login/scan?qrcode_key=$qrKey",
        )
        for (url in bad) {
            server.enqueue(MockResponse().setBody(generateJson(url = url)))
            val error = assertThrows(IOException::class.java) { runBlocking { client.generate() } }
            assertFalse("exception must not leak URL", error.message.orEmpty().contains(qrKey))
            assertFalse("exception must not leak host", error.message.orEmpty().contains("evil.example"))
        }
        assertTrue(BilibiliSecurity.validQrLoginUrl("https://passport.bilibili.com/h5-app/passport/login/scan?qrcode_key=x"))
        assertTrue(BilibiliSecurity.validQrLoginUrl(qrUrl))
        assertFalse(BilibiliSecurity.validQrLoginUrl("https://bilibili.com/h5/account-h5/auth/scan-web"))
    }

    @Test fun pollMapsAllStatusesAndKeepsOnlySessdata() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"code":86101}}"""))
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"code":86090}}"""))
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"code":86038}}"""))
        assertEquals(BilibiliQrPollResult.Waiting, client.poll(qrKey))
        assertEquals(BilibiliQrPollResult.Scanned, client.poll(qrKey))
        assertEquals(BilibiliQrPollResult.Expired, client.poll(qrKey))

        val sess = "sess%2Csecret%2Avalue"
        server.enqueue(
            MockResponse().setBody("""{"code":0,"data":{"code":0,"url":"https://www.bilibili.com/?SESSDATA=ignored"}}""")
                .addHeader("Set-Cookie", "bili_jct=csrf-secret; Path=/; HttpOnly")
                .addHeader("Set-Cookie", "DedeUserID=12345; Path=/")
                .addHeader("Set-Cookie", "SESSDATA=$sess; Path=/; HttpOnly")
        )
        val result = client.poll(qrKey)
        assertTrue(result is BilibiliQrPollResult.Success)
        assertEquals(sess, (result as BilibiliQrPollResult.Success).sessdata)
        assertTrue(hits.all { it.cookie == null })
        assertTrue(hits.all { it.url.startsWith("https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=") })
        // bili_jct and DedeUserID are never part of the result surface.
        assertFalse(result.toString().contains("csrf-secret"))
        assertFalse(result.toString().contains("12345"))
    }

    @Test fun pollFallsBackToResponseUrlSessdataAndRejectsBadSecrets() = runBlocking {
        val fallback = "url%2FToken%2A1"
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"code":0,"url":"https://passport.bilibili.com/x/passport-login/web/crossDomain?DedeUserID=99&SESSDATA=$fallback&bili_jct=jct-secret"}}"""))
        val ok = client.poll(qrKey)
        assertEquals(fallback, (ok as BilibiliQrPollResult.Success).sessdata)
        assertFalse(ok.toString().contains("jct-secret"))
        assertFalse(ok.toString().contains("DedeUserID"))

        server.enqueue(
            MockResponse().setBody("""{"code":0,"data":{"code":0}}""")
                .addHeader("Set-Cookie", "SESSDATA=bad value; Path=/")
        )
        val bad = client.poll(qrKey)
        assertTrue(bad is BilibiliQrPollResult.Error)
        val badError = bad as BilibiliQrPollResult.Error
        assertFalse(badError.message.contains("bad value"))
        assertFalse(badError.message.contains(qrKey))
        // URL fallback must reject semicolon/control-shaped secrets as well.
        server.enqueue(MockResponse().setBody("""{"code":0,"data":{"code":0,"url":"https://passport.bilibili.com/x?SESSDATA=bad;inject=1"}}"""))
        assertTrue(client.poll(qrKey) is BilibiliQrPollResult.Error)
    }

    @Test fun pollAndNavRejectRedirectsWithoutFollowing() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/next"))
        val redirect = assertThrows(IOException::class.java) { runBlocking { client.poll(qrKey) } }
        assertFalse(redirect.message.orEmpty().contains(qrKey))
        assertEquals(1, hits.size)
        assertTrue(hits.none { it.url.contains("evil.example") })

        hits.clear()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.example/next"))
        val nav = client.nav("SESS_SECRET_VALUE")
        assertTrue(nav is BilibiliNavResult.Failed)
        assertEquals(1, hits.size)
        assertTrue(hits.none { it.url.contains("evil.example") })
    }

    @Test fun navUsesCookieOnlyOnExactApiPathAndSanitizesNickname() = runBlocking {
        val img = "7cd084941338484aae1ad9425b84077c"
        val sub = "4932caff0ff746eab6f01bf08b70ac45"
        val rawName = "小号\u0000\u0007" + "名字".repeat(30)
        val body = JSONObject().put("code", 0).put(
            "data",
            JSONObject().put("isLogin", 1).put("uname", rawName)
                .put("wbi_img", JSONObject().put("img_url", "https://i0.hdslb.com/bfs/wbi/$img.png")
                    .put("sub_url", "https://i0.hdslb.com/bfs/wbi/$sub.png")),
        ).toString()
        server.enqueue(MockResponse().setBody(body))
        val result = client.nav("SESS_SECRET_VALUE")
        assertTrue(result is BilibiliNavResult.Ok)
        val ok = result as BilibiliNavResult.Ok
        assertEquals(img, ok.imgKey)
        assertEquals(sub, ok.subKey)
        assertTrue(ok.name.length <= 40)
        assertTrue(ok.name.none { it.isISOControl() })
        assertEquals(1, hits.size)
        assertEquals("https://api.bilibili.com/x/web-interface/nav", hits[0].url)
        assertEquals("SESSDATA=SESS_SECRET_VALUE", hits[0].cookie)

        hits.clear()
        server.enqueue(MockResponse().setBody("""{"code":-101,"message":"未登录"}"""))
        assertTrue(client.nav("SESS_EXPIRED") is BilibiliNavResult.Expired)
        server.enqueue(MockResponse().setResponseCode(412).setBody("blocked"))
        val limited = client.nav("SESS_LIMITED")
        assertTrue(limited is BilibiliNavResult.Failed)
        assertFalse((limited as BilibiliNavResult.Failed).message.contains("SESS_LIMITED"))
        assertFalse(limited.message.contains("api.bilibili.com"))
    }

    @Test fun navAcceptsBooleanTrueAndNumericOneOnly() = runBlocking {
        fun body(isLogin: Any?): String {
            val data = JSONObject().put("uname", "小号")
                .put("wbi_img", JSONObject().put("img_url", "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png")
                    .put("sub_url", "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"))
            if (isLogin != null) data.put("isLogin", isLogin)
            return JSONObject().put("code", 0).put("data", data).toString()
        }
        // Real Bilibili nav sends boolean true; fixtures may send numeric 1. Both must pass.
        for (accepted in listOf<Any>(true, 1)) {
            server.enqueue(MockResponse().setBody(body(accepted)))
            val result = client.nav("SESS_OK")
            assertTrue("isLogin=$accepted should pass", result is BilibiliNavResult.Ok)
        }
        // Missing / null / false / 0 / string "true" must all be rejected.
        val missing = JSONObject().put("code", 0).put(
            "data",
            JSONObject().put("uname", "小号").put("wbi_img", JSONObject().put("img_url", "").put("sub_url", "")),
        ).toString()
        val rejected = listOf(body(false), body(0), body(null), missing, body("true"))
        for (raw in rejected) {
            server.enqueue(MockResponse().setBody(raw))
            val result = client.nav("SESS_BAD")
            assertTrue("bad isLogin payload must fail: $raw", result is BilibiliNavResult.Failed)
        }
    }

    @Test fun sessdataParsingIgnoresOtherCookiesAndInvalidShapes() {
        val headers = listOf(
            "bili_jct=csrf; Path=/",
            "DedeUserID=123; Path=/",
            "SESSDATA=good%2Cvalue; Path=/; HttpOnly",
        )
        assertEquals("good%2Cvalue", BilibiliSecurity.extractSessdataFromSetCookie(headers))
        assertNull(BilibiliSecurity.extractSessdataFromSetCookie(listOf("bili_jct=csrf; Path=/", "DedeUserID=123")))
        assertEquals("a%2Fb", BilibiliSecurity.extractSessdataFromUrl("https://passport.bilibili.com/x?SESSDATA=a%2Fb&bili_jct=x"))
        assertNull(BilibiliSecurity.extractSessdataFromUrl("http://passport.bilibili.com/x?SESSDATA=a"))
        assertEquals(40, BilibiliSecurity.sanitizeNickname("名".repeat(80)).length)
    }

    @Test fun navRethrowsCancellationExceptionInsteadOfNetworkError() = runBlocking {
        val cancelling = OkHttpClient.Builder().followRedirects(false).addInterceptor {
            throw kotlinx.coroutines.CancellationException("cancelled")
        }.build()
        val cancellingClient = BilibiliQrClient(PublicWebTransport(cancelling), pollIntervalMs = 1, maxPolls = 1)
        var caught: kotlinx.coroutines.CancellationException? = null
        try {
            cancellingClient.nav("SESS_CANCEL_TEST")
        } catch (e: kotlinx.coroutines.CancellationException) {
            caught = e
        }
        assertNotNull("CancellationException must propagate from nav()", caught)
    }
}
