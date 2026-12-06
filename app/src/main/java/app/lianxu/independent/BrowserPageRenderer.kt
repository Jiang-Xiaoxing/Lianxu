package app.lianxu.independent

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Looper
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

internal data class BrowserRenderedPage(val title: String, val url: String, val text: String)

internal interface BrowserPageRenderer {
    suspend fun render(activity: Activity, url: String, isCurrent: () -> Boolean, onOpened: () -> Unit, onGone: () -> Unit): BrowserRenderedPage
    fun destroy()
}

internal class SystemBrowserPageRenderer(private val wire: PublicWebTransport=PublicWebTransport()) : BrowserPageRenderer {
    private var view: WebView? = null
    @Volatile private var closed=false
    private var lost=false

    override suspend fun render(activity: Activity,url: String,isCurrent: () -> Boolean,onOpened: () -> Unit,onGone: () -> Unit): BrowserRenderedPage {
        val doc=withTimeoutOrNull(12_000L) {
            BrowserPageDocument(wire) { !closed && isCurrent() }.prepare(url)
        } ?: throw BrowserReadUnavailable("读取网页或动态资源超时，未取得正文。")
        return withContext(Dispatchers.Main.immediate) {
            if (closed || !isCurrent() || activity.isFinishing || activity.isDestroyed) throw BrowserPageClosed()
            val loaded=CompletableDeferred<Unit>()
            // An opaque, in-memory entry survives blockNetworkLoads. An HTTPS base URL can instead
            // commit Chromium's network error document even when loadDataWithBaseURL supplied HTML.
            val entry="data:text/html;charset=utf-8;base64,"+
                Base64.encodeToString(doc.markup.toByteArray(Charsets.UTF_8),Base64.NO_WRAP)
            val web=WebView(activity)
            view=web
            configure(web)
            web.webViewClient=object: WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView,request: WebResourceRequest)=true
                @Deprecated("Android legacy callback")
                override fun shouldOverrideUrlLoading(view: WebView,url: String)=true
                override fun shouldInterceptRequest(view: WebView,request: WebResourceRequest): WebResourceResponse? =
                    if(request.isForMainFrame && request.method=="GET" && request.url.toString()==entry) null else blocked()
                override fun onReceivedError(view: WebView,request: WebResourceRequest,error: WebResourceError) {
                    if(request.isForMainFrame) loaded.completeExceptionally(BrowserReadUnavailable("未能打开本机的离线网页，未取得正文。"))
                }
                override fun onPageFinished(view: WebView,url: String) { loaded.complete(Unit) }
                override fun onRenderProcessGone(view: WebView,detail: RenderProcessGoneDetail): Boolean {
                    lost=true
                    loaded.completeExceptionally(BrowserRendererLost())
                    onGone()
                    return true
                }
            }
            val parent=activity.findViewById<ViewGroup>(android.R.id.content)
            // An attached host provides an actual layout viewport; the app's existing content remains on top.
            parent.addView(web,0,ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT))
            onOpened()
            web.loadUrl(entry)
            if (withTimeoutOrNull(6500){loaded.await()}==null) throw BrowserRendererLost()
            if (closed || !isCurrent()) throw BrowserPageClosed()
            if(web.evaluate("location.protocol==='data:' && !!document.body && !!document.querySelector('meta[http-equiv]')")!="true")
                throw BrowserReadUnavailable("系统网页内核没有装载离线正文。")
            val styles=doc.styles.joinToString("\n") { "document.head.appendChild(document.createElement('style')).textContent="+JSONObject.quote(it)+";" }
            val init="document.title="+JSONObject.quote(doc.title)+";"+styles+observe+"\n"+doc.scripts.joinToString("\n")
            val result=withTimeoutOrNull(6500) {
                web.evaluate(init)
                // All supported data have already arrived. Only JS microtasks and layout are pending.
                repeat(12) {
                    if (lost) throw BrowserRendererLost()
                    if (closed || !isCurrent()) throw BrowserPageClosed()
                    val json=JSONTokener(web.evaluate(readText)).nextValue() as? JSONObject
                    val text=json?.optString("text").orEmpty().trim()
                    if (text.isNotEmpty()) {
                        if (BrowserPageDocument.wallText(text)) throw BrowserReadUnavailable("网页要求登录、验证或订阅，未读取正文。")
                        return@withTimeoutOrNull BrowserRenderedPage(json!!.optString("title").ifBlank{doc.url},doc.url,text)
                    }
                    delay(65)
                }
                throw BrowserReadUnavailable("未在这个页面读到可核对的动态正文。")
            }
            result ?: throw BrowserRendererLost()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun configure(web: WebView) {
        web.alpha=0f
        web.isFocusable=false
        web.isClickable=false
        web.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        web.settings.apply {
            javaScriptEnabled=true
            blockNetworkLoads=true
            domStorageEnabled=false
            databaseEnabled=false
            allowFileAccess=false
            allowContentAccess=false
            allowFileAccessFromFileURLs=false
            allowUniversalAccessFromFileURLs=false
            javaScriptCanOpenWindowsAutomatically=false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            loadsImagesAutomatically=false
            cacheMode=WebSettings.LOAD_NO_CACHE
            mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().apply { setAcceptCookie(false); setAcceptThirdPartyCookies(web,false) }
        ServiceWorkerController.getInstance().apply {
            serviceWorkerWebSettings.apply { blockNetworkLoads=true; allowContentAccess=false; allowFileAccess=false }
            setServiceWorkerClient(object: ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest)=blocked()
            })
        }
        web.setDownloadListener{_,_,_,_,_->}
        web.webChromeClient=object: WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin,false,false)
        }
    }

    private suspend fun WebView.evaluate(expression: String): String = suspendCancellableCoroutine { continuation ->
        evaluateJavascript(expression) { result -> if (continuation.isActive) continuation.resume(result ?: "null") }
    }

    override fun destroy() {
        check(Looper.myLooper()==Looper.getMainLooper())
        closed=true
        val web=view ?: return
        view=null
        (web.parent as? ViewGroup)?.removeView(web)
        if (!lost) web.stopLoading()
        web.destroy()
    }

    companion object {
        private fun blocked()=WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(byteArrayOf()))
        // Collect the rendered DOM nodes changed by these scripts, excluding the page's pre-existing chrome.
        private const val observe="""
            window.lxChanged = new Set();
            document.querySelectorAll('details').forEach(e => e.open = true);
            new MutationObserver(changes => {
              for (const change of changes) {
                const e = change.target.nodeType === 1 ? change.target : change.target.parentElement;
                if (e && document.body.contains(e)) window.lxChanged.add(e);
              }
            }).observe(document.body,{subtree:true, childList:true, characterData:true});
        """
        private const val readText="""
            (function(){
              const parts=[];
              let length=0;
              for (const e of window.lxChanged) {
                if (!e.isConnected || !e.getClientRects().length) continue;
                if (getComputedStyle(e).visibility !== 'visible') continue;
                let transparent=false;
                for (let node=e; node;node=node.parentElement) {
                  let style=getComputedStyle(node);
                  if (style.opacity === '0' || style.contentVisibility === 'hidden') { transparent=true; break; }
                }
                if (transparent) continue;
                const box=e.getBoundingClientRect();
                if (box.width<=0 || box.height<=0) continue;
                const value=(e.innerText || '').trim();
                if (value && !parts.includes(value)) {
                  parts.push(value.slice(0,3500-length)); length+=value.length+1;
                  if (length>=3500) break;
                }
              }
              return {title:document.title.slice(0,160),text:parts.join('\n')};
            })()
        """
    }
}
