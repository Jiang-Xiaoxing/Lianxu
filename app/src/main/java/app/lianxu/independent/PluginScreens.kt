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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
    var busy by remember(preview.stagingId) { mutableStateOf(false) }
    var err by remember(preview.stagingId) { mutableStateOf("") }
    val m = preview.manifest
    val perms = m.permissions
    val diff = preview.permissionDiff
    val caps = buildList {
        if (m.tools.isNotEmpty()) add("${m.tools.size} 项 AI 工具")
        if (m.ui != null) add("1 个聊天界面")
        if (m.skills.isNotEmpty()) add("${m.skills.size} 份技能指南")
    }
    val requestedPerms = buildList {
        if (perms.storage) add("独立数据存储" to diff.addedStorage)
        if (perms.network.domains.isNotEmpty()) add("访问网络 · ${perms.network.domains.joinToString("、")}" to diff.addedDomains.isNotEmpty())
        if (perms.network.allowLan) add("局域网访问" to diff.allowLanEnabled)
        if (perms.network.allowedLocalEndpoints.isNotEmpty()) add("本机接口 · ${perms.network.allowedLocalEndpoints.joinToString("、")}" to diff.addedLocalEndpoints.isNotEmpty())
        if (perms.chatSend) add("填入聊天草稿" to diff.addedChatSend)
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
                            if (busy) return@Button
                            busy = true; err = ""
                            scope.launch {
                                try {
                                    val installed = withContext(Dispatchers.IO) {
                                        installer.commitInstall(preview.stagingId, preview.digestSha256, keepExistingSecrets = keepSecrets)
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
                        enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("plugin-install-confirm"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary),
                    ) { Text(if (busy) "安装中…" else "确认安装") }
                }
            }
        }
    }
}

