package app.lianxu.independent

import com.google.gson.JsonParser
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress

class PluginHttpGateTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun testCerts(): Pair<HandshakeCertificates, HandshakeCertificates> {
        val cert = HeldCertificate.Builder()
            .addSubjectAlternativeName("127.0.0.1")
            .addSubjectAlternativeName("localhost")
            .build()
        val server = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        return server to client
    }

    private fun pluginWith(
        id: String = "com.example.http",
        domains: List<String> = listOf("api.example.com"),
        allowLan: Boolean = false,
        localEndpoints: List<String> = emptyList(),
        secretFields: List<PluginConfigField> = emptyList(),
    ): InstalledPlugin {
        val perms = PluginPermissions(
            network = PluginNetworkPermissions(
                domains = domains,
                allowLan = allowLan,
                allowedLocalEndpoints = localEndpoints,
            ),
        )
        return InstalledPlugin(
            id = id,
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "deadbeef",
            manifest = PluginManifest(
                id = id,
                name = "HTTP Test",
                version = "1.0.0",
                permissions = perms,
                configFields = secretFields,
            ),
            approvedPermissions = perms,
        )
    }

    private fun mock200Client(dnsProbe: ((String) -> Unit)? = null): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                dnsProbe?.invoke(chain.request().url.host)
                val addrs = chain.call().request().let { emptyList<InetAddress>() }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/json")
                    .body("""{"ok":true,"host":"${chain.request().url.host}"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

    @Test fun domainAllowlistAndLiteralIpRejection() {
        val gate = PluginHttpGate(baseClient = mock200Client())
        val p = pluginWith(domains = listOf("api.example.com"), allowLan = false)

        assertTrue(runCatching { gate.request(p, "GET", "https://evil.example.org/data", guard = { true }) }.isFailure)
        assertTrue(runCatching { gate.request(p, "GET", "http://api.example.com/data", guard = { true }) }.isFailure)
        assertTrue(runCatching { gate.request(p, "GET", "https://user:pass@api.example.com/data", guard = { true }) }.isFailure)
        assertTrue(runCatching { gate.request(p, "GET", "http://127.0.0.1:8188/ping", guard = { true }) }.isFailure)

        val ipPlugin = pluginWith(domains = listOf("192.168.1.5", "198.18.0.5", "127.0.0.1"), allowLan = false)
        assertTrue(runCatching { gate.request(ipPlugin, "GET", "https://192.168.1.5/x", guard = { true }) }.isFailure)
        assertTrue(runCatching { gate.request(ipPlugin, "GET", "https://198.18.0.5/x", guard = { true }) }.isFailure)
        assertTrue(runCatching { gate.request(ipPlugin, "GET", "https://127.0.0.1/x", guard = { true }) }.isFailure)
    }

    @Test fun dnsAllowsVpnFakeIpAndRejectsMixedPrivateRebinding() {
        val fakeIpDns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("198.18.0.42"))
        }
        val mixedDns = object : Dns {
            override fun lookup(hostname: String) = listOf(
                InetAddress.getByName("93.184.216.34"),
                InetAddress.getByName("192.168.1.10"),
            )
        }
        val loopbackDns = object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
        }
        val p = pluginWith(domains = listOf("api.example.com"), allowLan = false)

        val okGate = PluginHttpGate(resolver = fakeIpDns, baseClient = mock200Client())
        val resp = okGate.request(p, "GET", "https://api.example.com/ok", guard = { true })
        assertEquals(200, resp.status)

        // Verify PublicWeb.publicDns directly for Fake-IP allow and mixed/loopback rejection.
        assertEquals(1, PublicWeb.publicDns(fakeIpDns).lookup("api.example.com").size)
        assertTrue(runCatching { PublicWeb.publicDns(mixedDns).lookup("api.example.com") }.isFailure)
        assertTrue(runCatching { PublicWeb.publicDns(loopbackDns).lookup("api.example.com") }.isFailure)

        // LAN mode rejects when runtime local-network permission is absent.
        val lanPlugin = pluginWith(domains = listOf("nas.local"), allowLan = true)
        val lanGate = PluginHttpGate(resolver = mixedDns, hasLocalNetworkPermission = { false })
        val lanErr = runCatching { lanGate.request(lanPlugin, "GET", "https://nas.local/status", guard = { true }) }.exceptionOrNull()
        assertTrue(lanErr is IOException)
    }

    @Test fun httpsLocalEndpointAllowsSecretInjectionRedactsAndBlocksRedirects() {
        val (serverCerts, clientCerts) = testCerts()
        val secretVal = "sk-m2-test-secret-987654"
        val vault = PluginVault(tmp.newFolder("http-vault"), FakeAesGcmPluginCipher())
        vault.putSecret("com.example.http", "apiKey", secretVal)

        MockWebServer().use { server ->
            server.useHttps(serverCerts.sslSocketFactory())
            server.start()
            val origin = "https://127.0.0.1:${server.port}"
            val client = OkHttpClient.Builder()
                .sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)
                .build()
            val gate = PluginHttpGate(baseClient = client)
            val p = pluginWith(
                localEndpoints = listOf(origin),
                secretFields = listOf(
                    PluginConfigField(key = "apiKey", label = "Key", secret = true, allowedOrigin = origin),
                ),
            )

            // 1. Secret injected host-side & echoed secret redacted from body and headers.
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-Echo", "got $secretVal")
                    .body("""{"echo":"$secretVal","nested":{"val":"ok"}}""")
                    .build()
            )
            val resp = gate.request(
                plugin = p,
                method = "GET",
                rawUrl = "$origin/notes",
                headers = mapOf("Authorization" to "Bearer {{secret.apiKey}}"),
                vault = vault,
                guard = { true },
            )
            val recorded = server.takeRequest()
            assertEquals("Bearer $secretVal", recorded.headers["Authorization"])
            assertEquals(200, resp.status)
            assertFalse(resp.body.contains(secretVal))
            assertTrue(resp.body.contains("[已脱敏]"))
            assertFalse(resp.headers["x-echo"].orEmpty().contains(secretVal))

            // 2. Wrong allowedOrigin rejects secret injection before sending request.
            val wrongOriginPlugin = pluginWith(
                localEndpoints = listOf(origin),
                secretFields = listOf(
                    PluginConfigField(key = "apiKey", label = "Key", secret = true, allowedOrigin = "https://other.example.com"),
                ),
            )
            assertTrue(
                runCatching {
                    gate.request(wrongOriginPlugin, "GET", "$origin/notes", mapOf("Authorization" to "Bearer {{secret.apiKey}}"), vault = vault, guard = { true })
                }.isFailure
            )

            // 3. 3xx redirect rejected without following.
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://evil.example.org/steal").build())
            val redirErr = runCatching { gate.request(p, "GET", "$origin/redir", vault = vault, guard = { true }) }.exceptionOrNull()
            assertTrue(redirErr is IOException && redirErr.message.orEmpty().contains("重定向"))

            // 4. Secret marker forbidden in URL or body.
            assertTrue(runCatching { gate.request(p, "GET", "$origin/x?k={{secret.apiKey}}", vault = vault, guard = { true }) }.isFailure)
            assertTrue(runCatching { gate.request(p, "POST", "$origin/x", body = """{"k":"{{secret.apiKey}}"}""", vault = vault, guard = { true }) }.isFailure)

            // 5. Revoked guard rejected.
            assertTrue(runCatching { gate.request(p, "GET", "$origin/notes", vault = vault, guard = { false }) }.isFailure)

            // 6. P0-1: Non-ASCII custom header mixed with secret placeholder NEVER leaks plaintext in request or openRaw.
            val reqErr = runCatching {
                gate.request(
                    p, "GET", "$origin/notes",
                    headers = mapOf("X-Custom" to "测试-{{secret.apiKey}}"),
                    vault = vault, guard = { true },
                )
            }.exceptionOrNull()
            assertNotNull(reqErr)
            assertFalse("request error leaked secret: ${reqErr!!.message}", reqErr.message.orEmpty().contains(secretVal))

            val rawErr = runCatching {
                gate.openRaw(
                    p, "GET", "$origin/notes",
                    headers = mapOf("X-Custom" to "测试-{{secret.apiKey}}"),
                    body = null, vault = vault, guard = { true },
                ) { _, _ -> "never" }
            }.exceptionOrNull()
            assertNotNull(rawErr)
            assertFalse("openRaw error leaked secret: ${rawErr!!.message}", rawErr.message.orEmpty().contains(secretVal))

            // Non-ASCII secret value itself must also be blocked without leaking.
            val badSecret = "密钥明文-测试-9988"
            vault.putSecret(p.secretScope(), "apiKey", badSecret)
            val valErr = runCatching {
                gate.request(p, "GET", "$origin/notes", headers = mapOf("Authorization" to "Bearer {{secret.apiKey}}"), vault = vault, guard = { true })
            }.exceptionOrNull()
            assertNotNull(valErr)
            assertFalse("non-ASCII secret leaked: ${valErr!!.message}", valErr.message.orEmpty().contains(badSecret))
        }
    }

    @Test fun loopbackHttpAllowsNoSecretRejectsSecretAndExecutesTemplatedToolWithCaps() {
        val secretVal = "sk-local-http-forbidden"
        val vault = PluginVault(tmp.newFolder("local-vault"), FakeAesGcmPluginCipher())
        vault.putSecret("com.example.local", "apiKey", secretVal)

        MockWebServer().use { server ->
            server.start()
            val origin = "http://127.0.0.1:${server.port}"
            val gate = PluginHttpGate()
            val p = pluginWith(
                id = "com.example.local",
                domains = emptyList(),
                localEndpoints = listOf(origin),
                secretFields = listOf(PluginConfigField(key = "apiKey", label = "Key", secret = true)),
            )

            // Secret rejected on HTTP loopback even when allowedLocalEndpoints permits the origin.
            assertTrue(
                runCatching {
                    gate.request(p, "GET", "$origin/ping", mapOf("Authorization" to "Bearer {{secret.apiKey}}"), vault = vault, guard = { true })
                }.isFailure
            )

            // executeHttpTool URL-encodes {{arg.q}}, JSON-escapes {{arg.note}}, and projects responseFields.
            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""{"data":{"items":[{"title":"星海"}]},"extra":"ignored"}""")
                    .build()
            )
            val tool = PluginToolSpec(
                type = "http",
                name = "search_note",
                title = "检索",
                description = "检索本地服务",
                parametersJson = """{"type":"object"}""",
                method = "POST",
                url = "$origin/search?q={{arg.q}}",
                bodyTemplate = """{"note":"{{arg.note}}"}""",
                responseFields = listOf("data.items.0.title"),
            )
            val out = gate.executeHttpTool(
                p,
                tool,
                """{"q":"a b&c=1","note":"line1\n\"quoted\""}""",
                vault,
                guard = { true },
            )
            val req = server.takeRequest()
            assertEquals("/search?q=a%20b%26c%3D1", req.target)
            assertEquals("line1\n\"quoted\"", JsonParser.parseString(req.body!!.utf8()).asJsonObject["note"].asString)
            val outObj = JsonParser.parseString(out).asJsonObject
            assertEquals(200, outObj["status"].asInt)
            assertTrue(outObj["body"].asString.contains("data.items.0.title"))
            assertTrue(outObj["body"].asString.contains("星海"))
            assertFalse(outObj["body"].asString.contains("ignored"))

            // 256 KiB streaming truncation and 4000-char output cap.
            val huge = "x".repeat(PluginHttpGate.MAX_RESPONSE_BYTES + 40_000)
            server.enqueue(MockResponse.Builder().code(200).body(huge).build())
            val hugeResp = gate.request(p, "GET", "$origin/big", guard = { true })
            assertTrue(hugeResp.truncated)
            assertEquals(PluginHttpGate.MAX_RESPONSE_BYTES, hugeResp.body.toByteArray(Charsets.UTF_8).size)

            server.enqueue(MockResponse.Builder().code(200).body(huge).build())
            val bigTool = PluginToolSpec(
                type = "http",
                name = "big_get",
                title = "大响应",
                description = "截断测试",
                parametersJson = """{"type":"object"}""",
                method = "GET",
                url = "$origin/big",
            )
            val bigOut = gate.executeHttpTool(p, bigTool, "{}", vault, guard = { true })
            assertTrue(bigOut.length <= PluginHttpGate.MAX_OUTPUT_CHARS)
        }
    }
}
