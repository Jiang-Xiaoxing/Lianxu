package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal sealed interface ImageGenModelsResult {
    data class Success(val models: List<String>) : ImageGenModelsResult
    data class Failure(val message: String, val status: Int? = null) : ImageGenModelsResult
}

internal sealed interface ImageGenResult {
    data class Success(val images: List<PendingChatImage>, val pollPath: String? = null) : ImageGenResult {
        val image: PendingChatImage get() = images.first()
    }
    data class Failure(val message: String, val status: Int? = null, val cancelled: Boolean = false) : ImageGenResult
}

/** Local reference image prepared for one generation request. */
internal data class ImageGenRefInput(
    val mime: String,
    val bytes: ByteArray,
    val name: String = "ref.jpg",
)

/** Open, multi-provider image generation client with strict anti-SSRF and zero POST retries. */
internal class ImageGenClient(
    private val factory: HttpsConnectionFactory = AppServices.imageGenConnections,
    private val urlFactory: HttpsConnectionFactory = AppServices.imageGenUrlConnections,
    private val dns: (String) -> List<InetAddress> = AppServices.imageGenDns,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val maxPollMs: Long = MAX_POLL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val imageImporter: ((ByteArray, String?) -> ImageGenResult)? = null,
    private val maxTransientPollErrors: Int = MAX_TRANSIENT_POLL_ERRORS,
    private val httpClient: OkHttpClient? = null,
) {
    private enum class ProviderKind { ARK, MODELSCOPE, GENERIC }

    private data class HttpResponse(val code: Int, val body: ByteArray, val errorBody: String = "")

    companion object {
        const val USER_AGENT = "Lianxu (Android; companion-chat)"
        const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        const val MAX_JSON_BODY_BYTES = 16 * 1024 * 1024
        const val POLL_INTERVAL_MS = 2500L
        const val MAX_POLL_MS = 480_000L
        const val MAX_TRANSIENT_POLL_ERRORS = 6
        private const val POST_TIMEOUT_MS = 120_000L
        private const val GET_TIMEOUT_MS = 20_000L
        private const val ERROR_BODY_CAP = 8192
        private val TRANSIENT_POLL_STATUSES = setOf(408, 429, 502, 503, 504, 520, 521, 522, 523, 524)
        private val VERSION_SEGMENT_REGEX = Regex("^v[1-9][0-9]*$", RegexOption.IGNORE_CASE)
        private val MODELSCOPE_TASK_ID_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")
        val POLL_PATH_REGEX = Regex("^/v1/images/jobs/job_[0-9a-f]{24}$")
        private val FORBIDDEN_SERVICE_QUERY_KEYS = setOf(
            "api_key", "apikey", "key", "token", "access_token", "client_secret", "secret", "authorization", "x-api-key",
        )
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")

        internal fun isLoopbackHost(rawHost: String): Boolean =
            rawHost.trim().trim('[', ']').lowercase(Locale.ROOT) in LOOPBACK_HOSTS

        internal fun isLiteralIp(rawHost: String): Boolean {
            val h = rawHost.trim().trim('[', ']')
            return ':' in h || (h.isNotEmpty() && h.all { it.isDigit() || it == '.' })
        }

        internal fun parseServiceUrl(rawUrl: String): HttpUrl? {
            val clean = rawUrl.trim()
            if (clean.isEmpty() || clean.length > 2048) return null
            if (clean.contains('#') || clean.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return null
            val url = clean.toHttpUrlOrNull() ?: return null
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val host = url.host.lowercase(Locale.ROOT)
            if (host.isEmpty() || host.endsWith('.')) return null
            if (url.scheme == "http") {
                if (!isLoopbackHost(host)) return null
            } else if (url.scheme != "https") {
                return null
            }
            if (isLiteralIp(host) && !isLoopbackHost(host)) {
                val addr = runCatching { InetAddress.getByName(host.trim('[', ']')) }.getOrNull() ?: return null
                if (!PublicWeb.publicAddress(addr)) return null
            }
            for (name in url.queryParameterNames) {
                if (name.lowercase(Locale.ROOT) in FORBIDDEN_SERVICE_QUERY_KEYS) return null
            }
            return url
        }

        internal fun urlError(rawUrl: String): String? {
            val clean = rawUrl.trim()
            if (clean.isEmpty()) return "请输入画图服务地址。"
            if (clean.length > 2048) return "画图服务地址过长。"
            if (clean.contains('#')) return "服务地址不支持 # 片段。"
            if (clean.any { it.isWhitespace() || it.code < 32 || it.code == 127 }) return "服务地址含无效字符。"
            val url = clean.toHttpUrlOrNull() ?: return "请输入完整的画图服务地址。"
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) return "服务地址不支持内嵌账号或密码。"
            val host = url.host.lowercase(Locale.ROOT)
            if (host.isEmpty() || host.endsWith('.')) return "服务地址域名无效。"
            if (url.scheme == "http" && !isLoopbackHost(host)) {
                return "请使用 https://（仅本机 127.0.0.1 / localhost / ::1 支持 http://）。"
            }
            if (url.scheme != "https" && url.scheme != "http") {
                return "仅支持 https:// 或本机回环 http:// 地址。"
            }
            if (isLiteralIp(host) && !isLoopbackHost(host)) {
                val addr = runCatching { InetAddress.getByName(host.trim('[', ']')) }.getOrNull()
                    ?: return "服务地址 IP 无效。"
                if (!PublicWeb.publicAddress(addr)) return "服务地址不能指向内网或保留 IP。"
            }
            for (name in url.queryParameterNames) {
                if (name.lowercase(Locale.ROOT) in FORBIDDEN_SERVICE_QUERY_KEYS) {
                    return "请把 API Key 填在密钥栏，避免放在地址参数中。"
                }
            }
            return null
        }

        internal fun originOf(raw: String): Triple<String, String, Int>? = runCatching {
            val u = raw.trim().toHttpUrlOrNull() ?: return null
            val scheme = u.scheme.lowercase(Locale.ROOT)
            if (scheme != "https" && scheme != "http") return null
            val host = u.host.trim('[', ']').lowercase(Locale.ROOT)
            if (host.isEmpty()) return null
            Triple(scheme, host, u.port)
        }.getOrNull()

        internal fun sameOrigin(a: String, b: String): Boolean {
            val oa = originOf(a) ?: return false
            val ob = originOf(b) ?: return false
            return oa == ob
        }

        internal fun isServiceLoopback(rawUrl: String): Boolean {
            val u = parseServiceUrl(rawUrl) ?: return false
            return isLoopbackHost(u.host)
        }

        internal fun sizeForAspect(aspect: String): String = when (aspect.lowercase(Locale.ROOT)) {
            "square" -> "1024x1024"
            "landscape" -> "1536x1024"
            else -> "1024x1536"
        }

        internal fun extractPollError(json: JSONObject, secret: String): String {
            val nested = json.optJSONObject("error")
            val raw = when {
                nested != null -> nested.optString("message", "").ifBlank { "画图失败" }
                json.isNull("error") -> json.optString("message", "").ifBlank { "画图失败" }
                else -> json.optString("error", "画图失败").ifBlank { json.optString("message", "画图失败") }.ifBlank { "画图失败" }
            }
            val list = if (secret.isBlank()) emptyList() else listOf(secret)
            return Diagnostics.redact(raw, list).take(120)
        }

        internal fun isPublicAddress(addr: InetAddress): Boolean = PublicWeb.publicAddress(addr)

        private fun isArkHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            return h.contains("volces.com") && h.contains("ark")
        }

        private fun isModelScopeHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            return h == "modelscope.cn" || h.endsWith(".modelscope.cn")
        }

        private fun detectProvider(url: HttpUrl): ProviderKind = when {
            isArkHost(url.host) -> ProviderKind.ARK
            isModelScopeHost(url.host) -> ProviderKind.MODELSCOPE
            else -> ProviderKind.GENERIC
        }

        private fun lastSegment(encodedPath: String): String =
            encodedPath.trimEnd('/').substringAfterLast('/', "")

        /** Preserves full custom/generation paths for new configs; keeps legacy /v1 appending for pre-beta.5 records. */
        internal fun generationEndpoint(baseUrl: String, legacyEndpoint: Boolean = false): String {
            val parsed = parseServiceUrl(baseUrl) ?: return endpoint(baseUrl, "/images/generations")
            val trimmedPath = parsed.encodedPath.trimEnd('/')
            val nextPath = if (legacyEndpoint) {
                if (trimmedPath.endsWith("/v1")) "$trimmedPath/images/generations"
                else "$trimmedPath/v1/images/generations"
            } else {
                when {
                    trimmedPath.isEmpty() -> "/v1/images/generations"
                    VERSION_SEGMENT_REGEX.matches(lastSegment(trimmedPath)) -> "$trimmedPath/images/generations"
                    else -> trimmedPath
                }
            }
            return parsed.newBuilder().encodedPath(nextPath).fragment(null).build().toString()
        }

        internal fun editsEndpoint(generationUrl: String): String {
            val parsed = generationUrl.toHttpUrlOrNull() ?: return generationUrl
            val path = parsed.encodedPath.trimEnd('/')
            return if (path.endsWith("/images/generations")) {
                parsed.newBuilder()
                    .encodedPath(path.removeSuffix("/images/generations") + "/images/edits")
                    .fragment(null)
                    .build()
                    .toString()
            } else {
                generationUrl
            }
        }

        internal fun modelsEndpoint(baseUrl: String, legacyEndpoint: Boolean = false): String {
            val parsed = parseServiceUrl(baseUrl) ?: return endpoint(baseUrl, "/models")
            val trimmedPath = parsed.encodedPath.trimEnd('/')
            val nextPath = if (legacyEndpoint) {
                if (trimmedPath.endsWith("/v1")) "$trimmedPath/models"
                else "$trimmedPath/v1/models"
            } else {
                when {
                    trimmedPath.isEmpty() -> "/v1/models"
                    trimmedPath.endsWith("/models") -> trimmedPath
                    VERSION_SEGMENT_REGEX.matches(lastSegment(trimmedPath)) -> "$trimmedPath/models"
                    trimmedPath.endsWith("/images/generations") ->
                        trimmedPath.removeSuffix("/images/generations").ifEmpty { "/v1" } + "/models"
                    trimmedPath.endsWith("/images/edits") ->
                        trimmedPath.removeSuffix("/images/edits").ifEmpty { "/v1" } + "/models"
                    trimmedPath.endsWith("/generations") ->
                        trimmedPath.removeSuffix("/generations").ifEmpty { "/v1" } + "/models"
                    else -> {
                        val segs = trimmedPath.trimStart('/').split('/')
                        val verIdx = segs.indexOfLast { VERSION_SEGMENT_REGEX.matches(it) }
                        if (verIdx >= 0) "/" + segs.take(verIdx + 1).joinToString("/") + "/models"
                        else "$trimmedPath/models"
                    }
                }
            }
            return parsed.newBuilder().encodedPath(nextPath).fragment(null).build().toString()
        }

        internal fun modelScopeTaskUrl(baseUrl: String, taskId: String): String? {
            val clean = taskId.trim()
            if (!MODELSCOPE_TASK_ID_REGEX.matches(clean) || clean.contains("..")) return null
            val parsed = parseServiceUrl(baseUrl) ?: return null
            return parsed.newBuilder()
                .encodedPath("/v1/tasks/$clean")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }

        /** Validates relative or same-origin poll_url strictly matching ^/v1/images/jobs/job_[0-9a-f]{24}$. */
        internal fun validatePollPath(baseUrl: String, pollUrl: String): Pair<String, String>? {
            val raw = pollUrl.trim()
            if (raw.isEmpty() || raw.any { it.isWhitespace() || it.code < 32 }) return null
            val baseOrigin = originOf(baseUrl) ?: return null
            val baseParsed = parseServiceUrl(baseUrl) ?: return null
            val path = if (!raw.contains("://") && raw.startsWith("/")) {
                if (raw.contains('?') || raw.contains('#') || raw.contains('@')) return null
                raw
            } else {
                val parsed = raw.toHttpUrlOrNull() ?: return null
                if (originOf(raw) != baseOrigin) return null
                if (parsed.encodedQuery != null || parsed.fragment != null || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
                parsed.encodedPath
            }
            if (!POLL_PATH_REGEX.matches(path)) return null
            val full = baseParsed.newBuilder().encodedPath(path).query(null).fragment(null).build().toString()
            return path to full
        }

        internal fun endpoint(baseUrl: String, suffix: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            return if (clean.endsWith("/v1")) clean + suffix else "$clean/v1$suffix"
        }

        private fun parseDataUri(raw: String): ByteArray? {
            if (!raw.startsWith("data:", ignoreCase = true)) return null
            val comma = raw.indexOf(',')
            if (comma <= 5) return null
            val meta = raw.substring(5, comma).lowercase(Locale.ROOT)
            if (!meta.startsWith("image/") || !meta.contains(";base64")) return null
            val payload = raw.substring(comma + 1).trim()
            return runCatching { Base64.getDecoder().decode(payload) }.getOrNull()
        }

        private fun toDataUri(ref: ImageGenRefInput): String {
            val b64 = Base64.getEncoder().encodeToString(ref.bytes)
            val safeMime = ref.mime.ifBlank { "image/jpeg" }
            return "data:$safeMime;base64,$b64"
        }
    }

    private fun readBounded(stream: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (true) {
            val n = stream.read(buf, 0, minOf(buf.size, limit + 1 - total))
            if (n < 0) break
            total += n
            require(total <= limit) { "响应超过大小上限" }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun safeError(status: Int, body: String, secret: String): String {
        val msg = runCatching {
            val o = JSONObject(body)
            o.optJSONObject("error")?.optString("message").orEmpty()
                .ifBlank { o.optString("message", "") }
        }.getOrDefault("")
        val secrets = if (secret.isBlank()) emptyList() else listOf(secret)
        return Diagnostics.redact(msg.ifBlank { "HTTP $status" }, secrets).take(180)
    }

    private fun useOkHttpForService(): Boolean = httpClient != null || factory === AppServices.defaultImageGenConnections
    private fun useOkHttpForImageDownload(): Boolean = httpClient != null || urlFactory === AppServices.defaultImageGenUrlConnections

    private fun buildDns(allowLoopbackOnly: Boolean): Dns {
        val rawResolver = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val list = dns(hostname)
                if (list.isEmpty()) throw UnknownHostException(hostname)
                return list
            }
        }
        return if (allowLoopbackOnly) {
            object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addrs = rawResolver.lookup(hostname)
                    if (addrs.any { !it.isLoopbackAddress }) throw PublicAddressDenied()
                    return addrs
                }
            }
        } else {
            PublicWeb.publicDns(rawResolver)
        }
    }

    private fun buildOkHttpClient(timeoutMs: Long, allowLoopbackOnly: Boolean): OkHttpClient {
        val base = httpClient ?: OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
        return base.newBuilder()
            .dns(buildDns(allowLoopbackOnly))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(minOf(timeoutMs, 15_000L), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs + 5_000L, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun oneShotBytes(bytes: ByteArray, mediaType: MediaType): RequestBody = object : RequestBody() {
        override fun contentType() = mediaType
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: okio.BufferedSink) { sink.write(bytes) }
    }

    private fun oneShotMultipart(inner: MultipartBody): RequestBody = object : RequestBody() {
        override fun contentType() = inner.contentType()
        override fun contentLength() = inner.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: okio.BufferedSink) { inner.writeTo(sink) }
    }

    private fun executeRequest(
        method: String,
        urlStr: String,
        headers: Map<String, String>,
        timeoutMs: Long,
        readLimit: Int,
        body: ByteArray? = null,
        contentType: String? = null,
        multipartBody: RequestBody? = null,
        useUrlFactory: Boolean = false,
        allowLoopbackOnly: Boolean = false,
    ): HttpResponse {
        val useOk = if (useUrlFactory) useOkHttpForImageDownload() else useOkHttpForService()
        if (useOk) {
            val client = buildOkHttpClient(timeoutMs, allowLoopbackOnly)
            val reqBody: RequestBody? = when {
                multipartBody != null -> multipartBody
                body != null -> oneShotBytes(body, (contentType ?: "application/json; charset=utf-8").toMediaType())
                method == "POST" -> oneShotBytes(ByteArray(0), (contentType ?: "application/json; charset=utf-8").toMediaType())
                else -> null
            }
            val builder = Request.Builder().url(urlStr).method(method, reqBody)
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.build()).execute().use { resp ->
                val code = resp.code
                val stream = resp.body.byteStream()
                val bytes = if (code in 200..299) {
                    readBounded(stream, readLimit)
                } else {
                    ByteArray(0)
                }
                val err = if (code !in 200..299 && code !in 300..399) {
                    runCatching { String(readBounded(stream, ERROR_BODY_CAP), Charsets.UTF_8) }.getOrDefault("")
                } else ""
                return HttpResponse(code, bytes, err)
            }
        }
        val activeFactory = if (useUrlFactory) urlFactory else factory
        var conn: HttpsURLConnection? = null
        try {
            conn = activeFactory.open(URL(urlStr))
            conn.instanceFollowRedirects = false
            conn.connectTimeout = minOf(timeoutMs.toInt(), 15_000)
            conn.readTimeout = timeoutMs.toInt()
            conn.requestMethod = method
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (multipartBody != null) {
                conn.doOutput = true
                multipartBody.contentType()?.let { conn.setRequestProperty("Content-Type", it.toString()) }
                val buf = okio.Buffer()
                multipartBody.writeTo(buf)
                val rawBytes = buf.readByteArray()
                conn.setFixedLengthStreamingMode(rawBytes.size)
                conn.outputStream.use { it.write(rawBytes) }
            } else if (body != null) {
                conn.doOutput = true
                if (!contentType.isNullOrBlank()) conn.setRequestProperty("Content-Type", contentType)
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val bytes = if (code in 200..299) {
                conn.inputStream.use { readBounded(it, readLimit) }
            } else ByteArray(0)
            val err = if (code !in 200..299 && code !in 300..399) {
                runCatching { conn.errorStream?.use { String(readBounded(it, ERROR_BODY_CAP), Charsets.UTF_8) } }.getOrNull().orEmpty()
            } else ""
            return HttpResponse(code, bytes, err)
        } finally {
            conn?.disconnect()
        }
    }

    private fun baseHeaders(secret: String?, accept: String = "application/json", extra: Map<String, String> = emptyMap()): Map<String, String> =
        buildMap {
            put("User-Agent", USER_AGENT)
            put("Accept", accept)
            if (!secret.isNullOrBlank()) put("Authorization", "Bearer $secret")
            putAll(extra)
        }

    fun fetchModels(service: ImageGenService, secret: String): ImageGenModelsResult {
        if (secret.isNotBlank()) Diagnostics.registerSecret(secret)
        urlError(service.baseUrl)?.let { return ImageGenModelsResult.Failure(it) }
        val url = modelsEndpoint(service.baseUrl, service.legacyEndpoint)
        val allowLoopback = isServiceLoopback(service.baseUrl)
        return try {
            val resp = executeRequest(
                method = "GET",
                urlStr = url,
                headers = baseHeaders(secret),
                timeoutMs = GET_TIMEOUT_MS,
                readLimit = 1024 * 1024,
                allowLoopbackOnly = allowLoopback,
            )
            if (resp.code in 300..399) return ImageGenModelsResult.Failure("服务返回重定向，已停止", resp.code)
            if (resp.code !in 200..299) return ImageGenModelsResult.Failure(safeError(resp.code, resp.errorBody, secret), resp.code)
            val raw = String(resp.body, Charsets.UTF_8).trim()
            if (raw.isEmpty()) return ImageGenModelsResult.Failure("服务返回空响应", resp.code)
            val json = JSONObject(raw)
            val data = json.optJSONArray("data")
            val models = buildList {
                if (data != null) {
                    for (i in 0 until data.length()) {
                        val id = data.optJSONObject(i)?.optString("id", "")?.trim().orEmpty()
                        if (id.isNotEmpty() && id !in this) add(id)
                    }
                }
            }
            ImageGenModelsResult.Success(models)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SocketTimeoutException) {
            ImageGenModelsResult.Failure("连接超时，请稍后重试")
        } catch (e: Exception) {
            val detail = Diagnostics.redact(e.message ?: e.javaClass.simpleName, if (secret.isBlank()) emptyList() else listOf(secret)).take(120)
            ImageGenModelsResult.Failure("连接失败：$detail")
        }
    }

    suspend fun generate(
        service: ImageGenService,
        secret: String,
        prompt: String,
        size: String = "",
        count: Int = 1,
        refImages: List<ImageGenRefInput> = emptyList(),
        onJobCreated: suspend (String) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): ImageGenResult {
        if (secret.isNotBlank()) Diagnostics.registerSecret(secret)
        urlError(service.baseUrl)?.let { return ImageGenResult.Failure(it) }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty() || cleanPrompt.length > 1500) {
            return ImageGenResult.Failure("画面描述长度须在 1～1500 字之间")
        }
        val cleanCount = count.coerceIn(1, 4)
        val cleanSize = size.trim()
        val parsedBase = parseServiceUrl(service.baseUrl) ?: return ImageGenResult.Failure("画图服务地址无效")
        val provider = detectProvider(parsedBase)
        val baseGenUrl = generationEndpoint(service.baseUrl, service.legacyEndpoint)
        val allowLoopback = isLoopbackHost(parsedBase.host)
        val normalizedRefMode = ImageGenService.normalizeRefMode(service.refMode)
        val isOpenAiGenPath = run {
            val p = baseGenUrl.toHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
            p.endsWith("/images/generations") || p.endsWith("/images/edits")
        }
        val useMultipart = refImages.isNotEmpty() && when (provider) {
            ProviderKind.ARK, ProviderKind.MODELSCOPE -> false
            ProviderKind.GENERIC -> when (normalizedRefMode) {
                ImageGenService.REF_MODE_MULTIPART -> true
                ImageGenService.REF_MODE_JSON -> false
                else -> isOpenAiGenPath
            }
        }
        val postUrl = if (useMultipart) editsEndpoint(baseGenUrl) else baseGenUrl
        val extraHeaders = buildMap {
            if (provider == ProviderKind.MODELSCOPE) put("X-ModelScope-Async-Mode", "true")
            else put("Prefer", "respond-async")
        }

        val multipartBody: RequestBody?
        val jsonBytes: ByteArray?
        if (useMultipart) {
            val mb = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", service.modelId)
                .addFormDataPart("prompt", cleanPrompt)
            if (cleanSize.isNotEmpty()) mb.addFormDataPart("size", cleanSize)
            if (cleanCount > 1) mb.addFormDataPart("n", cleanCount.toString())
            refImages.forEachIndexed { idx, ref ->
                val partName = if (refImages.size == 1) "image" else "image[]"
                mb.addFormDataPart(
                    partName,
                    ref.name.ifBlank { "ref-$idx.jpg" },
                    oneShotBytes(ref.bytes, ref.mime.ifBlank { "image/jpeg" }.toMediaType()),
                )
            }
            multipartBody = oneShotMultipart(mb.build())
            jsonBytes = null
        } else {
            val obj = JSONObject()
                .put("model", service.modelId)
                .put("prompt", cleanPrompt)
            if (cleanSize.isNotEmpty()) obj.put("size", cleanSize)
            if (cleanCount > 1) {
                if (provider == ProviderKind.ARK) {
                    obj.put("sequential_image_generation", "auto")
                    obj.put("sequential_image_generation_options", JSONObject().put("max_images", cleanCount))
                } else {
                    obj.put("n", cleanCount)
                }
            }
            if (refImages.isNotEmpty()) {
                val uris = refImages.map(::toDataUri)
                val fieldName = if (provider == ProviderKind.MODELSCOPE) "image_url" else "image"
                if (uris.size == 1) obj.put(fieldName, uris.first())
                else obj.put(fieldName, JSONArray(uris))
            }
            multipartBody = null
            jsonBytes = obj.toString().toByteArray(Charsets.UTF_8)
        }

        var activePollUrl: String? = null
        try {
            currentCoroutineContext().ensureActive()
            if (cancelled()) return ImageGenResult.Failure("已取消画图", cancelled = true)
            val resp = executeRequest(
                method = "POST",
                urlStr = postUrl,
                headers = baseHeaders(secret, extra = extraHeaders),
                timeoutMs = POST_TIMEOUT_MS,
                readLimit = MAX_JSON_BODY_BYTES,
                body = jsonBytes,
                contentType = if (jsonBytes != null) "application/json; charset=utf-8" else null,
                multipartBody = multipartBody,
                allowLoopbackOnly = allowLoopback,
            )
            if (resp.code in 300..399) return ImageGenResult.Failure("服务返回重定向，已停止", resp.code)
            if (resp.code == 202) {
                val raw = String(resp.body, Charsets.UTF_8)
                val json = JSONObject(raw)
                val rawPoll = json.optString("poll_url", "")
                if (rawPoll.isNotBlank()) {
                    val (pollPath, fullPollUrl) = validatePollPath(service.baseUrl, rawPoll)
                        ?: return ImageGenResult.Failure("异步任务地址不符合安全要求", resp.code)
                    activePollUrl = fullPollUrl
                    onJobCreated(pollPath)
                    return pollUntilDone(service, fullPollUrl, pollPath, secret, cleanCount, allowLoopback, isModelScope = false, cancelled = cancelled)
                }
                val taskId = json.optString("task_id", "").trim()
                if (provider == ProviderKind.MODELSCOPE && taskId.isNotEmpty()) {
                    val taskUrl = modelScopeTaskUrl(service.baseUrl, taskId)
                        ?: return ImageGenResult.Failure("异步任务地址不符合安全要求", resp.code)
                    return pollUntilDone(service, taskUrl, null, secret, cleanCount, allowLoopback, isModelScope = true, cancelled = cancelled)
                }
                return ImageGenResult.Failure("异步任务地址不符合安全要求", resp.code)
            }
            if (resp.code !in 200..299) {
                return ImageGenResult.Failure(safeError(resp.code, resp.errorBody, secret), resp.code)
            }
            val json = JSONObject(String(resp.body, Charsets.UTF_8))
            if (provider == ProviderKind.MODELSCOPE && !hasAnyImageArray(json)) {
                val taskId = json.optString("task_id", "").trim()
                if (taskId.isNotEmpty()) {
                    val taskUrl = modelScopeTaskUrl(service.baseUrl, taskId)
                        ?: return ImageGenResult.Failure("异步任务地址不符合安全要求", resp.code)
                    return pollUntilDone(service, taskUrl, null, secret, cleanCount, allowLoopback, isModelScope = true, cancelled = cancelled)
                }
            }
            return decodeImagePayload(json, service.baseUrl, secret, null, cleanCount)
        } catch (e: CancellationException) {
            activePollUrl?.let { sendCancelDelete(it, secret, allowLoopback) }
            throw e
        } catch (_: SocketTimeoutException) {
            // POST timeout MUST NEVER auto-retry (avoids double billing or GPU queue saturation).
            return ImageGenResult.Failure("画图请求超时，已停止且不会自动重试")
        } catch (e: Exception) {
            val secrets = if (secret.isBlank()) emptyList() else listOf(secret)
            val detail = Diagnostics.redact(e.message ?: e.javaClass.simpleName, secrets).take(120)
            return ImageGenResult.Failure("画图失败：$detail")
        }
    }

    private fun hasAnyImageArray(json: JSONObject): Boolean =
        (json.optJSONArray("data")?.length() ?: 0) > 0 ||
            (json.optJSONArray("images")?.length() ?: 0) > 0 ||
            (json.optJSONArray("output_images")?.length() ?: 0) > 0

    private suspend fun pollUntilDone(
        service: ImageGenService,
        fullPollUrl: String,
        pollPath: String?,
        secret: String,
        expectedCount: Int,
        allowLoopback: Boolean,
        isModelScope: Boolean,
        cancelled: () -> Boolean,
    ): ImageGenResult {
        val started = clockMs()
        var consecutiveTransient = 0
        val extraHeaders = if (isModelScope) mapOf("X-ModelScope-Task-Type" to "image_generation") else emptyMap()
        while (true) {
            if (cancelled()) {
                if (!isModelScope) sendCancelDelete(fullPollUrl, secret, allowLoopback)
                return ImageGenResult.Failure("已取消画图", cancelled = true)
            }
            currentCoroutineContext().ensureActive()
            if (clockMs() - started > maxPollMs) {
                if (!isModelScope) sendCancelDelete(fullPollUrl, secret, allowLoopback)
                return ImageGenResult.Failure("画图等待超时，已停止")
            }
            if (pollIntervalMs > 0L) delay(pollIntervalMs)
            if (cancelled()) {
                if (!isModelScope) sendCancelDelete(fullPollUrl, secret, allowLoopback)
                return ImageGenResult.Failure("已取消画图", cancelled = true)
            }
            try {
                val resp = executeRequest(
                    method = "GET",
                    urlStr = fullPollUrl,
                    headers = baseHeaders(secret, extra = extraHeaders),
                    timeoutMs = GET_TIMEOUT_MS,
                    readLimit = MAX_JSON_BODY_BYTES,
                    allowLoopbackOnly = allowLoopback,
                )
                if (resp.code in 300..399) return ImageGenResult.Failure("轮询返回重定向，已停止", resp.code)
                if (resp.code == 202) {
                    consecutiveTransient = 0
                    continue
                }
                if (resp.code in TRANSIENT_POLL_STATUSES) {
                    consecutiveTransient++
                    if (consecutiveTransient > maxTransientPollErrors || clockMs() - started > maxPollMs) {
                        return ImageGenResult.Failure(safeError(resp.code, resp.errorBody, secret), resp.code)
                    }
                    if (pollIntervalMs > 0L) delay(minOf(pollIntervalMs * consecutiveTransient, 10_000L))
                    continue
                }
                if (resp.code !in 200..299) {
                    return ImageGenResult.Failure(safeError(resp.code, resp.errorBody, secret), resp.code)
                }
                val json = JSONObject(String(resp.body, Charsets.UTF_8))
                consecutiveTransient = 0
                val state = json.optString("task_status", json.optString("status", "")).lowercase(Locale.ROOT)
                when (state) {
                    "queued", "pending", "running", "processing" -> continue
                    "failed", "error" -> return ImageGenResult.Failure(extractPollError(json, secret))
                    "cancelled", "canceled" -> return ImageGenResult.Failure("已取消画图", cancelled = true)
                    else -> {
                        val inner = json.optJSONObject("result") ?: json
                        return decodeImagePayload(inner, service.baseUrl, secret, pollPath, expectedCount)
                    }
                }
            } catch (e: CancellationException) {
                if (!isModelScope) sendCancelDelete(fullPollUrl, secret, allowLoopback)
                throw e
            } catch (_: IOException) {
                if (cancelled()) {
                    if (!isModelScope) sendCancelDelete(fullPollUrl, secret, allowLoopback)
                    return ImageGenResult.Failure("已取消画图", cancelled = true)
                }
                consecutiveTransient++
                if (consecutiveTransient > maxTransientPollErrors || clockMs() - started > maxPollMs) {
                    return ImageGenResult.Failure("轮询画图进度超时，网络不稳定，请稍后重试")
                }
                if (pollIntervalMs > 0L) delay(minOf(pollIntervalMs * consecutiveTransient, 10_000L))
                continue
            }
        }
    }

    internal fun sendCancelDelete(fullPollUrl: String, secret: String, allowLoopback: Boolean = false) {
        try {
            executeRequest(
                method = "DELETE",
                urlStr = fullPollUrl,
                headers = baseHeaders(secret),
                timeoutMs = 8_000L,
                readLimit = 8192,
                allowLoopbackOnly = allowLoopback,
            )
        } catch (_: Exception) {
            // Best-effort remote cancellation only.
        }
    }

    internal fun cancelPollPath(service: ImageGenService, secret: String, pollPath: String) {
        if (service.hasKey && secret.isBlank()) return
        val (_, fullUrl) = validatePollPath(service.baseUrl, pollPath) ?: return
        sendCancelDelete(fullUrl, secret, isServiceLoopback(service.baseUrl))
    }

    private fun decodeImagePayload(
        json: JSONObject,
        serviceBaseUrl: String,
        secret: String,
        pollPath: String?,
        expectedCount: Int,
    ): ImageGenResult {
        val arr = json.optJSONArray("data")?.takeIf { it.length() > 0 }
            ?: json.optJSONArray("images")?.takeIf { it.length() > 0 }
            ?: json.optJSONArray("output_images")?.takeIf { it.length() > 0 }
            ?: return ImageGenResult.Failure("返回缺少图片数据")
        val limit = expectedCount.coerceIn(1, 4)
        val collected = mutableListOf<PendingChatImage>()
        try {
            val take = minOf(arr.length(), limit)
            for (i in 0 until take) {
                val elem = arr.opt(i)
                val bytes = when (elem) {
                    is JSONObject -> {
                        val b64 = elem.optString("b64_json", "").trim()
                        val url = elem.optString("url", "").trim()
                        when {
                            b64.isNotEmpty() -> {
                                parseDataUri(b64) ?: runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                                    ?: return cleanFail(collected, "图片数据解码失败")
                            }
                            url.isNotEmpty() -> {
                                parseDataUri(url) ?: when (val downloaded = downloadPublicImage(url, secret, serviceBaseUrl)) {
                                    is ByteArray -> downloaded
                                    is String -> return cleanFail(collected, downloaded)
                                    else -> return cleanFail(collected, "图片下载失败")
                                }
                            }
                            else -> return cleanFail(collected, "返回缺少图片内容或地址")
                        }
                    }
                    is String -> {
                        val raw = elem.trim()
                        if (raw.isEmpty()) return cleanFail(collected, "返回缺少图片内容或地址")
                        parseDataUri(raw) ?: when (val downloaded = downloadPublicImage(raw, secret, serviceBaseUrl)) {
                            is ByteArray -> downloaded
                            is String -> return cleanFail(collected, downloaded)
                            else -> return cleanFail(collected, "图片下载失败")
                        }
                    }
                    else -> return cleanFail(collected, "返回缺少图片数据")
                }
                if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) {
                    return cleanFail(collected, "图片大小超过 10 MiB 上限")
                }
                when (val imported = inspectAndStoreTemp(bytes, pollPath)) {
                    is ImageGenResult.Success -> collected += imported.images
                    is ImageGenResult.Failure -> return cleanFail(collected, imported.message)
                }
            }
            if (collected.isEmpty()) return ImageGenResult.Failure("返回缺少图片数据")
            return ImageGenResult.Success(collected, pollPath)
        } catch (e: Throwable) {
            collected.forEach { runCatching { it.close() } }
            return if (e is OutOfMemoryError) ImageGenResult.Failure("内存不足，无法处理图片")
            else ImageGenResult.Failure(e.message?.take(80) ?: "图片格式不支持")
        }
    }

    private fun cleanFail(collected: MutableList<PendingChatImage>, message: String): ImageGenResult.Failure {
        collected.forEach { runCatching { it.close() } }
        return ImageGenResult.Failure(message)
    }

    /**
     * Downloads result image URL with NO Authorization header, NO redirects, <= 10 MiB, preserving signed query params.
     * - Public hostnames resolve via PublicWeb.publicDns (VPN FakeIP 198.18.0.0/15 allowed over TLS; private/rebind mixes denied).
     * - Literal private/FakeIP addresses are always denied.
     * - Loopback image URLs are allowed strictly when serviceBaseUrl itself is loopback AND origin matches exactly.
     */
    internal fun downloadPublicImage(rawUrl: String, secretForRedaction: String, serviceBaseUrl: String = ""): Any {
        val clean = rawUrl.trim()
        if (clean.isEmpty() || clean.length > 4096 || clean.contains('#') ||
            clean.any { it.isWhitespace() || it.code < 32 || it.code == 127 }
        ) return "图片地址不安全"
        val parsed = clean.toHttpUrlOrNull() ?: return "图片地址无效"
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return "图片地址不安全"
        val host = parsed.host.trim('[', ']').lowercase(Locale.ROOT)
        if (host.isEmpty() || host.endsWith('.')) return "图片地址无效"

        val loopbackService = serviceBaseUrl.isNotBlank() && isServiceLoopback(serviceBaseUrl)
        val sameOriginLoopback = loopbackService && isLoopbackHost(host) && sameOrigin(serviceBaseUrl, clean)

        if (!sameOriginLoopback) {
            if (parsed.scheme != "https") return "图片地址不安全"
            if (isLoopbackHost(host)) return "图片地址指向非公网网络，已拒绝下载"
            if (isLiteralIp(host)) {
                val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return "图片地址无效"
                if (!PublicWeb.publicAddress(addr)) return "图片地址指向非公网网络，已拒绝下载"
            }
            val resolved = runCatching { buildDns(allowLoopbackOnly = false).lookup(host) }.getOrNull()
                ?: return "图片地址指向非公网网络，已拒绝下载"
            if (resolved.isEmpty()) return "图片地址指向非公网网络，已拒绝下载"
        } else {
            val resolved = runCatching { buildDns(allowLoopbackOnly = true).lookup(host) }.getOrNull()
                ?: return "图片地址指向非公网网络，已拒绝下载"
            if (resolved.isEmpty()) return "图片地址指向非公网网络，已拒绝下载"
        }

        return try {
            val resp = executeRequest(
                method = "GET",
                urlStr = clean,
                headers = baseHeaders(secret = null, accept = "image/*,*/*"),
                timeoutMs = GET_TIMEOUT_MS,
                readLimit = MAX_IMAGE_BYTES,
                useUrlFactory = true,
                allowLoopbackOnly = sameOriginLoopback,
            )
            if (resp.code in 300..399) return "图片地址返回重定向，已拒绝"
            if (resp.code !in 200..299) return "图片下载失败（HTTP ${resp.code}）"
            if (resp.body.isEmpty()) "图片内容为空" else resp.body
        } catch (e: PublicAddressDenied) {
            "图片地址指向非公网网络，已拒绝下载"
        } catch (e: Exception) {
            val secrets = if (secretForRedaction.isBlank()) emptyList() else listOf(secretForRedaction)
            val detail = Diagnostics.redact(e.message ?: e.javaClass.simpleName, secrets).take(80)
            "图片下载失败：$detail"
        }
    }

    private fun inspectAndStoreTemp(bytes: ByteArray, pollPath: String?): ImageGenResult {
        imageImporter?.let { return it(bytes, pollPath) }
        val dir = ImageDisk.directory()
        val temp = File.createTempFile("image-gen-", ".image", ImageDisk.root(dir))
        return try {
            temp.writeBytes(bytes)
            val source = ImageSource(temp)
            val info = ChatImages.inspect(source)
            ImagePixels.preview(source, 1024).recycle()
            ImageGenResult.Success(listOf(PendingChatImage(info.mime, temp, info.width, info.height)), pollPath)
        } catch (e: Throwable) {
            temp.delete()
            if (e is OutOfMemoryError) ImageGenResult.Failure("内存不足，无法处理图片")
            else ImageGenResult.Failure(e.message?.take(80) ?: "图片格式不支持")
        }
    }
}
