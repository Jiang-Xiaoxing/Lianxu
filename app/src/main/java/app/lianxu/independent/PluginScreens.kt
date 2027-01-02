package app.lianxu.independent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal data class PluginEnv(
    val rootDir: File,
    val vault: PluginVault,
    val registry: PluginRegistry,
    val installer: PluginInstaller,
)

@Composable
internal fun rememberPluginEnv(store: Store): PluginEnv {
    val context = LocalContext.current.applicationContext
    return remember(store) {
        val root = PluginStore.rootDir(context)
        val vault = PluginVault(context, store.databaseName)
        val registry = PluginRegistry(ProcessingRepository(store), root, vault)
        val installer = PluginInstaller(root, registry, vault)
        PluginEnv(root, vault, registry, installer)
    }
}

private fun pluginTypeLabel(plugin: InstalledPlugin): String = buildList {
    if (plugin.manifest.skills.isNotEmpty()) add("技能")
    if (plugin.manifest.tools.isNotEmpty()) add("工具")
    if (plugin.manifest.ui != null) add("界面")
}.ifEmpty { listOf("插件") }.joinToString(" · ")

@Composable
internal fun OpenPluginCard(
    plugin: InstalledPlugin,
    enabledRoleCount: Int,
    onClick: () -> Unit,
) {
    val badge = when {
        !plugin.enabled -> "已停用"
        enabledRoleCount > 0 -> "$enabledRoleCount 位开启"
        else -> "已开启"
    }
    val active = plugin.enabled
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("open-plugin-card-${plugin.id}")
            .alpha(if (active) 1f else .72f)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ToolIcon(if (plugin.manifest.ui != null) "chat" else if (plugin.manifest.tools.isNotEmpty()) "plug" else "document")
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                plugin.manifest.name,
                Modifier.weight(1f, fill = false),
                color = Ink,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                pluginTypeLabel(plugin),
                Modifier.background(Chrome, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                color = Muted,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
        Text(
            badge,
            Modifier.background(if (active) GreenText.copy(alpha = .11f) else Chrome, CircleShape)
                .padding(horizontal = 9.dp, vertical = 4.dp),
            color = if (active) GreenText else Muted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
internal fun ImportPluginEntry(enabled: Boolean, onClick: () -> Unit) {
    val border = Line
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).drawBehind {
            drawRoundRect(
                border,
                cornerRadius = CornerRadius(20.dp.toPx()),
                style = Stroke(2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()))),
            )
        }.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag("import-open-plugin")
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        ToolIcon("plus")
        Column {
            Text("导入插件或技能", color = Ink, style = MaterialTheme.typography.titleSmall)
            Text(".lxplugin.zip 或 .md 文件", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun PluginDevGuideSheet(onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var guideText by remember { mutableStateOf("") }
    LaunchedEffect(context) {
        guideText = withContext(Dispatchers.IO) {
            runCatching { context.assets.open("plugin_dev_guide.md").bufferedReader(Charsets.UTF_8).use { it.readText() } }
                .getOrDefault("")
        }
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri == null || guideText.isBlank()) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(guideText.toByteArray(Charsets.UTF_8)) } != null
                }.getOrDefault(false)
            }
            Toast.makeText(context, if (ok) "已保存" else "保存失败", Toast.LENGTH_SHORT).show()
            if (ok) onClose()
        }
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (Paper.luminance() < .5f) .45f else .22f))
                .clickable(onClick = onClose),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Paper)
                    .clickable(enabled = false) {}
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .testTag("plugin-dev-guide-sheet"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("开发规范", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink)
                    SoftTextButton(onClose) { Text("关闭", color = Muted) }
                }
                Button(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("恋叙插件开发规范", guideText))
                        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                        onClose()
                    },
                    enabled = guideText.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("copy-plugin-dev-guide"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary),
                ) { Text("复制规范发给 AI") }
                OutlinedButton(
                    onClick = { saver.launch("lianxu-plugin-dev-guide.md") },
                    enabled = guideText.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("export-plugin-dev-guide"),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Line),
                ) { Text("保存为 .md 文件", color = Ink) }
                Spacer(Modifier.height(6.dp))
            }
        }
    }
}

