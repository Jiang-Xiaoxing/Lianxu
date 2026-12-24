package app.lianxu.independent

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File

/** 极简「栖枝设置」页：无副文、无免责小字，收拢专属模型、说话语气、长期记忆、指南、摘要与开启新对话。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QizhiSettingsScreen(vm: AppState, models: ModelConfigState = viewModel()) {
    val context = LocalContext.current
    val store = vm.processing.store
    val prefs = remember(context) { QizhiPreferences(context) }
    val diagnosticsDirectory = remember(context) { File(context.filesDir, "diagnostics/${AppServices.vaultNamespace}") }
    val versionLabel = remember(context) { runCatching { InstalledBuild.read(context).versionLabel }.getOrNull() }
    val session = vm.qizhiSession
    var style by remember { mutableStateOf(prefs.style()) }
    var modelSheetOpen by remember { mutableStateOf(false) }
    var guideOpen by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(session) { session.ensureMemoryLoaded() }
    LaunchedEffect(models.vaultVersion, vm.processingRevision) {
        try {
            models.loadDirectory()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800)
            copied = false
        }
    }

    val chosenId = models.purposes[ModelPurpose.QIZHI].orEmpty()
    val chosen = models.configs.firstOrNull { it.id == chosenId && !it.embedding }
    val chatCapable = models.configs.filterNot(ProviderCatalog::isEmbedding)
    val memoryLength = QizhiMemoryRules.codePoints(session.memoryContent.trim())
    val hasMessages = session.messages.isNotEmpty()

    suspend fun copySummary() {
        val snapshot = try {
            QizhiHealthCheck.inspect(context, vm.modelVault, store, diagnosticsDirectory)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        runCatching {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                ClipData.newPlainText("恋叙栖枝排查摘要", snapshot.summaryText(versionLabel)),
            )
        }
        copied = true
    }

    var copyTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(copyTick) {
        if (copyTick > 0) copySummary()
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("qizhi-settings-page")) {
        AppTopBar("栖枝设置", { vm.back() }, backTag = "qizhi-settings-back", backDescription = "返回栖枝")
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius))
                    .background(Paper).border(.5.dp, Line, RoundedCornerShape(UiSpace.radius))
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                QizhiAvatar(44.dp)
                Text("栖枝", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Ink)
            }
            DirectoryGroup {
                DirectoryRow(
                    icon = "model",
                    title = "栖枝模型",
                    tag = "qizhi-settings-model",
                    value = chosen?.name ?: "沿用聊天",
                    valueColor = if (chosen != null) ContactAccent else Muted,
                    chevron = true,
                ) { modelSheetOpen = true }
                DirectoryDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).testTag("qizhi-settings-style")
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DirectoryBadge("thinking")
                    Spacer(Modifier.width(14.dp))
                    Text("说话语气", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = Ink)
                    Row(
                        Modifier.clip(RoundedCornerShape(50)).background(Chrome).padding(2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        QizhiStyle.entries.forEach { option ->
                            val active = option == style
                            Box(
                                Modifier.clip(RoundedCornerShape(50))
                                    .background(if (active) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent)
                                    .clickable(role = Role.RadioButton) {
                                        style = option
                                        prefs.saveStyle(option)
                                    }
                                    .testTag("qizhi-style-${option.key}")
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    option.shortLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (active) MaterialTheme.colorScheme.onPrimary else Muted,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                DirectoryDivider()
                DirectoryRow(
                    icon = "memory",
                    title = "长期记忆",
                    tag = "qizhi-settings-memory",
                    value = if (memoryLength == 0) "未填写" else "$memoryLength 字",
                    chevron = true,
                ) { vm.open("qizhi-memory") }
            }
            DirectoryGroup {
                DirectoryRow("list", "使用指南", tag = "qizhi-settings-guide", chevron = true) { guideOpen = true }
                DirectoryDivider()
                DirectoryRow(
                    icon = "archive",
                    title = "复制排查摘要",
                    tag = "qizhi-settings-copy",
                    value = if (copied) "已复制" else "",
                    valueColor = ContactAccent,
                    chevron = !copied,
                ) { copyTick++ }
            }
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.fillMaxWidth().height(48.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Paper.copy(alpha = if (hasMessages) 1f else .56f))
                    .border(.6.dp, Line, RoundedCornerShape(16.dp))
                    .clickable(enabled = hasMessages, role = Role.Button) {
                        session.newConversation()
                        vm.back()
                    }
                    .testTag("qizhi-new-chat"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "开启新对话",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (hasMessages) MaterialTheme.colorScheme.primary else Muted.copy(alpha = .58f),
                )
            }
        }
    }

    if (modelSheetOpen) {
        QizhiModelSheet(
            configs = chatCapable,
            selectedId = chosenId,
            busy = models.busy,
            onSelect = { id ->
                modelSheetOpen = false
                models.selectPurpose(ModelPurpose.QIZHI, id)
            },
            onManageModels = {
                modelSheetOpen = false
                vm.openModelsFromQizhiSettings()
            },
            onDismiss = { modelSheetOpen = false },
        )
    }
    if (guideOpen) {
        QizhiGuideSheet(copied = copied, onCopy = { copyTick++ }) { guideOpen = false }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QizhiModelSheet(
    configs: List<ModelConfig>,
    selectedId: String,
    busy: Boolean,
    onSelect: (String) -> Unit,
    onManageModels: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Paper,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("qizhi-model-sheet"),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("选择栖枝模型", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Ink)
                SoftIconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = "关闭" }) {
                    Text("×", style = MaterialTheme.typography.titleLarge, color = Muted)
                }
            }
            QizhiModelOption("默认沿用聊天模型", null, selectedId.isEmpty(), !busy, "qizhi-model-default") { onSelect("") }
            configs.forEach { config ->
                QizhiModelOption(
                    title = config.name,
                    modelId = config.modelId,
                    selected = selectedId == config.id,
                    enabled = !busy,
                    tag = "qizhi-model-${config.id}",
                ) { onSelect(config.id) }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp), thickness = .5.dp, color = Line)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button, onClick = onManageModels)
                    .testTag("qizhi-model-manage")
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("前往大模型配置", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = GreenText, fontWeight = FontWeight.Medium)
                Text("›", color = GreenText, fontSize = 19.sp)
            }
        }
    }
}

@Composable
private fun QizhiModelOption(
    title: String,
    modelId: String?,
    selected: Boolean,
    enabled: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val bg = if (selected) ContactTone.Sage.fill else androidx.compose.ui.graphics.Color.Transparent
    val fg = if (selected) ContactTone.Sage.ink else Ink
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(bg)
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .testTag(tag).heightIn(min = 50.dp).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = fg, style = MaterialTheme.typography.bodyLarge, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            if (!modelId.isNullOrBlank()) {
                Text(modelId, color = Muted, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) {
            Box(Modifier.size(8.dp).background(ContactTone.Sage.ink, CircleShape))
        }
    }
}

/** 纯大文本「长期记忆」子页：无顶部灰底免责声明，仅编辑框、字数与清空。 */
@Composable
internal fun QizhiMemoryScreen(vm: AppState) {
    val session = vm.qizhiSession
    var text by remember { mutableStateOf(session.memoryContent) }
    var openedContent by remember { mutableStateOf(session.memoryContent) }
    var openedVersion by remember { mutableLongStateOf(session.memoryVersion) }
    var openedGeneration by remember { mutableStateOf(session.memoryGeneration) }
    var edited by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    LaunchedEffect(session) { session.ensureMemoryLoaded(force = true) }
    LaunchedEffect(session.memoryLoaded, session.memoryContent, session.memoryVersion, session.memoryGeneration) {
        if (!edited && session.memoryLoaded) {
            text = session.memoryContent
            openedContent = session.memoryContent
            openedVersion = session.memoryVersion
            openedGeneration = session.memoryGeneration
        }
    }

    val normalized = QizhiMemoryRules.normalize(text)
    val dirty = normalized != openedContent
    val count = QizhiMemoryRules.codePoints(text)

    fun saveNow() {
        if (!dirty || saving) return
        saving = true
        errorText = ""
        session.commitMemory(text, openedVersion, openedGeneration) { err ->
            saving = false
            if (err != null) {
                errorText = err
            } else {
                text = session.memoryContent
                openedContent = session.memoryContent
                openedVersion = session.memoryVersion
                openedGeneration = session.memoryGeneration
                edited = false
                vm.back()
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Chrome).imePadding().testTag("qizhi-memory-page")) {
        AppTopBar(
            title = "长期记忆",
            onBack = { vm.back() },
            backTag = "qizhi-memory-back",
            backDescription = "返回",
            extra = {
                val saveEnabled = dirty && !saving
                Box(
                    Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(50))
                        .clickable(enabled = saveEnabled, role = Role.Button, onClick = ::saveNow)
                        .testTag("qizhi-memory-save")
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "保存",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (saveEnabled) ContactAccent else Muted.copy(alpha = .48f),
                    )
                }
            },
        )
        Column(
            Modifier.fillMaxWidth().weight(1f).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (errorText.isNotBlank()) {
                Text(
                    errorText,
                    Modifier.fillMaxWidth().testTag("qizhi-memory-error").padding(horizontal = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Surface(
                modifier = Modifier.fillMaxWidth().weight(1f),
                shape = RoundedCornerShape(18.dp),
                color = Paper,
                border = BorderStroke(.6.dp, Line),
            ) {
                Column(Modifier.fillMaxSize().padding(horizontal = 15.dp, vertical = 14.dp)) {
                    Box(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
                        BasicTextField(
                            value = text,
                            onValueChange = {
                                text = it
                                edited = true
                                if (errorText.isNotBlank()) errorText = ""
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp).testTag("qizhi-memory-input"),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = Ink,
                                lineHeight = 24.sp,
                            ),
                            cursorBrush = SolidColor(ContactAccent),
                            decorationBox = { inner ->
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopStart) {
                                    if (text.isEmpty()) {
                                        Text(
                                            "记下你的常用设备、回复偏好或习惯…",
                                            style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 24.sp),
                                            color = Muted.copy(alpha = .56f),
                                        )
                                    }
                                    inner()
                                }
                            },
                        )
                    }
                    HorizontalDivider(Modifier.padding(top = 10.dp, bottom = 8.dp), thickness = .5.dp, color = Line)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "$count / ${QizhiMemoryRules.MAX_CODE_POINTS}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = if (count > QizhiMemoryRules.MAX_CODE_POINTS) MaterialTheme.colorScheme.error else Muted,
                        )
                        if (text.isNotEmpty()) {
                            Text(
                                "清空",
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !saving, role = Role.Button) { confirmClear = true }
                                    .testTag("qizhi-memory-clear")
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = Paper,
            title = { Text("清空长期记忆？", color = Ink) },
            text = { Text("清空后将移除已保存的全部偏好文本。", color = Muted) },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消", color = Muted) }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    saving = true
                    session.clearMemory(openedVersion, openedGeneration) { err ->
                        saving = false
                        if (err != null) {
                            errorText = err
                        } else {
                            text = ""
                            openedContent = ""
                            openedVersion = session.memoryVersion
                            openedGeneration = session.memoryGeneration
                            edited = false
                        }
                    }
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}
