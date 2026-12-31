package app.lianxu.independent

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.atomic.AtomicInteger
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
        ImageGenResult.Success(listOf(PendingChatImage("image/png", bytes, 16, 16)), poll)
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

    @Test fun generate200Base64OmitsBlankSizeSingleCountAndResponseFormat() = runBlocking {
        val captured = mutableListOf<ByteArray>()
        val calls = mutableListOf<FakeHttps>()
        val b64 = Base64.getEncoder().encodeToString(tinyPng)
        val client = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"b64_json":"$b64"}]}""".toByteArray()) { calls += it }
            },
            imageImporter = testImporter(captured),
        )
        val res = client.generate(service, secret, "雨夜窗台橘猫", size = "", count = 1) as ImageGenResult.Success
        res.image.use {
            assertArrayEquals(tinyPng, captured.single())
            val req = String(calls.single().written.toByteArray(), Charsets.UTF_8)
            assertEquals("respond-async", calls.single().headers["Prefer"])
            assertFalse(req.contains("\"size\""))
            assertFalse(req.contains("\"n\""))
            assertFalse(req.contains("\"response_format\""))
            assertTrue(req.contains("\"model\":\"synth-draw-v1\""))
        }
        val sized = client.generate(service, secret, "雨夜窗台", size = "1536x1024", count = 2) as ImageGenResult.Success
        sized.images.forEach { it.close() }
        val req2 = String(calls[1].written.toByteArray(), Charsets.UTF_8)
        assertTrue(req2.contains("\"size\":\"1536x1024\""))
        assertTrue(req2.contains("\"n\":2"))
    }

    @Test fun generate200UrlAllowsVpnFakeIpForHostnameWhileBlockingPrivateLiteralAndRedirect() = runBlocking {
        val captured = mutableListOf<ByteArray>()
        val urlCalls = mutableListOf<FakeHttps>()
        val okClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"url":"https://cdn.example.test/pic.png?sig=signed123&token=ok"}]}""".toByteArray())
            },
            urlFactory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, tinyPng) { urlCalls += it }
            },
            dns = { listOf(InetAddress.getByName("93.184.216.34")) },
            imageImporter = testImporter(captured),
        )
        val ok = okClient.generate(service, secret, "晴空海边") as ImageGenResult.Success
        ok.image.use {
            assertArrayEquals(tinyPng, captured.single())
            assertNull(urlCalls.single().headers["Authorization"])
            assertFalse(urlCalls.single().recordedFollowRedirects)
            assertTrue(urlCalls.single().url.toString().contains("sig=signed123&token=ok"))
        }

        // VPN FakeIP (198.18.0.1) resolved from a hostname is allowed over TLS.
        val fakeIpCaptured = mutableListOf<ByteArray>()
        val fakeIpClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"url":"https://cdn.example.test/pic.png?sig=fakeip"}]}""".toByteArray())
            },
            urlFactory = HttpsConnectionFactory { url -> FakeHttps(url, 200, tinyPng) },
            dns = { listOf(InetAddress.getByName("198.18.0.1"), InetAddress.getByName("fc00::1")) },
            imageImporter = testImporter(fakeIpCaptured),
        )
        val fakeIpOk = fakeIpClient.generate(service, secret, "晴空") as ImageGenResult.Success
        fakeIpOk.images.forEach { it.close() }
        assertEquals(1, fakeIpCaptured.size)

        // Redirect must be rejected.
        val redirectClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"url":"https://cdn.example.test/pic.png"}]}""".toByteArray())
            },
            urlFactory = HttpsConnectionFactory { url -> FakeHttps(url, 302, ByteArray(0)) },
            dns = { listOf(InetAddress.getByName("93.184.216.34")) },
            imageImporter = testImporter(mutableListOf()),
        )
        assertTrue(redirectClient.generate(service, secret, "晴空") is ImageGenResult.Failure)

        // Private, loopback, link-local, standalone ULA, mapped IPv4, and mixed FakeIP+private rebind must be blocked.
        val blockedIps = listOf(
            "127.0.0.1", "10.0.0.5", "172.16.2.1", "192.168.1.9", "169.254.1.1",
            "100.64.0.10", "::1", "fc00::1", "::ffff:127.0.0.1",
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
            val fail = blockedClient.generate(service, secret, "晴空") as ImageGenResult.Failure
            assertFalse("Expected $ip to be rejected without connecting", hitUrlFactory)
            assertTrue("Expected public IP rejection for $ip, got: ${fail.message}", fail.message.contains("非公网"))
        }

        // Literal FakeIP URL must still be rejected.
        var literalHit = false
        val literalClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"url":"https://198.18.0.1/pic.png"}]}""".toByteArray())
            },
            urlFactory = HttpsConnectionFactory { url -> literalHit = true; FakeHttps(url, 200, tinyPng) },
            imageImporter = testImporter(mutableListOf()),
        )
        assertTrue(literalClient.generate(service, secret, "晴空") is ImageGenResult.Failure)
        assertFalse(literalHit)
    }

    @Test fun freeUrlsArkModelScopeKeylessMultipartAndOriginRules() = runBlocking {
        // URL derivation & validation.
        assertNull(ImageGenClient.urlError("https://api.example.com/v1?api-version=2025-01-01"))
        assertNull(ImageGenClient.urlError("http://127.0.0.1:8188/custom/draw"))
        assertNull(ImageGenClient.urlError("http://localhost:7860/v1"))
        assertNull(ImageGenClient.urlError("http://[::1]:8000/v1"))
        assertTrue(ImageGenClient.urlError("http://192.168.1.2:8188/v1") != null)
        assertTrue(ImageGenClient.urlError("https://198.18.0.1/v1") != null)
        assertTrue(ImageGenClient.urlError("https://user:pass@api.example.com/v1") != null)
        assertTrue(ImageGenClient.urlError("https://api.example.com/v1#frag") != null)
        assertTrue(ImageGenClient.urlError("https://api.example.com/v1?api_key=sk-bad") != null)

        assertEquals("https://api.example.com/v1/images/generations", ImageGenClient.generationEndpoint("https://api.example.com"))
        assertEquals("https://ark.cn-beijing.volces.com/api/v3/images/generations", ImageGenClient.generationEndpoint("https://ark.cn-beijing.volces.com/api/v3"))
        assertEquals("https://api.example.com/proxy/draw?api-version=2025", ImageGenClient.generationEndpoint("https://api.example.com/proxy/draw?api-version=2025"))
        assertEquals("https://api.example.com/v1/images/edits?api-version=2025", ImageGenClient.editsEndpoint("https://api.example.com/v1/images/generations?api-version=2025"))
        assertFalse(ImageGenClient.sameOrigin("https://a.example.com/v1", "https://b.example.com/v1"))
        assertFalse(ImageGenClient.sameOrigin("https://a.example.com/v1", "https://a.example.com:8443/v1"))
        assertTrue(ImageGenClient.sameOrigin("https://A.example.com:443/v1", "https://a.example.com/v2"))

        // Volcengine Ark: JSON image + sequential_image_generation for count > 1.
        val b64 = Base64.getEncoder().encodeToString(tinyPng)
        val arkCalls = mutableListOf<FakeHttps>()
        val arkSvc = service.copy(baseUrl = "https://ark.cn-beijing.volces.com/api/v3")
        val arkClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"data":[{"b64_json":"$b64"},{"b64_json":"$b64"}]}""".toByteArray()) { arkCalls += it }
            },
            imageImporter = testImporter(mutableListOf()),
        )
        val arkRes = arkClient.generate(
            arkSvc, secret, "海边灯塔", size = "2K", count = 3,
            refImages = listOf(ImageGenRefInput("image/jpeg", tinyPng, "ref1.jpg")),
        ) as ImageGenResult.Success
        assertEquals(2, arkRes.images.size)
        val arkBody = org.json.JSONObject(String(arkCalls.single().written.toByteArray(), Charsets.UTF_8))
        assertEquals("auto", arkBody.getString("sequential_image_generation"))
        assertEquals(3, arkBody.getJSONObject("sequential_image_generation_options").getInt("max_images"))
        assertFalse(arkBody.has("n"))
        assertTrue(arkBody.getString("image").startsWith("data:image/jpeg;base64,"))
        assertEquals("2K", arkBody.getString("size"))

        // ModelScope: X-ModelScope-Async-Mode, image_url, /v1/tasks/{task_id} poll with X-ModelScope-Task-Type, output_images.
        val msCalls = mutableListOf<FakeHttps>()
        var msPoll = 0
        val msSvc = service.copy(baseUrl = "https://api-inference.modelscope.cn/v1")
        val msClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                when {
                    url.path == "/v1/images/generations" ->
                        FakeHttps(url, 200, """{"task_id":"task_abc123"}""".toByteArray()) { msCalls += it }
                    url.path == "/v1/tasks/task_abc123" && msPoll++ == 0 ->
                        FakeHttps(url, 200, """{"task_status":"RUNNING"}""".toByteArray()) { msCalls += it }
                    url.path == "/v1/tasks/task_abc123" ->
                        FakeHttps(url, 200, """{"task_status":"SUCCEED","output_images":["https://cdn.example.test/ms1.png?sig=1"]}""".toByteArray()) { msCalls += it }
                    else -> FakeHttps(url, 404, ByteArray(0)) { msCalls += it }
                }
            },
            urlFactory = HttpsConnectionFactory { url -> FakeHttps(url, 200, tinyPng) },
            dns = { listOf(InetAddress.getByName("93.184.216.34")) },
            pollIntervalMs = 0L,
            imageImporter = testImporter(mutableListOf()),
        )
        val msRes = msClient.generate(
            msSvc, secret = "", prompt = "雪夜木屋", count = 2,
            refImages = listOf(ImageGenRefInput("image/jpeg", tinyPng, "r1.jpg"), ImageGenRefInput("image/png", tinyPng, "r2.png")),
        ) as ImageGenResult.Success
        assertEquals(1, msRes.images.size)
        assertEquals("true", msCalls[0].headers["X-ModelScope-Async-Mode"])
        assertNull("Keyless request must omit Authorization header", msCalls[0].headers["Authorization"])
        val msBody = org.json.JSONObject(String(msCalls[0].written.toByteArray(), Charsets.UTF_8))
        assertEquals(2, msBody.getJSONArray("image_url").length())
        assertEquals("image_generation", msCalls[1].headers["X-ModelScope-Task-Type"])

        // Generic OpenAI auto with ref image switches /images/generations -> /images/edits multipart.
        val mpCalls = mutableListOf<FakeHttps>()
        val mpClient = ImageGenClient(
            factory = HttpsConnectionFactory { url ->
                FakeHttps(url, 200, """{"images":[{"b64_json":"$b64"}]}""".toByteArray()) { mpCalls += it }
            },
            imageImporter = testImporter(mutableListOf()),
        )
        val mpRes = mpClient.generate(
            service, "", "小橘猫",
            refImages = listOf(ImageGenRefInput("image/jpeg", tinyPng, "cat.jpg")),
        ) as ImageGenResult.Success
        assertEquals(1, mpRes.images.size)
        assertTrue(mpCalls.single().url.path.endsWith("/images/edits"))
        assertTrue(mpCalls.single().headers["Content-Type"].orEmpty().startsWith("multipart/form-data"))
        assertNull(mpCalls.single().headers["Authorization"])

        // Loopback image download allowed ONLY when same origin as loopback service; cross-port rejected.
        val loopSvc = service.copy(baseUrl = "http://127.0.0.1:8188/v1")
        val okLoop = ImageGenClient(
            urlFactory = HttpsConnectionFactory { url -> FakeHttps(url, 200, tinyPng) },
            dns = { listOf(InetAddress.getByName("127.0.0.1")) },
        ).downloadPublicImage("http://127.0.0.1:8188/view/out.png", "", loopSvc.baseUrl)
        assertTrue(okLoop is ByteArray)
        val crossPort = ImageGenClient(
            urlFactory = HttpsConnectionFactory { url -> FakeHttps(url, 200, tinyPng) },
            dns = { listOf(InetAddress.getByName("127.0.0.1")) },
        ).downloadPublicImage("http://127.0.0.1:9999/view/out.png", "", loopSvc.baseUrl)
        assertTrue(crossPort is String)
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

    @Test fun okHttpPost503WithRetryAfterZeroNeverRetriesJsonOrMultipart() = runBlocking {
        val jsonHits = AtomicInteger(0)
        val multipartHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/images/generations") { ex ->
            jsonHits.incrementAndGet()
            ex.requestBody.use { it.readBytes() }
            val body = """{"error":{"message":"temporarily unavailable"}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("Retry-After", "0")
            ex.sendResponseHeaders(503, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/images/edits") { ex ->
            multipartHits.incrementAndGet()
            ex.requestBody.use { it.readBytes() }
            val body = """{"error":{"message":"temporarily unavailable"}}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("Retry-After", "0")
            ex.sendResponseHeaders(503, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val port = server.address.port
            val ok = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val loopbackSvc = service.copy(
                baseUrl = "http://127.0.0.1:$port/v1",
                refMode = ImageGenService.REF_MODE_MULTIPART,
            )
            val client = ImageGenClient(
                dns = { listOf(InetAddress.getByName("127.0.0.1")) },
                pollIntervalMs = 0L,
                httpClient = ok,
            )
            val jsonFail = client.generate(loopbackSvc, secret, "雨夜街灯", "portrait") as ImageGenResult.Failure
            assertEquals(503, jsonFail.status)
            assertEquals(1, jsonHits.get())

            val mpFail = client.generate(
                loopbackSvc,
                secret,
                "雨夜街灯",
                "portrait",
                refImages = listOf(ImageGenRefInput("image/png", tinyPng, "ref.png")),
            ) as ImageGenResult.Failure
            assertEquals(503, mpFail.status)
            assertEquals(1, multipartHits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun legacyEndpointPreservesV1RootWhileNewConfigKeepsCustomPath() {
        assertEquals(
            "https://host.example/proxy/v1/images/generations",
            ImageGenClient.generationEndpoint("https://host.example/proxy", legacyEndpoint = true),
        )
        assertEquals(
            "https://host.example/proxy/v1/models",
            ImageGenClient.modelsEndpoint("https://host.example/proxy", legacyEndpoint = true),
        )
        assertEquals(
            "https://host.example/proxy",
            ImageGenClient.generationEndpoint("https://host.example/proxy", legacyEndpoint = false),
        )
        assertEquals(
            "https://host.example/proxy/models",
            ImageGenClient.modelsEndpoint("https://host.example/proxy", legacyEndpoint = false),
        )
    }
}
