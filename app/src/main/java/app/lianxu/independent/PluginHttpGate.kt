package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class PluginHttpResponse(
    val status: Int,
    val contentType: String,
    val headers: Map<String, String>,
    val body: String,
    val truncated: Boolean,
    val injectedSecrets: List<String> = emptyList(),
)

/** Strict isolated HTTP egress gate for plugins: allowlist, VPN Fake-IP safe DNS, zero redirect, host-side HTTPS secret injection. */
internal class PluginHttpGate(
    private val resolver: Dns = Dns.SYSTEM,
    private val baseClient: OkHttpClient? = null,
    private val hasLocalNetworkPermission: () -> Boolean = { true },
) {
    companion object {
        const val MAX_RESPONSE_BYTES = 256 * 1024
        const val MAX_OUTPUT_CHARS = 4000
        private val SECRET_PLACEHOLDER = Regex("\\{\\{\\s*secret\\.([a-zA-Z0-9_]+)\\s*\\}\\}")
        private val ANY_SECRET_MARKER = Regex("\\{\\{\\s*secret\\.", RegexOption.IGNORE_CASE)
        private val ARG_PLACEHOLDER = Regex("\\{\\{\\s*arg\\.([a-zA-Z0-9_]+)\\s*\\}\\}")
        private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")
        private val gson = Gson()

        fun originOf(url: HttpUrl): String {
            val host = url.host.lowercase(Locale.ROOT)
            val portPart = if (url.port != HttpUrl.defaultPort(url.scheme)) ":${url.port}" else ""
            return "${url.scheme.lowercase(Locale.ROOT)}://$host$portPart"
        }

        private fun isValidHeaderName(name: String): Boolean =
            name.isNotEmpty() && name.all { it.code in 0x21..0x7E && it !in "\"(),/:;<=>?@[\\]{}" }
        private fun isAsciiHeaderValue(value: String): Boolean =
            value.all { it == '\t' || it.code in 0x20..0x7E }
        private fun isLoopbackHost(host: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            return h == "127.0.0.1" || h == "localhost" || h == "::1"
        }

        private fun isIpLiteral(host: String): Boolean =
            ':' in host || host.all { it.isDigit() || it == '.' }

        private fun readBounded(response: Response, limit: Int): Pair<ByteArray, Boolean> {
            val stream = response.body.byteStream()
            val out = ByteArrayOutputStream(minOf(limit, 8192))
            val buf = ByteArray(8192)
            var truncated = false
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                val room = limit - out.size()
                if (n > room) {
                    if (room > 0) out.write(buf, 0, room)
                    truncated = true
                    break
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray() to truncated
        }

        fun projectFields(rawJson: String, fields: List<String>): String {
            if (fields.isEmpty()) return rawJson.take(MAX_OUTPUT_CHARS)
            val root = runCatching { JsonParser.parseString(rawJson) }.getOrNull() ?: return rawJson.take(MAX_OUTPUT_CHARS)
            val projected = JsonObject()
            for (path in fields) {
                val parts = path.split('.').filter { it.isNotEmpty() }
                var cur: JsonElement? = root
                for (seg in parts) {
                    cur = when {
                        cur == null -> null
                        cur.isJsonObject -> cur.asJsonObject[seg]
                        cur.isJsonArray -> seg.toIntOrNull()?.let { idx ->
                            val arr = cur.asJsonArray
                            if (idx in 0 until arr.size()) arr[idx] else null
                        }
                        else -> null
                    }
                }
                if (cur != null) projected.add(path, cur)
            }
            return gson.toJson(projected).take(MAX_OUTPUT_CHARS)
        }

        private fun renderUrlTemplate(template: String, args: JsonObject): String {
            require(!ANY_SECRET_MARKER.containsMatchIn(template)) { "严禁在 URL 或 query 中引用密钥" }
            return ARG_PLACEHOLDER.replace(template) { m ->
                val name = m.groupValues[1]
                val el = args[name] ?: error("缺少工具参数：$name")
                val value = if (el.isJsonPrimitive) el.asString else gson.toJson(el)
                require(!ANY_SECRET_MARKER.containsMatchIn(value)) { "工具参数不得包含密钥占位符" }
                URLEncoder.encode(value, "UTF-8").replace("+", "%20")
            }
        }

        private fun renderBodyTemplate(template: String, args: JsonObject): String {
            require(!ANY_SECRET_MARKER.containsMatchIn(template)) { "严禁在请求体模板中引用密钥" }
            return ARG_PLACEHOLDER.replace(template) { m ->
                val name = m.groupValues[1]
                val el = args[name] ?: error("缺少工具参数：$name")
                val raw = if (el.isJsonPrimitive) el.asString else gson.toJson(el)
                require(!ANY_SECRET_MARKER.containsMatchIn(raw)) { "工具参数不得包含密钥占位符" }
                val quoted = gson.toJson(raw)
                quoted.substring(1, quoted.length - 1)
            }
        }
    }

    internal data class ResolvedTarget(val url: HttpUrl, val origin: String, val exactLocal: Boolean, val lanAllowed: Boolean)

    private fun resolveTarget(rawUrl: String, perms: PluginNetworkPermissions): ResolvedTarget {
        require(!ANY_SECRET_MARKER.containsMatchIn(rawUrl)) { "严禁在 URL 或 query 中引用密钥" }
        val url = rawUrl.toHttpUrlOrNull() ?: throw IOException("无效的目标 URL")
        require(url.username.isEmpty() && url.password.isEmpty()) { "URL 不得包含用户名或密码" }
        val origin = originOf(url)
        val exactLocal = perms.allowedLocalEndpoints.any { it.equals(origin, ignoreCase = true) }
        val host = url.host.lowercase(Locale.ROOT)
        when (url.scheme.lowercase(Locale.ROOT)) {
            "http" -> {
                require(exactLocal && isLoopbackHost(host)) { "仅允许访问白名单中的本机回环 HTTP 端点" }
            }
            "https" -> {
                val domainOk = perms.domains.any { PluginManifest.hostMatchesDomain(host, it) }
                require(exactLocal || domainOk) { "目标域名未在插件网络权限白名单中：$host" }
                if (!exactLocal && !perms.allowLan && isIpLiteral(host)) {
                    val ip = InetAddress.getByName(host)
                    require(PublicWeb.publicAddress(ip)) { "公开域名模式下禁止访问私网、回环或保留 IP" }
                }
            }
            else -> throw IOException("仅支持 HTTPS 或已批准的本机 HTTP 端点")
        }
        return ResolvedTarget(url, origin, exactLocal, perms.allowLan)
    }

    private fun dnsFor(target: ResolvedTarget): Dns {
        if (!target.exactLocal && !target.lanAllowed) return PublicWeb.publicDns(resolver)
        return object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = resolver.lookup(hostname)
                if (!target.exactLocal && addresses.any { !PublicWeb.publicAddress(it) && !PublicWeb.vpnFakeIpv4(it) }) {
                    if (!hasLocalNetworkPermission()) {
                        throw IOException("缺少局域网访问权限，请在系统设置中允许访问本地网络")
                    }
                }
                return addresses
            }
        }
    }

    private fun clientFor(target: ResolvedTarget): OkHttpClient {
        val builder = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .dns(dnsFor(target))
        return builder.build()
    }

    private fun resolveHeaders(
        plugin: InstalledPlugin,
        target: ResolvedTarget,
        rawHeaders: Map<String, String>,
        vault: PluginVault?,
        guard: () -> Boolean,
    ): Pair<Map<String, String>, List<String>> {
        val secretFields = plugin.manifest.configFields.filter { it.secret }.associateBy { it.key }
        val injected = mutableListOf<String>()
        val resolved = linkedMapOf<String, String>()
        for ((k, v) in rawHeaders) {
            require(isValidHeaderName(k) && isAsciiHeaderValue(v)) { "请求头格式无效" }
            if (SECRET_PLACEHOLDER.containsMatchIn(v)) {
                require(target.url.isHttps) { "密钥仅允许注入到 HTTPS 端点" }
                require(guard()) { "插件状态或角色授权已变化" }
                val replaced = SECRET_PLACEHOLDER.replace(v) { m ->
                    val keyName = m.groupValues[1]
                    val field = secretFields[keyName] ?: error("未声明的密钥字段：$keyName")
                    if (field.allowedOrigin.isNotEmpty()) {
                        require(field.allowedOrigin.equals(target.origin, ignoreCase = true)) {
                            "密钥 $keyName 不允许注入到 ${target.origin}"
                        }
                    }
                    val secret = vault?.getSecret(plugin.secretScope(), keyName)
                        ?.takeIf { it.isNotEmpty() }
                        ?: error("插件密钥尚未配置：$keyName")
                    Diagnostics.registerSecret(secret)
                    injected += secret
                    secret
                }
                if (!isAsciiHeaderValue(replaced)) throw IllegalArgumentException("请求头格式无效")
                resolved[k] = replaced
            } else {
                resolved[k] = v
            }
        }
        return resolved to injected
    }

    private fun safeRequestError(e: Exception, injected: List<String>, fallbackIo: String, fallbackOther: String): Exception {
        if (injected.isNotEmpty()) {
            return when (e) {
                is IllegalArgumentException -> IllegalArgumentException("请求头格式无效")
                is IOException -> {
                    val safeMsg = Diagnostics.redact(e.message.orEmpty(), injected)
                    IOException(if (safeMsg.isBlank() || injected.any { safeMsg.contains(it) }) fallbackIo else safeMsg)
                }
                else -> IllegalStateException(fallbackOther)
            }
        }
        val msg = e.message.orEmpty()
        return if (e is IOException) IOException(msg.ifBlank { fallbackIo })
        else IllegalStateException(msg.ifBlank { fallbackOther })
    }

    fun request(
        plugin: InstalledPlugin,
        method: String,
        rawUrl: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        contentType: String = "application/json; charset=utf-8",
        vault: PluginVault? = null,
        guard: () -> Boolean,
    ): PluginHttpResponse {
        require(guard()) { "插件状态或角色授权已变化" }
        val upperMethod = method.uppercase(Locale.ROOT)
        require(upperMethod in ALLOWED_METHODS) { "不支持的 HTTP 方法：$upperMethod" }
        if (body != null) require(!ANY_SECRET_MARKER.containsMatchIn(body)) { "严禁在请求体中引用密钥" }
        val target = resolveTarget(rawUrl, plugin.approvedPermissions.network)
        val (resolvedHeaders, injected) = resolveHeaders(plugin, target, headers, vault, guard)
        require(guard()) { "插件状态或角色授权已变化" }

        return try {
            val reqBody = when {
                upperMethod == "GET" || upperMethod == "DELETE" -> null
                body != null -> body.toRequestBody(contentType.toMediaType())
                else -> "".toRequestBody(contentType.toMediaType())
            }
            val reqBuilder = Request.Builder().url(target.url).method(upperMethod, reqBody)
            resolvedHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

            clientFor(target).newCall(reqBuilder.build()).execute().use { response ->
                if (response.code in 300..399) {
                    throw IOException("插件请求发生重定向（HTTP ${response.code}），已拒绝")
                }
                val (bytes, truncated) = readBounded(response, MAX_RESPONSE_BYTES)
                val rawText = String(bytes, Charsets.UTF_8)
                val safeText = if (injected.isNotEmpty()) Diagnostics.redact(rawText, injected) else rawText
                val respHeaders = linkedMapOf<String, String>()
                response.headers.names().forEach { name ->
                    val hv = response.header(name).orEmpty()
                    respHeaders[name.lowercase(Locale.ROOT)] = if (injected.isNotEmpty()) Diagnostics.redact(hv, injected) else hv
                }
                PluginHttpResponse(
                    status = response.code,
                    contentType = response.header("Content-Type").orEmpty(),
                    headers = respHeaders,
                    body = safeText,
                    truncated = truncated,
                    injectedSecrets = injected,
                )
            }
        } catch (e: Exception) {
            throw safeRequestError(e, injected, "插件网络请求失败", "插件网络请求被拒绝")
        }
    }

    /** Streaming raw call for MCP SSE/Streamable HTTP; inherits identical DNS, redirect, and secret rules. */
    internal fun <T> openRaw(
        plugin: InstalledPlugin,
        method: String,
        rawUrl: String,
        headers: Map<String, String>,
        body: String?,
        vault: PluginVault?,
        guard: () -> Boolean,
        block: (Response, List<String>) -> T,
    ): T {
        require(guard()) { "插件状态或角色授权已变化" }
        val upperMethod = method.uppercase(Locale.ROOT)
        require(upperMethod in ALLOWED_METHODS) { "不支持的 HTTP 方法：$upperMethod" }
        if (body != null) require(!ANY_SECRET_MARKER.containsMatchIn(body)) { "严禁在请求体中引用密钥" }
        val target = resolveTarget(rawUrl, plugin.approvedPermissions.network)
        val (resolvedHeaders, injected) = resolveHeaders(plugin, target, headers, vault, guard)
        require(guard()) { "插件状态或角色授权已变化" }
        return try {
            val reqBody = when {
                upperMethod == "GET" || upperMethod == "DELETE" -> null
                else -> (body ?: "").toRequestBody("application/json; charset=utf-8".toMediaType())
            }
            val reqBuilder = Request.Builder().url(target.url).method(upperMethod, reqBody)
            resolvedHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            clientFor(target).newCall(reqBuilder.build()).execute().use { response ->
                if (response.code in 300..399) {
                    throw IOException("MCP 请求发生重定向（HTTP ${response.code}），已拒绝")
                }
                block(response, injected)
            }
        } catch (e: Exception) {
            throw safeRequestError(e, injected, "MCP 网络请求失败", "MCP 网络请求被拒绝")
        }
    }

    fun executeHttpTool(
        plugin: InstalledPlugin,
        tool: PluginToolSpec,
        argsJson: String,
        vault: PluginVault?,
        guard: () -> Boolean,
    ): String {
        require(tool.type == "http") { "工具类型非 HTTP" }
        val args = if (argsJson.isBlank()) JsonObject() else runCatching { JsonParser.parseString(argsJson).asJsonObject }
            .getOrElse { error("工具参数须为 JSON 对象") }
        val url = renderUrlTemplate(requireNotNull(tool.url), args)
        val body = tool.bodyTemplate?.let { renderBodyTemplate(it, args) }
        val resp = request(
            plugin = plugin,
            method = requireNotNull(tool.method),
            rawUrl = url,
            headers = tool.headers,
            body = body,
            vault = vault,
            guard = guard,
        )
        require(guard()) { "插件状态或角色授权已变化" }
        val payload = if (resp.status in 200..299) {
            projectFields(resp.body, tool.responseFields)
        } else {
            resp.body.take(MAX_OUTPUT_CHARS)
        }
        return gson.toJson(
            JsonObject().apply {
                addProperty("status", resp.status)
                addProperty("truncated", resp.truncated)
                addProperty("body", payload.take(MAX_OUTPUT_CHARS))
            }
        ).take(MAX_OUTPUT_CHARS)
    }
}
