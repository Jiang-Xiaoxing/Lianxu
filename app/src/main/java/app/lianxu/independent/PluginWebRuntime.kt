package app.lianxu.independent

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class PluginSessionSnapshot(
    val mode: PluginRunMode,
    val pluginId: String,
    val packageDigest: String,
    val installGen: Long,
    val roleId: String?,
    val roleBindingGen: Long,
    val dataEpoch: Long,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    val scheduleContext: Pair<String, String>? = null,
)

/** Process-wide priority single-flight queue: foreground (UI/TOOL/CONTEXT) always runs ahead of SCHEDULE. */
internal object PluginHeadlessQueue {
    private data class Waiter(
        val foreground: Boolean,
        val ticket: CompletableDeferred<Unit>,
        var granted: Boolean = false,
        var cancelled: Boolean = false,
        var released: Boolean = false,
    )

    private val lock = Any()
    private var busy = false
    private val foregroundQueue = ArrayDeque<Waiter>()
    private val backgroundQueue = ArrayDeque<Waiter>()

    private suspend fun acquire(foreground: Boolean) {
        val waiter = Waiter(foreground, CompletableDeferred())
        val grantedNow = synchronized(lock) {
            if (!busy) {
                busy = true
                waiter.granted = true
                true
            } else {
                if (foreground) foregroundQueue.addLast(waiter) else backgroundQueue.addLast(waiter)
                false
            }
        }
        if (grantedNow) return
        try {
            waiter.ticket.await()
        } catch (e: Throwable) {
            val releaseNeeded = synchronized(lock) {
                waiter.cancelled = true
                if (waiter.granted && !waiter.released) {
                    waiter.released = true
                    true
                } else {
                    if (!waiter.granted) {
                        if (foreground) foregroundQueue.remove(waiter) else backgroundQueue.remove(waiter)
                    }
                    false
                }
            }
            if (releaseNeeded) release()
            throw e
        }
    }

    private fun release() {
        while (true) {
            val next = synchronized(lock) {
                var chosen: Waiter? = null
                while (true) {
                    val polled = foregroundQueue.pollFirst() ?: backgroundQueue.pollFirst() ?: break
                    if (!polled.cancelled) {
                        polled.granted = true
                        chosen = polled
                        break
                    }
                }
                if (chosen == null) busy = false
                chosen
            } ?: return
            if (next.ticket.complete(Unit)) return
            val retryNext = synchronized(lock) {
                next.cancelled = true
                if (!next.released) {
                    next.released = true
                    true
                } else {
                    false
                }
            }
            if (!retryNext) return
        }
    }

    suspend fun <T> withSlot(foreground: Boolean, block: suspend () -> T): T {
        acquire(foreground)
        try {
            return block()
        } finally {
            release()
        }
    }
}

/** Shared process-wide WebView deny policy so OnDemandBrowser and plugins never overwrite each other. */
internal object WebViewSandboxPolicy {
    private val installed = AtomicBoolean(false)

    fun blockedResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))

    fun ensureGlobalDenyInstalled() {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            CookieManager.getInstance().setAcceptCookie(false)
            ServiceWorkerController.getInstance().apply {
                serviceWorkerWebSettings.apply {
                    blockNetworkLoads = true
                    allowContentAccess = false
                    allowFileAccess = false
                }
                setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest) = blockedResponse()
                })
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun applyBaseSettings(web: WebView) {
        ensureGlobalDenyInstalled()
        web.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, false)
        web.setDownloadListener { _, _, _, _, _ -> }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
        }
    }
}

internal data class PluginAssetResponse(
    val status: Int,
    val reason: String,
    val mime: String,
    val headers: Map<String, String>,
    val bytes: ByteArray,
)