@Composable
internal fun PluginInstallSheet(
    preview: StagedPluginPreview,
    installer: PluginInstaller,
    onDismiss: () -> Unit,
    onInstalled: (InstalledPlugin) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var keepSecrets by remember(preview.stagingId) { mutableStateOf(false) }
    var riskAccepted by remember(preview.stagingId) { mutableStateOf(false) }
    var viewingCode by remember(preview.stagingId) { mutableStateOf(false) }
    var busy by remember(preview.stagingId) { mutableStateOf(false) }
    var err by remember(preview.stagingId) { mutableStateOf("") }
    val m = preview.manifest
    val perms = m.permissions
    val diff = preview.permissionDiff
    val dark = Paper.luminance() < .5f
    val warnTint = if (dark) Color(0xFFDF7B73) else Color(0xFF9E3B34)
    val caps = buildList {
        if (m.tools.isNotEmpty()) add("${m.tools.size} 项 AI 工具")
        if (m.ui != null) add("1 个界面")
        if (m.skills.isNotEmpty()) add("${m.skills.size} 份技能")
        if (m.schedules.isNotEmpty()) add("${m.schedules.size} 项定时")
    }
    val requestedPerms = buildList {
        if (perms.storage) add("独立数据存储" to diff.addedStorage)
        if (perms.network.domains.isNotEmpty()) add("访问网络 · ${perms.network.domains.joinToString("、")}" to diff.addedDomains.isNotEmpty())
        if (perms.network.allowLan) add("局域网访问" to diff.allowLanEnabled)
        if (perms.network.allowedLocalEndpoints.isNotEmpty()) add("本机接口 · ${perms.network.allowedLocalEndpoints.joinToString("、")}" to diff.addedLocalEndpoints.isNotEmpty())
        if (perms.chatSend) add("填入聊天草稿" to diff.addedChatSend)
        if (perms.dataChat) add("读取聊天记录" to diff.addedDataChat)
        if (perms.dataMemory) add("读取长期记忆" to diff.addedDataMemory)
        if (perms.dataProfile) add("读取角色与资料" to diff.addedDataProfile)
        if (perms.dataInner) add("读取内心世界" to diff.addedDataInner)
        if (perms.dataWorldBook) add("读取世界书" to diff.addedDataWorldBook)
        if (perms.llm) add("调用模型" to diff.addedLlm)
        if (perms.schedules) add("后台定时整理" to diff.addedSchedules)
    }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (Paper.luminance() < .5f) .45f else .22f))
                .clickable(enabled = !busy, onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 680.dp)
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Chrome)
                    .clickable(enabled = false) {}
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .testTag("plugin-install-sheet"),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ToolIcon(if (m.ui != null) "chat" else if (m.tools.isNotEmpty()) "plug" else "document")
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(m.name, style = MaterialTheme.typography.titleMedium, color = Ink)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("v${m.version}", style = MaterialTheme.typography.labelSmall, color = Muted)
                            Text(
                                if (preview.sourceKind == PluginSourceKind.ZIP) "扩展包" else "技能文档",
                                Modifier.background(Paper, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = Muted,
                            )
                            preview.existingVersion?.let {
                                Text(
                                    "升级自 v$it",
                                    Modifier.background(Accent, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Ink,
                                )
                            }
                        }
                    }
                }

                if (caps.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        caps.forEach { cap ->
                            Text(
                                cap,
                                Modifier.background(Paper, CircleShape).border(.5.dp, Line, CircleShape)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = Ink,
                            )
                        }
                    }
                }

                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Paper).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("所需权限", style = MaterialTheme.typography.labelLarge, color = Muted)
                    if (requestedPerms.isEmpty()) {
                        Text("无需额外权限", style = MaterialTheme.typography.bodyMedium, color = GreenText)
                    } else {
                        requestedPerms.forEach { (label, added) ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("·", color = if (added && preview.existingVersion != null) MaterialTheme.colorScheme.primary else Muted)
                                Text(
                                    label,
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Ink,
                                    fontWeight = if (added && preview.existingVersion != null) FontWeight.Medium else FontWeight.Normal,
                                )
                                if (added && preview.existingVersion != null) {
                                    Text(
                                        "新增",
                                        Modifier.background(Accent, CircleShape).padding(horizontal = 6.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = GreenText,
                                    )
                                }
                            }
                        }
                    }
                }

                if (diff.highRiskWarnings.isNotEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(warnTint.copy(alpha = if (dark) .16f else .09f))
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("plugin-install-warnings"),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        diff.highRiskWarnings.forEach { w ->
                            Text(w, style = MaterialTheme.typography.bodySmall, color = warnTint)
                        }
                    }
                }

                if (preview.existingVersion != null && diff.expandedPermissions) {
                    Text(
                        "新增权限后需重新在角色中启用",
                        style = MaterialTheme.typography.bodySmall,
                        color = warnTint,
                        modifier = Modifier.testTag("plugin-install-rebind-hint"),
                    )
                }

                OutlinedButton(
                    onClick = { viewingCode = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("plugin-install-inspect-code"),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Line),
                ) { Text("查看代码", color = Ink) }

                if (preview.existingVersion != null && m.configFields.any { it.secret }) {
                    val action = remember { InkAction() }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Paper)
                            .clickable(enabled = !busy) { action.change(!keepSecrets) { keepSecrets = it } }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("保留已有密钥", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                        LianxuInkSwitch(keepSecrets, { keepSecrets = it }, enabled = !busy, action = action)
                    }
                }

                if (diff.requiresRiskConsent) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Paper)
                            .toggleable(value = riskAccepted, enabled = !busy, role = Role.Checkbox) { riskAccepted = it }
                            .testTag("plugin-install-risk-consent")
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = riskAccepted,
                            onCheckedChange = null,
                            enabled = !busy,
                            colors = CheckboxDefaults.colors(
                                checkedColor = MaterialTheme.colorScheme.primary,
                                checkmarkColor = MaterialTheme.colorScheme.onPrimary,
                                uncheckedColor = Muted,
                            ),
                        )
                        Text("高权限扩展：我已自查，风险自担", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = Ink)
                    }
                }

                if (err.isNotBlank()) Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("plugin-install-cancel"),
                        shape = RoundedCornerShape(14.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Line),
                    ) { Text("取消", color = Ink) }
                    Button(
                        onClick = {
                            if (busy || (diff.requiresRiskConsent && !riskAccepted)) return@Button
                            busy = true; err = ""
                            scope.launch {
                                try {
                                    val installed = withContext(Dispatchers.IO) {
                                        installer.commitInstall(
                                            preview.stagingId,
                                            preview.digestSha256,
                                            keepExistingSecrets = keepSecrets,
                                            expectedPrevGen = preview.expectedPrevGen,
                                            riskAccepted = riskAccepted,
                                        )
                                    }
                                    onInstalled(installed)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    err = e.message?.takeIf { it.isNotBlank() } ?: "安装失败"
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy && (!diff.requiresRiskConsent || riskAccepted),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("plugin-install-confirm"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary),
                    ) { Text(if (busy) "安装中…" else "确认安装") }
                }
            }
        }
    }
    if (viewingCode) {
        PluginCodeViewerDialog(
            title = "${m.name} · 源码",
            loader = { installer.inspectStaged(preview.stagingId, preview.digestSha256) },
            onDismiss = { viewingCode = false },
        )
    }
}

