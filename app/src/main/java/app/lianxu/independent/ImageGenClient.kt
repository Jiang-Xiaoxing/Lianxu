package app.lianxu.independent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

internal sealed interface ImageGenModelsResult {
    data class Success(val models: List<String>) : ImageGenModelsResult
    data class Failure(val message: String, val status: Int? = null) : ImageGenModelsResult
}

internal sealed interface ImageGenResult {
    data class Success(val image: PendingChatImage, val pollPath: String? = null) : ImageGenResult
    data class Failure(val message: String, val status: Int? = null, val cancelled: Boolean = false) : ImageGenResult
}

/** Secure OpenAI-compatible image generation client supporting 200 b64/url and 202 same-origin polling. */
internal class ImageGenClient(
    private val factory: HttpsConnectionFactory = AppServices.imageGenConnections,
    private val urlFactory: HttpsConnectionFactory = AppServices.imageGenUrlConnections,
    private val dns: (String) -> List<InetAddress> = AppServices.imageGenDns,
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val maxPollMs: Long = MAX_POLL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val imageImporter: ((ByteArray, String?) -> ImageGenResult)? = null,
    private val maxTransientPollErrors: Int = MAX_TRANSIENT_POLL_ERRORS,
) {
    companion object {
        const val USER_AGENT = "Lianxu (Android; companion-chat)"
        const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
        const val POLL_INTERVAL_MS = 2500L
        const val MAX_POLL_MS = 480_000L
        const val MAX_TRANSIENT_POLL_ERRORS = 6
        private const val POST_TIMEOUT_MS = 120_000
        private const val GET_TIMEOUT_MS = 20_000
        private const val ERROR_BODY_CAP = 8192
        private val TRANSIENT_POLL_STATUSES = setOf(408, 429, 502, 503, 504, 520, 521, 522, 523, 524)
        val POLL_PATH_REGEX = Regex("^/v1/images/jobs/job_[0-9a-f]{24}$")

        internal fun sizeForAspect(aspect: String): String = when (aspect.lowercase(Locale.ROOT)) {
            "square" -> "1024x1024"
            "landscape" -> "1536x1024"
            else -> "1024x1536"
        }

        internal fun extractPollError(json: JSONObject, secret: String): String {
            val nested = json.optJSONObject("error")
            val raw = when {
                nested != null -> nested.optString("message", "").ifBlank { "画图失败" }
                json.isNull("error") -> "画图失败"
                else -> json.optString("error", "画图失败").ifBlank { "画图失败" }
            }
            return Diagnostics.redact(raw, listOf(secret)).take(120)
        }

        internal fun isPublicAddress(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress || addr.isMulticastAddress
            ) return false
            val bytes = addr.address
            if (addr is Inet4Address && bytes.size == 4) {
                val b0 = bytes[0].toInt() and 0xff
                val b1 = bytes[1].toInt() and 0xff
                if (b0 == 0 || b0 == 10 || b0 == 127) return false
                if (b0 == 100 && b1 in 64..127) return false // CGNAT 100.64.0.0/10
                if (b0 == 169 && b1 == 254) return false     // Link-local
                if (b0 == 172 && b1 in 16..31) return false  // RFC1918
                if (b0 == 192 && b1 == 168) return false     // RFC1918
                if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // FakeIP / benchmark 198.18.0.0/15
                if (b0 >= 224) return false
                return true
            }
            if (addr is Inet6Address && bytes.size == 16) {
                val b0 = bytes[0].toInt() and 0xff
                if ((b0 and 0xfe) == 0xfc) return false // ULA fc00::/7
                // Reject IPv4-mapped IPv6 wrapping non-public IPv4 (::ffff:a.b.c.d).
                val isMapped = (0 until 10).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xff) == 0xff && (bytes[11].toInt() and 0xff) == 0xff
                if (isMapped) {
                    val v4 = InetAddress.getByAddress(bytes.copyOfRange(12, 16))
                    return isPublicAddress(v4)
                }
                return true
            }
            return false
        }

        private fun originOf(raw: String): Triple<String, String, Int>? = runCatching {
            val u = URI(raw.trim())
            val scheme = u.scheme?.lowercase(Locale.ROOT).orEmpty()
            val host = u.host?.lowercase(Locale.ROOT).orEmpty()
            if (scheme != "https" || host.isEmpty()) return null
            val port = if (u.port == -1) 443 else u.port
            Triple(scheme, host, port)
        }.getOrNull()

        /** Validates relative or same-origin poll_url strictly matching ^/v1/images/jobs/job_[0-9a-f]{24}$. */
        internal fun validatePollPath(baseUrl: String, pollUrl: String): Pair<String, String>? {
            val raw = pollUrl.trim()
            if (raw.isEmpty() || raw.any { it.isWhitespace() || it.code < 32 }) return null
            val baseOrigin = originOf(baseUrl) ?: return null
            val parsed = runCatching { URI(raw) }.getOrNull() ?: return null
            val path = if (parsed.scheme == null && parsed.host == null) {
                if (parsed.rawQuery != null || parsed.rawFragment != null || parsed.rawUserInfo != null) return null
                parsed.rawPath.orEmpty()
            } else {
                val pollOrigin = originOf(raw) ?: return null
                if (pollOrigin != baseOrigin) return null
                if (parsed.rawQuery != null || parsed.rawFragment != null || parsed.rawUserInfo != null) return null
                parsed.rawPath.orEmpty()
            }
            if (!POLL_PATH_REGEX.matches(path)) return null
            val portSuffix = if (baseOrigin.third == 443) "" else ":${baseOrigin.third}"
            return path to "${baseOrigin.first}://${baseOrigin.second}$portSuffix$path"
        }

        internal fun endpoint(baseUrl: String, suffix: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            return if (clean.endsWith("/v1")) clean + suffix else "$clean/v1$suffix"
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
        val redacted = Diagnostics.redact(msg.ifBlank { "HTTP $status" }, listOf(secret)).take(180)
        return redacted
    }

    private fun configure(conn: HttpsURLConnection, method: String, secret: String?, timeoutMs: Int) {
        conn.instanceFollowRedirects = false
        conn.connectTimeout = minOf(timeoutMs, 15_000)
        conn.readTimeout = timeoutMs
        conn.requestMethod = method
        conn.setRequestProperty("User-Agent", USER_AGENT)
        conn.setRequestProperty("Accept", "application/json")
        if (!secret.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $secret")
    }

    fun fetchModels(service: ImageGenService, secret: String): ImageGenModelsResult {
        Diagnostics.registerSecret(secret)
        ConfigRules.urlError(service.baseUrl)?.let { return ImageGenModelsResult.Failure(it) }
        val url = endpoint(service.baseUrl, "/models")
        var conn: HttpsURLConnection? = null
        return try {
            conn = factory.open(URL(url))
            configure(conn, "GET", secret, GET_TIMEOUT_MS)
            val status = conn.responseCode
            if (status in 300..399) return ImageGenModelsResult.Failure("服务返回重定向，已停止", status)
            if (status !in 200..299) {
                val err = runCatching { conn.errorStream?.use { String(readBounded(it, ERROR_BODY_CAP), Charsets.UTF_8) } }.getOrNull().orEmpty()
                return ImageGenModelsResult.Failure(safeError(status, err, secret), status)
            }
            val raw = conn.inputStream.use { String(readBounded(it, 1024 * 1024), Charsets.UTF_8) }.trim()
            if (raw.isEmpty()) return ImageGenModelsResult.Failure("服务返回空响应", status)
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
            val detail = Diagnostics.redact(e.message ?: e.javaClass.simpleName, listOf(secret)).take(120)
            ImageGenModelsResult.Failure("连接失败：$detail")
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun generate(
        service: ImageGenService,
        secret: String,
        prompt: String,
        aspect: String,
        onJobCreated: suspend (String) -> Unit = {},
        cancelled: () -> Boolean = { false },
    ): ImageGenResult {
        Diagnostics.registerSecret(secret)
        ConfigRules.urlError(service.baseUrl)?.let { return ImageGenResult.Failure(it) }
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty() || cleanPrompt.length > 1500) {
            return ImageGenResult.Failure("画面描述长度须在 1～1500 字之间")
        }
        val postUrl = endpoint(service.baseUrl, "/images/generations")
        val payload = JSONObject()
            .put("model", service.modelId)
            .put("prompt", cleanPrompt)
            .put("response_format", "b64_json")
            .put("size", sizeForAspect(aspect))
            .toString()
            .toByteArray(Charsets.UTF_8)

        var activePollUrl: String? = null
        var conn: HttpsURLConnection? = null
        try {
            currentCoroutineContext().ensureActive()
            if (cancelled()) return ImageGenResult.Failure("已取消画图", cancelled = true)
            conn = factory.open(URL(postUrl))
            configure(conn, "POST", secret, POST_TIMEOUT_MS)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Prefer", "respond-async")
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }

            val status = conn.responseCode
            if (status in 300..399) return ImageGenResult.Failure("服务返回重定向，已停止", status)
            if (status == 202) {
                val raw = conn.inputStream.use { String(readBounded(it, 65536), Charsets.UTF_8) }
                val json = JSONObject(raw)
                val rawPoll = json.optString("poll_url", "")
                val (pollPath, fullPollUrl) = validatePollPath(service.baseUrl, rawPoll)
                    ?: return ImageGenResult.Failure("异步任务地址不符合安全要求", status)
                activePollUrl = fullPollUrl
                onJobCreated(pollPath)
                conn.disconnect()
                conn = null
                return pollUntilDone(fullPollUrl, pollPath, secret, cancelled)
            }
            if (status !in 200..299) {
                val err = runCatching { conn.errorStream?.use { String(readBounded(it, ERROR_BODY_CAP), Charsets.UTF_8) } }.getOrNull().orEmpty()
                return ImageGenResult.Failure(safeError(status, err, secret), status)
            }
            val raw = conn.inputStream.use { String(readBounded(it, MAX_IMAGE_BYTES * 2), Charsets.UTF_8) }
            return decodeImagePayload(JSONObject(raw), secret, null)
        } catch (e: CancellationException) {
            activePollUrl?.let { sendCancelDelete(it, secret) }
            throw e
        } catch (_: SocketTimeoutException) {
            // POST timeout MUST NEVER auto-retry (avoids double billing or GPU queue saturation).
            return ImageGenResult.Failure("画图请求超时，已停止且不会自动重试")
        } catch (e: Exception) {
            val detail = Diagnostics.redact(e.message ?: e.javaClass.simpleName, listOf(secret)).take(120)
            return ImageGenResult.Failure("画图失败：$detail")
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun pollUntilDone(
        fullPollUrl: String,
        pollPath: String,
        secret: String,
        cancelled: () -> Boolean,
    ): ImageGenResult {
        val started = clockMs()
        var consecutiveTransient = 0
        while (true) {
            if (cancelled()) {
                sendCancelDelete(fullPollUrl, secret)
                return ImageGenResult.Failure("已取消画图", cancelled = true)
            }
            currentCoroutineContext().ensureActive()
            if (clockMs() - started > maxPollMs) {
                sendCancelDelete(fullPollUrl, secret)
                return ImageGenResult.Failure("画图等待超时，已停止")
            }
            if (pollIntervalMs > 0L) delay(pollIntervalMs)
            if (cancelled()) {
                sendCancelDelete(fullPollUrl, secret)
                return ImageGenResult.Failure("已取消画图", cancelled = true)
            }
            var conn: HttpsURLConnection? = null
            try {
                conn = factory.open(URL(fullPollUrl))
                configure(conn, "GET", secret, GET_TIMEOUT_MS)
                val status = conn.responseCode
                if (status in 300..399) return ImageGenResult.Failure("轮询返回重定向，已停止", status)
                if (status == 202) {
                    consecutiveTransient = 0
                    continue
                }
                if (status in TRANSIENT_POLL_STATUSES) {
                    val err = runCatching { conn.errorStream?.use { String(readBounded(it, ERROR_BODY_CAP), Charsets.UTF_8) } }.getOrNull().orEmpty()
                    consecutiveTransient++
                    if (consecutiveTransient > maxTransientPollErrors || clockMs() - started > maxPollMs) {
                        return ImageGenResult.Failure(safeError(status, err, secret), status)
                    }
                    if (pollIntervalMs > 0L) delay(minOf(pollIntervalMs * consecutiveTransient, 10_000L))
                    continue
                }
                if (status !in 200..299) {
                    val err = runCatching { conn.errorStream?.use { String(readBounded(it, ERROR_BODY_CAP), Charsets.UTF_8) } }.getOrNull().orEmpty()
                    return ImageGenResult.Failure(safeError(status, err, secret), status)
                }
                val raw = conn.inputStream.use { String(readBounded(it, MAX_IMAGE_BYTES * 2), Charsets.UTF_8) }
                val json = JSONObject(raw)
                consecutiveTransient = 0
                val state = json.optString("status", "").lowercase(Locale.ROOT)
                when (state) {
                    "queued", "pending", "running", "processing" -> continue
                    "failed", "error" -> {
                        return ImageGenResult.Failure(extractPollError(json, secret))
                    }
                    "cancelled", "canceled" -> return ImageGenResult.Failure("已取消画图", cancelled = true)
                    else -> {
                        val inner = json.optJSONObject("result") ?: json
                        return decodeImagePayload(inner, secret, pollPath)
                    }
                }
            } catch (e: CancellationException) {
                sendCancelDelete(fullPollUrl, secret)
                throw e
            } catch (_: IOException) {
                if (cancelled()) {
                    sendCancelDelete(fullPollUrl, secret)
                    return ImageGenResult.Failure("已取消画图", cancelled = true)
                }
                consecutiveTransient++
                if (consecutiveTransient > maxTransientPollErrors || clockMs() - started > maxPollMs) {
                    return ImageGenResult.Failure("轮询画图进度超时，网络不稳定，请稍后重试")
                }
                if (pollIntervalMs > 0L) delay(minOf(pollIntervalMs * consecutiveTransient, 10_000L))
                continue
            } finally {
                conn?.disconnect()
            }
        }
    }

    internal fun sendCancelDelete(fullPollUrl: String, secret: String) {
        var conn: HttpsURLConnection? = null
        try {
            conn = factory.open(URL(fullPollUrl))
            configure(conn, "DELETE", secret, 8_000)
            runCatching { conn.responseCode }
        } catch (_: Exception) {
            // Best-effort remote cancellation only.
        } finally {
            conn?.disconnect()
        }
    }

    internal fun cancelPollPath(service: ImageGenService, secret: String, pollPath: String) {
        val (_, fullUrl) = validatePollPath(service.baseUrl, pollPath) ?: return
        sendCancelDelete(fullUrl, secret)
    }

    private fun decodeImagePayload(json: JSONObject, secret: String, pollPath: String?): ImageGenResult {
        val data = json.optJSONArray("data") ?: return ImageGenResult.Failure("返回缺少图片数据")
        val first = data.optJSONObject(0) ?: return ImageGenResult.Failure("返回缺少图片数据")
        val b64 = first.optString("b64_json", "").trim()
        if (b64.isNotEmpty()) {
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull()
                ?: return ImageGenResult.Failure("图片数据解码失败")
            if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) {
                return ImageGenResult.Failure("图片大小超过 10 MiB 上限")
            }
            return inspectAndStoreTemp(bytes, pollPath)
        }
        val imageUrl = first.optString("url", "").trim()
        if (imageUrl.isEmpty()) return ImageGenResult.Failure("返回缺少图片内容或地址")
        val downloaded = downloadPublicImage(imageUrl, secret)
        return when (downloaded) {
            is ByteArray -> inspectAndStoreTemp(downloaded, pollPath)
            is String -> ImageGenResult.Failure(downloaded)
            else -> ImageGenResult.Failure("图片下载失败")
        }
    }

    /** Downloads data[0].url with NO Authorization header, NO redirects, ALL DNS records public, <= 10 MiB. */
    internal fun downloadPublicImage(rawUrl: String, secretForRedaction: String): Any {
        ConfigRules.urlError(rawUrl)?.let { return "图片地址不安全" }
        val host = runCatching { URI(rawUrl).host }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: return "图片地址无效"
        val resolved = runCatching { dns(host) }.getOrNull().orEmpty()
        if (resolved.isEmpty() || resolved.any { !isPublicAddress(it) }) {
            return "图片地址指向非公网网络，已拒绝下载"
        }
        var conn: HttpsURLConnection? = null
        return try {
            conn = urlFactory.open(URL(rawUrl))
            configure(conn, "GET", secret = null, timeoutMs = GET_TIMEOUT_MS)
            val status = conn.responseCode
            if (status in 300..399) return "图片地址返回重定向，已拒绝"
            if (status !in 200..299) return "图片下载失败（HTTP $status）"
            val bytes = conn.inputStream.use { readBounded(it, MAX_IMAGE_BYTES) }
            if (bytes.isEmpty()) "图片内容为空" else bytes
        } catch (e: Exception) {
            val detail = Diagnostics.redact(e.message ?: e.javaClass.simpleName, listOf(secretForRedaction)).take(80)
            "图片下载失败：$detail"
        } finally {
            conn?.disconnect()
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
            ImageGenResult.Success(PendingChatImage(info.mime, temp, info.width, info.height), pollPath)
        } catch (e: Throwable) {
            temp.delete()
            if (e is OutOfMemoryError) ImageGenResult.Failure("内存不足，无法处理图片")
            else ImageGenResult.Failure(e.message?.take(80) ?: "图片格式不支持")
        }
    }
}
