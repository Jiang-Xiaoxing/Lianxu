package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URI
import java.util.Locale

internal enum class PluginSourceKind { ZIP, MARKDOWN }
internal enum class SkillActivationMode { ON_DEMAND, ALWAYS }

internal data class PluginNetworkPermissions(
    val domains: List<String> = emptyList(),
    val allowLan: Boolean = false,
    val allowedLocalEndpoints: List<String> = emptyList(),
)

internal data class PluginPermissions(
    val network: PluginNetworkPermissions = PluginNetworkPermissions(),
    val storage: Boolean = false,
    val chatSend: Boolean = false,
    val ui: Boolean = false,
)

internal data class PluginConfigField(
    val key: String,
    val label: String,
    val secret: Boolean = false,
    val required: Boolean = false,
    val defaultValue: String = "",
    val allowedOrigin: String = "",
)

internal data class PluginToolSpec(
    val type: String,
    val name: String,
    val title: String,
    val description: String,
    val parametersJson: String,
    val mutating: Boolean = false,
    val script: String? = null,
    val exportName: String? = null,
    val method: String? = null,
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val bodyTemplate: String? = null,
    val responseFields: List<String> = emptyList(),
    val endpoint: String? = null,
    val remoteTool: String? = null,
)

internal data class PluginSkillSpec(
    val id: String,
    val title: String,
    val summary: String,
    val file: String,
    val defaultMode: SkillActivationMode = SkillActivationMode.ON_DEMAND,
    val bindTools: List<String> = emptyList(),
    val keywords: List<String> = emptyList(),
)

internal data class PluginContextSpec(
    val file: String? = null,
    val script: String? = null,
    val maxChars: Int = 1200,
)

internal data class PluginUiSpec(
    val entry: String,
    val title: String,
    val mode: String = "sheet",
    val chatEntry: Boolean = false,
)

internal data class PluginPermissionDiff(
    val addedDomains: List<String> = emptyList(),
    val allowLanEnabled: Boolean = false,
    val addedLocalEndpoints: List<String> = emptyList(),
    val addedStorage: Boolean = false,
    val addedChatSend: Boolean = false,
    val addedUi: Boolean = false,
    val addedTools: List<String> = emptyList(),
) {
    val hasAdditions: Boolean
        get() = addedDomains.isNotEmpty() || allowLanEnabled || addedLocalEndpoints.isNotEmpty() ||
            addedStorage || addedChatSend || addedUi || addedTools.isNotEmpty()

    companion object {
        fun between(
            old: PluginPermissions?,
            new: PluginPermissions,
            oldTools: Collection<String> = emptyList(),
            newTools: Collection<String> = emptyList(),
        ): PluginPermissionDiff {
            val prevDomains = old?.network?.domains.orEmpty().map { it.lowercase(Locale.ROOT) }.toSet()
            val prevLocal = old?.network?.allowedLocalEndpoints.orEmpty().toSet()
            val prevTools = oldTools.toSet()
            return PluginPermissionDiff(
                addedDomains = new.network.domains.filter { it.lowercase(Locale.ROOT) !in prevDomains },
                allowLanEnabled = new.network.allowLan && old?.network?.allowLan != true,
                addedLocalEndpoints = new.network.allowedLocalEndpoints.filter { it !in prevLocal },
                addedStorage = new.storage && old?.storage != true,
                addedChatSend = new.chatSend && old?.chatSend != true,
                addedUi = new.ui && old?.ui != true,
                addedTools = newTools.filter { it !in prevTools },
            )
        }
    }
}

