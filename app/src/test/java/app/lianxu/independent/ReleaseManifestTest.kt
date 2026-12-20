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
    private val version = "2.0.13"
    private val directUrl = "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk"
    private val document = """{"versionCode":85,"versionName":"1.0.8","highlights":["新功能"],"releaseUrl":"$page"}"""

    private fun currentDocument(
        version: String = this.version,
        releaseUrl: String = page,
        downloadUrl: String? = null,
        rawDownload: String? = null,
    ): String {
        val base = "{\"versionCode\":213,\"versionName\":\"$version\",\"highlights\":[\"更新说明\"],\"releaseUrl\":\"$releaseUrl\""
        return when {
            rawDownload != null -> "$base,\"downloadUrl\":$rawDownload}"
            downloadUrl != null -> "$base,\"downloadUrl\":\"$downloadUrl\"}"
            else -> "$base}"
        }
    }

    @Test fun readsShippedManifestAndChecksTypesAndBounds() {
        val file = listOf(File("latest-release.json"), File("../latest-release.json")).first { it.isFile }
        val shipped = ReleaseManifest.parse(file.readBytes())
        assertTrue(shipped.highlights.isNotEmpty())
        assertTrue(ReleaseManifest.allowed(shipped.url, shipped.version))
        val parsed = ReleaseManifest.parse(document.toByteArray())
        assertEquals(85L, parsed.code)
        assertEquals(page, parsed.url)
        assertEquals(page, ReleaseManifest.parse(currentDocument().toByteArray()).url)
        for (broken in listOf(document.replace(":85",":\"85\""), document.replace(":85",":8.5"),
            document.replace(":85",":0"), document.replace(":85",":2147483648"),
            document.replace("[\"新功能\"]","[]"), document.replace("[\"新功能\"]","[true]"),
            document.replace("1.0.8","1.0.8\\n夸张版本"), document+"{}", " ".repeat(32769))) {
            assertTrue(runCatching { ReleaseManifest.parse(broken.toByteArray()) }.isFailure)
        }
    }

    @Test fun acceptsOnlyReleasePagesInsideTheOfficialRepository() {
        assertTrue(ReleaseManifest.allowed(page))
        assertTrue(ReleaseManifest.allowedReleasePage(page))
        assertTrue(ReleaseManifest.allowed(page.replace("latest","tag/v1.0.8")))
        for (bad in listOf(page.replace("https:","http:"),page.replace("github.com","github.com.evil.example"),
            page.replace("github.com","github.com@evil.example"),page.replace("Lianxu/","Lianxu-next/"),
            page.replace("latest","tag/%2e%2e"),page + "?next=https://other.example", page + "#other",
            page.replace("/releases/latest","/issues/1"))) {
            assertFalse(ReleaseManifest.allowed(bad))
            assertFalse(ReleaseManifest.allowedReleasePage(bad))
            assertTrue(runCatching { ReleaseManifest.parse(document.replace(page,bad).toByteArray()) }.isFailure)
        }
    }

    @Test fun directDownloadUrlRequiresExactOfficialHttpsUrlAndMatchingVersion() {
        assertEquals("https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk", ReleaseManifest.directDownloadUrl(version))
        assertTrue(ReleaseManifest.allowedDirectDownload(directUrl, version))
        assertTrue(ReleaseManifest.allowed(directUrl, version))
        assertTrue(ReleaseManifest.allowed(page))
        assertTrue(ReleaseManifest.allowed(page, version))
        // 不传 version 时保持严格语义：直链不被放行，仍只接受 canonical releasePage。
        assertFalse(ReleaseManifest.allowed(directUrl))
        assertFalse(ReleaseManifest.allowedDirectDownload(page, version))
        val badUrls = listOf(
            "https://lianxu.jiangxiaoxing.win/latest.apk",
            ReleaseManifest.directDownloadUrl("2.0.12"),
            "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk?download=1",
            "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk?x=1",
            "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk#top",
            "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk&x=1",
            "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk/",
            "https://lianxu.jiangxiaoxing.win//Lianxu-2.0.13.apk",
            "https://lianxu.jiangxiaoxing.win/../Lianxu-2.0.13.apk",
            "http://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk",
            "https://evil.example/Lianxu-2.0.13.apk",
            "https://lianxu.jiangxiaoxing.win.evil.example/Lianxu-2.0.13.apk",
        )
        for (bad in badUrls) {
            assertFalse("direct should reject $bad", ReleaseManifest.allowedDirectDownload(bad, version))
            assertFalse("allowed should reject $bad", ReleaseManifest.allowed(bad, version))
            assertFalse("allowed without version should reject $bad", ReleaseManifest.allowed(bad))
        }
        for (badVersion in listOf("", " 2.0.13", "2.0.13 ", "2.0.13/", "2.0.13?x", "2.0.13#x", "2.0.13\n", "v2.0.13")) {
            assertFalse("version should reject [$badVersion]",
                ReleaseManifest.allowedDirectDownload(ReleaseManifest.directDownloadUrl(badVersion), badVersion))
            assertFalse(ReleaseManifest.allowed(ReleaseManifest.directDownloadUrl(badVersion), badVersion))
        }
    }

    @Test fun missingDownloadUrlFallsBackToReleasePage() {
        val parsed = ReleaseManifest.parse(currentDocument().toByteArray())
        assertEquals(213L, parsed.code)
        assertEquals(version, parsed.version)
        assertEquals(page, parsed.url)
        assertTrue(ReleaseManifest.allowed(parsed.url, parsed.version))
        assertFalse(ReleaseManifest.allowedDirectDownload(parsed.url, parsed.version))
    }

    @Test fun matchingDownloadUrlBecomesManifestUrl() {
        val parsed = ReleaseManifest.parse(currentDocument(downloadUrl = directUrl).toByteArray())
        assertEquals(213L, parsed.code)
        assertEquals(version, parsed.version)
        assertEquals(directUrl, parsed.url)
        assertTrue(ReleaseManifest.allowed(parsed.url, parsed.version))
        assertFalse(ReleaseManifest.allowed(parsed.url))
    }

    @Test fun invalidDownloadUrlValuesAreRejected() {
        for (raw in listOf("null", "123", "true", "false", "[]", "{}", "\"\"")) {
            assertTrue("raw downloadUrl [$raw] must be rejected",
                runCatching { ReleaseManifest.parse(currentDocument(rawDownload = raw).toByteArray()) }.isFailure)
        }
        val badUrls = listOf(
            // 清单版本为 2.0.13，却指向 2.0.12 的 APK。
            ReleaseManifest.directDownloadUrl("2.0.12"),
            "https://lianxu.jiangxiaoxing.win/latest.apk",
            "$directUrl?download=1",
            "$directUrl?x=1",
            "$directUrl#top",
            "$directUrl&x=1",
            "http://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk",
            "https://evil.example/Lianxu-2.0.13.apk",
            "https://lianxu.jiangxiaoxing.win/../Lianxu-2.0.13.apk",
            "https://lianxu.jiangxiaoxing.win/Lianxu-2.0.13.apk/",
        )
        for (bad in badUrls) {
            assertThrows("downloadUrl [$bad] must be rejected", IllegalArgumentException::class.java) {
                ReleaseManifest.parse(currentDocument(downloadUrl = bad).toByteArray())
            }
        }
    }

    @Test fun tamperedReleaseUrlIsRejectedEvenWithValidDownloadUrl() {
        for (badRelease in listOf(
            page.replace("https:", "http:"),
            page.replace("github.com", "github.com.evil.example"),
            page.replace("github.com", "github.com@evil.example"),
            page.replace("/releases/latest", "/issues/1"),
            page + "?next=https://other.example",
            page + "#other",
            "",
        )) {
            assertThrows("releaseUrl [$badRelease] must be rejected", IllegalArgumentException::class.java) {
                ReleaseManifest.parse(currentDocument(releaseUrl = badRelease, downloadUrl = directUrl).toByteArray())
            }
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

    @Test fun mirrorsTryOfficialDomainFirstThenThreeFallbacks() {
        assertEquals(
            listOf(
                "https://lianxu.jiangxiaoxing.win/latest-release.json",
                "https://cdn.jsdelivr.net/gh/Jiang-Xiaoxing/Lianxu@main/latest-release.json",
                "https://fastly.jsdelivr.net/gh/Jiang-Xiaoxing/Lianxu@main/latest-release.json",
                "https://raw.githubusercontent.com/Jiang-Xiaoxing/Lianxu/main/latest-release.json",
            ),
            ReleaseFeed.mirrors,
        )
    }

    @Test fun rawIsTriedAfterOfficialAndBothCdnMirrorsFail() = runBlocking {
        val sent = mutableListOf<String>()
        val badCdn = document.replace(page,"https://other.example/")
        val client = feed(listOf(404 to "",200 to badCdn,502 to "",200 to document.replace(":85",":86")),sent)
        assertEquals(86L,client.fetch().code)
        assertEquals(listOf("lianxu.jiangxiaoxing.win","cdn.jsdelivr.net","fastly.jsdelivr.net","raw.githubusercontent.com"),
            sent.map { java.net.URI(it).host })
    }

    @Test fun aValidOfficialManifestStopsBeforeContactingMirrors() = runBlocking {
        val sent = mutableListOf<String>()
        val client = feed(listOf(200 to document.replace(":85", ":87")), sent)
        assertEquals(87L, client.fetch().code)
        assertEquals(listOf(ReleaseFeed.mirrors.first()), sent)
        assertEquals("lianxu.jiangxiaoxing.win", java.net.URI(sent.single()).host)
    }

    @Test fun invalidManifestOnFirstMirrorFallsBackToNextMirror() = runBlocking {
        val sent = mutableListOf<String>()
        val wrongVersion = currentDocument(downloadUrl = ReleaseManifest.directDownloadUrl("2.0.12"))
        val valid = currentDocument(downloadUrl = directUrl)
        val client = feed(listOf(200 to wrongVersion, 200 to valid), sent)
        val parsed = client.fetch()
        assertEquals(213L, parsed.code)
        assertEquals(directUrl, parsed.url)
        assertEquals(listOf(ReleaseFeed.mirrors[0], ReleaseFeed.mirrors[1]), sent)
        assertEquals(listOf("lianxu.jiangxiaoxing.win", "cdn.jsdelivr.net"), sent.map { java.net.URI(it).host })
    }

    @Test fun tamperedReleaseUrlMirrorFallsBackToNextMirror() = runBlocking {
        val sent = mutableListOf<String>()
        val tampered = currentDocument(releaseUrl = "$page?x=1", downloadUrl = directUrl)
        val valid = currentDocument(downloadUrl = directUrl)
        val client = feed(listOf(200 to tampered, 200 to valid), sent)
        val parsed = client.fetch()
        assertEquals(directUrl, parsed.url)
        assertEquals(listOf(ReleaseFeed.mirrors[0], ReleaseFeed.mirrors[1]), sent)
        assertEquals(listOf("lianxu.jiangxiaoxing.win", "cdn.jsdelivr.net"), sent.map { java.net.URI(it).host })
    }

    @Test fun redirectsOversizedBodiesAndMalformedResponsesDoNotBecomeReleases() {
        val sent = mutableListOf<String>()
        val client = feed(listOf(302 to document,200 to "x".repeat(32769),200 to "<html>错误页</html>",200 to "{\"versionCode\":"),sent)
        assertThrows(IOException::class.java) { runBlocking { client.fetch() } }
        assertEquals(ReleaseFeed.mirrors,sent)
    }
}
