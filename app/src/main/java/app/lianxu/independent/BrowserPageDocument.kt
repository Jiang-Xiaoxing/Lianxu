package app.lianxu.independent

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

internal data class OfflinePage(val url: String, val title: String, val markup: String, val styles: List<String>, val scripts: List<String>)

/** All network I/O happens before rendering. Chromium receives inert markup and only validated read programs. */
internal class BrowserPageDocument(private val wire: PublicWebTransport, private val current: () -> Boolean) {
    private var remaining = 1024L * 1024
    private var requests = 0
    private data class Resource(val url: HttpUrl, val text: String)

    private suspend fun fetch(initial: HttpUrl, types: Set<String>, limit: Long, requiredOrigin: HttpUrl? = null): Resource {
        var url = initial
        repeat(4) {
            currentCoroutineContext().ensureActive()
            if (!current()) throw BrowserPageClosed()
            if (requiredOrigin != null && (url.host != requiredOrigin.host || url.port != requiredOrigin.port))
                throw BrowserReadUnavailable("这个网页依赖其他站点的动态资源，未读到正文。")
            if (++requests > 12 || remaining <= 0) throw BrowserReadUnavailable("网页超过本次读取范围。")
            var next: HttpUrl? = null
            val result = wire.use(Request.Builder().url(url).get().header("Accept",types.joinToString(", ")).build()) { response ->
                if (response.code in setOf(301,302,303,307,308)) {
                    next = response.header("Location")?.let(url::resolve)?.let { PublicWeb.url(it.toString()) }
                        ?: throw BrowserReadUnavailable("网页跳转目标无效。")
                    return@use null
                }
                if (response.code in setOf(401,402,403,429)) throw BrowserReadUnavailable("网页限制匿名读取，未取得正文。")
                PublicWebTransport.requireSuccess(response)
                val type=response.body.contentType()
                val mime=type?.let { it.type+"/"+it.subtype }
                if (mime !in types) throw BrowserReadUnavailable("这个网页使用了不支持的资源类型。")
                if (mime in pageTypes && (response.headers.values("Content-Security-Policy").any(::constrainsReader) ||
                    !response.header("Integrity-Policy").isNullOrBlank())) unsupportedPolicy()
                val bytes=PublicWebTransport.bytes(response,minOf(remaining,limit))
                remaining-=bytes.size
                Resource(url,ToolboxNetwork.decodePage(bytes,type))
            }
            if (result!=null) return result
            url=requireNotNull(next)
        }
        throw BrowserReadUnavailable("网页跳转次数过多。")
    }

    private fun resolve(base: HttpUrl, value: String): HttpUrl =
        base.resolve(value)?.let { PublicWeb.url(it.toString()) } ?: throw IOException("动态资源地址无效")

    // Classic scripts and styles may come from a public CDN. Resources that require CORS
    // stay same-origin because the offline reader does not implement the browser's CORS protocol.
    private fun resourceOrigin(page: HttpUrl, element: Element): HttpUrl? =
        page.takeIf { element.hasAttr("crossorigin") || element.attr("type").substringBefore(';').trim().equals("module", true) }