internal data class PluginManifest(
    val schemaVersion: Int = 1,
    val id: String,
    val name: String,
    val version: String,
    val description: String = "",
    val author: String = "",
    val permissions: PluginPermissions = PluginPermissions(),
    val configFields: List<PluginConfigField> = emptyList(),
    val skills: List<PluginSkillSpec> = emptyList(),
    val tools: List<PluginToolSpec> = emptyList(),
    val context: PluginContextSpec? = null,
    val ui: PluginUiSpec? = null,
) {
    fun declaredFiles(): List<String> = buildList {
        skills.forEach { add(it.file) }
        tools.forEach { it.script?.let(::add) }
        context?.file?.let(::add)
        context?.script?.let(::add)
        ui?.entry?.let(::add)
    }.distinct()

    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_MANIFEST_BYTES = 128 * 1024
        const val MAX_SCHEMA_BYTES = 16 * 1024
        const val MAX_SCHEMA_DEPTH = 6
        const val MAX_MARKDOWN_BYTES = 256 * 1024

        private val ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{2,63}$")
        private val RESERVED_ID_PREFIXES = listOf("lianxu.", "builtin.", "system.", "agent_", "lx_")
        private val TOOL_NAME_REGEX = Regex("^[a-z][a-z0-9_]{1,39}$")
        private val SKILL_ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,39}$")
        private val FIELD_KEY_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]{0,39}$")
        private val JS_IDENT_REGEX = Regex("^[a-zA-Z_\$][a-zA-Z0-9_\$]{0,63}$")
        private val SEMVER_REGEX = Regex("^\\d+\\.\\d+\\.\\d+(?:-[0-9A-Za-z.-]+)?(?:\\+[0-9A-Za-z.-]+)?$")
        private val SECRET_PLACEHOLDER = Regex("\\{\\{\\s*secret\\.([a-zA-Z0-9_]+)\\s*\\}\\}")
        private val ANY_SECRET_MARKER = Regex("\\{\\{\\s*secret\\.", RegexOption.IGNORE_CASE)
        private val ALLOWED_HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE")
        private val HOST_LABEL = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        private val IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
        private val RESERVED_LOCAL_SUFFIXES = listOf(".local", ".localhost", ".internal", ".lan", ".home.arpa")
        private val gson = Gson()

        fun wireToolName(pluginId: String, toolName: String): String {
            require(TOOL_NAME_REGEX.matches(toolName)) { "工具名格式无效：$toolName" }
            val out = "lx_p_${stableDigest(pluginId).take(8)}_${toolName}"
            require(out.length <= 64) { "工具注册名超长" }
            return out
        }

        fun normalizeRelativePath(raw: String): String {
            require(raw.isNotEmpty() && raw.length <= 240) { "插件内路径为空或过长" }
            require('\u0000' !in raw && raw.none { it.code < 0x20 || it.code == 0x7f }) { "插件内路径含非法控制字符" }
            require('\\' !in raw && !raw.startsWith("/") && !raw.endsWith("/")) { "插件内路径须为相对 POSIX 路径" }
            require(!raw.matches(Regex("^[A-Za-z]:.*"))) { "插件内路径不得含盘符" }
            val parts = raw.split('/')
            for (seg in parts) {
                require(seg.isNotEmpty() && seg != "." && seg != "..") { "插件内路径存在越界或空段：$raw" }
            }
            return parts.joinToString("/")
        }

        private fun isReservedOrPrivateHost(host: String): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.startsWith("[")) return true
            if (RESERVED_LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
            if (IPV4_REGEX.matches(host)) return true
            return false
        }

        private fun isValidDomainPattern(pattern: String, allowLan: Boolean): Boolean {
            if (pattern.isBlank() || pattern != pattern.trim()) return false
            if (pattern == "*" || "://" in pattern || "/" in pattern || "@" in pattern || "?" in pattern || "#" in pattern || ":" in pattern) return false
            if (pattern.endsWith(".") || pattern.startsWith(".")) return false
            val lowered = pattern.lowercase(Locale.ROOT)
            val bare = if (lowered.startsWith("*.")) {
                val rest = lowered.removePrefix("*.")
                if ("*" in rest || '.' !in rest) return false
                rest
            } else {
                if ("*" in lowered) return false
                lowered
            }
            if (bare.length > 253) return false
            if (isReservedOrPrivateHost(bare) && !allowLan) return false
            if (IPV4_REGEX.matches(bare)) {
                val octets = bare.split('.').map { it.toIntOrNull() ?: return false }
                return octets.all { it in 0..255 }
            }
            val labels = bare.split('.')
            return labels.size >= 2 && labels.all { HOST_LABEL.matches(it) }
        }

        private fun isValidLocalEndpoint(raw: String): Boolean {
            val uri = runCatching { URI(raw) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            if (uri.userInfo != null || uri.query != null || uri.fragment != null) return false
            if (!uri.path.isNullOrEmpty()) return false
            return when (scheme) {
                "http" -> (host == "127.0.0.1" || host == "localhost") && uri.port in 1..65535
                "https" -> isValidDomainPattern(host, allowLan = true) && (uri.port == -1 || uri.port in 1..65535)
                else -> false
            }
        }

        private fun originOf(rawUrl: String): String? {
            val cleaned = rawUrl.replace(Regex("\\{\\{[^}]*\\}\\}"), "x")
            val uri = runCatching { URI(cleaned) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (uri.userInfo != null) return null
            val portPart = if (uri.port in 1..65535) ":${uri.port}" else ""
            return "$scheme://$host$portPart"
        }

        internal fun hostMatchesDomain(host: String, domainPattern: String): Boolean {
            val h = host.lowercase(Locale.ROOT)
            val p = domainPattern.lowercase(Locale.ROOT)
            return if (p.startsWith("*.")) {
                val suffix = p.removePrefix("*.")
                h.endsWith(".$suffix") && h.length > suffix.length + 1
            } else {
                h == p
            }
        }

        private fun endpointAllowed(rawUrl: String, perms: PluginNetworkPermissions): Pair<Boolean, String?> {
            val cleaned = rawUrl.replace(Regex("\\{\\{[^}]*\\}\\}"), "x")
            val uri = runCatching { URI(cleaned) }.getOrNull() ?: return false to null
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false to null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false to null
            if (uri.userInfo != null) return false to null
            val origin = originOf(rawUrl) ?: return false to null
            if (origin in perms.allowedLocalEndpoints) return true to origin
            if (scheme != "https") return false to origin
            val matched = perms.domains.any { hostMatchesDomain(host, it) }
            return matched to origin
        }

        private fun validateHttpsOrigin(raw: String, perms: PluginNetworkPermissions): String {
            val uri = runCatching { URI(raw) }.getOrNull() ?: error("密钥 allowedOrigin 格式无效：$raw")
            require(uri.scheme?.lowercase(Locale.ROOT) == "https") { "密钥 allowedOrigin 须为 HTTPS：$raw" }
            val host = uri.host?.lowercase(Locale.ROOT) ?: error("密钥 allowedOrigin 缺少主机：$raw")
            require(uri.userInfo == null && uri.query == null && uri.fragment == null && uri.path.isNullOrEmpty()) {
                "密钥 allowedOrigin 仅允许协议、主机与可选端口：$raw"
            }
            require(perms.domains.any { hostMatchesDomain(host, it) }) {
                "密钥 allowedOrigin 未在 permissions.network.domains 中声明：$raw"
            }
            val portPart = if (uri.port in 1..65535) ":${uri.port}" else ""
            return "https://$host$portPart"
        }

        private fun schemaDepth(el: JsonElement, current: Int = 1): Int {
            require(current <= MAX_SCHEMA_DEPTH) { "工具参数 Schema 嵌套深度超过上限 $MAX_SCHEMA_DEPTH" }
            return when {
                el.isJsonObject -> el.asJsonObject.entrySet().maxOfOrNull { schemaDepth(it.value, current + 1) } ?: current
                el.isJsonArray -> el.asJsonArray.maxOfOrNull { schemaDepth(it, current + 1) } ?: current
                else -> current
            }
        }

        private fun validateParametersSchema(el: JsonElement?): String {
            require(el != null && el.isJsonObject) { "工具 parameters 须为 JSON Object Schema" }
            val obj = el.asJsonObject
            val type = obj["type"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
            require(type == "object") { "工具 parameters.type 须为 \"object\"" }
            val raw = gson.toJson(obj)
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_SCHEMA_BYTES) { "工具 parameters 超过 16 KiB 上限" }
            schemaDepth(obj)
            return raw
        }

        private fun str(obj: JsonObject, key: String, default: String? = null): String {
            val el = obj[key]
            if (el == null || el.isJsonNull) return default ?: error("清单缺少必填字段：$key")
            require(el.isJsonPrimitive && el.asJsonPrimitive.isString) { "清单字段 $key 须为字符串" }
            return el.asString
        }

        private fun bool(obj: JsonObject, key: String, default: Boolean = false): Boolean {
            val el = obj[key] ?: return default
            if (el.isJsonNull) return default
            require(el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) { "清单字段 $key 须为布尔值" }
            return el.asBoolean
        }

        private fun strList(obj: JsonObject, key: String): List<String> {
            val el = obj[key] ?: return emptyList()
            if (el.isJsonNull) return emptyList()
            require(el.isJsonArray) { "清单字段 $key 须为字符串数组" }
            return el.asJsonArray.map {
                require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "清单字段 $key 元素须为字符串" }
                it.asString
            }
        }

        fun parseJson(raw: String): PluginManifest {
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_MANIFEST_BYTES) { "manifest.json 超过 128 KiB 上限" }
            require('\u0000' !in raw) { "manifest.json 含非法空字节" }
            val root = runCatching { JsonParser.parseString(raw).asJsonObject }
                .getOrElse { error("manifest.json 不是有效的 JSON 对象") }
            val schemaEl = root["schemaVersion"] ?: error("manifest.json 缺少 schemaVersion")
            require(schemaEl.isJsonPrimitive && schemaEl.asJsonPrimitive.isNumber) { "schemaVersion 须为整数" }
            val schemaVersion = schemaEl.asInt
            require(schemaVersion == SCHEMA_VERSION) { "不支持的清单版本：$schemaVersion" }

            val id = str(root, "id").trim()
            require(ID_REGEX.matches(id)) { "插件 id 格式无效：$id" }
            require(RESERVED_ID_PREFIXES.none { id.startsWith(it) }) { "插件 id 使用了保留前缀：$id" }

            val name = str(root, "name").trim()
            require(name.length in 1..48) { "插件名称长度须在 1..48 字之间" }
            val version = str(root, "version").trim()
            require(version.length in 1..32 && SEMVER_REGEX.matches(version)) { "插件版本号须为 semver：$version" }
            val description = str(root, "description", "").trim()
            require(description.length <= 240) { "插件简介超过 240 字" }
            val author = str(root, "author", "").trim()
            require(author.length <= 64) { "插件作者名超过 64 字" }

            val permissions = parsePermissions(root["permissions"])
            val configFields = parseConfigFields(root["configFields"], permissions.network)
            val secretsByKey = configFields.filter { it.secret }.associateBy { it.key }
            val skills = parseSkills(root["skills"])
            val tools = parseTools(root["tools"], permissions.network, secretsByKey)
            val context = parseContext(root["context"])
            val ui = parseUi(root["ui"], permissions.ui)

            val manifest = PluginManifest(
                schemaVersion = schemaVersion,
                id = id,
                name = name,
                version = version,
                description = description,
                author = author,
                permissions = permissions,
                configFields = configFields,
                skills = skills,
                tools = tools,
                context = context,
                ui = ui,
            )
            // Ensure no case-insensitive path collision among declared files.
            val seenPaths = mutableSetOf<String>()
            for (path in manifest.declaredFiles()) {
                val lower = path.lowercase(Locale.ROOT)
                require(seenPaths.add(lower)) { "清单引用路径存在大小写冲突：$path" }
            }
            return manifest
        }

        private fun parsePermissions(el: JsonElement?): PluginPermissions {
            if (el == null || el.isJsonNull) return PluginPermissions()
            require(el.isJsonObject) { "permissions 须为对象" }
            val obj = el.asJsonObject
            val netEl = obj["network"]
            val net = if (netEl == null || netEl.isJsonNull) PluginNetworkPermissions() else {
                require(netEl.isJsonObject) { "permissions.network 须为对象" }
                val n = netEl.asJsonObject
                val allowLan = bool(n, "allowLan", false)
                val domains = strList(n, "domains").map { d ->
                    val trimmed = d.trim().lowercase(Locale.ROOT)
                    require(isValidDomainPattern(trimmed, allowLan)) { "非法域名白名单项：$d" }
                    trimmed
                }.distinct()
                val localEndpoints = strList(n, "allowedLocalEndpoints").map { ep ->
                    val trimmed = ep.trim()
                    require(isValidLocalEndpoint(trimmed)) { "非法本地端地址：$ep" }
                    trimmed
                }.distinct()
                PluginNetworkPermissions(domains = domains, allowLan = allowLan, allowedLocalEndpoints = localEndpoints)
            }
            return PluginPermissions(
                network = net,
                storage = bool(obj, "storage", false),
                chatSend = bool(obj, "chatSend", false),
                ui = bool(obj, "ui", false),
            )
        }

        private fun parseConfigFields(el: JsonElement?, net: PluginNetworkPermissions): List<PluginConfigField> {
            if (el == null || el.isJsonNull) return emptyList()
            require(el.isJsonArray) { "configFields 须为数组" }
            val keys = mutableSetOf<String>()
            return el.asJsonArray.map { raw ->
                require(raw.isJsonObject) { "configFields 元素须为对象" }
                val obj = raw.asJsonObject
                val key = str(obj, "key").trim()
                require(FIELD_KEY_REGEX.matches(key) && keys.add(key)) { "配置字段 key 非法或重复：$key" }
                val label = str(obj, "label", key).trim()
                require(label.length in 1..48) { "配置字段 label 长度须在 1..48 字之间" }
                val secret = bool(obj, "secret", false)
                val defaultValue = str(obj, "defaultValue", "")
                require(!secret || defaultValue.isEmpty()) { "密钥字段不得设置 defaultValue：$key" }
                val rawOrigin = str(obj, "allowedOrigin", "").trim()
                val allowedOrigin = if (rawOrigin.isEmpty()) "" else {
                    require(secret) { "仅 secret 字段允许声明 allowedOrigin：$key" }
                    validateHttpsOrigin(rawOrigin, net)
                }
                PluginConfigField(
                    key = key,
                    label = label,
                    secret = secret,
                    required = bool(obj, "required", false),
                    defaultValue = defaultValue,
                    allowedOrigin = allowedOrigin,
                )
            }
        }

        private fun parseSkills(el: JsonElement?): List<PluginSkillSpec> {
            if (el == null || el.isJsonNull) return emptyList()
            require(el.isJsonArray) { "skills 须为数组" }
            val ids = mutableSetOf<String>()
            return el.asJsonArray.map { raw ->
                require(raw.isJsonObject) { "skills 元素须为对象" }
                val obj = raw.asJsonObject
                val id = str(obj, "id").trim()
                require(SKILL_ID_REGEX.matches(id) && ids.add(id)) { "技能 id 非法或重复：$id" }
                val title = str(obj, "title").trim()
                require(title.length in 1..48) { "技能标题长度须在 1..48 字之间" }
                val summary = str(obj, "summary").trim()
                require(summary.length in 1..160) { "技能摘要长度须在 1..160 字之间" }
                val file = normalizeRelativePath(str(obj, "file").trim())
                require(file.lowercase(Locale.ROOT).endsWith(".md")) { "技能文件须为 .md：$file" }
                val mode = when (str(obj, "defaultMode", "ON_DEMAND").uppercase(Locale.ROOT)) {
                    "ON_DEMAND" -> SkillActivationMode.ON_DEMAND
                    "ALWAYS" -> SkillActivationMode.ALWAYS
                    else -> error("未知技能启用模式")
                }
                val bindTools = strList(obj, "bindTools").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                val keywords = strList(obj, "keywords").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                require(keywords.size <= 12) { "技能 keywords 最多 12 个：$id" }
                PluginSkillSpec(id, title, summary, file, mode, bindTools, keywords)
            }
        }

        private fun validateHeaders(
            headersObj: JsonElement?,
            targetOrigin: String,
            secretsByKey: Map<String, PluginConfigField>,
        ): Map<String, String> {
            if (headersObj == null || headersObj.isJsonNull) return emptyMap()
            require(headersObj.isJsonObject) { "工具 headers 须为对象" }
            return headersObj.asJsonObject.entrySet().associate { (k, v) ->
                require(k.isNotBlank() && '\r' !in k && '\n' !in k) { "非法请求头名" }
                require(v.isJsonPrimitive && v.asJsonPrimitive.isString) { "请求头值须为字符串：$k" }
                val value = v.asString
                require('\r' !in value && '\n' !in value) { "非法请求头值：$k" }
                for (match in SECRET_PLACEHOLDER.findAll(value)) {
                    require(targetOrigin.startsWith("https://", ignoreCase = true)) { "密钥仅允许注入到 HTTPS 端点" }
                    val secretKey = match.groupValues[1]
                    val field = secretsByKey[secretKey] ?: error("请求头引用了未声明的密钥字段：$secretKey")
                    if (field.allowedOrigin.isNotEmpty()) {
                        require(field.allowedOrigin.equals(targetOrigin, ignoreCase = true)) {
                            "密钥 $secretKey 不允许注入到目标源 $targetOrigin"
                        }
                    }
                }
                k to value
            }
        }

        private fun parseTools(
            el: JsonElement?,
            net: PluginNetworkPermissions,
            secretsByKey: Map<String, PluginConfigField>,
        ): List<PluginToolSpec> {
            if (el == null || el.isJsonNull) return emptyList()
            require(el.isJsonArray) { "tools 须为数组" }
            val names = mutableSetOf<String>()
            return el.asJsonArray.map { raw ->
                require(raw.isJsonObject) { "tools 元素须为对象" }
                val obj = raw.asJsonObject
                val type = str(obj, "type").trim().lowercase(Locale.ROOT)
                require(type in setOf("js", "http", "mcp")) { "不支持的工具类型：$type" }
                val name = str(obj, "name").trim()
                require(TOOL_NAME_REGEX.matches(name) && names.add(name)) { "工具名非法或重复：$name" }
                val title = str(obj, "title", name).trim()
                require(title.length in 1..48) { "工具标题长度须在 1..48 字之间" }
                val description = str(obj, "description").trim()
                require(description.length in 1..240) { "工具描述长度须在 1..240 字之间" }
                val parametersJson = validateParametersSchema(obj["parameters"])
                val mutating = bool(obj, "mutating", false)
                when (type) {
                    "js" -> {
                        val script = normalizeRelativePath(str(obj, "script").trim())
                        require(script.lowercase(Locale.ROOT).endsWith(".js")) { "js 工具 script 须为 .js：$script" }
                        val exportName = str(obj, "exportName").trim()
                        require(JS_IDENT_REGEX.matches(exportName)) { "非法 JS exportName：$exportName" }
                        PluginToolSpec(type, name, title, description, parametersJson, mutating, script = script, exportName = exportName)
                    }
                    "http" -> {
                        val method = str(obj, "method").trim().uppercase(Locale.ROOT)
                        require(method in ALLOWED_HTTP_METHODS) { "不支持的 HTTP 方法：$method" }
                        val url = str(obj, "url").trim()
                        require(!ANY_SECRET_MARKER.containsMatchIn(url)) { "严禁在 URL 或 query 中引用 {{secret.*}}" }
                        val (allowed, origin) = endpointAllowed(url, net)
                        require(allowed && origin != null) { "HTTP 工具地址未在网络权限白名单内：$url" }
                        val headers = validateHeaders(obj["headers"], origin, secretsByKey)
                        val bodyTemplate = obj["bodyTemplate"]?.takeUnless { it.isJsonNull }?.let {
                            require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "bodyTemplate 须为字符串" }
                            require(!ANY_SECRET_MARKER.containsMatchIn(it.asString)) { "严禁在 bodyTemplate 中引用 {{secret.*}}" }
                            it.asString
                        }
                        val responseFields = strList(obj, "responseFields").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                        PluginToolSpec(
                            type, name, title, description, parametersJson, mutating,
                            method = method, url = url, headers = headers,
                            bodyTemplate = bodyTemplate, responseFields = responseFields,
                        )
                    }
                    else -> {
                        val endpoint = str(obj, "endpoint").trim()
                        require(!ANY_SECRET_MARKER.containsMatchIn(endpoint)) { "严禁在 MCP endpoint 中引用 {{secret.*}}" }
                        val (allowed, origin) = endpointAllowed(endpoint, net)
                        require(allowed && origin != null) { "MCP 工具地址未在网络权限白名单内：$endpoint" }
                        val remoteTool = str(obj, "remoteTool").trim()
                        require(remoteTool.length in 1..80) { "MCP remoteTool 长度须在 1..80 字之间" }
                        val headers = validateHeaders(obj["headers"], origin, secretsByKey)
                        PluginToolSpec(
                            type, name, title, description, parametersJson, mutating,
                            endpoint = endpoint, remoteTool = remoteTool, headers = headers,
                        )
                    }
                }
            }
        }

        private fun parseContext(el: JsonElement?): PluginContextSpec? {
            if (el == null || el.isJsonNull) return null
            require(el.isJsonObject) { "context 须为对象" }
            val obj = el.asJsonObject
            val file = obj["file"]?.takeUnless { it.isJsonNull }?.let {
                val p = normalizeRelativePath(str(obj, "file").trim())
                require(p.lowercase(Locale.ROOT).let { s -> s.endsWith(".md") || s.endsWith(".txt") }) { "context.file 须为 .md 或 .txt" }
                p
            }
            val script = obj["script"]?.takeUnless { it.isJsonNull }?.let {
                val p = normalizeRelativePath(str(obj, "script").trim())
                require(p.lowercase(Locale.ROOT).endsWith(".js")) { "context.script 须为 .js" }
                p
            }
            require((file != null) xor (script != null)) { "context 须且仅须声明 file 或 script 之一" }
            val maxChars = obj["maxChars"]?.takeUnless { it.isJsonNull }?.asInt ?: 1200
            require(maxChars in 1..2400) { "context.maxChars 须在 1..2400 之间" }
            return PluginContextSpec(file = file, script = script, maxChars = maxChars)
        }

        private fun parseUi(el: JsonElement?, uiPermitted: Boolean): PluginUiSpec? {
            if (el == null || el.isJsonNull) return null
            require(uiPermitted) { "声明 ui 界面入口须开启 permissions.ui" }
            require(el.isJsonObject) { "ui 须为对象" }
            val obj = el.asJsonObject
            val entry = normalizeRelativePath(str(obj, "entry").trim())
            require(entry.lowercase(Locale.ROOT).endsWith(".html")) { "ui.entry 须为 .html：$entry" }
            val title = str(obj, "title").trim()
            require(title.length in 1..48) { "ui.title 长度须在 1..48 字之间" }
            val mode = str(obj, "mode", "sheet").trim().lowercase(Locale.ROOT)
            require(mode in setOf("sheet", "page")) { "ui.mode 仅支持 sheet 或 page" }
            return PluginUiSpec(entry = entry, title = title, mode = mode, chatEntry = bool(obj, "chatEntry", false))
        }

        fun parseStandaloneSkillMarkdown(fileName: String, raw: String): Pair<PluginManifest, String> {
            val bytes = raw.toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_MARKDOWN_BYTES) { "技能 Markdown 超过 256 KiB 上限" }
            require('\u0000' !in raw) { "技能 Markdown 含非法空字节" }
            val normalized = raw.replace("\r\n", "\n").replace('\r', '\n')
            require(normalized.isNotBlank()) { "技能 Markdown 内容为空" }

            var fmName = ""
            var fmDesc = ""
            val fmTriggers = mutableListOf<String>()
            val bodyStart: String
            if (normalized.startsWith("---\n")) {
                val closeIdx = normalized.indexOf("\n---", startIndex = 4)
                if (closeIdx > 0) {
                    val afterClose = closeIdx + 4
                    val rest = if (afterClose < normalized.length && normalized[afterClose] == '\n') {
                        normalized.substring(afterClose + 1)
                    } else normalized.substring(afterClose)
                    val fmLines = normalized.substring(4, closeIdx).lines()
                    var inTriggers = false
                    for (line in fmLines) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                        if (inTriggers && trimmed.startsWith("- ")) {
                            fmTriggers += trimmed.removePrefix("- ").trim().trim('"', '\'')
                            continue
                        }
                        inTriggers = false
                        val colon = trimmed.indexOf(':')
                        if (colon > 0) {
                            val k = trimmed.substring(0, colon).trim().lowercase(Locale.ROOT)
                            val v = trimmed.substring(colon + 1).trim()
                            when (k) {
                                "name" -> fmName = v.trim('"', '\'')
                                "description" -> fmDesc = v.trim('"', '\'')
                                "triggers" -> {
                                    if (v.startsWith("[") && v.endsWith("]")) {
                                        v.substring(1, v.length - 1).split(',')
                                            .map { it.trim().trim('"', '\'') }
                                            .filter { it.isNotEmpty() }
                                            .forEach { fmTriggers += it }
                                    } else if (v.isEmpty()) {
                                        inTriggers = true
                                    } else {
                                        v.split(',').map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }.forEach { fmTriggers += it }
                                    }
                                }
                            }
                        }
                    }
                    bodyStart = rest
                } else {
                    bodyStart = normalized
                }
            } else {
                bodyStart = normalized
            }

            val baseName = fileName.substringAfterLast('/').substringAfterLast('\\')
                .removeSuffix(".md").removeSuffix(".MD").trim()
                .ifBlank { "skill" }
            val fallbackLine = bodyStart.lines().map { it.trim().removePrefix("#").trim() }.firstOrNull { it.isNotEmpty() } ?: baseName
            val title = (fmName.ifBlank { baseName }).take(48)
            val summary = (fmDesc.ifBlank { fallbackLine }).take(160)
            val slug = title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24).ifBlank { "skill" }
            val digest = stableDigest(title.lowercase(Locale.ROOT)).take(8)
            val pluginId = "md.$slug.$digest"
            val manifest = PluginManifest(
                schemaVersion = SCHEMA_VERSION,
                id = pluginId,
                name = title,
                version = "1.0.0",
                description = summary,
                permissions = PluginPermissions(),
                skills = listOf(
                    PluginSkillSpec(
                        id = "main",
                        title = title,
                        summary = summary,
                        file = "skills/SKILL.md",
                        defaultMode = SkillActivationMode.ON_DEMAND,
                        keywords = fmTriggers.distinct().take(12),
                    )
                ),
            )
            return manifest to normalized
        }
    }
}