internal fun readDedupedPluginSkillFiles(
    plugin: InstalledPlugin,
    rootDir: File,
    reader: (InstalledPlugin, File, String, Int) -> String? = PluginTurnPlan::readSafeFile,
): Map<String, String> {
    val docs = linkedMapOf<String, String>()
    for (skill in plugin.manifest.skills) {
        val normalized = runCatching { PluginManifest.normalizeRelativePath(skill.file) }.getOrNull() ?: continue
        if (normalized !in docs) {
            docs[normalized] = reader(plugin, rootDir, normalized, PluginManifest.MAX_MARKDOWN_BYTES) ?: ""
        }
    }
    return docs
}

@Composable
internal fun PluginDetailScreen(vm: AppState, pluginId: String) {
    val context = LocalContext.current
    val env = rememberPluginEnv(vm.processing.store)
    val scope = rememberCoroutineScope()
    var plugin by remember(pluginId) { mutableStateOf<InstalledPlugin?>(null) }
    var roleEnabled by remember(pluginId) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var skillTexts by remember(pluginId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var configDraft by remember(pluginId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var secretDraft by remember(pluginId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var secretVisible by remember(pluginId) { mutableStateOf<Set<String>>(emptySet()) }
    var keyedFields by remember(pluginId) { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember(pluginId) { mutableStateOf(false) }
    var menuOpen by remember(pluginId) { mutableStateOf(false) }
    var rolesDialog by remember(pluginId) { mutableStateOf(false) }
    var keywordsDialog by remember(pluginId) { mutableStateOf(false) }
    var uninstallConfirm by remember(pluginId) { mutableStateOf(false) }
    var clearConfirm by remember(pluginId) { mutableStateOf(false) }
    var openUiFor by remember(pluginId) { mutableStateOf<Friend?>(null) }
    var pickRoleForUi by remember(pluginId) { mutableStateOf(false) }
    var viewingCode by remember(pluginId) { mutableStateOf(false) }
    var exporting by remember(pluginId) { mutableStateOf(false) }
    var modelPickerOpen by remember(pluginId) { mutableStateOf(false) }
    var availableModels by remember(pluginId) { mutableStateOf<List<ModelConfig>>(emptyList()) }
    var llmOverride by remember(pluginId) { mutableStateOf<PluginLlmModelOverride?>(null) }
    var llmOverrideLabel by remember(pluginId) { mutableStateOf("跟随回顾 / 总结链") }
    var llmOverrideBroken by remember(pluginId) { mutableStateOf(false) }
    var scheduleEnabled by remember(pluginId) { mutableStateOf(true) }
    var reload by remember(pluginId) { mutableIntStateOf(0) }
    val modelVault = remember(vm.processing.store) { ModelVault(context, AppServices.vaultNamespace, vm.processing.store) }

    LaunchedEffect(pluginId, vm.pluginRevision, reload, vm.friends) {
        val loaded = withContext(Dispatchers.IO) {
            val item = env.registry.get(pluginId) ?: return@withContext null
            val bindings = vm.friends.associate { f -> f.id to (pluginId in env.registry.roleBindings(f.id).enabledPluginIds) }
            val secrets = runCatching { env.vault.configuredKeys(item.secretScope()) }.getOrDefault(emptySet())
            val docs = readDedupedPluginSkillFiles(item, env.rootDir)
            val models = if (item.approvedPermissions.llm) runCatching { modelVault.list() }.getOrDefault(emptyList()) else emptyList()
            val ov = if (item.approvedPermissions.llm) runCatching { env.registry.llmModelOverride(pluginId) }.getOrNull() else null
            val ovBroken = ov != null && runCatching {
                val liveCfg = models.firstOrNull { it.id == ov.modelId }
                liveCfg == null || modelVault.recordStamp(liveCfg.id).let { it.isEmpty() || it != ov.recordStamp }
            }.getOrDefault(true)
            val ovLabel = when {
                ov == null -> "跟随回顾 / 总结链"
                ovBroken -> "原模型已变动，请重选"
                else -> models.firstOrNull { it.id == ov.modelId }?.let { it.name.ifBlank { it.modelId } } ?: "原模型已变动，请重选"
            }
            val schedOn = if (item.approvedPermissions.schedules) runCatching { env.registry.isScheduleEnabled(pluginId) }.getOrDefault(true) else true
            listOf(item, bindings, secrets, docs, models, ov ?: "", ovLabel, ovBroken, schedOn)
        }
        if (loaded == null) {
            plugin = null
            skillTexts = emptyMap()
        } else {
            @Suppress("UNCHECKED_CAST")
            val item = loaded[0] as InstalledPlugin
            @Suppress("UNCHECKED_CAST")
            val bindings = loaded[1] as Map<String, Boolean>
            @Suppress("UNCHECKED_CAST")
            val secrets = loaded[2] as Set<String>
            @Suppress("UNCHECKED_CAST")
            val docs = loaded[3] as Map<String, String>
            @Suppress("UNCHECKED_CAST")
            availableModels = loaded[4] as List<ModelConfig>
            llmOverride = loaded[5] as? PluginLlmModelOverride
            llmOverrideLabel = loaded[6] as String
            llmOverrideBroken = loaded[7] as Boolean
            scheduleEnabled = loaded[8] as Boolean
            plugin = item
            roleEnabled = bindings
            keyedFields = secrets
            skillTexts = docs
            if (configDraft.isEmpty()) {
                configDraft = item.manifest.configFields.filterNot { it.secret }
                    .associate { it.key to (item.nonSecretConfig[it.key] ?: it.defaultValue) }
            }
        }
    }

    val current = plugin
    val allKeywords = remember(current?.id, current?.installGen) {
        current?.manifest?.skills.orEmpty()
            .flatMap { it.keywords }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
    val toggleSkillMode: (PluginSkillSpec, SkillActivationMode) -> Unit = { skill, currentMode ->
        val item = current
        if (item != null && !busy) {
            val nextMode = if (currentMode == SkillActivationMode.ON_DEMAND) SkillActivationMode.ALWAYS else SkillActivationMode.ON_DEMAND
            busy = true
            scope.launch {
                withContext(Dispatchers.IO) { env.registry.setSkillMode(item.id, skill.id, nextMode) }
                vm.bumpPluginRevision()
                reload++
                busy = false
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("plugin-detail-page")) {
        AppTopBar(
            current?.manifest?.name ?: "扩展详情",
            { vm.back() },
            extra = {
                if (current != null) {
                    PluginDetailOverflowMenu(
                        isMarkdown = current.sourceKind == PluginSourceKind.MARKDOWN,
                        showClearData = current.manifest.permissions.storage,
                        expanded = menuOpen,
                        enabled = !busy,
                        onExpandedChange = { menuOpen = it },
                        onExport = { menuOpen = false; exporting = true },
                        onClearData = { menuOpen = false; clearConfirm = true },
                        onUninstall = { menuOpen = false; uninstallConfirm = true },
                    )
                }
            },
        )
        if (current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("未找到扩展", color = Muted)
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                PluginSettingsCard(
                    plugin = current,
                    friends = vm.friends,
                    roleEnabled = roleEnabled,
                    keywords = allKeywords,
                    llmValue = llmOverrideLabel,
                    llmBroken = llmOverrideBroken,
                    scheduleEnabled = scheduleEnabled,
                    busy = busy,
                    onToggleGlobal = { next ->
                        if (!busy) {
                            busy = true
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    env.registry.setEnabled(current.id, next)
                                    runCatching { PluginScheduler.enqueue(context, vm.processing.store) }
                                }
                                vm.bumpPluginRevision()
                                busy = false
                            }
                        }
                    },
                    onOpenRoles = { rolesDialog = true },
                    onToggleSingleSkillMode = { skill, mode -> toggleSkillMode(skill, mode) },
                    onOpenKeywords = { keywordsDialog = true },
                    onOpenModel = { modelPickerOpen = true },
                    onToggleSchedule = { next ->
                        if (!busy) {
                            busy = true
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    env.registry.setScheduleEnabled(current.id, next)
                                    runCatching { PluginScheduler.enqueue(context, vm.processing.store) }
                                }
                                scheduleEnabled = next
                                vm.bumpPluginRevision()
                                busy = false
                            }
                        }
                    },
                    onInspectCode = { viewingCode = true },
                    onOpenUi = {
                        val bound = vm.friends.filter { roleEnabled[it.id] == true }
                        when {
                            bound.isEmpty() -> Toast.makeText(context, "请先为角色开启此扩展", Toast.LENGTH_SHORT).show()
                            bound.size == 1 -> openUiFor = bound.first()
                            else -> pickRoleForUi = true
                        }
                    },
                )

                val ink = Ink
                val muted = Muted
                val formattedByPath = remember(skillTexts, ink, muted) {
                    skillTexts.mapValues { (_, raw) ->
                        if (raw.isEmpty()) null else formatPluginMarkdown(raw, ink, muted)
                    }
                }
                current.manifest.skills.forEach { skill ->
                    val normalizedPath = remember(skill.file) {
                        runCatching { PluginManifest.normalizeRelativePath(skill.file) }.getOrNull().orEmpty()
                    }
                    PluginSkillDocumentSection(
                        skill = skill,
                        singleSkill = current.manifest.skills.size == 1,
                        mode = current.effectiveSkillMode(skill),
                        markdown = skillTexts[normalizedPath].orEmpty(),
                        formatted = formattedByPath[normalizedPath],
                        busy = busy,
                        onToggleMode = { toggleSkillMode(skill, current.effectiveSkillMode(skill)) },
                        onCopy = {
                            val raw = skillTexts[normalizedPath].orEmpty()
                            if (raw.isNotEmpty()) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText(skill.title, raw))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }

                if (current.manifest.configFields.isNotEmpty()) {
                    PluginConfigSection(
                        plugin = current,
                        configDraft = configDraft,
                        secretDraft = secretDraft,
                        secretVisible = secretVisible,
                        keyedFields = keyedFields,
                        busy = busy,
                        onConfigChange = { k, v -> configDraft = configDraft + (k to v) },
                        onSecretChange = { k, v -> secretDraft = secretDraft + (k to v) },
                        onToggleSecretVisible = { k ->
                            secretVisible = if (k in secretVisible) secretVisible - k else secretVisible + k
                        },
                        onSave = {
                            if (!busy) {
                                busy = true
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val nonSecrets = current.manifest.configFields.filterNot { it.secret }
                                                .associate { it.key to configDraft[it.key].orEmpty() }
                                            env.registry.updateConfig(current.id, nonSecrets)
                                            secretDraft.forEach { (k, v) ->
                                                if (v.isNotBlank()) env.vault.putSecret(current.secretScope(), k, v)
                                            }
                                        }.isSuccess
                                    }
                                    if (ok) {
                                        secretDraft = emptyMap()
                                        vm.bumpPluginRevision()
                                        Toast.makeText(context, "已保存", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, "保存失败", Toast.LENGTH_SHORT).show()
                                    }
                                    busy = false
                                }
                            }
                        },
                    )
                }

                if (current.manifest.tools.isNotEmpty()) {
                    PluginToolsSection(current.manifest.tools)
                }
            }
        }
    }

    if (rolesDialog && current != null) {
        PluginRolesDialog(
            friends = vm.friends,
            roleEnabled = roleEnabled,
            busy = busy,
            onToggleRole = { friendId, next ->
                if (!busy) {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            env.registry.setRolePluginEnabled(friendId, current.id, next)
                            runCatching { PluginScheduler.enqueue(context, vm.processing.store) }
                        }
                        vm.bumpPluginRevision()
                        busy = false
                    }
                }
            },
            onDismiss = { rolesDialog = false },
        )
    }

    if (keywordsDialog && allKeywords.isNotEmpty()) {
        PluginKeywordsDialog(
            keywords = allKeywords,
            onDismiss = { keywordsDialog = false },
        )
    }

    if (pickRoleForUi && current != null) {
        val bound = vm.friends.filter { roleEnabled[it.id] == true }
        PluginPickRoleDialog(
            friends = bound,
            onPick = { f -> pickRoleForUi = false; openUiFor = f },
            onDismiss = { pickRoleForUi = false },
        )
    }

    openUiFor?.let { friend ->
        if (current != null) {
            PluginUiContainer(
                plugin = current,
                store = vm.processing.store,
                rootDir = env.rootDir,
                vault = env.vault,
                registry = env.registry,
                roleId = friend.id,
                roleName = friend.name,
                onDismiss = { openUiFor = null; vm.bumpPluginRevision() },
                onProposeDraft = { text -> Toast.makeText(context, "草稿：${text.take(40)}", Toast.LENGTH_SHORT).show() },
            )
        }
    }

    if (exporting && current != null) {
        PluginExportSheet(
            plugin = current,
            rootDir = env.rootDir,
            onClose = { exporting = false },
        )
    }

    if (viewingCode && current != null) {
        PluginCodeViewerDialog(
            title = "${current.manifest.name} · 源码",
            loader = { PluginCodeInspector.inspectDirectory(current.versionDir(env.rootDir)) },
            onDismiss = { viewingCode = false },
        )
    }

    if (modelPickerOpen && current != null) {
        PluginModelPickerDialog(
            models = availableModels,
            currentModelId = llmOverride?.modelId,
            onSelect = { picked ->
                modelPickerOpen = false
                if (!busy) {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            val ov = picked?.let { cfg ->
                                val stamp = modelVault.recordStamp(cfg.id)
                                if (stamp.isNotBlank()) PluginLlmModelOverride(cfg.id, stamp) else null
                            }
                            env.registry.setLlmModelOverride(current.id, ov)
                        }
                        reload++
                        busy = false
                    }
                }
            },
            onDismiss = { modelPickerOpen = false },
        )
    }

    if (clearConfirm && current != null) {
        AlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text("清空数据？") },
            confirmButton = {
                SoftTextButton({
                    clearConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) { PluginStore.clearPluginData(env.rootDir, current.id) }
                        Toast.makeText(context, "已清空", Toast.LENGTH_SHORT).show()
                    }
                }, Modifier.testTag("plugin-clear-data-confirm")) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { SoftTextButton({ clearConfirm = false }) { Text("取消") } },
        )
    }

    if (uninstallConfirm && current != null) {
        AlertDialog(
            onDismissRequest = { uninstallConfirm = false },
            title = { Text("卸载「${current.manifest.name}」？") },
            confirmButton = {
                SoftTextButton({
                    uninstallConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            env.registry.uninstall(current.id)
                            runCatching { PluginScheduler.enqueue(context, vm.processing.store) }
                        }
                        vm.bumpPluginRevision()
                        vm.back()
                    }
                }, Modifier.testTag("plugin-uninstall-confirm")) { Text("卸载", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { SoftTextButton({ uninstallConfirm = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PluginDetailOverflowMenu(
    isMarkdown: Boolean,
    showClearData: Boolean,
    expanded: Boolean,
    enabled: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onExport: () -> Unit,
    onClearData: () -> Unit,
    onUninstall: () -> Unit,
) {
    Box {
        Box(
            Modifier.size(44.dp).clip(CircleShape)
                .clickable(enabled = enabled, role = Role.Button) { onExpandedChange(true) }
                .testTag("plugin-more-btn"),
            contentAlignment = Alignment.Center,
        ) {
            Text("···", style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.Bold)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { onExpandedChange(false) }) {
            DropdownMenuItem(
                text = { Text(if (isMarkdown) "导出技能" else "导出扩展包", color = Ink) },
                onClick = onExport,
                modifier = Modifier.testTag("plugin-detail-export"),
            )
            HorizontalDivider(thickness = 0.5.dp, color = Line)
            if (showClearData) {
                DropdownMenuItem(
                    text = { Text("清空数据", color = Ink) },
                    onClick = onClearData,
                    modifier = Modifier.testTag("plugin-clear-data-btn"),
                )
            }
            DropdownMenuItem(
                text = { Text("卸载", color = MaterialTheme.colorScheme.error) },
                onClick = onUninstall,
                modifier = Modifier.testTag("plugin-uninstall-btn"),
            )
        }
    }
}

private fun summarizeEnabledRoles(friends: List<Friend>, roleEnabled: Map<String, Boolean>): String {
    val names = friends.filter { roleEnabled[it.id] == true }.map { it.name }
    return when {
        names.isEmpty() -> "未选择"
        names.size <= 2 -> names.joinToString("、")
        else -> "${names.first()}等 ${names.size} 位"
    }
}

private fun summarizeKeywords(keywords: List<String>): String =
    if (keywords.size <= 2) keywords.joinToString("、")
    else "${keywords.take(2).joinToString("、")}等 ${keywords.size} 个"

@Composable
private fun PluginSettingsRow(
    label: String,
    value: String,
    enabled: Boolean = true,
    valueColor: Color = Muted,
    tag: String? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .let { if (tag != null) it.testTag(tag) else it }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = if (enabled) Ink else Muted)
        if (value.isNotEmpty()) {
            Text(
                value,
                color = valueColor,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text("›", color = Muted, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun PluginSettingsCard(
    plugin: InstalledPlugin,
    friends: List<Friend>,
    roleEnabled: Map<String, Boolean>,
    keywords: List<String>,
    llmValue: String,
    llmBroken: Boolean,
    scheduleEnabled: Boolean,
    busy: Boolean,
    onToggleGlobal: (Boolean) -> Unit,
    onOpenRoles: () -> Unit,
    onToggleSingleSkillMode: (PluginSkillSpec, SkillActivationMode) -> Unit,
    onOpenKeywords: () -> Unit,
    onOpenModel: () -> Unit,
    onToggleSchedule: (Boolean) -> Unit,
    onInspectCode: () -> Unit,
    onOpenUi: () -> Unit,
) {
    val singleSkill = plugin.manifest.skills.singleOrNull()
    val enableAction = remember(plugin.id) { InkAction() }
    val scheduleAction = remember(plugin.id) { InkAction() }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("启用", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
            LianxuInkSwitch(
                plugin.enabled,
                onToggleGlobal,
                Modifier.testTag("plugin-global-switch"),
                enabled = !busy,
                action = enableAction,
            )
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
        PluginSettingsRow(
            label = "适用角色",
            value = summarizeEnabledRoles(friends, roleEnabled),
            enabled = !busy,
            tag = "plugin-roles-row",
            onClick = onOpenRoles,
        )
        if (singleSkill != null) {
            val mode = plugin.effectiveSkillMode(singleSkill)
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
            PluginSettingsRow(
                label = "生效方式",
                value = if (mode == SkillActivationMode.ALWAYS) "始终开启" else "按需翻阅",
                enabled = !busy,
                valueColor = if (mode == SkillActivationMode.ALWAYS) GreenText else Muted,
                tag = "plugin-skill-mode-${singleSkill.id}",
                onClick = { onToggleSingleSkillMode(singleSkill, mode) },
            )
        }
        if (keywords.isNotEmpty()) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
            PluginSettingsRow(
                label = "触发词",
                value = summarizeKeywords(keywords),
                tag = "plugin-keywords-row",
                onClick = onOpenKeywords,
            )
        }
        if (plugin.approvedPermissions.llm) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
            PluginSettingsRow(
                label = "专属模型",
                value = llmValue,
                enabled = !busy,
                valueColor = if (llmBroken) MaterialTheme.colorScheme.error else Muted,
                tag = "plugin-llm-model-row",
                onClick = onOpenModel,
            )
        }
        if (plugin.approvedPermissions.schedules) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("后台自动整理", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                LianxuInkSwitch(
                    scheduleEnabled,
                    onToggleSchedule,
                    Modifier.testTag("plugin-schedule-switch"),
                    enabled = !busy,
                    action = scheduleAction,
                )
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
        PluginSettingsRow(
            label = "查看代码",
            value = "",
            enabled = !busy,
            tag = "plugin-detail-inspect-code",
            onClick = onInspectCode,
        )
        if (plugin.manifest.ui != null) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
            PluginSettingsRow(
                label = "打开界面",
                value = "",
                enabled = plugin.enabled,
                tag = "plugin-open-ui-btn",
                onClick = onOpenUi,
            )
        }
    }
}

@Composable
private fun PluginRolesDialog(
    friends: List<Friend>,
    roleEnabled: Map<String, Boolean>,
    busy: Boolean,
    onToggleRole: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(22.dp)).background(Paper)
                .padding(horizontal = 18.dp, vertical = 18.dp)
                .testTag("plugin-roles-dialog"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("适用角色", style = MaterialTheme.typography.titleMedium, color = Ink)
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                friends.forEachIndexed { idx, friend ->
                    val on = roleEnabled[friend.id] == true
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .toggleable(value = on, enabled = !busy, role = Role.Checkbox) { next -> onToggleRole(friend.id, next) }
                            .testTag("plugin-role-switch-${friend.id}")
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Avatar(friend, 34)
                        Text(friend.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Checkbox(
                            checked = on,
                            onCheckedChange = null,
                            enabled = !busy,
                            colors = CheckboxDefaults.colors(
                                checkedColor = MaterialTheme.colorScheme.primary,
                                checkmarkColor = MaterialTheme.colorScheme.onPrimary,
                                uncheckedColor = Muted,
                            ),
                        )
                    }
                    if (idx < friends.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 6.dp), color = Line, thickness = .5.dp)
                }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("plugin-roles-done"),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) { Text("完成") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PluginKeywordsDialog(
    keywords: List<String>,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(22.dp)).background(Paper)
                .padding(horizontal = 18.dp, vertical = 18.dp)
                .testTag("plugin-keywords-dialog"),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("触发词", style = MaterialTheme.typography.titleMedium, color = Ink)
            Box(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    keywords.forEach { kw ->
                        Text(
                            kw,
                            Modifier.background(Chrome, CircleShape)
                                .border(.5.dp, Line, CircleShape)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = Ink,
                        )
                    }
                }
            }
            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("plugin-keywords-close"),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) { Text("关闭") }
        }
    }
}

private val HEADING_REGEX = Regex("^(#{1,3})\\s+(.*)$")
private val BULLET_REGEX = Regex("^[-*]\\s+(.*)$")

internal fun formatPluginMarkdown(raw: String, ink: Color, muted: Color): AnnotatedString {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    return buildAnnotatedString {
        lines.forEachIndexed { idx, line ->
            val heading = HEADING_REGEX.matchEntire(line)
            val bullet = if (heading == null) BULLET_REGEX.matchEntire(line) else null
            when {
                heading != null -> {
                    val level = heading.groupValues[1].length
                    val text = heading.groupValues[2]
                    val size = when (level) {
                        1 -> 17.sp
                        2 -> 15.5.sp
                        else -> 14.5.sp
                    }
                    withStyle(SpanStyle(color = ink, fontWeight = FontWeight.SemiBold, fontSize = size)) {
                        append(text)
                    }
                }
                bullet != null -> {
                    withStyle(SpanStyle(color = muted, fontWeight = FontWeight.Bold)) { append("•  ") }
                    withStyle(SpanStyle(color = ink, fontSize = 14.sp)) { append(bullet.groupValues[1]) }
                }
                else -> {
                    withStyle(SpanStyle(color = ink, fontSize = 14.sp)) { append(line) }
                }
            }
            if (idx < lines.lastIndex) append('\n')
        }
    }
}

@Composable
private fun PluginSkillDocumentSection(
    skill: PluginSkillSpec,
    singleSkill: Boolean,
    mode: SkillActivationMode,
    markdown: String,
    formatted: AnnotatedString?,
    busy: Boolean,
    onToggleMode: () -> Unit,
    onCopy: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                if (singleSkill) "内容" else skill.title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!singleSkill) {
                Text(
                    if (mode == SkillActivationMode.ALWAYS) "始终开启" else "按需翻阅",
                    Modifier.clip(CircleShape)
                        .background(if (mode == SkillActivationMode.ALWAYS) Accent else Paper)
                        .clickable(enabled = !busy, role = Role.Button, onClick = onToggleMode)
                        .testTag("plugin-skill-mode-${skill.id}")
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (mode == SkillActivationMode.ALWAYS) GreenText else Muted,
                )
            }
            Text(
                "复制",
                Modifier.clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = markdown.isNotEmpty(), role = Role.Button, onClick = onCopy)
                    .testTag("plugin-skill-copy-${skill.id}")
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                style = MaterialTheme.typography.labelLarge,
                color = if (markdown.isNotEmpty()) GreenText else Muted,
            )
        }
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper).padding(16.dp),
        ) {
            if (formatted == null) {
                Text("暂无内容", style = MaterialTheme.typography.bodyMedium, color = Muted)
            } else {
                SelectionContainer {
                    Text(
                        text = formatted,
                        modifier = Modifier.fillMaxWidth().testTag("plugin-skill-content-${skill.id}"),
                        color = Ink,
                        style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 23.sp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginConfigSection(
    plugin: InstalledPlugin,
    configDraft: Map<String, String>,
    secretDraft: Map<String, String>,
    secretVisible: Set<String>,
    keyedFields: Set<String>,
    busy: Boolean,
    onConfigChange: (String, String) -> Unit,
    onSecretChange: (String, String) -> Unit,
    onToggleSecretVisible: (String) -> Unit,
    onSave: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("配置与密钥", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge, color = Muted)
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            plugin.manifest.configFields.forEach { field ->
                if (field.secret) {
                    val visible = field.key in secretVisible
                    val configured = field.key in keyedFields
                    OutlinedTextField(
                        value = secretDraft[field.key].orEmpty(),
                        onValueChange = { onSecretChange(field.key, it) },
                        modifier = Modifier.fillMaxWidth().testTag("plugin-secret-${field.key}"),
                        singleLine = true,
                        label = { Text(field.label) },
                        placeholder = if (configured) { { Text("已配置") } } else null,
                        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            SoftTextButton({ onToggleSecretVisible(field.key) }) {
                                Text(if (visible) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall)
                            }
                        },
                    )
                } else {
                    OutlinedTextField(
                        value = configDraft[field.key].orEmpty(),
                        onValueChange = { onConfigChange(field.key, it) },
                        modifier = Modifier.fillMaxWidth().testTag("plugin-config-${field.key}"),
                        singleLine = true,
                        label = { Text(field.label) },
                    )
                }
            }
            Button(
                onClick = onSave,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("plugin-config-save"),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) { Text("保存") }
        }
    }
}

@Composable
private fun PluginToolsSection(tools: List<PluginToolSpec>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("包含工具", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge, color = Muted)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)) {
            tools.forEachIndexed { idx, tool ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ToolIcon("plug")
                    Text(tool.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                    Text(
                        tool.type.uppercase(),
                        Modifier.background(Chrome, CircleShape).padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Muted,
                    )
                }
                if (idx < tools.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = Line, thickness = .5.dp)
            }
        }
    }
}
