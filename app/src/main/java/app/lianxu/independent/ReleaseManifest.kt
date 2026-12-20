package app.lianxu.independent

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class ReleaseManifest(val code: Long, val version: String, val highlights: List<String>, val url: String) {
    companion object {
        // Accept only canonical release pages. Encoded separators, user info and redirects are unnecessary here.
        private val releasePage = Regex("""https://github\.com/Jiang-Xiaoxing/Lianxu/releases/(latest|tag/[A-Za-z0-9][A-Za-z0-9._-]{0,99})""")
        private val versionPattern = Regex("""[0-9][0-9A-Za-z.+-]{0,31}""")
        fun directDownloadUrl(version: String) = "https://lianxu.jiangxiaoxing.win/Lianxu-$version.apk"
        fun allowedReleasePage(url: String) = releasePage.matches(url)
        fun allowedDirectDownload(url: String, version: String) =
            versionPattern.matches(version) && url == directDownloadUrl(version)
        fun allowed(url: String, version: String? = null): Boolean =
            allowedReleasePage(url) || (version != null && allowedDirectDownload(url, version))
        private fun string(value: JsonElement?): String {
            require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString)
            return value.asString
        }
        fun parse(bytes: ByteArray): ReleaseManifest {
            require(bytes.size in 1..32768)
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val reader = JsonReader(text.reader()).apply { strictness = Strictness.STRICT }
            val root = JsonParser.parseReader(reader).asJsonObject
            require(reader.peek() == JsonToken.END_DOCUMENT)
            val number = root.getAsJsonPrimitive("versionCode")
            require(number != null && number.isNumber)
            val code = requireNotNull(number.asString.toIntOrNull()).also { require(it > 0) }
            val version = string(root["versionName"])
            require(versionPattern.matches(version))
            val items = root.getAsJsonArray("highlights")
            require(items != null && items.size() in 1..12)
            val highlights = items.map { string(it).trim().also { line ->
                require(line.length in 1..200 && line.none(Char::isISOControl))
            } }
            val releaseUrl = string(root["releaseUrl"])
            require(allowedReleasePage(releaseUrl))
            val url = if (root.has("downloadUrl")) {
                val downloadUrl = string(root["downloadUrl"])
                require(allowedDirectDownload(downloadUrl, version))
                downloadUrl
            } else {
                releaseUrl
            }
            return ReleaseManifest(code.toLong(), version, highlights, url)
        }
    }
}

internal class ReleaseFeed(private val wire: PublicWebTransport = defaultWire) {
    suspend fun fetch(): ReleaseManifest {
        for (url in mirrors) {
            try {
                val bytes = wire.use(Request.Builder().url(url).get().build()) { response ->
                    PublicWebTransport.requireSuccess(response)
                    PublicWebTransport.bytes(response, 32768L)
                }
                return try { ReleaseManifest.parse(bytes) } catch (bad: RuntimeException) {
                    throw IOException("版本清单格式无效", bad)
                }
            } catch (_: IOException) {
                // Each mirror is independent, including when one serves a stale error page.
            }
        }
        throw IOException("暂时连不上版本清单")
    }
    companion object {
        internal val mirrors = listOf(
            "https://lianxu.jiangxiaoxing.win/latest-release.json",
            "https://cdn.jsdelivr.net/gh/Jiang-Xiaoxing/Lianxu@main/latest-release.json",
            "https://fastly.jsdelivr.net/gh/Jiang-Xiaoxing/Lianxu@main/latest-release.json",
            "https://raw.githubusercontent.com/Jiang-Xiaoxing/Lianxu/main/latest-release.json"
        )
        private val defaultWire by lazy {
            // The four fixed HTTPS endpoints use the device's normal VPN/proxy route.
            PublicWebTransport(OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .build())
        }
    }
}