@Composable
internal fun PluginDetailScreen(vm: AppState, pluginId: String) {
    val context = LocalContext.current
    val env = rememberPluginEnv(vm.processing.store)
    val scope = rememberCoroutineScope()
    var plugin by remember(pluginId) { mutableStateOf<InstalledPlugin?>(null) }
    var roleEnabled by remember(pluginId) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var configDraft by remember(pluginId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var secretDraft by remember(pluginId) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var secretVisible by remember(pluginId) { mutableStateOf<Set<String>>(emptySet()) }
    var keyedFields by remember(pluginId) { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember(pluginId) { mutableStateOf(false) }
    var uninstallConfirm by remember(pluginId) { mutableStateOf(false) }
    var clearConfirm by remember(pluginId) { mutableStateOf(false) }
    var openUi by remember(pluginId) { mutableStateOf(false) }
    var reload by remember(pluginId) { mutableIntStateOf(0) }

    LaunchedEffect(pluginId, vm.pluginRevision, reload, vm.friends) {
        val loaded = withContext(Dispatchers.IO) {
            val item = env.registry.get(pluginId) ?: return@withContext null
            val bindings = vm.friends.associate { f -> f.id to (pluginId in env.registry.roleBindings(f.id).enabledPluginIds) }
            val secrets = runCatching { env.vault.configuredKeys(item.secretScope()) }.getOrDefault(emptySet())
            Triple(item, bindings, secrets)
        }
        if (loaded == null) {
            plugin = null
        } else {
            plugin = loaded.first
            roleEnabled = loaded.second
            keyedFields = loaded.third
            if (configDraft.isEmpty()) {
                configDraft = loaded.first.manifest.configFields.filterNot { it.secret }
                    .associate { it.key to (loaded.first.nonSecretConfig[it.key] ?: it.defaultValue) }
            }
        }
    }

    val current = plugin
    Column(Modifier.fillMaxSize().background(Chrome).testTag("plugin-detail-page")) {
        AppTopBar(
            current?.manifest?.name ?: "插件详情",
            { vm.back() },
            extra = {
                if (current != null) {
                    SoftTextButton({ uninstallConfirm = true }, enabled = !busy, modifier = Modifier.testTag("plugin-uninstall-btn")) {
                        Text("卸载", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
        )
        if (current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("未找到插件", color = Muted)
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Top enable + optional UI entry card.
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val enableAction = remember(current.id) { InkAction() }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("启用插件", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                        LianxuInkSwitch(
                            current.enabled,
                            { next ->
                                if (busy) return@LianxuInkSwitch
                                busy = true
                                scope.launch {
                                    withContext(Dispatchers.IO) { env.registry.setEnabled(current.id, next) }
                                    vm.bumpPluginRevision()
                                    busy = false
                                }
                            },
                            Modifier.testTag("plugin-global-switch"),
                            enabled = !busy,
                            action = enableAction,
                        )
                    }
                    if (current.manifest.ui != null) {
                        Button(
                            onClick = { openUi = true },
                            enabled = current.enabled,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("plugin-open-ui-btn"),
                            shape = RoundedCornerShape(14.dp),
                            colors = freshButtonColors(),
                        ) { Text("打开插件界面") }
                    }
                }

                // Applicable roles.
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("适用角色", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge, color = Muted)
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)) {
                        vm.friends.forEachIndexed { idx, friend ->
                            val on = roleEnabled[friend.id] == true
                            val roleAction = remember(current.id, friend.id) { InkAction() }
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Avatar(friend, 34)
                                Text(friend.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                                LianxuInkSwitch(
                                    on,
                                    { next ->
                                        if (busy) return@LianxuInkSwitch
                                        busy = true
                                        scope.launch {
                                            withContext(Dispatchers.IO) { env.registry.setRolePluginEnabled(friend.id, current.id, next) }
                                            vm.bumpPluginRevision()
                                            busy = false
                                        }
                                    },
                                    Modifier.testTag("plugin-role-switch-${friend.id}"),
                                    enabled = !busy,
                                    action = roleAction,
                                )
                            }
                            if (idx < vm.friends.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = Line, thickness = .5.dp)
                        }
                    }
                }

                // Config & secrets (only when declared).
                if (current.manifest.configFields.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("配置与密钥", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge, color = Muted)
                        Column(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            current.manifest.configFields.forEach { field ->
                                if (field.secret) {
                                    val visible = field.key in secretVisible
                                    val configured = field.key in keyedFields
                                    OutlinedTextField(
                                        value = secretDraft[field.key].orEmpty(),
                                        onValueChange = { secretDraft = secretDraft + (field.key to it) },
                                        modifier = Modifier.fillMaxWidth().testTag("plugin-secret-${field.key}"),
                                        singleLine = true,
                                        label = { Text(field.label) },
                                        placeholder = if (configured) { { Text("已配置") } } else null,
                                        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                                        trailingIcon = {
                                            SoftTextButton({
                                                secretVisible = if (visible) secretVisible - field.key else secretVisible + field.key
                                            }) { Text(if (visible) "隐藏" else "显示", style = MaterialTheme.typography.labelSmall) }
                                        },
                                    )
                                } else {
                                    OutlinedTextField(
                                        value = configDraft[field.key].orEmpty(),
                                        onValueChange = { configDraft = configDraft + (field.key to it) },
                                        modifier = Modifier.fillMaxWidth().testTag("plugin-config-${field.key}"),
                                        singleLine = true,
                                        label = { Text(field.label) },
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    if (busy) return@Button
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
                                },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).testTag("plugin-config-save"),
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary),
                            ) { Text("保存") }
                        }
                    }
                }

                // Contents: skills + tools.
                if (current.manifest.skills.isNotEmpty() || current.manifest.tools.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("包含内容", Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelLarge, color = Muted)
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)) {
                            current.manifest.skills.forEachIndexed { idx, skill ->
                                val mode = current.effectiveSkillMode(skill)
                                val nextMode = if (mode == SkillActivationMode.ON_DEMAND) SkillActivationMode.ALWAYS else SkillActivationMode.ON_DEMAND
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    ToolIcon("document")
                                    Text(skill.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                                    Text(
                                        if (mode == SkillActivationMode.ALWAYS) "始终开启 ▾" else "按需翻阅 ▾",
                                        Modifier.clip(CircleShape).background(if (mode == SkillActivationMode.ALWAYS) Accent else Chrome)
                                            .clickable(enabled = !busy, role = Role.Button) {
                                                busy = true
                                                scope.launch {
                                                    withContext(Dispatchers.IO) { env.registry.setSkillMode(current.id, skill.id, nextMode) }
                                                    vm.bumpPluginRevision()
                                                    reload++
                                                    busy = false
                                                }
                                            }
                                            .testTag("plugin-skill-mode-${skill.id}")
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (mode == SkillActivationMode.ALWAYS) GreenText else Muted,
                                    )
                                }
                                if (idx < current.manifest.skills.lastIndex || current.manifest.tools.isNotEmpty()) {
                                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = Line, thickness = .5.dp)
                                }
                            }
                            current.manifest.tools.forEachIndexed { idx, tool ->
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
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
                                if (idx < current.manifest.tools.lastIndex) {
                                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = Line, thickness = .5.dp)
                                }
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = { clearConfirm = true },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("plugin-clear-data-btn"),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, Line),
                ) { Text("清空插件数据", color = Ink) }
            }
        }
    }

    if (openUi && current != null) {
        PluginChatSheet(
            plugin = current,
            rootDir = env.rootDir,
            vault = env.vault,
            registry = env.registry,
            roleId = null,
            onDismiss = { openUi = false },
            onProposeDraft = { text -> Toast.makeText(context, "草稿：${text.take(40)}", Toast.LENGTH_SHORT).show() },
        )
    }

    if (clearConfirm && current != null) {
        AlertDialog(
            onDismissRequest = { clearConfirm = false },
            title = { Text("清空插件数据？") },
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
                        withContext(Dispatchers.IO) { env.registry.uninstall(current.id) }
                        vm.bumpPluginRevision()
                        vm.back()
                    }
                }, Modifier.testTag("plugin-uninstall-confirm")) { Text("卸载", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { SoftTextButton({ uninstallConfirm = false }) { Text("取消") } },
        )
    }
}
