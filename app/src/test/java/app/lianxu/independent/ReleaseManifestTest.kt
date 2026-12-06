package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class ReleaseManifestTest {
    private val page = "https://github.com/Jiang-Xiaoxing/Lianxu/releases/latest"
    private val document = """{"versionCode":85,"versionName":"1.0.8","highlights":["新功能"],"releaseUrl":"$page"}"""

    @Test fun readsShippedManifestAndChecksTypesAndBounds() {
        val file = listOf(File("latest-release.json"), File("../latest-release.json")).first { it.isFile }
        val shipped = ReleaseManifest.parse(file.readBytes())
        assertTrue(shipped.highlights.isNotEmpty())
        assertTrue(ReleaseManifest.allowed(shipped.url))
        assertEquals(85L, ReleaseManifest.parse(document.toByteArray()).code)
        for (broken in listOf(document.replace(":85",":\"85\""), document.replace(":85",":8.5"),
            document.replace(":85",":0"), document.replace(":85",":2147483648"),
            document.replace("[\"新功能\"]","[]"), document.replace("[\"新功能\"]","[true]"),
            document.replace("1.0.8","1.0.8\\n夸张版本"), document+"{}", " ".repeat(32769))) {
            assertTrue(runCatching { ReleaseManifest.parse(broken.toByteArray()) }.isFailure)
        }
    }

    @Test fun acceptsOnlyReleasePagesInsideTheOfficialRepository() {
        assertTrue(ReleaseManifest.allowed(page))
        assertTrue(ReleaseManifest.allowed(page.replace("latest","tag/v1.0.8")))
        for (bad in listOf(page.replace("https:","http:"),page.replace("github.com","github.com.evil.example"),
            page.replace("github.com","github.com@evil.example"),page.replace("Lianxu/","Lianxu-next/"),
            page.replace("latest","tag/%2e%2e"),page + "?next=https://other.example", page + "#other",
            page.replace("/releases/latest","/issues/1"))) {
            assertFalse(ReleaseManifest.allowed(bad))
            assertTrue(runCatching { ReleaseManifest.parse(document.replace(page,bad).toByteArray()) }.isFailure)
        }
    }

    private fun feed(responses: List<Pair<Int,String>>, sent: MutableList<String>): ReleaseFeed {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (status, body) = responses[sent.size]
            sent += request.url.toString()
            assertEquals("GET",request.method)
            assertNull(request.header("Authorization"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture").body(body.toResponseBody()).build()
        }.build()
        return ReleaseFeed(PublicWebTransport(client))
    }

    @Test fun eachMirrorIsTriedOnceAndStopsOnFirstValidManifest() = runBlocking {
        val sent = mutableListOf<String>()
        val client = feed(listOf(404 to "",200 to document.replace(page,"https://other.example/"),200 to document),sent)
        assertEquals("1.0.8",client.fetch().version)
        assertEquals(listOf("raw.githubusercontent.com","cdn.jsdelivr.net","fastly.jsdelivr.net"),
            sent.map { java.net.URI(it).host })
        sent.clear()
        assertEquals(85L,feed(listOf(200 to document),sent).fetch().code)
        assertEquals(1,sent.size)
    }

    @Test fun currentGitHubManifestWinsOverAnOlderCdnCopy() = runBlocking {
        val sent = mutableListOf<String>()
        val client = feed(listOf(200 to document.replace(":85", ":87"), 200 to document), sent)
        assertEquals(87L, client.fetch().code)
        assertEquals(listOf(ReleaseFeed.mirrors.first()), sent)
        assertEquals("raw.githubusercontent.com", java.net.URI(sent.single()).host)
    }

    @Test fun redirectsOversizedBodiesAndMalformedResponsesDoNotBecomeReleases() {
        val sent = mutableListOf<String>()
        val client = feed(listOf(302 to document,200 to "x".repeat(32769),200 to "<html>错误页</html>"),sent)
        assertThrows(IOException::class.java) { runBlocking { client.fetch() } }
        assertEquals(ReleaseFeed.mirrors,sent)
    }
}