/** Read-only virtual-origin asset server pinned to a plugin's immutable version directory. */
internal class PluginAssetServer(
    private val plugin: InstalledPlugin,
    private val rootDir: File,
    val virtualOrigin: String = randomVirtualOrigin(),
) {
    companion object {
        const val HTML_CSP = "default-src 'self' 'unsafe-inline' data:; connect-src 'none'; img-src 'self' data:; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"
        const val RUNNER_PATH = "/__runner.html"

        fun randomVirtualOrigin(): String =
            "https://s-${UUID.randomUUID().toString().replace("-", "").take(16)}.plugin.lianxu.invalid"

        fun virtualOriginFor(pluginId: String): String =
            "https://plugin-${PluginFileIO.safeDirName(pluginId).take(12)}.lianxu.invalid"

        fun mimeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "jpg", "jpeg" -> "image/jpeg"
            "md", "txt" -> "text/plain"
            else -> "application/octet-stream"
        }

        private fun blocked(): PluginAssetResponse =
            PluginAssetResponse(403, "Blocked", "text/plain", mapOf("X-Content-Type-Options" to "nosniff"), byteArrayOf())
        private fun injectIntoHead(rawHtml: String, snippet: String): String {
            val headRegex = Regex("<head(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
            val m = headRegex.find(rawHtml)
            return if (m != null) {
                rawHtml.substring(0, m.range.last + 1) + snippet + rawHtml.substring(m.range.last + 1)
            } else {
                snippet + rawHtml
            }
        }
    }

    private fun htmlResponse(body: String): PluginAssetResponse = PluginAssetResponse(
        status = 200,
        reason = "OK",
        mime = "text/html",
        headers = mapOf(
            "Content-Security-Policy" to HTML_CSP,
            "X-Content-Type-Options" to "nosniff",
        ),
        bytes = body.toByteArray(Charsets.UTF_8),
    )

    fun intercept(method: String, rawUrl: String, runnerHtml: String? = null, injectHeadHtml: String? = null): PluginAssetResponse {
        if (!method.equals("GET", ignoreCase = true)) return blocked()
        if ('\u0000' in rawUrl || '\\' in rawUrl) return blocked()
        val parsed = runCatching { java.net.URI(rawUrl) }.getOrNull() ?: return blocked()
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return blocked()
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return blocked()
        if (parsed.userInfo != null || parsed.port != -1) return blocked()
        if ("$scheme://$host" != virtualOrigin) return blocked()

        val rawPath = parsed.rawPath.orEmpty()
        if (rawPath == RUNNER_PATH && runnerHtml != null) return htmlResponse(runnerHtml)
        val rel = rawPath.removePrefix("/")
        val normalized = runCatching { PluginManifest.normalizeRelativePath(rel) }.getOrNull() ?: return blocked()
        val versionDir = plugin.versionDir(rootDir)
        val canonicalRoot = runCatching { versionDir.canonicalPath + File.separator }.getOrNull() ?: return blocked()
        val target = File(versionDir, normalized)
        if (!target.exists() || !target.isFile) return blocked()
        if (runCatching { Files.isSymbolicLink(target.toPath()) }.getOrDefault(true)) return blocked()
        val canonicalTarget = runCatching { target.canonicalPath }.getOrNull() ?: return blocked()
        if (!canonicalTarget.startsWith(canonicalRoot)) return blocked()

        val mime = mimeFor(normalized)
        val rawBytes = runCatching { target.readBytes() }.getOrNull() ?: return blocked()
        val bytes = if (mime == "text/html" && !injectHeadHtml.isNullOrEmpty()) {
            injectIntoHead(String(rawBytes, Charsets.UTF_8), injectHeadHtml).toByteArray(Charsets.UTF_8)
        } else rawBytes
        val headers = buildMap {
            put("X-Content-Type-Options", "nosniff")
            if (mime == "text/html") put("Content-Security-Policy", HTML_CSP)
        }
        return PluginAssetResponse(200, "OK", mime, headers, bytes)
    }

    fun toWebResourceResponse(res: PluginAssetResponse): WebResourceResponse =
        WebResourceResponse(res.mime, "UTF-8", res.status, res.reason, res.headers, ByteArrayInputStream(res.bytes))
}

