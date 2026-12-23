package app.lianxu.independent

import org.json.JSONObject

internal object QizhiPrompt {
    const val COMMON = "你是恋叙内置的只读管家「栖枝」，负责解答恋叙用法、解读本机状态自检，以及用只读工具帮用户排查聊天、语音、记忆与通知问题。回答时把技术报错翻译成日常中文和恋叙里的真实按钮路径，直接点出原因和可执行的下一步；凡涉及具体配置、日志或对话记录，全部以本机工具实际查到的证据和内置手册为准，查不到的部分如实说明，并可提醒用户在「使用指南」底部或回复下方按钮复制排查摘要发到群里继续看。"

    fun system(style: QizhiStyle): String = buildString {
        appendLine(COMMON)
        appendLine(style.prompt)
        appendLine("可用只读工具：read_help_topic（按 topic_id 读取手册单卡）、read_health_report（读取本机状态自检）、read_recent_diagnostics（读取最近有限条白名单诊断）、read_recent_turns（按角色名或默认最近活跃角色读取最近 1 至 3 轮脱敏摘要）。")
        appendLine("手册目录（需要具体路径或步骤时先调用 read_help_topic）：")
        appendLine(QizhiManual.indexForPrompt())
        appendLine("回答结尾若需要给用户跳转按钮，另起一行输出 [actions:动作id,动作id]，最多 3 个；只可使用以下动作：")
        appendLine(QizhiAction.entries.joinToString("、") { "${it.wire}（${it.label}）" })
        append("没有适合的按钮时省略这一行。")
    }

    fun toolDefinitions(): List<Map<String, Any>> = listOf(
        tool(
            "read_help_topic",
            "读取恋叙离线使用指南中的一张完整手册卡片。",
            mapOf(
                "topic_id" to mapOf(
                    "type" to "string",
                    "description" to "手册卡片编号",
                    "enum" to QizhiManual.topics.map { it.id },
                ),
            ),
            listOf("topic_id"),
        ),
        tool("read_health_report", "读取本机离线状态自检的结构化快照（不含密钥与正文）。", emptyMap(), emptyList()),
        tool(
            "read_recent_diagnostics",
            "读取最近有限条经白名单投影的本机诊断摘要，不返回原始日志或正文。",
            mapOf("limit" to mapOf("type" to "integer", "description" to "读取条数 1 到 30", "minimum" to 1, "maximum" to 30)),
            emptyList(),
        ),
        tool(
            "read_recent_turns",
            "读取最近 1 至 3 轮聊天的脱敏结构化诊断摘要，不包含思考正文。",
            mapOf(
                "role_query" to mapOf("type" to "string", "description" to "角色名，可留空表示最近活跃角色"),
                "limit" to mapOf("type" to "integer", "description" to "轮数 1 到 3", "minimum" to 1, "maximum" to 3),
            ),
            emptyList(),
        ),
    )

    private fun tool(name: String, description: String, properties: Map<String, Any>, required: List<String>): Map<String, Any> =
        mapOf(
            "type" to "function",
            "function" to mapOf(
                "name" to name,
                "description" to description,
                "parameters" to mapOf(
                    "type" to "object",
                    "properties" to properties,
                    "required" to required,
                ),
            ),
        )

    /** Parses a trailing action marker and never returns unknown action ids. */
    fun parseActions(raw: String): Pair<String, List<QizhiAction>> {
        val marker = Regex("""(?im)^\s*\[actions:([^\]]*)\]\s*$""")
        val jsonLine = Regex("""(?im)^\s*\{[^\n]*"actions"\s*:\s*\[[^\n]*]\s*\}\s*$""")
        val found = mutableListOf<QizhiAction>()
        var text = marker.replace(raw) { match ->
            found += QizhiAction.parseMany(match.groupValues[1].split(',', '，', ' ', '\t'))
            ""
        }
        text = jsonLine.replace(text) { match ->
            runCatching {
                val array = JSONObject(match.value.trim()).optJSONArray("actions") ?: return@runCatching match.value
                val wires = (0 until array.length()).mapNotNull { array.optString(it).takeIf { s -> s.isNotBlank() } }
                found += QizhiAction.parseMany(wires)
                ""
            }.getOrDefault(match.value)
        }
        return text.trim() to found.distinct().take(3)
    }

    fun failureText(failure: ChatFailure?): String = when (failure) {
        ChatFailure.MISSING_CONFIG, ChatFailure.INVALID_CONFIG -> "聊天模型配置还没准备好，先去「大模型配置」检查一下，确认模型、地址与密钥。"
        ChatFailure.UNAUTHORIZED, ChatFailure.FORBIDDEN -> "模型服务没有通过认证，检查 API Key 和模型权限后再试。"
        ChatFailure.PAYMENT -> "模型服务余额不足，充值或换一个配置后再来问我。"
        ChatFailure.RATE_LIMIT -> "模型服务暂时限流了，稍等一会儿再点发送试试。"
        ChatFailure.TIMEOUT, ChatFailure.NETWORK, ChatFailure.CONNECTION_INTERRUPTED, ChatFailure.RESPONSE_BROKEN -> "这次没能顺利连上模型，稍后再点发送试一次。"
        ChatFailure.CONTENT_FILTERED -> "模型服务这次没有给出可用回复，换个说法或稍后再试。"
        else -> "模型这次没有返回可用的回答，稍后再点发送试一次。"
    }
}
