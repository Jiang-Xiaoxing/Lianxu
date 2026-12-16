package app.lianxu.independent

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import okhttp3.Call
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.resume

internal data class BrowserRenderedPage(
    val title: String,
    val url: String,
    val text: String,
    val images: List<PageImage> = emptyList(),
)

internal interface BrowserPageRenderer {
    suspend fun render(activity: Activity, url: String, isCurrent: () -> Boolean, onOpened: () -> Unit, onGone: () -> Unit): BrowserRenderedPage
    fun destroy()
}

internal data class BrowserGateResponse(
    val statusCode: Int,
    val reason: String,
    val mimeType: String,
    val encoding: String?,
    val headers: Map<String, String>,
    val bytes: ByteArray
)

/** Read-only network gate for controlled WebView: public HTTPS GET only, no cookies, bounded requests/bytes. */
internal class BrowserNetworkGate(
    private val wire: PublicWebTransport,
    private val isCurrent: () -> Boolean,
    private val maxRequests: Int = 40,
    private val maxBytes: Long = 4L * 1024 * 1024
) {
    private val requestCount = AtomicInteger(0)
    private var remainingBytes = maxBytes
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false

    fun close() {
        closed = true
        calls.forEach(Call::cancel)
    }

    @Synchronized
    private fun readBody(response: okhttp3.Response): ByteArray {
        val size = response.body.contentLength()
        if (size > remainingBytes) throw IOException("网页超过本次读取范围。")
        val source = response.body.byteStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!closed && isCurrent()) {
            val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remainingBytes + 1).toInt())
            if (count < 0) return output.toByteArray()
            if (count > remainingBytes) {
                remainingBytes = 0
                throw IOException("网页超过本次读取范围。")
            }
            remainingBytes -= count
            output.write(buffer, 0, count)
        }
        throw IOException("网页已关闭")
    }
    @Volatile var finalMainUrl: String? = null
        private set
    @Volatile var mainFrameFailure: String? = null
        private set

    fun intercept(method: String, rawUrl: String, isMainFrame: Boolean, origin: String? = null): BrowserGateResponse {
        if (closed || !isCurrent()) return blocked(499, "Closed")
        if (!method.equals("GET", ignoreCase = true)) return blocked(403, "Blocked")
        val initial = try {
            PublicWeb.url(rawUrl)
        } catch (_: IOException) {
            if (isMainFrame) mainFrameFailure = "仅支持公开 HTTPS 网页地址。"
            return blocked(403, "Blocked")
        }
        if (!isMainFrame && isSkippedMedia(initial.encodedPath)) {
            return BrowserGateResponse(204, "No Content", "text/plain", "UTF-8", emptyMap(), byteArrayOf())
        }
        return try {
            fetchWithRedirects(initial, isMainFrame, origin)
        } catch (e: IOException) {
            if (isMainFrame) mainFrameFailure = e.message?.takeIf { it.isNotBlank() } ?: "暂时无法加载这个网页。"
            blocked(502, "Fetch Failed")
        }
    }

    private fun fetchWithRedirects(start: HttpUrl, isMainFrame: Boolean, origin: String?): BrowserGateResponse {
        var current = start
        repeat(5) { hop ->
            if (closed || !isCurrent()) return blocked(499, "Closed")
            if (requestCount.incrementAndGet() > maxRequests || synchronized(this) { remainingBytes <= 0 }) {
                if (isMainFrame) mainFrameFailure = "网页超过本次读取范围。"
                return blocked(403, "Budget Exceeded")
            }
            val request = Request.Builder()
                .url(current)
                .get()
                .header("Accept", if (isMainFrame) "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8" else "*/*")
                .apply { if (origin != null) header("Origin", origin) }
                .build()
            val call = wire.client.newCall(request)
            calls.add(call)
            try {
                if (closed || !isCurrent()) return blocked(499, "Closed")
                call.execute().use { response ->
                    if (response.code in setOf(301, 302, 303, 307, 308)) {
                        if (hop >= 4) {
                            if (isMainFrame) mainFrameFailure = "网页跳转次数过多。"
                            return blocked(403, "Too Many Redirects")
                        }
                        val target = response.header("Location")?.let(current::resolve)?.let {
                            try { PublicWeb.url(it.toString()) } catch (_: IOException) { null }
                        }
                        if (target == null) {
                            if (isMainFrame) mainFrameFailure = "网页跳转目标无效。"
                            return blocked(403, "Invalid Redirect")
                        }
                        // WebResourceResponse cannot deliver a redirect with its new origin to Chromium.
                        if (!isMainFrame && (current.host != target.host || current.port != target.port))
                            return blocked(403, "Cross-Origin Redirect")
                        current = target
                        return@use
                    }
                    if (isMainFrame && response.code in setOf(401, 402, 403, 429)) {
                        mainFrameFailure = "网页限制匿名读取，未取得正文。"
                        return blocked(response.code, "Restricted")
                    }
                    if (!response.isSuccessful) {
                        if (isMainFrame) mainFrameFailure = "网页返回 HTTP ${response.code}，未取得正文。"
                        return blocked(if (response.code in 300..399) 502 else response.code, "Fetch Failed")
                    }
                    val mediaType = response.body.contentType()
                    val mime = mediaType?.let { "${it.type}/${it.subtype}" }
                        ?: if (isMainFrame) "text/html" else guessMime(current.encodedPath)
                    if (isMainFrame && mime !in htmlTypes) {
                        mainFrameFailure = "网页未返回 HTML 正文。"
                        return blocked(415, "Unsupported Media Type")
                    }
                    if (!isMainFrame && (mime.startsWith("image/") || mime.startsWith("audio/") ||
                            mime.startsWith("video/") || mime.startsWith("font/") || mime == "application/octet-stream"))
                        return blocked(204, "No Content")
                    val body = readBody(response)
                    if (isMainFrame) finalMainUrl = current.toString()
                    val charset = mediaType?.charset()?.name()
                    val headers = buildHeaders(response.headers, mime)
                    return BrowserGateResponse(response.code, "OK", mime, charset, headers, body)
                }
            } finally { calls.remove(call) }
        }
        return blocked(403, "Too Many Redirects")
    }

    private fun buildHeaders(raw: okhttp3.Headers, mime: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (i in 0 until raw.size) {
            val name = raw.name(i)
            val lower = name.lowercase()
            if (lower in strippedHeaders) continue
            out[name] = raw.value(i)
        }
        if (mime in htmlTypes) {
            val policies = raw.values("Content-Security-Policy") + SANDBOX_CSP
            out["Content-Security-Policy"] = policies.joinToString(", ")
        }
        return out
    }

    companion object {
        private val htmlTypes = setOf("text/html", "application/xhtml+xml")
        private val strippedHeaders = setOf(
            "set-cookie", "content-security-policy", "content-encoding", "content-length", "transfer-encoding"
        )
        internal const val SANDBOX_CSP =
            "connect-src https:; form-action 'none'; object-src 'none'; media-src 'none'; frame-src 'none'; worker-src 'none'; base-uri 'self'"
        private val skippedExt = setOf(
            "png", "jpg", "jpeg", "gif", "webp", "ico", "bmp", "avif", "svg",
            "woff", "woff2", "ttf", "otf", "eot",
            "mp4", "webm", "m3u8", "ts", "mp3", "wav", "ogg", "m4a", "avi", "mov",
            "pdf", "zip", "gz", "tar", "apk", "exe", "dmg"
        )
        private val wall = Regex(
            "登录后(?:才能|可)(?:查看|阅读)|请先完成验证|付费后(?:查看|阅读)|订阅后(?:查看|阅读)|verify you are human|sign in to (?:continue|read)|subscribe to (?:continue|read)",
            RegexOption.IGNORE_CASE
        )

        fun wallText(text: String) = wall.containsMatchIn(text)

        internal fun isSkippedMedia(encodedPath: String): Boolean {
            val file = encodedPath.substringAfterLast('/')
            val dot = file.lastIndexOf('.')
            if (dot < 0 || dot == file.lastIndex) return false
            return file.substring(dot + 1).lowercase() in skippedExt
        }

        private fun guessMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "html", "htm" -> "text/html"
            else -> "text/plain"
        }

        fun blocked(code: Int = 403, reason: String = "Blocked") =
            BrowserGateResponse(code, reason, "text/plain", "UTF-8", emptyMap(), byteArrayOf())
    }
}

