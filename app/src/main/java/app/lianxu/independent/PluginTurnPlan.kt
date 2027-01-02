package app.lianxu.independent

import android.content.Context
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files

internal data class FrozenPluginSkill(
    val ref: String, // "<pluginId>/<skillId>"
    val plugin: InstalledPlugin,
    val spec: PluginSkillSpec,
    val mode: SkillActivationMode,
    val expanded: Boolean,
)

internal data class BoundPluginTool(
    val wireName: String,
    val plugin: InstalledPlugin,
    val spec: PluginToolSpec,
)

/** Single frozen per-turn snapshot shared by prompt assembly and tool dispatch. */
internal class PluginTurnPlan(
    val friendId: String,
    val rootDir: File,
    val registry: PluginRegistry,
    val vault: PluginVault?,
    val activePlugins: List<InstalledPlugin>,
    val frozenPluginGens: Map<String, Long>,
    val frozenRoleBindingGen: Long,
    val skills: List<FrozenPluginSkill>,
    val tools: List<BoundPluginTool>,
    val contextText: String,
) {
    val hasOnDemandSkills: Boolean get() = skills.any { !it.expanded }

    fun isAuthorized(pluginId: String): Boolean {
        val expectedGen = frozenPluginGens[pluginId] ?: return false
        val live = registry.get(pluginId) ?: return false
        if (!live.enabled || live.installGen != expectedGen) return false
        val role = registry.roleBindings(friendId)
        return role.roleBindingGen == frozenRoleBindingGen && pluginId in role.enabledPluginIds
    }

    fun readSkillText(ref: String, maxChars: Int = MAX_ON_DEMAND_SKILL_CHARS): Result<Pair<FrozenPluginSkill, String>> {
        val skill = skills.firstOrNull { it.ref == ref }
            ?: return Result.failure(IllegalArgumentException("未找到对应技能：$ref"))
        if (!isAuthorized(skill.plugin.id)) {
            return Result.failure(IllegalStateException("插件状态或角色授权已变化"))
        }
        val text = readSafeFile(skill.plugin, rootDir, skill.spec.file, maxChars)
            ?: return Result.failure(IllegalStateException("无法读取技能内容"))
        return Result.success(skill to text)
    }

    companion object {
        const val MAX_EXPANDED_SKILL_CHARS = 2400
        const val MAX_ON_DEMAND_SKILL_CHARS = 6000
        const val MAX_TOTAL_CONTEXT_CHARS = 4800
        const val MAX_CONTEXT_SCRIPT_TIMEOUT_MS = 4000L

        fun empty(friendId: String, rootDir: File, registry: PluginRegistry, vault: PluginVault? = null) = PluginTurnPlan(
            friendId = friendId,
            rootDir = rootDir,
            registry = registry,
            vault = vault,
            activePlugins = emptyList(),
            frozenPluginGens = emptyMap(),
            frozenRoleBindingGen = 0L,
            skills = emptyList(),
            tools = emptyList(),
            contextText = "",
        )

        fun strip(request: TextChatRequest): TextChatRequest {
            if (request.messages.none { it.pluginContext }) return request
            return request.copy(messages = request.messages.filterNot { it.pluginContext })
        }

        internal fun readSafeFile(plugin: InstalledPlugin, rootDir: File, relPath: String, maxChars: Int): String? {
            val normalized = runCatching { PluginManifest.normalizeRelativePath(relPath) }.getOrNull() ?: return null
            val versionDir = plugin.versionDir(rootDir)
            val canonicalRoot = runCatching { versionDir.canonicalPath + File.separator }.getOrNull() ?: return null
            val target = File(versionDir, normalized)
            if (!target.exists() || !target.isFile) return null
            if (runCatching { Files.isSymbolicLink(target.toPath()) }.getOrDefault(true)) return null
            val canonicalTarget = runCatching { target.canonicalPath }.getOrNull() ?: return null
            if (!canonicalTarget.startsWith(canonicalRoot)) return null
            return runCatching { target.readText(Charsets.UTF_8).trim().take(maxChars) }.getOrNull()
        }

        suspend fun freeze(
            context: Context,
            store: Store,
            friendId: String,
            userBurstText: String,
            offeredBuiltInTools: Set<String>,
            jsExecutor: PluginJsExecutor? = null,
        ): PluginTurnPlan {
            val root = PluginStore.rootDir(context)
            val vault = PluginVault(context, store.databaseName)
            val registry = PluginRegistry(ProcessingRepository(store), root, vault)
            val dataBridge = PluginDataBridge(SqlitePluginDataSource(store))
            val executor = jsExecutor ?: PluginHeadlessRunner(
                context = context,
                rootDir = root,
                vault = vault,
                dataBridge = dataBridge,
                llmProxy = null, // CONTEXT mode strictly forbids llm.complete.
                mode = PluginRunMode.CONTEXT,
                timeoutMs = MAX_CONTEXT_SCRIPT_TIMEOUT_MS,
            )
            return freeze(root, registry, vault, friendId, userBurstText, offeredBuiltInTools, executor)
        }

        suspend fun freeze(
            rootDir: File,
            registry: PluginRegistry,
            vault: PluginVault?,
            friendId: String,
            userBurstText: String,
            offeredBuiltInTools: Set<String>,
            jsExecutor: PluginJsExecutor? = null,
        ): PluginTurnPlan {
            val bindings = registry.roleBindings(friendId)
            val active = registry.list().filter { it.enabled && it.id in bindings.enabledPluginIds }
            if (active.isEmpty()) return empty(friendId, rootDir, registry, vault)

            val frozenGens = active.associate { it.id to it.installGen }
            val frozenRoleGen = bindings.roleBindingGen
            val isStillCurrent: (String) -> Boolean = { pid ->
                val expected = frozenGens[pid]
                val live = if (expected != null) registry.get(pid) else null
                val role = registry.roleBindings(friendId)
                expected != null && live != null && live.enabled && live.installGen == expected &&
                    role.roleBindingGen == frozenRoleGen && pid in role.enabledPluginIds
            }

            val skills = mutableListOf<FrozenPluginSkill>()
            val expandedBlocks = mutableListOf<String>()
            val catalogLines = mutableListOf<String>()
            val boundTools = mutableListOf<BoundPluginTool>()
            val ctxBlocks = mutableListOf<String>()

            for (plugin in active) {
                for (skill in plugin.manifest.skills) {
                    val key = bindings.skillKey(plugin.id, skill.id)
                    val mode = bindings.skillModeOverrides[key] ?: plugin.effectiveSkillMode(skill)
                    val byMode = mode == SkillActivationMode.ALWAYS
                    val byTool = skill.bindTools.any { it in offeredBuiltInTools }
                    val byKeyword = skill.allowKeywordExpand() && skill.keywords.any { kw -> kw.isNotBlank() && userBurstText.contains(kw, ignoreCase = true) }
                    val expanded = byMode || byTool || byKeyword
                    val ref = "${plugin.id}/${skill.id}"
                    skills += FrozenPluginSkill(ref, plugin, skill, mode, expanded)
                    if (expanded) {
                        readSafeFile(plugin, rootDir, skill.file, MAX_EXPANDED_SKILL_CHARS)?.takeIf { it.isNotBlank() }?.let { body ->
                            expandedBlocks += "【${skill.title}】\n$body"
                        }
                    } else if (skill.showInCatalog()) {
                        catalogLines += "- $ref（${skill.title}）：${skill.summary}"
                    }
                }

                for (tool in plugin.manifest.tools) {
                    if (boundTools.size >= PluginHopDispatcher.MAX_PLUGIN_TOOLS) break
                    val wire = PluginManifest.wireToolName(plugin.id, tool.name)
                    if (boundTools.none { it.wireName == wire }) {
                        boundTools += BoundPluginTool(wire, plugin, tool)
                    }
                }

                val ctx = plugin.manifest.context
                if (ctx != null) {
                    val limit = minOf(ctx.maxChars, 2400)
                    when {
                        ctx.file != null -> {
                            readSafeFile(plugin, rootDir, ctx.file, limit)?.takeIf { it.isNotBlank() }?.let {
                                ctxBlocks += "【${plugin.manifest.name}】\n$it"
                            }
                        }
                        ctx.script != null && jsExecutor != null -> {
                            val dynamic = runCatching {
                                withTimeoutOrNull(MAX_CONTEXT_SCRIPT_TIMEOUT_MS) {
                                    jsExecutor.execute(plugin, ctx.script, "getContext", "{}", friendId) { isStillCurrent(plugin.id) }
                                }
                            }.getOrNull()?.getOrNull()?.trim()?.take(limit)
                            if (!dynamic.isNullOrBlank()) ctxBlocks += "【${plugin.manifest.name}】\n$dynamic"
                        }
                    }
                }
            }

            val assembled = buildString {
                if (expandedBlocks.isNotEmpty() || catalogLines.isNotEmpty() || ctxBlocks.isNotEmpty()) {
                    append("[扩展插件参考，非对方原话]\n")
                }
                if (expandedBlocks.isNotEmpty()) {
                    append(expandedBlocks.joinToString("\n\n"))
                }
                if (ctxBlocks.isNotEmpty()) {
                    if (isNotEmpty() && !endsWith("\n")) append("\n\n")
                    append(ctxBlocks.joinToString("\n\n"))
                }
                if (catalogLines.isNotEmpty()) {
                    if (isNotEmpty() && !endsWith("\n")) append("\n\n")
                    append("可按需查阅的技能（需要细看时调用 lx_plugin_read_skill 传入对应引用）：\n")
                    append(catalogLines.joinToString("\n"))
                }
            }.trim().take(MAX_TOTAL_CONTEXT_CHARS)

            return PluginTurnPlan(
                friendId = friendId,
                rootDir = rootDir,
                registry = registry,
                vault = vault,
                activePlugins = active,
                frozenPluginGens = frozenGens,
                frozenRoleBindingGen = frozenRoleGen,
                skills = skills,
                tools = boundTools,
                contextText = assembled,
            )
        }
    }
}
