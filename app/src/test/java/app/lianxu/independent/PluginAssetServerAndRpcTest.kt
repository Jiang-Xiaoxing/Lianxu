package app.lianxu.independent

import com.google.gson.JsonParser
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PluginAssetServerAndRpcTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun samplePlugin(
        id: String = "com.example.web",
        root: File,
        storage: Boolean = true,
        chatSend: Boolean = false,
        ui: Boolean = true,
        localEndpoints: List<String> = emptyList(),
        configFields: List<PluginConfigField> = listOf(
            PluginConfigField("theme", "主题", secret = false, defaultValue = "warm"),
            PluginConfigField("apiKey", "密钥", secret = true),
        ),
        nonSecretConfig: Map<String, String> = mapOf("theme" to "paper"),
    ): InstalledPlugin {
        val perms = PluginPermissions(
            network = PluginNetworkPermissions(allowedLocalEndpoints = localEndpoints),
            storage = storage,
            chatSend = chatSend,
            ui = ui,
        )
        val p = InstalledPlugin(
            id = id,
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "abc123",
            manifest = PluginManifest(
                id = id,
                name = "Web Plugin",
                version = "1.0.0",
                permissions = perms,
                configFields = configFields,
                ui = if (ui) PluginUiSpec("ui/index.html", "面板") else null,
            ),
            approvedPermissions = perms,
            nonSecretConfig = nonSecretConfig,
        )
        val vdir = p.versionDir(root)
        File(vdir, "ui").mkdirs()
        File(vdir, "ui/index.html").writeText("<html><body>hi</body></html>", Charsets.UTF_8)
        File(vdir, "ui/app.js").writeText("window.ok = true;", Charsets.UTF_8)
        File(vdir, "ui/style.css").writeText("body{}", Charsets.UTF_8)
        return p
    }

    @Test fun assetServerEnforcesVirtualOriginMimeCspMethodTraversalAndSymlinks() {
        val root = tmp.newFolder("assets-root")
        val p = samplePlugin(root = root)
        val server = PluginAssetServer(p, root)

        assertTrue(server.virtualOrigin.matches(Regex("^https://s-[a-f0-9]{16}\\.plugin\\.lianxu\\.invalid$")))
        val server2 = PluginAssetServer(p, root)
        assertNotEquals("each session must receive a fresh random virtual origin", server.virtualOrigin, server2.virtualOrigin)

        val html = server.intercept("GET", "${server.virtualOrigin}/ui/index.html")
        assertEquals(200, html.status)
        assertEquals("text/html", html.mime)
        assertEquals(PluginAssetServer.HTML_CSP, html.headers["Content-Security-Policy"])
        assertEquals("nosniff", html.headers["X-Content-Type-Options"])

        val js = server.intercept("GET", "${server.virtualOrigin}/ui/app.js")
        assertEquals(200, js.status)
        assertEquals("application/javascript", js.mime)
        assertEquals("nosniff", js.headers["X-Content-Type-Options"])
        assertNull(js.headers["Content-Security-Policy"])

        val runner = server.intercept("GET", "${server.virtualOrigin}${PluginAssetServer.RUNNER_PATH}", runnerHtml = "<html>ok</html>")
        assertEquals(200, runner.status)
        assertEquals("text/html", runner.mime)
        assertEquals(PluginAssetServer.HTML_CSP, runner.headers["Content-Security-Policy"])

        // Blocked cases -> 403.
        val outside = tmp.newFile("outside.txt").apply { writeText("secret") }
        val blockedUrls = listOf(
            "POST" to "${server.virtualOrigin}/ui/index.html",
            "GET" to "https://evil.example.org/ui/index.html",
            "GET" to "http://plugin-${PluginFileIO.safeDirName(p.id).take(12)}.lianxu.invalid/ui/index.html",
            "GET" to "${server.virtualOrigin}:8443/ui/index.html",
            "GET" to "https://user@${server.virtualOrigin.removePrefix("https://")}/ui/index.html",
            "GET" to "${server.virtualOrigin}/../secret.txt",
            "GET" to "${server.virtualOrigin}/ui\\app.js",
            "GET" to "${server.virtualOrigin}/ui/app.js\u0000.png",
            "GET" to "${server.virtualOrigin}/missing.js",
        )
        for ((method, url) in blockedUrls) {
            assertEquals("Expected 403 for $method $url", 403, server.intercept(method, url).status)
        }

        // Symlink rejection (when OS allows creating symlinks).
        val linkFile = File(p.versionDir(root), "ui/link.txt")
        val linkCreated = runCatching { Files.createSymbolicLink(linkFile.toPath(), outside.toPath()) }.isSuccess
        if (linkCreated) {
            assertEquals(403, server.intercept("GET", "${server.virtualOrigin}/ui/link.txt").status)
        }

        // runnerHtml escapes </script> cleanly inside JSON.parse(...) and has no dummy toast roundtrip.
        val generated = PluginSdkScript.runnerHtml("/ui/app.js", "runTool", """{"x":"</script><script>alert(1)"}""", "run-1")
        assertFalse(generated.contains("__unused__"))
        assertFalse(generated.contains("</script><script>alert(1)"))
        assertTrue(generated.contains("JSON.parse("))
        assertTrue(generated.contains("""src="/ui/app.js""""))
    }

    @Test fun rpcRouterValidatesTokenGuardPermissionsSecretsHeadlessModeAndNoFriendLeak() {
        val root = tmp.newFolder("rpc-root")
        val vault = PluginVault(tmp.newFolder("rpc-vault"), FakeAesGcmPluginCipher())
        val secretVal = "sk-rpc-hidden-1122"
        vault.putSecret("com.example.web", "apiKey", secretVal)

        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()

        MockWebServer().use { mock ->
            mock.useHttps(serverCerts.sslSocketFactory())
            mock.start()
            val origin = "https://127.0.0.1:${mock.port}"
            val roleId = "friend-private-id-9988"
            val p = samplePlugin(
                root = root,
                localEndpoints = listOf(origin),
                configFields = listOf(
                    PluginConfigField("theme", "主题", secret = false, defaultValue = "warm"),
                    PluginConfigField("fallback", "默认项", secret = false, defaultValue = "auto"),
                    PluginConfigField("apiKey", "密钥", secret = true, allowedOrigin = origin),
                ),
            )
            val gate = PluginHttpGate(
                baseClient = OkHttpClient.Builder().sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build(),
            )
            var active = true
            val headlessRouter = PluginRpcRouter(
                plugin = p,
                rootDir = root,
                roleId = roleId,
                headless = true,
                sessionToken = "tok-1",
                vault = vault,
                httpGate = gate,
                guard = { active },
            )

            fun call(router: PluginRpcRouter, method: String, paramsJson: String = "{}", token: String = "tok-1") =
                JsonParser.parseString(
                    router.handle("""{"id":"1","sessionToken":"$token","method":"$method","params":$paramsJson}""")
                ).asJsonObject

            // Token mismatch rejected.
            assertFalse(call(headlessRouter, "config.get", """{"key":"theme"}""", token = "bad")["ok"].asBoolean)

            // Storage CRUD.
            assertTrue(call(headlessRouter, "storage.set", """{"key":"count","value":3}""")["ok"].asBoolean)
            assertEquals(3, call(headlessRouter, "storage.get", """{"key":"count"}""")["result"].asInt)
            assertEquals("count", call(headlessRouter, "storage.list")["result"].asJsonArray[0].asString)
            assertTrue(call(headlessRouter, "storage.remove", """{"key":"count"}""")["ok"].asBoolean)
            assertFalse(call(headlessRouter, "storage.get", """{"key":"count"}""").has("result"))

            // Config: non-secret & default allowed, secret denied.
            assertEquals("paper", call(headlessRouter, "config.get", """{"key":"theme"}""")["result"].asString)
            assertEquals("auto", call(headlessRouter, "config.get", """{"key":"fallback"}""")["result"].asString)
            assertFalse(call(headlessRouter, "config.get", """{"key":"apiKey"}""")["ok"].asBoolean)

            // http.request routed through gate with redaction and no friendId leakage.
            mock.enqueue(MockResponse.Builder().code(200).body("""{"echo":"$secretVal"}""").build())
            val httpRes = call(
                headlessRouter,
                "http.request",
                """{"method":"GET","url":"$origin/x","headers":{"Authorization":"Bearer {{secret.apiKey}}"}}""",
            )
            assertTrue(httpRes["ok"].asBoolean)
            val httpBody = httpRes["result"].asJsonObject["body"].asString
            assertFalse(httpBody.contains(secretVal))
            assertTrue(httpBody.contains("[已脱敏]"))
            assertFalse(httpRes.toString().contains(roleId))

            // Headless rejects UI and chat draft calls.
            assertFalse(call(headlessRouter, "chat.proposeDraft", """{"text":"hi"}""")["ok"].asBoolean)
            assertFalse(call(headlessRouter, "ui.close")["ok"].asBoolean)
            assertFalse(call(headlessRouter, "ui.toast", """{"message":"hi"}""")["ok"].asBoolean)

            // Guard revocation blocks all RPCs.
            active = false
            assertFalse(call(headlessRouter, "config.get", """{"key":"theme"}""")["ok"].asBoolean)

            // Permission checks: storage=false denied; chat.proposeDraft requires visible mode + chatSend=true.
            val noPerm = samplePlugin(root = root, storage = false, chatSend = false)
            val noPermRouter = PluginRpcRouter(noPerm, root, roleId, headless = false, sessionToken = "tok-2", vault = vault, guard = { true })
            assertFalse(call(noPermRouter, "storage.get", """{"key":"k"}""", token = "tok-2")["ok"].asBoolean)
            assertFalse(call(noPermRouter, "chat.proposeDraft", """{"text":"hi"}""", token = "tok-2")["ok"].asBoolean)

            val drafts = mutableListOf<String>()
            val toasts = mutableListOf<String>()
            var closed = false
            val uiPlugin = samplePlugin(root = root, storage = true, chatSend = true)
            val uiRouter = PluginRpcRouter(
                uiPlugin, root, roleId, headless = false, sessionToken = "tok-3", vault = vault, guard = { true },
                onProposeDraft = { drafts += it }, onToast = { toasts += it }, onClose = { closed = true },
            )
            assertTrue(call(uiRouter, "chat.proposeDraft", """{"text":"草稿内容"}""", token = "tok-3")["ok"].asBoolean)
            assertTrue(call(uiRouter, "ui.toast", """{"message":"提示"}""", token = "tok-3")["ok"].asBoolean)
            assertTrue(call(uiRouter, "ui.close", token = "tok-3")["ok"].asBoolean)
            assertEquals(listOf("草稿内容"), drafts)
            assertEquals(listOf("提示"), toasts)
            assertTrue(closed)

            // P0-1: http.request non-ASCII header mixed with secret NEVER leaks secret back to JS.
            val activeRouter = PluginRpcRouter(
                plugin = p,
                rootDir = root,
                roleId = roleId,
                headless = true,
                sessionToken = "tok-act",
                vault = vault,
                httpGate = gate,
                guard = { true },
            )
            val badHdrRes = call(
                activeRouter,
                "http.request",
                """{"method":"GET","url":"$origin/x","headers":{"X-Custom":"测试-{{secret.apiKey}}"}}""",
                token = "tok-act",
            )
            assertFalse(badHdrRes["ok"].asBoolean)
            assertEquals("请求头格式无效", badHdrRes["error"].asString)
            assertFalse(badHdrRes.toString().contains(secretVal))

            // P0-8: getWithVersion + expectedVersion CAS conflict returns code="conflict" & currentVersion.
            val v0 = call(activeRouter, "storage.getWithVersion", """{"key":"notes"}""", token = "tok-act")
            assertTrue(v0["ok"].asBoolean)
            val baseVer = v0["result"].asJsonObject["version"].asLong
            val w1 = call(activeRouter, "storage.set", """{"key":"notes","value":["a"],"expectedVersion":$baseVer}""", token = "tok-act")
            assertTrue(w1["ok"].asBoolean)
            assertEquals(baseVer + 1L, w1["result"].asLong)
            val stale = call(activeRouter, "storage.set", """{"key":"notes","value":["b"],"expectedVersion":$baseVer}""", token = "tok-act")
            assertFalse(stale["ok"].asBoolean)
            assertEquals("conflict", stale["code"].asString)
            assertEquals(baseVer + 1L, stale["currentVersion"].asLong)
        }
    }

    @Test fun parseDoneSentinelHandlesMalformedJsPayloadsWithoutThrowing() {
        assertEquals(PluginSdkScript.DoneSentinel.Pending, PluginSdkScript.parseDoneSentinel("", "r1"))
        assertEquals(PluginSdkScript.DoneSentinel.Pending, PluginSdkScript.parseDoneSentinel("\"\"", "r1"))
        assertEquals(PluginSdkScript.DoneSentinel.Pending, PluginSdkScript.parseDoneSentinel("null", "r1"))
        assertTrue(PluginSdkScript.parseDoneSentinel("\"{\\\"runId\\\":null}\"", "r1") is PluginSdkScript.DoneSentinel.Err)
        assertTrue(PluginSdkScript.parseDoneSentinel("\"{\\\"runId\\\":{},\\\"ok\\\":\\\"bad\\\"}\"", "r1") is PluginSdkScript.DoneSentinel.Err)
        assertTrue(PluginSdkScript.parseDoneSentinel("\"{\\\"runId\\\":\\\"r1\\\",\\\"ok\\\":true,\\\"result\\\":123}\"", "r1") is PluginSdkScript.DoneSentinel.Err)
        val ok = PluginSdkScript.parseDoneSentinel("\"{\\\"runId\\\":\\\"r1\\\",\\\"ok\\\":true,\\\"result\\\":\\\"42\\\"}\"", "r1")
        assertEquals(PluginSdkScript.DoneSentinel.Ok("42"), ok)
        val err = PluginSdkScript.parseDoneSentinel("\"{\\\"runId\\\":\\\"r1\\\",\\\"ok\\\":false,\\\"error\\\":\\\"boom\\\"}\"", "r1")
        assertEquals(PluginSdkScript.DoneSentinel.Err("boom"), err)
    }
}