internal class SystemBrowserPageRenderer(private val wire: PublicWebTransport = PublicWebTransport()) : BrowserPageRenderer {
    private var view: WebView? = null
    @Volatile private var network: BrowserNetworkGate? = null
    @Volatile private var closed = false
    @Volatile private var lost = false

    override suspend fun render(
        activity: Activity,
        url: String,
        isCurrent: () -> Boolean,
        onOpened: () -> Unit,
        onGone: () -> Unit
    ): BrowserRenderedPage {
        val validated = try {
            PublicWeb.url(url).toString()
        } catch (e: IOException) {
            throw BrowserReadUnavailable(e.message ?: "仅支持公开 HTTPS 网页地址。")
        }
        val gate = BrowserNetworkGate(wire, isCurrent = { !closed && isCurrent() })
        return withContext(Dispatchers.Main.immediate) {
            if (closed || !isCurrent() || activity.isFinishing || activity.isDestroyed) throw BrowserPageClosed()
            network = gate
            val main = suspendCancellableCoroutine<BrowserGateResponse> { continuation ->
                continuation.invokeOnCancellation { gate.close() }
                Dispatchers.IO.dispatch(continuation.context) {
                    try { continuation.resume(gate.intercept("GET", validated, true)) }
                    catch (failure: Exception) { continuation.resumeWithException(failure) }
                }
            }
            val landed = gate.finalMainUrl ?: throw BrowserReadUnavailable(gate.mainFrameFailure ?: "暂时无法加载这个网页。")
            if (closed || !isCurrent()) throw BrowserPageClosed()
            val loaded = CompletableDeferred<Unit>()
            val web = WebView(activity)
            view = web
            configure(web)
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                @Deprecated("Android legacy callback")
                override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val res = if (request.isForMainFrame) {
                        if (request.method == "GET" && request.url.toString().substringBefore('#') == landed.substringBefore('#')) main
                        else BrowserNetworkGate.blocked()
                    } else gate.intercept(request.method.orEmpty(), request.url.toString(), false,
                        request.requestHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value)
                    return WebResourceResponse(
                        res.mimeType, res.encoding, res.statusCode, res.reason,
                        res.headers, ByteArrayInputStream(res.bytes)
                    )
                }
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && !loaded.isCompleted) {
                        loaded.completeExceptionally(
                            BrowserReadUnavailable(gate.mainFrameFailure ?: "暂时无法加载这个网页，未取得正文。")
                        )
                    }
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (!loaded.isCompleted) loaded.complete(Unit)
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    lost = true
                    loaded.completeExceptionally(BrowserRendererLost())
                    onGone()
                    return true
                }
            }
            val parent = activity.findViewById<ViewGroup>(android.R.id.content)
            // Attached host provides a real layout viewport while the app UI remains on top.
            parent.addView(web, 0, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            onOpened()
            web.loadUrl(landed)
            if (withTimeoutOrNull(10_000L) { loaded.await() } == null) throw BrowserRendererLost()
            gate.mainFrameFailure?.let { throw BrowserReadUnavailable(it) }
            if (closed || !isCurrent()) throw BrowserPageClosed()

            val result = withTimeoutOrNull(7_000L) {
                var previous = ""
                var stableHits = 0
                var bestTitle = ""
                var bestText = ""
                var bestImages = emptyList<PageImage>()
                repeat(24) {
                    if (lost) throw BrowserRendererLost()
                    if (closed || !isCurrent()) throw BrowserPageClosed()
                    val raw = web.evaluate(extractVisibleText)
                    val json = try { JSONTokener(raw).nextValue() as? JSONObject } catch (_: org.json.JSONException) { null }
                    val text = json?.optString("text").orEmpty().trim()
                    val title = json?.optString("title").orEmpty().trim()
                    val images = ResearchImages.browser(json?.optJSONArray("images"))
                    val wallDom = json?.optBoolean("wall", false) == true
                    if (wallDom && text.length < 160) {
                        throw BrowserReadUnavailable("网页要求登录、验证或订阅，未读取正文。")
                    }
                    if (text.isNotEmpty()) {
                        if (BrowserNetworkGate.wallText(text) && text.length < 240) {
                            throw BrowserReadUnavailable("网页要求登录、验证或订阅，未读取正文。")
                        }
                        if (text != previous) {
                            bestText = text
                            bestTitle = title
                            bestImages = images
                        }
                        if (text == previous) {
                            stableHits++
                            if (stableHits >= 2) {
                                return@withTimeoutOrNull BrowserRenderedPage(bestTitle.ifBlank { landed }, landed, bestText, bestImages)
                            }
                        } else {
                            previous = text
                            stableHits = 0
                        }
                    }
                    delay(250)
                }
                if (bestText.isNotEmpty()) {
                    BrowserRenderedPage(bestTitle.ifBlank { landed }, landed, bestText, bestImages)
                } else {
                    throw BrowserReadUnavailable("未在这个页面读到可核对的动态正文。")
                }
            }
            gate.close()
            result ?: throw BrowserRendererLost()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun configure(web: WebView) {
        web.alpha = 0f
        web.isFocusable = false
        web.isClickable = false
        web.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        web.settings.apply {
            javaScriptEnabled = true
            blockNetworkLoads = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            loadsImagesAutomatically = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(false)
            setAcceptThirdPartyCookies(web, false)
        }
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
        web.setDownloadListener { _, _, _, _, _ -> }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
        }
    }

    private suspend fun WebView.evaluate(expression: String): String = suspendCancellableCoroutine { continuation ->
        evaluateJavascript(expression) { result -> if (continuation.isActive) continuation.resume(result ?: "null") }
    }

    override fun destroy() {
        check(Looper.myLooper() == Looper.getMainLooper())
        closed = true
        network?.close()
        network = null
        val web = view ?: return
        view = null
        (web.parent as? ViewGroup)?.removeView(web)
        if (!lost) web.stopLoading()
        web.destroy()
    }

    companion object {
        private fun blockedResponse() =
            WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))

        private const val extractVisibleText = """
            (function(){
              document.querySelectorAll('details').forEach(e => { e.open = true; });
              const wall = !!document.querySelector('input[type="password"],iframe[src*="captcha"],[data-sitekey],[class*="paywall"]');
              const skipTags = new Set(['SCRIPT','STYLE','NOSCRIPT','TEMPLATE','SVG','CANVAS','IFRAME','OBJECT','EMBED']);
              const chromeTags = new Set(['NAV','HEADER','FOOTER','ASIDE']);
              function isVisible(el) {
                for (let n = el; n && n.nodeType === 1; n = n.parentElement) {
                  if (n.hidden || n.getAttribute('aria-hidden') === 'true') return false;
                  const st = getComputedStyle(n);
                  if (st.display === 'none' || st.visibility === 'hidden' || st.visibility === 'collapse' || st.opacity === '0' || st.contentVisibility === 'hidden') return false;
                }
                const box = el.getBoundingClientRect();
                return box.width > 0 && box.height > 0;
              }
              function collect(root, ignoreChrome) {
                if (!root) return '';
                const parts = [];
                let total = 0;
                const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
                let node;
                while ((node = walker.nextNode()) && total < 12000) {
                  const value = (node.nodeValue || '').replace(/\s+/g, ' ').trim();
                  if (!value) continue;
                  const parent = node.parentElement;
                  if (!parent) continue;
                  let bad = false;
                  for (let cur = parent; cur && cur !== root.parentElement; cur = cur.parentElement) {
                    if (skipTags.has(cur.tagName) || (ignoreChrome && chromeTags.has(cur.tagName))) { bad = true; break; }
                  }
                  if (bad || !isVisible(parent)) continue;
                  if (parts.length === 0 || parts[parts.length - 1] !== value) {
                    const chunk = value.slice(0, 12000 - total);
                    parts.push(chunk);
                    total += chunk.length + 1;
                  }
                }
                return parts.join('\n').trim();
              }
              const main = document.querySelector('main, [role="main"]');
              let text = main ? collect(main, true) : Array.from(document.querySelectorAll('article'))
                .filter(e => !e.parentElement.closest('article')).map(e => collect(e, true)).filter(Boolean).join('\n').slice(0,12000);
              if (text.length < 40) {
                const bodyText = collect(document.body, true);
                if (bodyText.length > text.length) text = bodyText;
              }
              const imgs = [];
              const scope = main || document.body;
              if (scope) {
                for (const img of Array.from(scope.querySelectorAll('img'))) {
                  if (imgs.length >= 8) break;
                  const src = img.currentSrc || img.src || '';
                  if (!src || src.indexOf('data:') === 0) continue;
                  const box = img.getBoundingClientRect();
                  if (box.width < 80 || box.height < 60) continue;
                  const figure = img.closest('figure');
                  const cap = figure && figure.querySelector('figcaption') ? figure.querySelector('figcaption').textContent
                    : (img.parentElement ? img.parentElement.textContent : '');
                  imgs.push({ url: src, alt: (img.alt || '').slice(0, 240),
                    context: (cap || '').replace(/\s+/g, ' ').trim().slice(0, 240) });
                }
              }

              return { title: (document.title || '').slice(0, 160), text: text, wall: wall, images: imgs };
            })()
        """
    }
}
