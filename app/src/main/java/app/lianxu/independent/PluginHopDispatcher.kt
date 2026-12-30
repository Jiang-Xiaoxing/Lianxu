package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.IOException
import java.util.UUID

/** Dispatches plugin skills and js/http/mcp tools while isolating MemoryTools from register growth. */
internal class PluginHopDispatcher(
    private val plan: PluginTurnPlan,
    private val jsExecutor: PluginJsExecutor? = null,
    private val httpGate: PluginHttpGate = PluginHttpGate(),
    private val mcpClient: PluginMcpClient = PluginMcpClient(httpGate),
) {
    companion object {
        const val READ_SKILL_TOOL = "lx_plugin_read_skill"
        const val MAX_PLUGIN_TOOLS = 12
        const val MAX_PLUGIN_CALLS = 4
        const val MAX_OUTPUT_CHARS = 4000
    }

    private val gson = Gson()
    private val toolsByWire: Map<String, BoundPluginTool> = plan.tools.associateBy { it.wireName }
    private val executedCallPlugins = linkedMapOf<String, String>()
    private val executedActivities = linkedMapOf<String, ChatToolActivity>()
    private val revokedActivityIds = mutableSetOf<String>()
    private var callsUsed = 0

    private val revokedOutput: Map<String, Any> = mapOf(
        "success" to false,
        "error" to "plugin_revoked",
        "note" to "该插件已停用、更新或移出当前角色。",
    )

    fun hasTools(): Boolean = plan.hasOnDemandSkills || toolsByWire.isNotEmpty()

    fun handles(toolName: String): Boolean = toolName == READ_SKILL_TOOL || toolName in toolsByWire

    fun hasCalls(calls: List<ChatToolCall>): Boolean = calls.any { handles(it.name) }

    fun isCallStillAuthorized(call: ChatToolCall): Boolean {
        if (call.name == READ_SKILL_TOOL) {
            val skillRef = runCatching {
                JsonParser.parseString(call.arguments).asJsonObject["skill_ref"]?.asString.orEmpty().trim()
            }.getOrDefault("")
            val skill = plan.skills.firstOrNull { it.ref == skillRef } ?: return false
            return plan.isAuthorized(skill.plugin.id)
        }
        return toolsByWire[call.name]?.let { plan.isAuthorized(it.plugin.id) } == true
    }

    /** Re-checks already-enqueued plugin tool outputs and pluginContext immediately before every outbound model call. */
    fun sanitizeBeforeSend(
        messages: MutableList<WireMessage>,
        active: () -> Boolean,
    ): List<ChatToolActivity> {
        val updatedActivities = mutableListOf<ChatToolActivity>()
        val turnActive = active()
        val anyPluginRevoked = !turnActive || plan.frozenPluginGens.keys.any { !plan.isAuthorized(it) }
        if (anyPluginRevoked) messages.removeAll { it.pluginContext }
        for (i in messages.indices) {
            val m = messages[i]
            if (m.role != "tool" || m.toolCallId.isEmpty()) continue
            val pid = executedCallPlugins[m.toolCallId] ?: continue
            if (!turnActive || !plan.isAuthorized(pid)) {
                val safeJson = gson.toJson(revokedOutput)
                if (m.content != safeJson) messages[i] = m.copy(content = safeJson)
                val act = executedActivities[m.toolCallId]
                if (act != null && revokedActivityIds.add(m.toolCallId)) {
                    val failed = finishActivity(act, revokedOutput)
                    executedActivities[m.toolCallId] = failed
                    updatedActivities += failed
                }
            }
        }
        return updatedActivities
    }

    internal fun trackActivity(callId: String, activity: ChatToolActivity) {
        executedActivities[callId] = activity
    }

    private fun safeTitle(prefix: String, pluginName: String, toolTitle: String? = null): String {
        val p = pluginName.trim().take(28)
        val t = toolTitle?.trim()?.take(28).orEmpty()
        return if (t.isNotEmpty()) "$prefix · $p · $t".take(80) else "$prefix · $p".take(80)
    }

    fun definitions(): List<Map<String, Any>> = buildList {
        if (plan.hasOnDemandSkills) {
            add(
                mapOf(
                    "type" to "function",
                    "function" to mapOf(
                        "name" to READ_SKILL_TOOL,
                        "description" to "读取当前已启用的按需技能正文，传入技能引用（格式为 pluginId/skillId）。",
                        "parameters" to mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "skill_ref" to mapOf("type" to "string", "description" to "目录中列出的技能引用"),
                            ),
                            "required" to listOf("skill_ref"),
                        ),
                    ),
                )
            )
        }
        for (bound in toolsByWire.values) {
            val schemaMap = runCatching {
                @Suppress("UNCHECKED_CAST")
                gson.fromJson(bound.spec.parametersJson, Map::class.java) as Map<String, Any>
            }.getOrElse { mapOf("type" to "object", "properties" to emptyMap<String, Any>()) }
            add(
                mapOf(
                    "type" to "function",
                    "function" to mapOf(
                        "name" to bound.wireName,
                        "description" to "${bound.plugin.manifest.name} · ${bound.spec.description}".take(240),
                        "parameters" to schemaMap,
                    ),
                )
            )
        }
    }

    fun startActivity(call: ChatToolCall, attempt: Int, before: String): ChatToolActivity {
        val title = if (call.name == READ_SKILL_TOOL) "正在查阅技能"
        else toolsByWire[call.name]?.let { safeTitle("正在调用", it.plugin.manifest.name, it.spec.title) } ?: "正在调用插件"
        return ChatToolActivity(
            id = UUID.randomUUID().toString(),
            attempt = attempt,
            title = title,
            state = "running",
            before = before.take(16000),
            kind = ChatToolActivity.READ,
            tool = call.name,
        )
    }

    fun finishActivity(activity: ChatToolActivity, output: Map<String, Any>): ChatToolActivity {
        val ok = output["success"] == true
        val unknown = output["status"] == "unknown_outcome"
        val bound = toolsByWire[activity.tool]
        val title = when {
            activity.tool == READ_SKILL_TOOL -> if (ok) "已查阅技能" else "没读到技能"
            bound != null -> when {
                ok -> safeTitle("已调用", bound.plugin.manifest.name, bound.spec.title)
                unknown -> safeTitle("调用插件", bound.plugin.manifest.name, bound.spec.title)
                else -> safeTitle("调用失败", bound.plugin.manifest.name)
            }
            else -> activity.title.take(80)
        }
        return activity.copy(
            state = when {
                ok -> "success"
                unknown -> "unknown"
                else -> "failed"
            },
            title = title,
            detail = if (ok) "" else output["note"]?.toString().orEmpty().take(200),
        )
    }

    suspend fun execute(call: ChatToolCall, active: () -> Boolean): Map<String, Any> {
        if (!active()) return mapOf("success" to false, "error" to "source_changed", "note" to "对话状态已变化，未执行。")
        if (callsUsed >= MAX_PLUGIN_CALLS) {
            return mapOf("success" to false, "error" to "quota_exhausted", "note" to "本轮插件调用已达上限，请直接基于已有信息回复。")
        }
        callsUsed++

        if (call.name == READ_SKILL_TOOL) {
            val skillRef = runCatching {
                JsonParser.parseString(call.arguments).asJsonObject["skill_ref"]?.asString.orEmpty().trim()
            }.getOrDefault("")
            if (skillRef.isEmpty()) {
                return mapOf("success" to false, "error" to "invalid_arguments", "note" to "请传入有效的 skill_ref。")
            }
            val loaded = plan.readSkillText(skillRef)
            return loaded.fold(
                onSuccess = { (skill, text) ->
                    executedCallPlugins[call.id] = skill.plugin.id
                    if (!active() || !plan.isAuthorized(skill.plugin.id)) {
                        revokedOutput
                    } else mapOf(
                        "success" to true,
                        "skill" to skill.spec.title,
                        "content" to Diagnostics.redact(text).take(PluginTurnPlan.MAX_ON_DEMAND_SKILL_CHARS),
                    )
                },
                onFailure = { e ->
                    mapOf("success" to false, "error" to "skill_unavailable", "note" to (e.message ?: "无法读取技能。").take(200))
                },
            )
        }

        val bound = toolsByWire[call.name]
            ?: return mapOf("success" to false, "error" to "tool_unavailable", "note" to "未找到对应的插件工具。")
        executedCallPlugins[call.id] = bound.plugin.id
        if (!plan.isAuthorized(bound.plugin.id)) {
            return revokedOutput
        }

        val validArgs = if (call.arguments.isBlank()) "{}" else {
            val parsed = runCatching { JsonParser.parseString(call.arguments) }.getOrNull()
            if (parsed == null || !parsed.isJsonObject) {
                return mapOf("success" to false, "error" to "invalid_arguments", "note" to "工具参数须为有效的 JSON 对象。")
            }
            gson.toJson(parsed.asJsonObject)
        }
        val guard: () -> Boolean = { active() && plan.isAuthorized(bound.plugin.id) }

        return try {
            val rawOut = when (bound.spec.type) {
                "js" -> {
                    val exec = jsExecutor ?: error("当前环境不支持执行插件脚本")
                    exec.execute(
                        plugin = bound.plugin,
                        scriptPath = requireNotNull(bound.spec.script),
                        exportName = requireNotNull(bound.spec.exportName),
                        argsJson = validArgs,
                        roleId = plan.friendId,
                        guard = guard,
                    ).getOrThrow()
                }
                "http" -> httpGate.executeHttpTool(bound.plugin, bound.spec, validArgs, plan.vault, guard)
                "mcp" -> mcpClient.callTool(bound.plugin, bound.spec, validArgs, plan.vault, guard)
                else -> error("不支持的工具类型")
            }
            val safe = Diagnostics.redact(rawOut).take(MAX_OUTPUT_CHARS)
            if (!guard()) return revokedOutput
            mapOf("success" to true, "result" to safe)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: IOException) {
            val safeMsg = Diagnostics.redact(e.message.orEmpty()).take(200)
            if (bound.spec.mutating) {
                mapOf(
                    "success" to false,
                    "status" to "unknown_outcome",
                    "error" to "unknown_outcome",
                    "note" to "网络中断导致结果未确认，已保留原状未自动重试。",
                )
            } else {
                mapOf("success" to false, "error" to "network_error", "note" to safeMsg.ifBlank { "插件网络请求失败。" })
            }
        } catch (e: Exception) {
            val safeMsg = Diagnostics.redact(e.message.orEmpty()).take(200)
            mapOf("success" to false, "error" to "tool_failed", "note" to safeMsg.ifBlank { "插件工具执行失败。" })
        }
    }
}