/** Pure RPC router backing WebMessagePort messages; validates sessionToken, guard(), permissions, and secrets. */
internal class PluginRpcRouter(
    private val plugin: InstalledPlugin,
    private val rootDir: File,
    private val roleId: String?,
    private val headless: Boolean,
    private val sessionToken: String,
    private val vault: PluginVault?,
    private val httpGate: PluginHttpGate = PluginHttpGate(),
    private val guard: () -> Boolean,
    private val onProposeDraft: ((String) -> Unit)? = null,
    private val onClose: (() -> Unit)? = null,
    private val onToast: ((String) -> Unit)? = null,
    private val dataBridge: PluginDataBridge? = null,
    private val llmProxy: PluginLlmProxy? = null,
    private val sessionMode: PluginRunMode = if (headless) PluginRunMode.TOOL else PluginRunMode.UI,
    private val snapshot: PluginSessionSnapshot? = null,
    private val onCopyText: ((String) -> Boolean)? = null,
    private val onExportTextFile: ((String, String) -> Boolean)? = null,
    private val onImportTextFile: (() -> String?)? = null,
) {
    private val gson = Gson()
    private val secretKeys = plugin.manifest.configFields.filter { it.secret }.map { it.key }.toSet()

    private fun liveGuard(): Boolean {
        val snap = snapshot
        if (snap != null) {
            if (snap.cancelled.get()) return false
            if (AppMutationGate.dataEpoch() != snap.dataEpoch) return false
        }
        return guard()
    }

    private fun ok(id: String, result: JsonElement?): String = gson.toJson(
        JsonObject().apply {
            addProperty("id", id)
            addProperty("ok", true)
            if (result != null) add("result", result)
        }
    )

    private fun err(id: String, message: String, code: String? = null, currentVersion: Long? = null): String = gson.toJson(
        JsonObject().apply {
            addProperty("id", id)
            addProperty("ok", false)
            addProperty("error", Diagnostics.redact(message).take(300))
            if (!code.isNullOrEmpty()) addProperty("code", code)
            if (currentVersion != null) addProperty("currentVersion", currentVersion)
        }
    )

    private fun parseExpectedVersion(params: JsonObject): Pair<Boolean, Long?> {
        val el = params["expectedVersion"] ?: return true to null
        if (el.isJsonNull) return true to null
        if (!el.isJsonPrimitive || !el.asJsonPrimitive.isNumber) return false to null
        val d = el.asDouble
        if (!d.isFinite() || d != kotlin.math.floor(d) || d < 0.0 || d > Long.MAX_VALUE.toDouble()) return false to null
        return true to d.toLong()
    }

    fun handle(rawMessage: String): String {
        val req = runCatching { JsonParser.parseString(rawMessage).asJsonObject }.getOrNull()
            ?: return err("", "无效的 RPC 消息")
        val id = req["id"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val token = req["sessionToken"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (token != sessionToken) return err(id, "会话令牌无效")
        if (!liveGuard()) return err(id, "插件状态或角色授权已变化")
        val method = req["method"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val params = req["params"]?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()

        return try {
            when (method) {
                "storage.get" -> {
                    require(plugin.approvedPermissions.storage) { "未授权存储权限" }
                    val key = params["key"]?.asString.orEmpty()
                    val snap = PluginStore.read(rootDir, plugin.id, roleId)
                    if (snap.corrupt) return err(id, "插件存储文件已损坏", code = "storage_corrupt")
                    ok(id, snap.entries[key])
                }
                "storage.getWithVersion" -> {
                    require(plugin.approvedPermissions.storage) { "未授权存储权限" }
                    val key = params["key"]?.asString.orEmpty()
                    val snap = PluginStore.read(rootDir, plugin.id, roleId)
                    if (snap.corrupt) return err(id, "插件存储文件已损坏", code = "storage_corrupt")
                    ok(id, JsonObject().apply {
                        add("value", snap.entries[key] ?: com.google.gson.JsonNull.INSTANCE)
                        addProperty("version", snap.version)
                    })
                }
                "storage.list" -> {
                    require(plugin.approvedPermissions.storage) { "未授权存储权限" }
                    val snap = PluginStore.read(rootDir, plugin.id, roleId)
                    if (snap.corrupt) return err(id, "插件存储文件已损坏", code = "storage_corrupt")
                    ok(id, gson.toJsonTree(snap.entries.keys.toList()))
                }
                "storage.set" -> {
                    require(plugin.approvedPermissions.storage) { "未授权存储权限" }
                    val key = params["key"]?.asString.orEmpty()
                    val valueEl = params["value"]
                    val (verValid, expected) = parseExpectedVersion(params)
                    if (!verValid) return err(id, "expectedVersion 须为非负整数", code = "invalid_arguments")
                    val snap = if (expected == null) PluginStore.read(rootDir, plugin.id, roleId) else null
                    val targetVer = expected ?: snap!!.version
                    val writeRes = PluginStore.write(
                        rootDir, plugin.id, roleId, key,
                        valueEl?.let { gson.toJson(it) },
                        targetVer,
                        ::liveGuard,
                    )
                    when (writeRes) {
                        is PluginStore.WriteResult.Ok -> ok(id, gson.toJsonTree(writeRes.version))
                        is PluginStore.WriteResult.Conflict -> err(id, "存储并发冲突", code = "conflict", currentVersion = writeRes.currentVersion)
                        is PluginStore.WriteResult.Denied -> err(id, writeRes.reason)
                        is PluginStore.WriteResult.QuotaExceeded -> err(id, writeRes.reason)
                    }
                }
                "storage.remove" -> {
                    require(plugin.approvedPermissions.storage) { "未授权存储权限" }
                    val key = params["key"]?.asString.orEmpty()
                    val (verValid, expected) = parseExpectedVersion(params)
                    if (!verValid) return err(id, "expectedVersion 须为非负整数", code = "invalid_arguments")
                    val snap = if (expected == null) PluginStore.read(rootDir, plugin.id, roleId) else null
                    val targetVer = expected ?: snap!!.version
                    when (val writeRes = PluginStore.write(rootDir, plugin.id, roleId, key, null, targetVer, ::liveGuard)) {
                        is PluginStore.WriteResult.Ok -> ok(id, gson.toJsonTree(writeRes.version))
                        is PluginStore.WriteResult.Conflict -> err(id, "存储并发冲突", code = "conflict", currentVersion = writeRes.currentVersion)
                        is PluginStore.WriteResult.Denied -> err(id, writeRes.reason)
                        is PluginStore.WriteResult.QuotaExceeded -> err(id, writeRes.reason)
                    }
                }
                "storage.writeBatch" -> {
                    require(plugin.approvedPermissions.storage) { "未授权存储权限" }
                    val updatesObj = params["updates"]?.takeIf { it.isJsonObject }?.asJsonObject
                        ?: return err(id, "updates 须为对象", code = "invalid_arguments")
                    val (verValid, expected) = parseExpectedVersion(params)
                    if (!verValid) return err(id, "expectedVersion 须为非负整数", code = "invalid_arguments")
                    val snap = if (expected == null) PluginStore.read(rootDir, plugin.id, roleId) else null
                    val targetVer = expected ?: snap!!.version
                    val updates = updatesObj.entrySet().associate { (k, v) ->
                        k to if (v.isJsonNull) null else gson.toJson(v)
                    }
                    val summaryKey = params["summaryKey"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                        ?: plugin.manifest.ui?.roleSummaryKey
                    when (val writeRes = PluginStore.writeBatch(rootDir, plugin.id, roleId, updates, targetVer, ::liveGuard, summaryKey)) {
                        is PluginStore.WriteResult.Ok -> ok(id, gson.toJsonTree(writeRes.version))
                        is PluginStore.WriteResult.Conflict -> err(id, "存储并发冲突", code = "conflict", currentVersion = writeRes.currentVersion)
                        is PluginStore.WriteResult.Denied -> err(id, writeRes.reason)
                        is PluginStore.WriteResult.QuotaExceeded -> err(id, writeRes.reason)
                    }
                }
                "data.chat" -> {
                    val bridge = dataBridge ?: return err(id, "数据桥不可用", code = "unavailable")
                    val startMs = params["startMs"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                    val endMs = params["endMs"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                    val cursor = params["cursor"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                    val limit = params["limit"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 50
                    val res = runBlocking { bridge.readChat(plugin, roleId, startMs, endMs, cursor, limit, ::liveGuard) }
                    res.fold({ ok(id, it) }, { err(id, it.message ?: "读取失败", code = it.message) })
                }
                "data.chatMessage" -> {
                    val bridge = dataBridge ?: return err(id, "数据桥不可用", code = "unavailable")
                    val msgId = params["messageId"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
                        ?: return err(id, "缺少 messageId", code = "invalid_arguments")
                    val res = runBlocking { bridge.getChatMessage(plugin, roleId, msgId, ::liveGuard) }
                    res.fold({ ok(id, it) }, { err(id, it.message ?: "读取失败", code = it.message) })
                }
                "data.memory" -> {
                    val bridge = dataBridge ?: return err(id, "数据桥不可用", code = "unavailable")
                    val cursor = params["cursor"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
                    val limit = params["limit"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 30
                    val res = runBlocking { bridge.readMemory(plugin, roleId, cursor, limit, ::liveGuard) }
                    res.fold({ ok(id, it) }, { err(id, it.message ?: "读取失败", code = it.message) })
                }
                "data.profile" -> {
                    val bridge = dataBridge ?: return err(id, "数据桥不可用", code = "unavailable")
                    val res = runBlocking { bridge.readProfile(plugin, roleId, ::liveGuard) }
                    res.fold({ ok(id, it) }, { err(id, it.message ?: "读取失败", code = it.message) })
                }
                "data.inner" -> {
                    val bridge = dataBridge ?: return err(id, "数据桥不可用", code = "unavailable")
                    val res = runBlocking { bridge.readInner(plugin, roleId, ::liveGuard) }
                    res.fold({ ok(id, it) }, { err(id, it.message ?: "读取失败", code = it.message) })
                }
                "data.worldBook" -> {
                    val bridge = dataBridge ?: return err(id, "数据桥不可用", code = "unavailable")
                    val res = runBlocking { bridge.readWorldBook(plugin, roleId, ::liveGuard) }
                    res.fold({ ok(id, it) }, { err(id, it.message ?: "读取失败", code = it.message) })
                }
                "llm.complete" -> {
                    val proxy = llmProxy ?: return err(id, "模型调用未开放", code = "unavailable")
                    val sys = params["system"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
                    val prompt = params["prompt"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
                    val maxTokens = params["maxTokens"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt ?: 512
                    val res = runBlocking {
                        proxy.complete(
                            plugin = plugin,
                            roleId = roleId,
                            mode = sessionMode,
                            systemPrompt = sys,
                            userPrompt = prompt,
                            maxTokens = maxTokens,
                            scheduleContext = if (sessionMode == PluginRunMode.SCHEDULE) snapshot?.scheduleContext else null,
                            guard = ::liveGuard,
                        )
                    }
                    if (res.ok) ok(id, JsonObject().apply { addProperty("text", res.text) })
                    else err(id, res.error, code = res.error)
                }
                "config.get" -> {
                    val key = params["key"]?.asString.orEmpty()
                    if (key in secretKeys) return err(id, "禁止读取密钥字段")
                    val field = plugin.manifest.configFields.firstOrNull { it.key == key }
                        ?: return err(id, "未声明的配置项")
                    val value = plugin.nonSecretConfig[key] ?: field.defaultValue
                    ok(id, gson.toJsonTree(value))
                }
                "http.request" -> {
                    val reqMethod = params["method"]?.asString ?: "GET"
                    val url = params["url"]?.asString ?: return err(id, "缺少 URL")
                    val headers = params["headers"]?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.entrySet()?.associate { (k, v) -> k to v.asString }.orEmpty()
                    val body = params["body"]?.takeUnless { it.isJsonNull }?.asString
                    val resp = httpGate.request(plugin, reqMethod, url, headers, body, vault = vault, guard = ::liveGuard)
                    ok(id, JsonObject().apply {
                        addProperty("status", resp.status)
                        addProperty("body", resp.body)
                        addProperty("truncated", resp.truncated)
                    })
                }
                "chat.proposeDraft" -> {
                    if (headless) return err(id, "无头模式不允许发送草稿")
                    require(plugin.approvedPermissions.chatSend) { "未授权聊天草稿权限" }
                    val text = params["text"]?.asString.orEmpty().take(2000)
                    onProposeDraft?.invoke(text)
                    ok(id, null)
                }
                "ui.close" -> {
                    if (headless) return err(id, "无头模式不支持 UI 操作")
                    onClose?.invoke()
                    ok(id, null)
                }
                "ui.toast" -> {
                    if (headless) return err(id, "无头模式不支持 UI 操作")
                    val msg = params["message"]?.asString.orEmpty().take(80)
                    onToast?.invoke(msg)
                    ok(id, null)
                }
                "ui.copyText" -> {
                    if (headless) return err(id, "无头模式不支持 UI 操作")
                    val text = params["text"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
                    val copied = onCopyText?.invoke(text) ?: false
                    ok(id, JsonObject().apply { addProperty("ok", copied) })
                }
                "ui.exportTextFile" -> {
                    if (headless) return err(id, "无头模式不支持 UI 操作")
                    val fileName = params["fileName"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
                    val content = params["content"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString.orEmpty()
                    val exported = onExportTextFile?.invoke(fileName, content) ?: false
                    ok(id, JsonObject().apply { addProperty("ok", exported) })
                }
                "ui.importTextFile" -> {
                    if (headless) return err(id, "无头模式不支持 UI 操作")
                    val content = onImportTextFile?.invoke()
                    ok(id, if (content != null) JsonObject().apply { addProperty("content", content) } else com.google.gson.JsonNull.INSTANCE)
                }
                else -> err(id, "未知的 RPC 方法：$method")
            }
        } catch (e: Exception) {
            val safeMsg = if (method == "http.request") {
                val rawMsg = e.message.orEmpty()
                when {
                    rawMsg.contains("请求头格式无效") -> "请求头格式无效"
                    rawMsg.contains("插件状态或角色授权") -> "插件状态或角色授权已变化"
                    rawMsg.contains("白名单") || rawMsg.contains("HTTPS") || rawMsg.contains("重定向") -> Diagnostics.redact(rawMsg).take(200)
                    e is java.io.IOException -> "插件网络请求失败"
                    else -> "请求被拒绝"
                }
            } else Diagnostics.redact(e.message.orEmpty()).ifBlank { "RPC 执行失败" }
            err(id, safeMsg)
        }
    }
}

internal interface PluginJsExecutor {
    suspend fun execute(
        plugin: InstalledPlugin,
        scriptPath: String,
        exportName: String,
        argsJson: String,
        roleId: String?,
        guard: () -> Boolean,
    ): Result<String>
}

internal object PluginSdkScript {
    const val MAX_RESULT_CHARS = 4000

    internal sealed interface DoneSentinel {
        data object Pending : DoneSentinel
        data class Ok(val text: String) : DoneSentinel
        data class Err(val message: String) : DoneSentinel
    }

    internal fun parseDoneSentinel(rawEvalResult: String?, expectedRunId: String): DoneSentinel = runCatching {
        if (rawEvalResult.isNullOrBlank() || rawEvalResult == "null" || rawEvalResult == "\"\"") return@runCatching DoneSentinel.Pending
        val decodedEl = JsonParser.parseString(rawEvalResult)
        if (!decodedEl.isJsonPrimitive || !decodedEl.asJsonPrimitive.isString) return@runCatching DoneSentinel.Pending
        val decoded = decodedEl.asString
        if (decoded.isEmpty()) return@runCatching DoneSentinel.Pending
        val objEl = JsonParser.parseString(decoded)
        if (!objEl.isJsonObject) return@runCatching DoneSentinel.Err("插件脚本返回格式无效")
        val obj = objEl.asJsonObject
        val runIdEl = obj["runId"]
        if (runIdEl == null || !runIdEl.isJsonPrimitive || !runIdEl.asJsonPrimitive.isString) {
            return@runCatching DoneSentinel.Err("插件脚本返回格式无效")
        }
        if (runIdEl.asString != expectedRunId) return@runCatching DoneSentinel.Pending
        val okEl = obj["ok"]
        if (okEl == null || !okEl.isJsonPrimitive || !okEl.asJsonPrimitive.isBoolean) {
            return@runCatching DoneSentinel.Err("插件脚本返回格式无效")
        }
        if (okEl.asBoolean) {
            val resEl = obj["result"]
            val text = when {
                resEl == null || resEl.isJsonNull -> ""
                resEl.isJsonPrimitive && resEl.asJsonPrimitive.isString -> resEl.asString
                else -> return@runCatching DoneSentinel.Err("插件脚本返回格式无效")
            }
            DoneSentinel.Ok(text.take(MAX_RESULT_CHARS))
        } else {
            val errEl = obj["error"]
            val msg = if (errEl != null && errEl.isJsonPrimitive && errEl.asJsonPrimitive.isString) {
                errEl.asString.take(300).ifBlank { "插件脚本执行失败" }
            } else "插件脚本执行失败"
            DoneSentinel.Err(msg)
        }
    }.getOrElse { DoneSentinel.Err("插件脚本返回格式无效") }

    fun bootstrapJs(): String = """
        (function(){
          var port = null;
          var token = "";
          var initParams = {};
          var pending = {};
          var seq = 0;
          var readyResolve = null;
          var readyPromise = new Promise(function(r){ readyResolve = r; });
          function call(method, params){
            return readyPromise.then(function(){
              return new Promise(function(resolve, reject){
                var id = String(++seq);
                pending[id] = {resolve: resolve, reject: reject};
                port.postMessage(JSON.stringify({id: id, sessionToken: token, method: method, params: params || {}}));
              });
            });
          }
          window.addEventListener("message", function(ev){
            if (!port && ev.ports && ev.ports.length > 0) {
              var init = {};
              try { init = JSON.parse(ev.data || "{}"); } catch(e) {}
              if (init.type !== "lx_init") return;
              token = init.sessionToken || "";
              initParams = (init.initialParams && typeof init.initialParams === "object") ? init.initialParams : {};
              if (window.Lianxu) window.Lianxu.initialParams = initParams;
              port = ev.ports[0];
              port.onmessage = function(m){
                var msg = {};
                try { msg = JSON.parse(m.data || "{}"); } catch(e) { return; }
                var slot = pending[msg.id];
                if (!slot) return;
                delete pending[msg.id];
                if (msg.ok) slot.resolve(msg.result);
                else {
                  var e = new Error(msg.error || "rpc_error");
                  e.code = msg.code || "";
                  e.currentVersion = msg.currentVersion;
                  slot.reject(e);
                }
              };
              if (readyResolve) { readyResolve(); readyResolve = null; }
            }
          });
          window.Lianxu = {
            initialParams: initParams,
            ready: function(){ return readyPromise; },
            storage: {
              get: function(k){ return call("storage.get", {key: k}); },
              getWithVersion: function(k){ return call("storage.getWithVersion", {key: k}); },
              set: function(k, v, expectedVersion){
                var p = {key: k, value: v};
                if (expectedVersion !== undefined && expectedVersion !== null) p.expectedVersion = expectedVersion;
                return call("storage.set", p);
              },
              remove: function(k, expectedVersion){
                var p = {key: k};
                if (expectedVersion !== undefined && expectedVersion !== null) p.expectedVersion = expectedVersion;
                return call("storage.remove", p);
              },
              writeBatch: function(updates, expectedVersion, summaryKey){
                var p = {updates: updates || {}};
                if (expectedVersion !== undefined && expectedVersion !== null) p.expectedVersion = expectedVersion;
                if (summaryKey !== undefined && summaryKey !== null) p.summaryKey = summaryKey;
                return call("storage.writeBatch", p);
              },
              list: function(){ return call("storage.list", {}); }
            },
            data: {
              chat: function(opts){ return call("data.chat", opts || {}); },
              chatMessage: function(messageId){ return call("data.chatMessage", {messageId: messageId}); },
              memory: function(opts){ return call("data.memory", opts || {}); },
              profile: function(){ return call("data.profile", {}); },
              inner: function(){ return call("data.inner", {}); },
              worldBook: function(){ return call("data.worldBook", {}); }
            },
            llm: {
              complete: function(opts){ return call("llm.complete", opts || {}); }
            },
            config: {
              get: function(k){ return call("config.get", {key: k}); }
            },
            http: {
              request: function(opts){ return call("http.request", opts || {}); }
            },
            chat: {
              proposeDraft: function(text){ return call("chat.proposeDraft", {text: text}); }
            },
            ui: {
              close: function(){ return call("ui.close", {}); },
              toast: function(msg){ return call("ui.toast", {message: msg}); },
              copyText: function(text){ return call("ui.copyText", {text: text}); },
              exportTextFile: function(fileName, content){ return call("ui.exportTextFile", {fileName: fileName, content: content}); },
              importTextFile: function(){ return call("ui.importTextFile", {}); }
            }
          };
        })();
    """.trimIndent()

    fun runnerHtml(scriptPath: String, exportName: String, argsJson: String, runId: String): String {
        val cleanScript = PluginManifest.normalizeRelativePath(scriptPath.removePrefix("/"))
        val safeArgs = argsJson.ifBlank { "{}" }
        val gson = Gson()
        val exportLit = gson.toJson(exportName)
        val runLit = gson.toJson(runId)
        val argsLit = gson.toJson(safeArgs)
        return """
            <!doctype html>
            <html><head><meta charset="utf-8"></head><body>
            <script>${bootstrapJs()}</script>
            <script src="/$cleanScript"></script>
            <script>
              (function(){
                var runId = $runLit;
                var exportName = $exportLit;
                var args = JSON.parse($argsLit);
                window.Lianxu.ready().then(function(){
                  var fn = window[exportName];
                  if (typeof fn !== "function") throw new Error("missing_export:" + exportName);
                  return fn(args, window.Lianxu);
                }).then(function(res){
                  window.__lxDone = {runId: runId, ok: true, result: JSON.stringify(res === undefined ? null : res)};
                }).catch(function(err){
                  window.__lxDone = {runId: runId, ok: false, error: String((err && err.message) || err || "js_error")};
                });
              })();
            </script>
            </body></html>
        """.trimIndent()
    }
}

private fun localNetworkPermissionChecker(context: Context): () -> Boolean = {
    if (Build.VERSION.SDK_INT >= 37) {
        ContextCompat.checkSelfPermission(context, "android.permission.ACCESS_LOCAL_NETWORK") ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    } else true
}

/** Process-wide prioritized single-flight headless WebView runner; no main-thread SQLite polling. */
internal class PluginHeadlessRunner(
    private val context: Context,
    private val rootDir: File,
    private val vault: PluginVault?,
    private val httpGate: PluginHttpGate = PluginHttpGate(hasLocalNetworkPermission = localNetworkPermissionChecker(context)),
    private val timeoutMs: Long = 12_000L,
    private val dataBridge: PluginDataBridge? = null,
    private val llmProxy: PluginLlmProxy? = null,
    private val mode: PluginRunMode = PluginRunMode.TOOL,
) : PluginJsExecutor {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val gson = Gson()

    override suspend fun execute(
        plugin: InstalledPlugin,
        scriptPath: String,
        exportName: String,
        argsJson: String,
        roleId: String?,
        guard: () -> Boolean,
    ): Result<String> = PluginHeadlessQueue.withSlot(foreground = mode != PluginRunMode.SCHEDULE) {
        if (!guard()) return@withSlot Result.failure(IllegalStateException("插件状态或角色授权已变化"))
        val sessionToken = UUID.randomUUID().toString()
        val runId = UUID.randomUUID().toString()
        val schedCtx = if (mode == PluginRunMode.SCHEDULE) {
            runCatching {
                val obj = JsonParser.parseString(argsJson).asJsonObject
                val sid = obj["scheduleId"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                val td = obj["targetDate"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                if (!sid.isNullOrBlank() && !td.isNullOrBlank()) sid to td else null
            }.getOrNull()
        } else null
        val snapshot = PluginSessionSnapshot(
            mode = mode,
            pluginId = plugin.id,
            packageDigest = plugin.digestSha256,
            installGen = plugin.installGen,
            roleId = roleId,
            roleBindingGen = 0L,
            dataEpoch = AppMutationGate.dataEpoch(),
            scheduleContext = schedCtx,
        )
        val assetServer = PluginAssetServer(plugin, rootDir)
        val completion = CompletableDeferred<Result<String>>()
        val router = PluginRpcRouter(
            plugin = plugin,
            rootDir = rootDir,
            roleId = roleId,
            headless = true,
            sessionToken = sessionToken,
            vault = vault,
            httpGate = httpGate,
            guard = guard,
            dataBridge = dataBridge,
            llmProxy = llmProxy,
            sessionMode = mode,
            snapshot = snapshot,
        )
        val html = PluginSdkScript.runnerHtml(scriptPath, exportName, argsJson, runId)
        var webView: WebView? = null
        var hostPort: WebMessagePort? = null
        val closed = AtomicBoolean(false)
        val pageInitialized = AtomicBoolean(false)
        val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val revokeListener = object : PluginLifecycleBus.Listener {
            override fun onPluginRevoked(pluginId: String) {
                if (pluginId == plugin.id) {
                    snapshot.cancelled.set(true)
                    rpcScope.cancel()
                    completion.complete(Result.failure(IllegalStateException("插件已停用或更新")))
                }
            }
            override fun onRoleRevoked(friendId: String) {
                if (roleId != null && friendId == roleId) {
                    snapshot.cancelled.set(true)
                    rpcScope.cancel()
                    completion.complete(Result.failure(IllegalStateException("角色插件授权已撤销")))
                }
            }
            override fun onAllRolesRevoked() {
                if (roleId != null) {
                    snapshot.cancelled.set(true)
                    rpcScope.cancel()
                    completion.complete(Result.failure(IllegalStateException("角色插件授权已重置")))
                }
            }
        }
        PluginLifecycleBus.register(revokeListener)

        fun teardownOnMain() {
            if (!closed.compareAndSet(false, true)) return
            snapshot.cancelled.set(true)
            runCatching { hostPort?.close() }
            hostPort = null
            val wv = webView ?: return
            webView = null
            runCatching { wv.stopLoading() }
            runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
            runCatching { wv.destroy() }
        }

        val workerBg = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "lx-plugin-rpc").apply { isDaemon = true }
        }

        try {
            withContext(Dispatchers.Main) {
                val wv = WebView(context.applicationContext)
                webView = wv
                WebViewSandboxPolicy.applyBaseSettings(wv)
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        val res = assetServer.intercept(request.method, request.url.toString(), html)
                        return assetServer.toWebResourceResponse(res)
                    }
                    override fun onPageFinished(view: WebView, url: String) {
                        if (closed.get() || completion.isCompleted || !pageInitialized.compareAndSet(false, true)) return
                        val channels = view.createWebMessageChannel()
                        val local = channels[0]
                        val remote = channels[1]
                        hostPort = local
                        local.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                            override fun onMessage(port: WebMessagePort, message: WebMessage) {
                                val raw = message.data.orEmpty()
                                workerBg.execute {
                                    if (completion.isCompleted || snapshot.cancelled.get()) return@execute
                                    val reply = router.handle(raw)
                                    mainHandler.post {
                                        if (!closed.get() && !completion.isCompleted) {
                                            runCatching { port.postMessage(WebMessage(reply)) }
                                        }
                                    }
                                }
                            }
                        }, mainHandler)
                        val init = gson.toJson(mapOf("type" to "lx_init", "sessionToken" to sessionToken))
                        view.postWebMessage(WebMessage(init, arrayOf(remote)), Uri.parse(assetServer.virtualOrigin))

                        // Main thread polls only window.__lxDone; SQLite/auth checkpoints stay strictly on IO inside router.
                        val poll = object : Runnable {
                            override fun run() {
                                if (closed.get() || completion.isCompleted || snapshot.cancelled.get()) return
                                view.evaluateJavascript("window.__lxDone ? JSON.stringify(window.__lxDone) : ''") { raw ->
                                    if (closed.get() || completion.isCompleted) return@evaluateJavascript
                                    when (val parsed = PluginSdkScript.parseDoneSentinel(raw, runId)) {
                                        is PluginSdkScript.DoneSentinel.Ok ->
                                            completion.complete(Result.success(parsed.text))
                                        is PluginSdkScript.DoneSentinel.Err ->
                                            completion.complete(Result.failure(IllegalStateException(parsed.message)))
                                        PluginSdkScript.DoneSentinel.Pending ->
                                            mainHandler.postDelayed(this, 60L)
                                    }
                                }
                            }
                        }
                        mainHandler.postDelayed(poll, 40L)
                    }

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        snapshot.cancelled.set(true)
                        rpcScope.cancel()
                        completion.complete(Result.failure(IllegalStateException("插件脚本进程异常退出")))
                        return true
                    }
                }
                wv.loadUrl("${assetServer.virtualOrigin}${PluginAssetServer.RUNNER_PATH}")
            }

            withTimeoutOrNull(timeoutMs) { completion.await() }
                ?: Result.failure(IllegalStateException("插件脚本执行超时"))
        } finally {
            snapshot.cancelled.set(true)
            rpcScope.cancel()
            PluginLifecycleBus.unregister(revokeListener)
            withContext(kotlinx.coroutines.NonCancellable) {
                withContext(Dispatchers.Main.immediate) { teardownOnMain() }
            }
            workerBg.shutdownNow()
        }
    }
}

/** Visible sandboxed WebView host reusable by M3 Compose screens; enforces virtual origin + WebMessagePort SDK. */
internal class PluginWebSurface(
    context: Context,
    private val plugin: InstalledPlugin,
    private val rootDir: File,
    private val roleId: String?,
    private val darkMode: Boolean,
    private val vault: PluginVault?,
    private val guard: () -> Boolean,
    private val onProposeDraft: (String) -> Unit = {},
    private val onClose: () -> Unit = {},
    private val onToast: (String) -> Unit = {},
    private val onRenderGone: () -> Unit = {},
    private val dataBridge: PluginDataBridge? = null,
    private val llmProxy: PluginLlmProxy? = null,
    private val initialParams: Map<String, Any?> = emptyMap(),
    private val onCopyText: ((String) -> Boolean)? = null,
    private val onExportTextFile: ((String, String) -> Boolean)? = null,
    private val onImportTextFile: (() -> String?)? = null,
) {
    private val assetServer = PluginAssetServer(plugin, rootDir)
    private val sessionToken = UUID.randomUUID().toString()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerBg = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "lx-plugin-ui-rpc").apply { isDaemon = true }
    }
    private val httpGate = PluginHttpGate(hasLocalNetworkPermission = localNetworkPermissionChecker(context))
    private val snapshot = PluginSessionSnapshot(
        mode = PluginRunMode.UI,
        pluginId = plugin.id,
        packageDigest = plugin.digestSha256,
        installGen = plugin.installGen,
        roleId = roleId,
        roleBindingGen = 0L,
        dataEpoch = AppMutationGate.dataEpoch(),
    )
    private val router = PluginRpcRouter(
        plugin = plugin,
        rootDir = rootDir,
        roleId = roleId,
        headless = false,
        sessionToken = sessionToken,
        vault = vault,
        httpGate = httpGate,
        guard = guard,
        onProposeDraft = { text -> mainHandler.post { onProposeDraft(text) } },
        onClose = { mainHandler.post { onClose() } },
        onToast = { msg -> mainHandler.post { onToast(msg) } },
        dataBridge = dataBridge,
        llmProxy = llmProxy,
        sessionMode = PluginRunMode.UI,
        snapshot = snapshot,
        onCopyText = onCopyText,
        onExportTextFile = onExportTextFile,
        onImportTextFile = onImportTextFile,
    )
    private var hostPort: WebMessagePort? = null
    private val pageInitialized = AtomicBoolean(false)
    private var destroyed = false
    val view: WebView = WebView(context)
    private val revokeListener = object : PluginLifecycleBus.Listener {
        override fun onPluginRevoked(pluginId: String) {
            if (pluginId == plugin.id) {
                snapshot.cancelled.set(true)
                mainHandler.post { if (!destroyed) { onClose(); destroy() } }
            }
        }
        override fun onRoleRevoked(friendId: String) {
            if (roleId != null && friendId == roleId) {
                snapshot.cancelled.set(true)
                mainHandler.post { if (!destroyed) { onClose(); destroy() } }
            }
        }
        override fun onAllRolesRevoked() {
            if (roleId != null) {
                snapshot.cancelled.set(true)
                mainHandler.post { if (!destroyed) { onClose(); destroy() } }
            }
        }
    }

    init {
        val entry = (plugin.manifest.ui?.entry ?: error("插件未声明 UI 入口")).removePrefix("/")
        val entryUrl = "${assetServer.virtualOrigin}/$entry"
        val themeCss = if (darkMode) {
            ":root{--lx-bg:#1F1D1B;--lx-surface:#24211E;--lx-ink:#ECE4DE;--lx-muted:#C1B5AA;--lx-primary:#D0B9A3;--lx-accent:#453C34;--lx-line:#4C433B;--lx-dark:1;--lx-scheme:dark;color-scheme:dark;}"
        } else {
            ":root{--lx-bg:#F6F2EE;--lx-surface:#FFFCFA;--lx-ink:#28231F;--lx-muted:#756B62;--lx-primary:#6B5847;--lx-accent:#ECE3D8;--lx-line:#E5DED7;--lx-dark:0;--lx-scheme:light;color-scheme:light;}"
        }
        val headInjection = "<style>$themeCss</style><script>${PluginSdkScript.bootstrapJs()}</script>"
        PluginLifecycleBus.register(revokeListener)
        WebViewSandboxPolicy.applyBaseSettings(view)
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val url = request.url.toString()
                val inject = if (url.substringBefore('?').substringBefore('#').equals(entryUrl, ignoreCase = true)) headInjection else null
                val res = assetServer.intercept(request.method, url, injectHeadHtml = inject)
                return assetServer.toWebResourceResponse(res)
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (destroyed || !pageInitialized.compareAndSet(false, true)) return
                val channels = view.createWebMessageChannel()
                val local = channels[0]
                val remote = channels[1]
                hostPort?.close()
                hostPort = local
                local.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        val raw = message.data.orEmpty()
                        workerBg.execute {
                            if (destroyed) return@execute
                            val reply = router.handle(raw)
                            mainHandler.post {
                                if (!destroyed) runCatching { port.postMessage(WebMessage(reply)) }
                            }
                        }
                    }
                }, mainHandler)
                val initPayload = linkedMapOf<String, Any>(
                    "type" to "lx_init",
                    "sessionToken" to sessionToken,
                )
                if (initialParams.isNotEmpty()) initPayload["initialParams"] = initialParams
                val init = Gson().toJson(initPayload)
                view.postWebMessage(WebMessage(init, arrayOf(remote)), Uri.parse(assetServer.virtualOrigin))
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onRenderGone()
                return true
            }
        }
        view.loadUrl(entryUrl)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        snapshot.cancelled.set(true)
        PluginLifecycleBus.unregister(revokeListener)
        runCatching { hostPort?.close() }
        hostPort = null
        runCatching { view.stopLoading() }
        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
        runCatching { view.destroy() }
        workerBg.shutdownNow()
    }
}
