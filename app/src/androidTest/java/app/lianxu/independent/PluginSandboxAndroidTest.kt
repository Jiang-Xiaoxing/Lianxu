package app.lianxu.independent

import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PluginSandboxAndroidTest {
    private val tempDirs = mutableListOf<File>()

    private fun freshDir(name: String): File {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "plugin-m2-$name-${System.nanoTime()}").apply { mkdirs() }
        tempDirs += dir
        return dir
    }

    @After fun cleanup() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    @Test fun keystoreVaultRoundTripAndDelete() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val vaultDir = freshDir("vault")
        val dbName = "m2-android-test-${System.nanoTime()}"
        val pluginId = "com.example.androidvault"
        val secretVal = "sk-android-keystore-998877"
        val vault = PluginVault(vaultDir, AndroidKeystorePluginCipher(dbName))
        try {
            vault.putSecret(pluginId, "apiKey", secretVal)
            assertEquals(secretVal, vault.getSecret(pluginId, "apiKey"))
            assertEquals(setOf("apiKey"), vault.configuredKeys(pluginId))
            assertEquals("k=[已脱敏]", Diagnostics.redact("k=$secretVal"))

            val encFile = File(vaultDir, "${PluginFileIO.safeDirName(pluginId)}.enc")
            assertTrue(encFile.exists())
            assertFalse(String(encFile.readBytes(), Charsets.ISO_8859_1).contains(secretVal))
        } finally {
            vault.deletePluginSecrets(pluginId)
        }
        assertNull(vault.getSecret(pluginId, "apiKey"))
        assertTrue(vault.configuredKeys(pluginId).isEmpty())
    }

    @Test fun headlessWebViewExecutesToolWithStorageConfigAndLoopbackHttp() = runBlocking(Dispatchers.Default) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = freshDir("headless-root")
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val origin = "http://127.0.0.1:$port"
            val stop = AtomicBoolean(false)
            val hits = AtomicInteger(0)
            val serverThread = Thread {
                while (!stop.get()) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    runCatching {
                        sock.use { s ->
                            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                            val reqLine = reader.readLine() ?: return@use
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            hits.incrementAndGet()
                            val body = """{"path":"${reqLine.split(' ').getOrElse(1) { "/" }}","ok":true}"""
                            val writer = OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8)
                            writer.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body")
                            writer.flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            try {
                val perms = PluginPermissions(
                    network = PluginNetworkPermissions(allowedLocalEndpoints = listOf(origin)),
                    storage = true,
                    chatSend = true,
                    ui = true,
                )
                val plugin = InstalledPlugin(
                    id = "com.example.jsrun",
                    sourceKind = PluginSourceKind.ZIP,
                    installGen = 1L,
                    enabled = true,
                    digestSha256 = "001122",
                    manifest = PluginManifest(
                        id = "com.example.jsrun",
                        name = "JS Sandbox",
                        version = "1.0.0",
                        permissions = perms,
                        configFields = listOf(
                            PluginConfigField("greeting", "问候", secret = false, defaultValue = "你好"),
                            PluginConfigField("apiKey", "密钥", secret = true),
                        ),
                    ),
                    approvedPermissions = perms,
                    nonSecretConfig = mapOf("greeting" to "早安"),
                )
                val scriptFile = File(plugin.versionDir(root), "tools/calc.js")
                scriptFile.parentFile?.mkdirs()
                scriptFile.writeText(
                    """
                    window.runTool = async function(args, L) {
                      await L.storage.set("k", {n: args.n + 1});
                      var stored = await L.storage.get("k");
                      var cfg = await L.config.get("greeting");
                      var secretBlocked = false;
                      try { await L.config.get("apiKey"); } catch (e) { secretBlocked = true; }
                      var draftBlocked = false;
                      try { await L.chat.proposeDraft("nope"); } catch (e) { draftBlocked = true; }
                      var resp = await L.http.request({method: "GET", url: "$origin/echo"});
                      return {
                        n: stored.n,
                        cfg: cfg,
                        secretBlocked: secretBlocked,
                        draftBlocked: draftBlocked,
                        httpStatus: resp.status,
                        httpBody: resp.body
                      };
                    };
                    """.trimIndent(),
                    Charsets.UTF_8,
                )

                val runner = PluginHeadlessRunner(
                    context = ctx,
                    rootDir = root,
                    vault = null,
                    httpGate = PluginHttpGate(),
                    timeoutMs = 10_000L,
                )
                val res = runner.execute(
                    plugin = plugin,
                    scriptPath = "tools/calc.js",
                    exportName = "runTool",
                    argsJson = """{"n":41}""",
                    roleId = "role-android-1",
                    guard = { true },
                )
                assertTrue("Expected success, got ${res.exceptionOrNull()}", res.isSuccess)
                val obj = JsonParser.parseString(res.getOrThrow()).asJsonObject
                assertEquals(42, obj["n"].asInt)
                assertEquals("早安", obj["cfg"].asString)
                assertTrue(obj["secretBlocked"].asBoolean)
                assertTrue(obj["draftBlocked"].asBoolean)
                assertEquals(200, obj["httpStatus"].asInt)
                assertTrue(obj["httpBody"].asString.contains("/echo"))
                assertEquals(1, hits.get())
            } finally {
                stop.set(true)
                runCatching { ss.close() }
                serverThread.join(1000)
            }
        }
    }

    @Test fun headlessInfiniteLoopTimesOutWithoutFreezingMainThread() = runBlocking(Dispatchers.Default) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = freshDir("headless-loop")
        val plugin = InstalledPlugin(
            id = "com.example.loop",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "334455",
            manifest = PluginManifest(id = "com.example.loop", name = "Loop", version = "1.0.0"),
            approvedPermissions = PluginPermissions(),
        )
        val scriptFile = File(plugin.versionDir(root), "tools/spin.js")
        scriptFile.parentFile?.mkdirs()
        scriptFile.writeText("window.spin = function() { while (true) {} };", Charsets.UTF_8)

        val mainHandler = Handler(Looper.getMainLooper())
        val ticks = AtomicInteger(0)
        val keepTicking = AtomicBoolean(true)
        val tickLatch = CountDownLatch(5)
        val ticker = object : Runnable {
            override fun run() {
                if (!keepTicking.get()) return
                ticks.incrementAndGet()
                tickLatch.countDown()
                mainHandler.postDelayed(this, 100L)
            }
        }
        mainHandler.post(ticker)

        val runner = PluginHeadlessRunner(context = ctx, rootDir = root, vault = null, timeoutMs = 1500L)
        val start = System.currentTimeMillis()
        val res = runner.execute(plugin, "tools/spin.js", "spin", "{}", null) { true }
        val elapsed = System.currentTimeMillis() - start
        keepTicking.set(false)
        mainHandler.removeCallbacks(ticker)

        assertTrue("Infinite loop must fail with timeout", res.isFailure)
        assertTrue("Unexpected error: ${res.exceptionOrNull()?.message}", res.exceptionOrNull()?.message.orEmpty().contains("超时"))
        assertTrue("Main thread must stay responsive during JS infinite loop (ticks=${ticks.get()})", tickLatch.await(1, TimeUnit.SECONDS))
        assertTrue("Timeout teardown should finish promptly (elapsed=${elapsed}ms)", elapsed < 8000L)
    }

    @Test fun externalOriginBlockedAndSharedPolicyCoexistsWithOnDemandBrowser() {
        val root = freshDir("policy-root")
        val plugin = InstalledPlugin(
            id = "com.example.policy",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "667788",
            manifest = PluginManifest(id = "com.example.policy", name = "Policy", version = "1.0.0"),
            approvedPermissions = PluginPermissions(),
        )
        val assetServer = PluginAssetServer(plugin, root)
        assertEquals(403, assetServer.intercept("GET", "https://example.com/evil.js").status)
        assertEquals(403, assetServer.intercept("GET", "http://127.0.0.1:8080/x").status)
        assertEquals(403, assetServer.intercept("POST", "${assetServer.virtualOrigin}${PluginAssetServer.RUNNER_PATH}").status)

        // Calling shared policy twice is idempotent and keeps process-wide cookies disabled.
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.runOnMainSync {
            WebViewSandboxPolicy.ensureGlobalDenyInstalled()
            WebViewSandboxPolicy.ensureGlobalDenyInstalled()
            assertFalse(CookieManager.getInstance().acceptCookie())
            val blocked = WebViewSandboxPolicy.blockedResponse()
            assertEquals(403, blocked.statusCode)
        }

        // Verify OnDemandBrowser's network gate still blocks non-public HTTP URLs and keeps cookie deny intact.
        val gate = BrowserNetworkGate(wire = PublicWebTransport(), isCurrent = { true })
        val gateResp = gate.intercept("GET", "http://127.0.0.1:8080/secret", isMainFrame = true)
        assertEquals(403, gateResp.statusCode)
        inst.runOnMainSync {
            assertFalse(CookieManager.getInstance().acceptCookie())
        }
    }

    @Test fun webSurfaceInjectsSdkBeforeBodyScriptAndClosesOnRevoke() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = freshDir("surface-root")
        val plugin = InstalledPlugin(
            id = "com.example.surface",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "99aabb",
            manifest = PluginManifest(
                id = "com.example.surface",
                name = "Surface",
                version = "1.0.0",
                permissions = PluginPermissions(storage = true, ui = true),
                configFields = listOf(PluginConfigField("label", "标签", secret = false, defaultValue = "ok-theme")),
                ui = PluginUiSpec("ui/index.html", "Surface"),
            ),
            approvedPermissions = PluginPermissions(storage = true, ui = true),
        )
        val htmlFile = File(plugin.versionDir(root), "ui/index.html")
        htmlFile.parentFile?.mkdirs()
        // Calls window.Lianxu.ready() synchronously during initial page parse — fails if SDK injected late!
        htmlFile.writeText(
            """
            <!doctype html><html><head><meta charset="utf-8"></head><body>
            <script>
              window.__syncHasSdk = Boolean(window.Lianxu && typeof window.Lianxu.ready === "function");
              window.__readyDone = false;
              window.Lianxu.ready().then(function(){ return window.Lianxu.config.get("label"); }).then(function(v){
                window.__readyDone = true;
                window.__cfgVal = v;
              });
            </script>
            </body></html>
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val inst = InstrumentationRegistry.getInstrumentation()
        val closedLatch = CountDownLatch(1)
        var surfaceRef: PluginWebSurface? = null
        inst.runOnMainSync {
            surfaceRef = PluginWebSurface(
                context = ctx,
                plugin = plugin,
                rootDir = root,
                roleId = "role-surf",
                darkMode = false,
                vault = null,
                guard = { true },
                onClose = { closedLatch.countDown() },
            )
        }
        try {
            val deadline = System.currentTimeMillis() + 8000L
            var resolved = ""
            while (System.currentTimeMillis() < deadline) {
                val resLatch = CountDownLatch(1)
                inst.runOnMainSync {
                    surfaceRef?.view?.evaluateJavascript(
                        "JSON.stringify({sync:!!window.__syncHasSdk,done:!!window.__readyDone,val:window.__cfgVal||''})"
                    ) { raw ->
                        resolved = raw.orEmpty()
                        resLatch.countDown()
                    }
                }
                resLatch.await(1, TimeUnit.SECONDS)
                if (resolved.contains("\\\"done\\\":true") || resolved.contains("\"done\":true")) break
                Thread.sleep(100)
            }
            assertTrue("Expected synchronous window.Lianxu injection & ready() completion, got: $resolved", resolved.contains("sync") && resolved.contains("ok-theme"))

            // Triggering revoke bus must close and tear down PluginWebSurface.
            PluginLifecycleBus.onPluginRevoked(plugin.id)
            assertTrue("PluginWebSurface must close on revoke event", closedLatch.await(3, TimeUnit.SECONDS))
        } finally {
            inst.runOnMainSync { surfaceRef?.destroy() }
        }
    }

    @Test fun headlessRunnerCleansUpOnParentCoroutineCancellation() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = freshDir("cancel-root")
        val plugin = InstalledPlugin(
            id = "com.example.cancel",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "ccddee",
            manifest = PluginManifest(id = "com.example.cancel", name = "Cancel", version = "1.0.0"),
            approvedPermissions = PluginPermissions(),
        )
        val scriptFile = File(plugin.versionDir(root), "tools/wait.js")
        scriptFile.parentFile?.mkdirs()
        scriptFile.writeText("window.hang = function() { return new Promise(function(){}); };", Charsets.UTF_8)

        val runner = PluginHeadlessRunner(context = ctx, rootDir = root, vault = null, timeoutMs = 10_000L)
        val done = CountDownLatch(1)
        val thread = Thread {
            runBlocking {
                val job = launch(Dispatchers.Default) {
                    runner.execute(plugin, "tools/wait.js", "hang", "{}", null) { true }
                }
                Thread.sleep(400)
                job.cancel()
                job.join()
            }
            done.countDown()
        }.apply { start() }
        assertTrue("Cancelled runner must finish teardown promptly", done.await(5, TimeUnit.SECONDS))
        thread.join(1000)

        // Confirm subsequent run acquires mutex cleanly (no leaked WebView/lock).
        val okScript = File(plugin.versionDir(root), "tools/ok.js")
        okScript.writeText("window.okFn = function() { return 'alive'; };", Charsets.UTF_8)
        val followUp = runBlocking(Dispatchers.Default) {
            runner.execute(plugin, "tools/ok.js", "okFn", "{}", null) { true }
        }
        assertTrue(followUp.isSuccess && followUp.getOrThrow().contains("alive"))
    }

    @Test fun headlessMalformedDoneSentinelFailsSafelyWithoutMainThreadCrash() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = freshDir("malformed-root")
        val plugin = InstalledPlugin(
            id = "com.example.malformed",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "ddeeff",
            manifest = PluginManifest(id = "com.example.malformed", name = "Malformed", version = "1.0.0"),
            approvedPermissions = PluginPermissions(),
        )
        val scriptFile = File(plugin.versionDir(root), "tools/bad.js")
        scriptFile.parentFile?.mkdirs()
        scriptFile.writeText(
            """
            window.bad = function() {
              window.__lxDone = { runId: null, ok: "not-bool" };
              return new Promise(function(){});
            };
            """.trimIndent(),
            Charsets.UTF_8,
        )
        val runner = PluginHeadlessRunner(context = ctx, rootDir = root, vault = null, timeoutMs = 5_000L)
        val res = runBlocking(Dispatchers.Default) {
            runner.execute(plugin, "tools/bad.js", "bad", "{}", null) { true }
        }
        assertTrue("Malformed __lxDone must fail cleanly without crashing process", res.isFailure)
        assertTrue("Unexpected error: ${res.exceptionOrNull()?.message}", res.exceptionOrNull()?.message.orEmpty().contains("格式无效"))
    }
}
