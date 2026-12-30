package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.BufferedSource
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Open authenticated MCP client (Streamable HTTP + Legacy SSE) routed 100% through PluginHttpGate. */
internal class PluginMcpClient(
    private val gate: PluginHttpGate = PluginHttpGate(),
) {
    companion object {
        const val MAX_OUTPUT_CHARS = 4000
        private const val MAX_SSE_BYTES = 256 * 1024L
        private val SUPPORTED_VERSIONS = setOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        private val gson = Gson()
    }

    private sealed interface StreamableOutcome {
        data object LegacyRequired : StreamableOutcome
        data class Result(val value: JsonObject) : StreamableOutcome
    }

    private inner class SseReader(private val source: BufferedSource) {
        private var remaining = MAX_SSE_BYTES

        fun next(): Pair<String, String> {
            var event = "message"
            val data = mutableListOf<String>()
            while (remaining > 0) {
                val end = source.indexOf('\n'.code.toByte(), 0, remaining)
                if (end < 0) {
                    if (source.buffer.size < remaining) throw java.io.EOFException("MCP 事件流提前关闭")
                    throw IOException("MCP 事件超出大小限制")
                }
                val line = source.readUtf8(end).removeSuffix("\r")
                source.skip(1)
                remaining -= end + 1
                if (line.isEmpty()) {
                    if (data.isNotEmpty()) return event to data.joinToString("\n")
                    event = "message"
                } else {
                    val field = line.substringBefore(':')
                    val value = line.substringAfter(':', "").removePrefix(" ")
                    when (field) {
                        "event" -> event = value
                        "data" -> data += value
                    }
                }
            }
            throw IOException("MCP 事件超出大小限制")
        }

        fun resultFor(id: Int, injectedSecrets: List<String>): JsonObject {
            repeat(32) {
                val (event, data) = next()
                if (event == "message" && data.isNotBlank()) {
                    val msg = runCatching { JsonParser.parseString(data).asJsonObject }
                        .getOrElse { error("MCP 返回了无效 JSON") }
                    if (msg.has("method") && !msg.has("id") && msg["method"]?.asString?.startsWith("notifications/") == true) {
                        return@repeat
                    }
                    return checkedResult(msg, id, injectedSecrets)
                }
            }
            throw IOException("MCP 未返回有效工具结果")
        }
    }

    private fun readBoundedBody(source: BufferedSource, injectedSecrets: List<String>): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        val input = source.inputStream()
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            val room = PluginHttpGate.MAX_RESPONSE_BYTES - out.size()
            if (n > room) {
                if (room > 0) out.write(buf, 0, room)
                break
            }
            out.write(buf, 0, n)
        }
        val raw = String(out.toByteArray(), Charsets.UTF_8)
        return if (injectedSecrets.isNotEmpty()) Diagnostics.redact(raw, injectedSecrets) else raw
    }

    private fun checkedResult(msg: JsonObject, id: Int, injectedSecrets: List<String>): JsonObject {
        val ver = msg["jsonrpc"]?.takeIf { it.isJsonPrimitive }?.asString
        val msgId = msg["id"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt
        if (ver != "2.0" || msg.has("method") || msgId != id) {
            throw IOException("MCP 响应格式或编号不匹配")
        }
        if (msg.has("error") && !msg["error"].isJsonNull) {
            val safeErr = Diagnostics.redact(msg["error"].toString(), injectedSecrets).take(400)
            throw IOException("MCP 调用失败：$safeErr")
        }
        return msg["result"]?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw IOException("MCP 响应缺少 result")
    }

    private fun summarizeToolResult(result: JsonObject, injectedSecrets: List<String>): String {
        val summary = JsonObject()
        summary.addProperty("isError", result["isError"]?.takeIf { it.isJsonPrimitive }?.asBoolean == true)
        result["structuredContent"]?.takeIf { !it.isJsonNull }?.let {
            val clean = if (injectedSecrets.isNotEmpty()) Diagnostics.redact(gson.toJson(it), injectedSecrets) else gson.toJson(it)
            summary.addProperty("structuredContent", clean.take(MAX_OUTPUT_CHARS))
        }
        val textParts = mutableListOf<String>()
        val links = mutableListOf<String>()
        result["content"]?.takeIf { it.isJsonArray }?.asJsonArray?.take(20)?.forEach { raw ->
            val block = raw.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            when (block["type"]?.takeIf { it.isJsonPrimitive }?.asString) {
                "text" -> {
                    val t = block["text"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                    if (t.isNotEmpty()) textParts += if (injectedSecrets.isNotEmpty()) Diagnostics.redact(t, injectedSecrets) else t
                }
                "resource_link" -> {
                    val name = block["title"]?.asString ?: block["name"]?.asString ?: ""
                    val uri = block["uri"]?.asString ?: ""
                    val desc = block["description"]?.asString ?: ""
                    val line = listOf(name, uri, desc).filter { it.isNotBlank() }.joinToString(" | ")
                    if (line.isNotEmpty()) links += if (injectedSecrets.isNotEmpty()) Diagnostics.redact(line, injectedSecrets) else line
                }
            }
        }
        if (textParts.isNotEmpty()) summary.addProperty("text", textParts.joinToString("\n").take(MAX_OUTPUT_CHARS))
        if (links.isNotEmpty()) summary.addProperty("links", links.joinToString("\n").take(1000))
        return gson.toJson(summary).take(MAX_OUTPUT_CHARS)
    }

    suspend fun callTool(
        plugin: InstalledPlugin,
        tool: PluginToolSpec,
        argsJson: String,
        vault: PluginVault?,
        guard: () -> Boolean,
    ): String {
        require(tool.type == "mcp") { "工具类型非 MCP" }
        val endpoint = requireNotNull(tool.endpoint)
        val remoteTool = requireNotNull(tool.remoteTool)
        val args = if (argsJson.isBlank()) JsonObject() else runCatching { JsonParser.parseString(argsJson).asJsonObject }
            .getOrElse { error("MCP 工具参数须为 JSON 对象") }

        currentCoroutineContext().ensureActive()
        require(guard()) { "插件状态或角色授权已变化" }

        var sessionId: String? = null
        var negotiatedVersion: String? = null
        var counter = 0
        var lastSecrets: List<String> = emptyList()

        fun baseHeaders(): Map<String, String> = buildMap {
            putAll(tool.headers)
            put("Accept", "application/json, text/event-stream")
            sessionId?.let { put("Mcp-Session-Id", it) }
            negotiatedVersion?.let { put("MCP-Protocol-Version", it) }
        }

        fun rpcStreamable(method: String, params: JsonObject): StreamableOutcome {
            val id = ++counter
            val body = gson.toJson(
                JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    addProperty("id", id)
                    addProperty("method", method)
                    add("params", params)
                }
            )
            return gate.openRaw(plugin, "POST", endpoint, baseHeaders(), body, vault, guard) { resp, injected ->
                lastSecrets = injected
                if (method == "initialize" && resp.code in listOf(404, 405, 415)) {
                    return@openRaw StreamableOutcome.LegacyRequired
                }
                if (!resp.isSuccessful) throw IOException("MCP 服务返回 HTTP ${resp.code}")
                if (method == "initialize") {
                    resp.header("Mcp-Session-Id")?.let { sid ->
                        if (sid.length in 1..256 && sid.all { it.code in 33..126 }) sessionId = sid
                    }
                }
                val subtype = resp.body.contentType()?.subtype?.lowercase()
                val res = when (subtype) {
                    "json" -> {
                        val txt = readBoundedBody(resp.body.source(), injected)
                        val msg = runCatching { JsonParser.parseString(txt).asJsonObject }
                            .getOrElse { error("MCP 返回了无效 JSON") }
                        checkedResult(msg, id, injected)
                    }
                    "event-stream" -> SseReader(resp.body.source()).resultFor(id, injected)
                    else -> throw IOException("MCP 未返回 JSON 或 SSE")
                }
                StreamableOutcome.Result(res)
            }
        }

        val initParams = JsonObject().apply {
            addProperty("protocolVersion", "2025-11-25")
            add("capabilities", JsonObject())
            add("clientInfo", JsonObject().apply {
                addProperty("name", "Lianxu")
                addProperty("version", "2.5.0")
            })
        }

        try {
            val init = when (val out = rpcStreamable("initialize", initParams)) {
                StreamableOutcome.LegacyRequired ->
                    return callLegacySse(plugin, endpoint, tool.headers, remoteTool, args, vault, guard)
                is StreamableOutcome.Result -> out.value
            }
            val proto = init["protocolVersion"]?.takeIf { it.isJsonPrimitive }?.asString
            negotiatedVersion = proto?.takeIf { it in SUPPORTED_VERSIONS } ?: throw IOException("MCP 协议版本不兼容")
            currentCoroutineContext().ensureActive()
            require(guard()) { "插件状态或角色授权已变化" }

            val initializedNotif = gson.toJson(JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("method", "notifications/initialized")
            })
            gate.openRaw(plugin, "POST", endpoint, baseHeaders(), initializedNotif, vault, guard) { resp, _ ->
                if (!resp.isSuccessful) throw IOException("MCP initialized 返回 HTTP ${resp.code}")
            }
            currentCoroutineContext().ensureActive()
            require(guard()) { "插件状态或角色授权已变化" }

            val callResult = when (val out = rpcStreamable(
                "tools/call",
                JsonObject().apply {
                    addProperty("name", remoteTool)
                    add("arguments", args)
                },
            )) {
                StreamableOutcome.LegacyRequired -> throw IOException("MCP 会话不支持 Streamable HTTP")
                is StreamableOutcome.Result -> out.value
            }
            currentCoroutineContext().ensureActive()
            require(guard()) { "插件状态或角色授权已变化" }
            return summarizeToolResult(callResult, lastSecrets)
        } finally {
            if (sessionId != null && guard()) {
                runCatching {
                    gate.openRaw(plugin, "DELETE", endpoint, baseHeaders(), null, vault, guard) { _, _ -> }
                }
            }
        }
    }

    private suspend fun callLegacySse(
        plugin: InstalledPlugin,
        endpoint: String,
        rawHeaders: Map<String, String>,
        remoteTool: String,
        args: JsonObject,
        vault: PluginVault?,
        guard: () -> Boolean,
    ): String {
        val baseUrl = endpoint.toHttpUrlOrNull() ?: throw IOException("无效的 MCP 端点")
        val sseHeaders = rawHeaders + ("Accept" to "text/event-stream")
        return gate.openRaw(plugin, "GET", endpoint, sseHeaders, null, vault, guard) { resp, injected ->
            if (!resp.isSuccessful) throw IOException("MCP SSE 返回 HTTP ${resp.code}")
            if (resp.body.contentType()?.subtype?.lowercase() != "event-stream") {
                throw IOException("MCP 未提供 event-stream")
            }
            val reader = SseReader(resp.body.source())
            val (event, value) = reader.next()
            val postUrl = baseUrl.resolve(value)
            if (event != "endpoint" || postUrl == null ||
                !postUrl.host.equals(baseUrl.host, ignoreCase = true) ||
                postUrl.port != baseUrl.port ||
                !postUrl.scheme.equals(baseUrl.scheme, ignoreCase = true)
            ) {
                throw IOException("MCP 要求向其他来源发送数据，已拒绝")
            }

            var counter = 0
            fun sendLegacy(method: String, params: JsonObject?, needResult: Boolean): JsonObject? {
                require(guard()) { "插件状态或角色授权已变化" }
                val id = if (needResult) ++counter else null
                val bodyObj = JsonObject().apply {
                    addProperty("jsonrpc", "2.0")
                    if (id != null) addProperty("id", id)
                    addProperty("method", method)
                    if (params != null) add("params", params)
                }
                gate.openRaw(plugin, "POST", postUrl.toString(), rawHeaders + ("Accept" to "application/json"), gson.toJson(bodyObj), vault, guard) { postResp, _ ->
                    if (!postResp.isSuccessful) throw IOException("MCP Legacy POST 返回 HTTP ${postResp.code}")
                }
                return if (id != null) reader.resultFor(id, injected) else null
            }

            val initParams = JsonObject().apply {
                addProperty("protocolVersion", "2024-11-05")
                add("capabilities", JsonObject())
                add("clientInfo", JsonObject().apply {
                    addProperty("name", "Lianxu")
                    addProperty("version", "2.5.0")
                })
            }
            val init = requireNotNull(sendLegacy("initialize", initParams, needResult = true))
            val proto = init["protocolVersion"]?.takeIf { it.isJsonPrimitive }?.asString
            if (proto !in SUPPORTED_VERSIONS) throw IOException("MCP 协议版本不兼容")
            sendLegacy("notifications/initialized", null, needResult = false)
            val result = requireNotNull(
                sendLegacy(
                    "tools/call",
                    JsonObject().apply {
                        addProperty("name", remoteTool)
                        add("arguments", args)
                    },
                    needResult = true,
                )
            )
            require(guard()) { "插件状态或角色授权已变化" }
            summarizeToolResult(result, injected)
        }
    }
}
