package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class BrowserPageDocumentTest {
    private val origin="https://journal.example.org"
    private val calls=mutableListOf<String>()

    private fun loader(headers: Map<String,String> = emptyMap(),handler:(String)->Triple<Int,String,String>):BrowserPageDocument {
        val client=OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val req=chain.request()
            assertEquals("GET",req.method)
            assertNull(req.header("Cookie"))
            assertNull(req.header("Authorization"))
            calls+=req.url.toString()
            val (status,mime,data)=handler(req.url.encodedPath)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .apply { if (status==302) header("Location",data) }
                .apply { headers.forEach { (name,value) -> header(name,value) } }
                .body(data.toResponseBody(mime.toMediaType())).build()
        }.build()
        return BrowserPageDocument(PublicWebTransport(client)){true}
    }

    @Test fun documentScriptsAndGetDataAreFetchedAsBoundedPublicResources() = runBlocking {
        val doc=loader { path -> when(path) {
            "/a" -> Triple(302,"text/plain","/b")
            "/b" -> Triple(200,"text/html","<main id=app onclick='ignored()'></main><script src='/news.js'></script>")
            "/news.js" -> Triple(200,"text/javascript","fetch('/article.json').then(r=>r.json()).then(d=>document.getElementById('app').textContent=d.body)")
            "/article.json" -> Triple(200,"application/json","""{"body":"晚星的公开资料"}""")
            else -> error(path)
        } }.prepare("$origin/a")
        assertEquals("$origin/b",doc.url)
        assertEquals(4,calls.size)
        assertTrue("id=\"app\"" in doc.markup)
        assertFalse("onclick" in doc.markup)
        assertFalse("<script" in doc.markup)
        assertTrue(doc.scripts.single().contains("晚星的公开资料"))
    }

    @Test fun classicScriptsAndStylesCanFollowPublicCdnRedirects() = runBlocking {
        val doc=loader { path -> when(path) {
            "/doc" -> Triple(200,"text/html","""<main id="app"></main><script src="https://cdn.example.org/news.js"></script>
                <link rel="stylesheet" href="https://cdn.example.org/page.css">""")
            "/news.js" -> Triple(302,"text/plain","https://assets.example.net/news-final.js")
            "/news-final.js" -> Triple(200,"text/javascript","document.getElementById('app').textContent='刊登公告';")
            "/page.css" -> Triple(200,"text/css","main { color: black }")
            else -> error(path)
        } }.prepare("$origin/doc")
        assertTrue(doc.scripts.single().contains("刊登公告"))
        assertEquals(listOf("main { color: black }"),doc.styles)
        assertEquals(listOf("$origin/doc","https://cdn.example.org/news.js","https://assets.example.net/news-final.js",
            "https://cdn.example.org/page.css"),calls)
    }

    @Test fun corsResourcesAndDataStaySameOrigin() {
        for (markup in listOf(
            """<script type="module" src="https://cdn.example.org/news.js"></script>""",
            """<script crossorigin="anonymous" src="https://cdn.example.org/news.js"></script>""",
            """<main id="app"></main><script>fetch('https://data.example.org/notice.json').then(r=>r.json()).then(d=>document.getElementById('app').textContent=d.body)</script>"""
        )) {
            calls.clear()
            val loader=loader { Triple(200,"text/html",markup) }
            assertThrows(BrowserReadUnavailable::class.java) { runBlocking { loader.prepare("$origin/doc") } }
            assertEquals(listOf("$origin/doc"),calls)
        }
    }

    @Test fun rejectsNonPublicAssetsAndRedirectsBeforeContactingThem() {
        for (destination in listOf("https://127.0.0.1/private","file:///sdcard/private","content://provider/document")) {
            calls.clear()
            val loader=loader { Triple(200,"text/html","<main id='x'></main><script src='$destination'></script>") }
            assertThrows(IOException::class.java) { runBlocking { loader.prepare("$origin/doc") } }
            assertEquals(listOf("$origin/doc"),calls)
        }
        calls.clear()
        val loader=loader { Triple(302,"text/plain","https://127.0.0.1/private") }
        assertThrows(IOException::class.java){runBlocking{loader.prepare("$origin/doc")}}
        assertEquals(listOf("$origin/doc"),calls)
        calls.clear()
        val cdn=loader { path ->
            if (path == "/doc") Triple(200,"text/html","<script src='https://cdn.example.org/news.js'></script>")
            else Triple(302,"text/plain","https://127.0.0.1/private")
        }
        assertThrows(IOException::class.java) { runBlocking { cdn.prepare("$origin/doc") } }
        assertEquals(listOf("$origin/doc","https://cdn.example.org/news.js"),calls)
    }

    @Test fun protectedContentAndOversizePageReturnNoEvidence() {
        val login=loader { Triple(200,"text/html","<form><input type=password></form><script src='/news.js'></script>") }
        assertThrows(BrowserReadUnavailable::class.java){runBlocking{ login.prepare("$origin/login") }}
        assertEquals(1,calls.size)
        val big=loader { Triple(200,"text/html","x".repeat(512*1024+1)) }
        assertThrows(IOException::class.java){runBlocking{ big.prepare("$origin/big") }}
    }

    @Test fun enforcingPoliciesIntegrityAndNonDefaultBaseStopBeforeAnyScriptRequest() {
        val source="<script src='/boot.js'></script>"
        for ((headers,markup) in listOf(
            mapOf("Content-Security-Policy" to "upgrade-insecure-requests; SCRIPT-src-elem 'none'") to source,
            mapOf("Integrity-Policy" to "blocked-destinations=(script)") to source,
            emptyMap<String,String>() to "<meta http-equiv='Content-Security-Policy' content=\"connect-src 'none'\">$source",
            emptyMap<String,String>() to "<base href='/another/directory/'>$source",
            emptyMap<String,String>() to "<script src='article.js' integrity='sha384-fixture'></script>",
            emptyMap<String,String>() to "$source<link rel='stylesheet' href='/a.css' integrity='sha256-fixture'>"
        )) {
            calls.clear()
            val page=loader(headers) { Triple(200,"text/html",markup) }
            assertThrows(BrowserReadUnavailable::class.java) { runBlocking { page.prepare("$origin/doc") } }
            assertEquals(listOf("$origin/doc"),calls)
        }
    }

    @Test fun irrelevantOrReportOnlyPolicyPermitsReadingAndNomoduleFallbackIsNeverFetched() = runBlocking {
        val markup="""<base href="/doc#same"><main id="article"></main>
            <script nomodule src="/legacy.js" integrity="sha256-fixture"></script>
            <script type="module" src="/article.js"></script>""".trimIndent()
        val page=loader(mapOf("Content-Security-Policy" to "upgrade-insecure-requests; frame-ancestors 'none'",
            "Content-Security-Policy-Report-Only" to "default-src 'none'")) { path -> when(path) {
            "/doc" -> Triple(200,"text/html",markup)
            "/article.js" -> Triple(200,"text/javascript","document.getElementById('article').textContent='公开通知';")
            else -> error(path)
        } }.prepare("$origin/doc")
        assertTrue("公开通知" in page.scripts.single())
        assertEquals(listOf("$origin/doc","$origin/article.js"),calls)
    }
}
