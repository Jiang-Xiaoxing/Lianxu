package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

class ImageGenClientTest {
    private val service = ImageGenService(
        id = "svc-1",
        name = "合成画图",
        baseUrl = "https://img.example.test/v1",
        modelId = "synth-draw-v1",
        verified = true,
        revision = "rev-1",
        keyGen = "kg-1",
    )
    private val secret = "sk-synth-secret-9988776655"
    private val tinyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 1)

    private class FakeHttps(
        url: URL,
        private val code: Int,
        private val responseBody: ByteArray,
        private val throwOnResponse: Exception? = null,
        private val onRecord: (FakeHttps) -> Unit = {},
    ) : HttpsURLConnection(url) {
        val headers = mutableMapOf<String, String>()
        val written = ByteArrayOutputStream()
        var recordedMethod = "GET"
        var recordedFollowRedirects = true

        override fun setRequestMethod(method: String?) {
            super.setRequestMethod(method)
            recordedMethod = method ?: "GET"
        }

        override fun setInstanceFollowRedirects(followRedirects: Boolean) {
            super.setInstanceFollowRedirects(followRedirects)
            recordedFollowRedirects = followRedirects
        }

        override fun setRequestProperty(key: String?, value: String?) {
            if (key != null && value != null) headers[key] = value
        }

        override fun getRequestProperty(key: String?): String? = key?.let { headers[it] }

        override fun getOutputStream(): OutputStream = written

        override fun getResponseCode(): Int {
            onRecord(this)
            throwOnResponse?.let { throw it }
            return code
        }

        override fun getInputStream(): InputStream = ByteArrayInputStream(responseBody)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(responseBody)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite(): String = "TLS_AES_128_GCM_SHA256"
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = emptyArray<java.security.cert.Certificate>()
    }

    private fun testImporter(captured: MutableList<ByteArray>): (ByteArray, String?) -> ImageGenResult = { bytes, poll ->
        captured += bytes
        ImageGenResult.Success(PendingChatImage("image/png", bytes, 16, 16), poll)
    }

    @Test fun fetchModelsParsesOpenAiListAndSendsBearerAndUa() {
        val calls = mutableListOf<FakeHttps>()
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"id":"draw-a"},{"id":"draw-b"},{"id":"draw-a"}]}""".toByteArray()) { calls += it }
            },
        )
        val res = client.fetchModels(service, secret) as ImageGenModelsResult.Success
        assertEquals(listOf("draw-a", "draw-b"), res.models)
        assertEquals("GET", calls.single().recordedMethod)
        assertEquals("https://img.example.test/v1/models", calls.single().url.toString())
        assertEquals("Bearer $secret", calls.single().headers["Authorization"])
        assertEquals(ImageGenClient.USER_AGENT, calls.single().headers["User-Agent"])
        assertFalse(calls.single().recordedFollowRedirects)
    }

    @Test fun generate200Base64SendsAspectSizeAndDecodesBytes() = runBlocking {
        val captured = mutableListOf<ByteArray>()
        val calls = mutableListOf<FakeHttps>()
        val b64 = Base64.getEncoder().encodeToString(tinyPng)
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"b64_json":"$b64"}]}""".toByteArray()) { calls += it }
            },
            imageImporter = testImporter(captured),
        )
        val res = client.generate(service, secret, "雨夜窗台橘猫", "landscape") as ImageGenResult.Success
        res.image.use {
            assertArrayEquals(tinyPng, captured.single())
            val req = String(calls.single().written.toByteArray(), Charsets.UTF_8)
            assertEquals("respond-async", calls.single().headers["Prefer"])
            assertTrue(req.contains("\"size\":\"1536x1024\""))
            assertTrue(req.contains("\"response_format\":\"b64_json\""))
            assertTrue(req.contains("\"model\":\"synth-draw-v1\""))
        }
        assertEquals("1024x1536", ImageGenClient.sizeForAspect("portrait"))
        assertEquals("1024x1024", ImageGenClient.sizeForAspect("square"))
        assertEquals("1536x1024", ImageGenClient.sizeForAspect("landscape"))
    }

    @Test fun generate200UrlUsesUnauthenticatedClientAndBlocksRedirectAndPrivateAndFakeIp() = runBlocking {
        val captured = mutableListOf<ByteArray>()
        val urlCalls = mutableListOf<FakeHttps>()
        val okClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"url":"https://cdn.example.test/pic.png"}]}""".toByteArray())
            },
            urlFactory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, tinyPng) { urlCalls += it }
            },
            dns = { listOf(InetAddress.getByName("93.184.216.34")) },
            imageImporter = testImporter(captured),
        )
        val ok = okClient.generate(service, secret, "晴空海边", "square") as ImageGenResult.Success
        ok.image.use {
            assertArrayEquals(tinyPng, captured.single())
            assertNull(urlCalls.single().headers["Authorization"])
            assertFalse(urlCalls.single().recordedFollowRedirects)
        }

        // Redirect must be rejected.
        val redirectClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"url":"https://cdn.example.test/pic.png"}]}""".toByteArray())
            },
            urlFactory = HttpsConnectionFactory { url -> FakeHttps(url, 302, ByteArray(0)) },
            dns = { listOf(InetAddress.getByName("93.184.216.34")) },
            imageImporter = testImporter(mutableListOf()),
        )
        assertTrue(redirectClient.generate(service, secret, "晴空", "portrait") is ImageGenResult.Failure)

        // Private, loopback, link-local, ULA, mapped IPv4, and FakeIP 198.18.0.1 must all be blocked.
        val blockedIps = listOf(
            "127.0.0.1", "10.0.0.5", "172.16.2.1", "192.168.1.9", "169.254.1.1",
            "100.64.0.10", "198.18.0.1", "198.19.255.254", "::1", "fc00::1", "::ffff:127.0.0.1",
        )
        for (ip in blockedIps) {
            var hitUrlFactory = false
            val blockedClient = ImageGenClient(
                factory = HttpsConnectionFactory { url ->
                    FakeHttps(url, 200, """{"data":[{"url":"https://cdn.example.test/pic.png"}]}""".toByteArray())
                },
                urlFactory = HttpsConnectionFactory { url ->
                    hitUrlFactory = true
                    FakeHttps(url, 200, tinyPng)
                },
                dns = { listOf(InetAddress.getByName(ip)) },
                imageImporter = testImporter(mutableListOf()),
            )
            val fail = blockedClient.generate(service, secret, "晴空", "portrait") as ImageGenResult.Failure
            assertFalse("Expected $ip to be rejected without connecting", hitUrlFactory)
            assertTrue("Expected public IP rejection for $ip, got: ${fail.message}", fail.message.contains("非公网"))
        }
    }

    @Test fun generate202PollsSameOriginAndRejectsExternalPollUrl() = runBlocking {
        val jobPath = "/v1/images/jobs/job_0123456789abcdef01234567"
        val b64 = Base64.getEncoder().encodeToString(tinyPng)
        val captured = mutableListOf<ByteArray>()
        val sequence = mutableListOf<FakeHttps>()
        var pollCount = 0
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                val resp = when {
                    url.path.endsWith("/images/generations") ->
                        FakeHttps(url, 202, """{"poll_url":"$jobPath"}""".toByteArray()) { sequence += it }
                    pollCount++ == 0 ->
                        FakeHttps(url, 200, """{"status":"running"}""".toByteArray()) { sequence += it }
                    else ->
                        FakeHttps(url, 200, """{"status":"completed","result":{"data":[{"b64_json":"$b64"}]}}""".toByteArray()) { sequence += it }
                }
                resp
            },
            pollIntervalMs = 0L,
            imageImporter = testImporter(captured),
        )
        var createdPath = ""
        val ok = client.generate(service, secret, "雪山日出", "portrait", onJobCreated = { createdPath = it }) as ImageGenResult.Success
        ok.image.use {
            assertEquals(jobPath, createdPath)
            assertEquals(jobPath, ok.pollPath)
            assertArrayEquals(tinyPng, captured.single())
            assertEquals(listOf("POST", "GET", "GET"), sequence.map { it.recordedMethod })
            assertEquals("Bearer $secret", sequence[1].headers["Authorization"])
        }

        // External poll_url and malformed path must be rejected immediately.
        assertNull(ImageGenClient.validatePollPath(service.baseUrl, "https://evil.example.test$jobPath"))
        assertNull(ImageGenClient.validatePollPath(service.baseUrl, "/v1/images/jobs/not_valid"))
        assertNull(ImageGenClient.validatePollPath(service.baseUrl, "$jobPath?token=x"))
        assertEquals(jobPath, ImageGenClient.validatePollPath(service.baseUrl, "https://img.example.test$jobPath")?.first)
    }

    @Test fun generate202CancelSendsDelete() = runBlocking {
        val jobPath = "/v1/images/jobs/job_abcdef0123456789abcdef01"
        val methods = mutableListOf<String>()
        val isCancelled = AtomicBoolean(false)
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(
                    url,
                    code = if (url.path.endsWith("/images/generations")) 202 else 200,
                    responseBody = if (url.path.endsWith("/images/generations")) {
                        """{"poll_url":"$jobPath"}""".toByteArray()
                    } else {
                        """{"status":"running"}""".toByteArray()
                    },
                ) { conn ->
                    methods += conn.recordedMethod
                    if (conn.recordedMethod == "GET") isCancelled.set(true)
                }
            },
            pollIntervalMs = 0L,
            imageImporter = testImporter(mutableListOf()),
        )
        val res = client.generate(
            service,
            secret,
            "木屋咖啡",
            "portrait",
            onJobCreated = { isCancelled.set(true) },
            cancelled = { isCancelled.get() },
        ) as ImageGenResult.Failure
        assertTrue(res.cancelled)
        assertEquals(listOf("POST", "DELETE"), methods)
    }

    @Test fun postTimeoutNeverRetriesAndErrorsRedactSecret() = runBlocking {
        var postCount = 0
        val timeoutClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                postCount++
                FakeHttps(url, 200, ByteArray(0), throwOnResponse = SocketTimeoutException("read timed out"))
            },
        )
        val timeoutRes = timeoutClient.generate(service, secret, "森林晨雾", "portrait") as ImageGenResult.Failure
        assertEquals(1, postCount)
        assertTrue(timeoutRes.message.contains("不会自动重试"))

        val errClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 401, """{"error":{"message":"invalid api key $secret"}}""".toByteArray())
            },
        )
        val errRes = errClient.generate(service, secret, "秘密画面描述", "portrait") as ImageGenResult.Failure
        assertFalse(errRes.message.contains(secret))
        assertFalse(errRes.message.contains("秘密画面描述"))
    }

    @Test fun generate202FailedObjectErrorExtractsMessageAndRedactsSecret() = runBlocking {
        val jobPath = "/v1/images/jobs/job_1234567890abcdef12345678"
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                if (url.path.endsWith("/images/generations")) {
                    FakeHttps(url, 202, """{"poll_url":"$jobPath"}""".toByteArray())
                } else {
                    FakeHttps(
                        url,
                        200,
                        """{"status":"failed","error":{"message":"backend rejected key $secret"}}""".toByteArray(),
                    )
                }
            },
            pollIntervalMs = 0L,
        )
        val fail = client.generate(service, secret, "雨后竹林", "portrait") as ImageGenResult.Failure
        assertTrue(fail.message.contains("backend rejected key"))
        assertFalse(fail.message.contains(secret))
        assertFalse(fail.message.startsWith("{"))

        val fallback = ImageGenClient.extractPollError(org.json.JSONObject("""{"status":"failed","error":{}}"""), secret)
        assertEquals("画图失败", fallback)
    }

    @Test fun pollRetriesTransientTimeoutIoAnd502ThenSucceeds() = runBlocking {
        val jobPath = "/v1/images/jobs/job_111122223333444455556666"
        val b64 = Base64.getEncoder().encodeToString(tinyPng)
        val captured = mutableListOf<ByteArray>()
        var postCount = 0
        var getCount = 0
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                if (url.path.endsWith("/images/generations")) {
                    postCount++
                    FakeHttps(url, 202, """{"poll_url":"$jobPath"}""".toByteArray())
                } else {
                    when (++getCount) {
                        1 -> FakeHttps(url, 200, ByteArray(0), throwOnResponse = SocketTimeoutException("poll read timed out"))
                        2 -> FakeHttps(url, 200, ByteArray(0), throwOnResponse = IOException("connection reset"))
                        3 -> FakeHttps(url, 502, """{"error":{"message":"bad gateway"}}""".toByteArray())
                        else -> FakeHttps(url, 200, """{"status":"succeeded","result":{"data":[{"b64_json":"$b64"}]}}""".toByteArray())
                    }
                }
            },
            pollIntervalMs = 0L,
            imageImporter = testImporter(captured),
        )
        val res = client.generate(service, secret, "晚风海堤", "portrait") as ImageGenResult.Success
        res.image.use {
            assertEquals(1, postCount)
            assertEquals(4, getCount)
            assertArrayEquals(tinyPng, captured.single())
        }
        assertEquals(480_000L, ImageGenClient.MAX_POLL_MS)
        assertEquals(6, ImageGenClient.MAX_TRANSIENT_POLL_ERRORS)
    }

    @Test fun pollFailsAfterExceedingTransientErrorLimitWithoutDelete() = runBlocking {
        val jobPath = "/v1/images/jobs/job_222233334444555566667777"
        val methods = mutableListOf<String>()
        var getCount = 0
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                if (url.path.endsWith("/images/generations")) {
                    FakeHttps(url, 202, """{"poll_url":"$jobPath"}""".toByteArray()) { methods += it.recordedMethod }
                } else {
                    getCount++
                    FakeHttps(url, 200, ByteArray(0), throwOnResponse = SocketTimeoutException("poll read timed out")) {
                        methods += it.recordedMethod
                    }
                }
            },
            pollIntervalMs = 0L,
            maxTransientPollErrors = 3,
        )
        val fail = client.generate(service, secret, "雨幕远山", "portrait") as ImageGenResult.Failure
        assertFalse(fail.cancelled)
        assertTrue("Expected poll timeout message, got: ${fail.message}", fail.message.contains("轮询画图进度超时"))
        assertEquals(4, getCount)
        assertEquals(listOf("POST", "GET", "GET", "GET", "GET"), methods)
        assertFalse(methods.contains("DELETE"))
    }

    @Test fun pollDoesNotRetry404AndPostTimeoutNeverRetries() = runBlocking {
        val jobPath = "/v1/images/jobs/job_333344445555666677778888"
        var get404Count = 0
        val notFoundClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                if (url.path.endsWith("/images/generations")) {
                    FakeHttps(url, 202, """{"poll_url":"$jobPath"}""".toByteArray())
                } else {
                    get404Count++
                    FakeHttps(url, 404, """{"error":{"message":"job missing"}}""".toByteArray())
                }
            },
            pollIntervalMs = 0L,
        )
        val res404 = notFoundClient.generate(service, secret, "星夜小镇", "portrait") as ImageGenResult.Failure
        assertEquals(1, get404Count)
        assertEquals(404, res404.status)

        var postCount = 0
        val postTimeoutClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                postCount++
                FakeHttps(url, 200, ByteArray(0), throwOnResponse = SocketTimeoutException("post timed out"))
            },
            pollIntervalMs = 0L,
        )
        val postFail = postTimeoutClient.generate(service, secret, "雾中灯塔", "portrait") as ImageGenResult.Failure
        assertEquals(1, postCount)
        assertTrue(postFail.message.contains("不会自动重试"))
    }
}