    suspend fun prepare(address: String): OfflinePage = withContext(Dispatchers.Default) {
        val page=fetch(PublicWeb.url(address),pageTypes,512*1024)
        val doc=Ksoup.parse(page.text,page.url.toString())
        if (doc.select("meta[http-equiv][content]").any {
                it.attr("http-equiv").trim().equals("Content-Security-Policy",true) && constrainsReader(it.attr("content"))
            }) unsupportedPolicy()
        doc.selectFirst("base[href]")?.let { base ->
            val original=page.url.newBuilder().fragment(null).build()
            if (page.url.resolve(base.attr("href"))?.newBuilder()?.fragment(null)?.build()!=original)
                throw BrowserReadUnavailable("网页使用了额外的资源基址，暂时无法核对动态正文。")
        }
        if (doc.selectFirst("input[type=password],iframe[src*=captcha],[data-sitekey],[class*=paywall]")!=null ||
            wallText(doc.title()) || wallText(doc.body().text().take(300)))
            throw BrowserReadUnavailable("网页要求登录、验证或订阅，未读取正文。")
        val programs=doc.select("script").filter { !it.hasAttr("nomodule") &&
            it.attr("type").lowercase().substringBefore(';').trim() in setOf("","text/javascript","application/javascript","module") }
        val stylesheets=doc.select("style,link[rel][href]").filter {
            val rel=it.attr("rel").lowercase().split(Regex("\\s+"))
            !it.hasAttr("disabled") && it.attr("type").trim().lowercase() in setOf("","text/css") &&
                (it.tagName()=="style" || "stylesheet" in rel && "alternate" !in rel)
        }
        if (programs.any { it.hasAttr("src") && it.attr("integrity").isNotBlank() } ||
            stylesheets.any { it.hasAttr("href") && it.attr("integrity").isNotBlank() }) unsupportedPolicy()
        val scripts=mutableListOf<String>()
        for (element in programs) {
            val code = if (element.hasAttr("src"))
                fetch(resolve(page.url,element.attr("src")),setOf("text/javascript","application/javascript","application/ecmascript"),
                    64*1024,resourceOrigin(page.url,element)).text
            else element.data()
            if (code.isBlank()) continue
            if (scripts.size>=5) throw BrowserReadUnavailable("网页需要的脚本超出本次读取范围。")
            val program=BrowserReadScript.parse(code)
            val resource=program.resource
            val data=if (resource!=null) {
                val content=fetch(resolve(page.url,resource),setOf("application/json","text/json","text/plain"),128*1024,page.url)
                JSONObject.quote(content.text)
            } else "null"
            // Lexical fetch only serves the one credential-free GET already bound to this program.
            scripts += "(function(){const fetch=()=>Promise.resolve({json:()=>Promise.resolve(JSON.parse($data)),text:()=>Promise.resolve($data)});"+
                program.javascript+"\n})();"
        }
        if (scripts.isEmpty()) throw BrowserReadUnavailable("页面没有可读取的动态正文。")
        // Preserve visibility rules. Dropping a stylesheet could turn concealed DOM into apparent evidence.
        val styles=mutableListOf<String>()
        for (element in stylesheets) {
            if (styles.size >= 4) throw BrowserReadUnavailable("网页样式超出本次读取范围。")
            val css = if (element.hasAttr("href"))
                fetch(resolve(page.url,element.attr("href")),setOf("text/css"),96*1024,resourceOrigin(page.url,element)).text
            else element.data()
            if (css.contains("@import",ignoreCase=true)) throw BrowserReadUnavailable("网页依赖额外样式，暂时无法确认可见正文。")
            val media=element.attr("media").trim()
            if(media.isNotEmpty() && !media.matches(Regex("[a-zA-Z0-9 :(),.-]{1,160}")))
                throw BrowserReadUnavailable("页面使用了不支持的显示条件。")
            styles+=if(media.isEmpty()) css else "@media $media { $css }"
        }
        doc.select("script,form,iframe,template,noscript,object,embed,svg,canvas,nav,aside,header,footer,[hidden],[inert],[aria-hidden=true]").remove()
        doc.select("[style]").filter { invisible.containsMatchIn(it.attr("style")) }.forEach { it.remove() }
        // Preserve the ancestor tree, including body classes and data/ARIA selectors used to hide text.
        // Discard unsupported subtrees rather than promoting their children into a newly visible parent.
        val html=doc.selectFirst("html") ?: throw BrowserReadUnavailable("页面结构不支持读取。")
        keepPresentationAttributes(html)
        for (node in doc.body().getAllElements()) {
            if (node.tagName() !in safeTags) node.remove() else keepPresentationAttributes(node)
        }
        val title=doc.title().take(160)
        doc.head().clearAttributes().empty()
        doc.head().appendElement("meta").attr("charset","utf-8")
        doc.head().appendElement("meta").attr("http-equiv","Content-Security-Policy")
            .attr("content","default-src 'none'; style-src 'unsafe-inline'; connect-src 'none'; form-action 'none'; frame-src 'none'; base-uri 'none'")
        OfflinePage(page.url.toString(),title,"<!doctype html>"+html.outerHtml(),styles,scripts)
    }

    companion object {
        private val pageTypes=setOf("text/html","application/xhtml+xml")
        private val relevantDirectives=setOf("default-src","script-src","script-src-elem","connect-src","style-src",
            "style-src-elem","style-src-attr","sandbox","require-trusted-types-for","trusted-types","require-sri-for")
        private fun constrainsReader(policy: String) = policy.split(';',',').any { clause ->
            clause.trimStart().takeWhile { !it.isWhitespace() }.lowercase() in relevantDirectives
        }
        private fun unsupportedPolicy(): Nothing = throw BrowserReadUnavailable("这个网页设有脚本或样式执行策略，当前无法核验动态正文。")
        private val invisible=Regex("""(?:display\s*:\s*none|visibility\s*:\s*(?:collapse|hidden)|opacity\s*:\s*0(?:\s*;|\s*$))""",RegexOption.IGNORE_CASE)
        private val wall=Regex("登录后(?:才能|可)(?:查看|阅读)|请先完成验证|付费后(?:查看|阅读)|订阅后(?:查看|阅读)|verify you are human|sign in to (?:continue|read)|subscribe to (?:continue|read)",RegexOption.IGNORE_CASE)
        fun wallText(text: String) = wall.containsMatchIn(text)
        private val safeTags=setOf("body","main","section","article","div","span","p","h1","h2","h3","h4","h5","h6",
            "ul","ol","li","br","strong","em","pre","code","table","thead","tbody","tr","th","td","details","summary","blockquote")
        private fun keepPresentationAttributes(node: Element) {
            for (attr in node.attributes().asList()) {
                val key=attr.key
                if (key !in setOf("id","class","lang","dir","role","style","hidden","inert","open") &&
                    !key.startsWith("aria-") && !key.startsWith("data-")) node.removeAttr(key)
            }
        }
    }
}
