package app.lianxu.independent

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * 模型用途：清单 34、35。
 * 一页只回答“哪份配置负责哪件事”，聊天气泡样的配置列表只回显结果。
 * 分组沿用批准稿：聊天与陪伴四项一组，向量模型单列在「更多能力」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PurposeSelection(state: ModelConfigState, only: ModelPurpose? = null,
    onVisionChoiceStarted: ((String) -> VisionChoice?)? = null,
    onVisionChoiceSaved: ((VisionChoice?, String) -> Unit)? = null,
    onVisionChoiceFailed: ((VisionChoice?) -> Unit)? = null,
    onAuxVisionDisabled: (() -> Unit)? = null,
    onChatPurposeBounds: ((Rect) -> Unit)? = null,
    openChatPurposeTick: Int = 0,
    onOpenVectorBackfill: (() -> Unit)? = null,
    imageGenAccount: ImageGenAccount? = null,
    onCancelImageGenService: ((String) -> Unit)? = null) {
    val scope = rememberCoroutineScope()
    var selecting by remember { mutableStateOf<ModelPurpose?>(null) }
    var pickingImageGen by remember { mutableStateOf(false) }
    var imageGenServices by remember { mutableStateOf(emptyList<ImageGenService>()) }
    var selectedImageGenId by remember { mutableStateOf("") }
    fun reloadImageGen() {
        val acct = imageGenAccount ?: return
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val list = acct.listServices()
            val selected = acct.selectedServiceId()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                imageGenServices = list
                selectedImageGenId = selected
            }
        }
    }
    LaunchedEffect(imageGenAccount, state.vaultVersion) { reloadImageGen() }
    var switchedVectorDialog by remember { mutableStateOf(false) }
    LaunchedEffect(openChatPurposeTick) {
        if (openChatPurposeTick > 0) selecting = ModelPurpose.CHAT
    }
    val groups = if (only != null) listOf(listOf(only)) else listOf(
        listOf(ModelPurpose.CHAT, ModelPurpose.MEMORY, ModelPurpose.REVIEW, ModelPurpose.RESEARCH),
        listOf(ModelPurpose.QIZHI, ModelPurpose.EMBEDDING)
    )
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (only == null) Text("所有角色共用下方分工；未单独指定的项会自动顺着上级沿用。",
            Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = Muted)
        if (only == ModelPurpose.AUX_VISION) {
            val action=remember { InkAction() }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper)
                .toggleable(state.auxiliaryVision,enabled=!state.busy,role=Role.Switch){
                    val next=it
                    if(!next)onAuxVisionDisabled?.invoke()
                    action.change(next,state::changeAuxiliaryVision)
                }
                .testTag("auxiliary-vision-switch").padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){
                ToolIcon("eye")
                Column(Modifier.weight(1f)){
                    Text("辅助看图",style=MaterialTheme.typography.titleSmall)
                    Text(if(state.auxiliaryVision)"先用看图模型理解画面，再交给聊天模型" else "直接将图片交给聊天模型",style=MaterialTheme.typography.bodySmall,color=Muted)
                }
                LianxuInkSwitch(state.auxiliaryVision,null,enabled=!state.busy,action=action)
            }
        }
        if (only == null) {
            listOf("聊天与陪伴", "更多能力").forEachIndexed { index, label ->
                ModelSectionHeader(label)
                PurposeGroupCard(
                    state,
                    groups[index],
                    selecting = { selecting = it },
                    onChatPurposeBounds = onChatPurposeBounds,
                    selectedImageGen = if (index == 0 && imageGenAccount != null) imageGenServices.firstOrNull { it.id == selectedImageGenId } else null,
                    showImageGenRow = index == 0 && imageGenAccount != null,
                    onSelectImageGen = { reloadImageGen(); pickingImageGen = true },
                )
            }
        } else {
            PurposeGroupCard(state, groups.first(), selecting = { selecting = it }, onChatPurposeBounds = onChatPurposeBounds)
        }
        if(only==ModelPurpose.AUX_VISION)ToolNotes("聊天模型看不了图时，可以指定辅助视觉模型。","此页即时保存，视频理解也沿用这里的配置。")
    }
    selecting?.let { purpose ->
        val id = state.purposes[purpose].orEmpty()
        val options = purposeOptions(state.configs, purpose, id)
        val dark = Paper.luminance() < 0.5f
        fun choose(next: String) {
            selecting = null
            if (purpose == ModelPurpose.AUX_VISION) {
                val choice = onVisionChoiceStarted?.invoke(next)
                state.selectPurpose(purpose, next) { ok ->
                    if (ok) onVisionChoiceSaved?.invoke(choice, next) else onVisionChoiceFailed?.invoke(choice)
                }
            } else if (purpose == ModelPurpose.EMBEDDING) {
                val oldConfig = state.configs.firstOrNull { it.id == id }
                val newConfig = state.configs.firstOrNull { it.id == next }
                state.selectPurpose(purpose, next) { ok ->
                    if (ok) scope.launch {
                        if (state.shouldPromptVectorModelSwitch(oldConfig, newConfig)) {
                            switchedVectorDialog = true
                        }
                    }
                }
            } else state.selectPurpose(purpose, next)
        }
        ModalBottomSheet(onDismissRequest = { selecting = null }, containerColor = Paper,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).testTag("purpose-sheet")) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(purpose.sheetTitle(), Modifier.weight(1f), color = Ink,
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    val closeInk = Ink
                    SoftIconButton(onClick = { selecting = null }, modifier = Modifier.size(UiSpace.action)
                        .testTag("purpose-sheet-close").semantics { contentDescription = "关闭" }) {
                        Box(Modifier.size(32.dp).background(
                            if (dark) Color(0xFF312B25) else Color(0xFFEFE9DF), CircleShape
                        ), contentAlignment = Alignment.Center) {
                            Canvas(Modifier.size(10.dp)) {
                                val width = 1.8.dp.toPx()
                                drawLine(closeInk, Offset.Zero, Offset(size.width, size.height), width, StrokeCap.Round)
                                drawLine(closeInk, Offset(size.width, 0f), Offset(0f, size.height), width, StrokeCap.Round)
                            }
                        }
                    }
                }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(bottom = 16.dp).selectableGroup()) {
                    val defaultLabel = when (purpose) {
                        ModelPurpose.RESEARCH, ModelPurpose.MEMORY, ModelPurpose.QIZHI -> "默认沿用聊天模型"
                        ModelPurpose.REVIEW -> "默认沿用记忆模型（未配时沿用聊天）"
                        else -> "不选择"
                    }
                    PurposeOption(defaultLabel, id.isEmpty(), "purpose-clear-${purpose.key}", dark) { choose("") }
                    var previousSelected = id.isEmpty()
                    options.visible.forEach { config ->
                        val selected = id == config.id
                        if (!previousSelected && !selected) {
                            HorizontalDivider(Modifier.padding(horizontal = 12.dp), 0.5.dp, Line)
                        }
                        PurposeOption(config.name, selected, "purpose-option-${purpose.key}-${config.id}", dark, config.modelId) {
                            choose(config.id)
                        }
                        previousSelected = selected
                    }
                    if (options.visible.isEmpty()) {
                        Text(if (purpose == ModelPurpose.EMBEDDING) "暂无向量模型，可前往「向量」页添加"
                            else "暂无可用模型，可前往「聊天」页添加",
                            Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    if (pickingImageGen && imageGenAccount != null) {
        val dark = Paper.luminance() < 0.5f
        fun chooseImageGen(nextId: String) {
            pickingImageGen = false
            scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val prevId = runCatching { imageGenAccount.setSelectedService(nextId) }.getOrNull().orEmpty()
                if (nextId.isEmpty()) {
                    imageGenServices.forEach { onCancelImageGenService?.invoke(it.id) }
                    if (prevId.isNotEmpty()) onCancelImageGenService?.invoke(prevId)
                } else if (prevId.isNotEmpty() && prevId != nextId) {
                    onCancelImageGenService?.invoke(prevId)
                }
                val list = imageGenAccount.listServices()
                val selected = imageGenAccount.selectedServiceId()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    imageGenServices = list
                    selectedImageGenId = selected
                }
            }
        }
        ModalBottomSheet(onDismissRequest = { pickingImageGen = false }, containerColor = Paper,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).testTag("purpose-sheet")) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("选择画图模型", Modifier.weight(1f), color = Ink,
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    val closeInk = Ink
                    SoftIconButton(onClick = { pickingImageGen = false }, modifier = Modifier.size(UiSpace.action)
                        .testTag("purpose-sheet-close").semantics { contentDescription = "关闭" }) {
                        Box(Modifier.size(32.dp).background(
                            if (dark) Color(0xFF312B25) else Color(0xFFEFE9DF), CircleShape
                        ), contentAlignment = Alignment.Center) {
                            Canvas(Modifier.size(10.dp)) {
                                val width = 1.8.dp.toPx()
                                drawLine(closeInk, Offset.Zero, Offset(size.width, size.height), width, StrokeCap.Round)
                                drawLine(closeInk, Offset(size.width, 0f), Offset(0f, size.height), width, StrokeCap.Round)
                            }
                        }
                    }
                }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(bottom = 16.dp).selectableGroup()) {
                    PurposeOption("不选择", selectedImageGenId.isEmpty(), "purpose-clear-image_gen", dark) { chooseImageGen("") }
                    var previousSelected = selectedImageGenId.isEmpty()
                    imageGenServices.forEach { svc ->
                        val selected = selectedImageGenId == svc.id
                        if (!previousSelected && !selected) {
                            HorizontalDivider(Modifier.padding(horizontal = 12.dp), 0.5.dp, Line)
                        }
                        PurposeOption(svc.name, selected, "purpose-option-image_gen-${svc.id}", dark, svc.modelId) {
                            chooseImageGen(svc.id)
                        }
                        previousSelected = selected
                    }
                    if (imageGenServices.isEmpty()) {
                        Text("暂无画图服务，可前往「画图」页添加",
                            Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                            color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    if (switchedVectorDialog) {
        AlertDialog(
            onDismissRequest = { switchedVectorDialog = false },
            containerColor = Paper,
            titleContentColor = Ink,
            textContentColor = Muted,
            title = { Text("已切换向量模型") },
            text = { Text("新旧向量模型不互通，已有回忆需要重新建档。") },
            dismissButton = {
                SoftTextButton(
                    onClick = { switchedVectorDialog = false },
                    modifier = Modifier.testTag("vector-switch-later"),
                ) { Text("稍后再说", color = Muted) }
            },
            confirmButton = {
                SoftTextButton(
                    onClick = {
                        switchedVectorDialog = false
                        onOpenVectorBackfill?.invoke()
                    },
                    modifier = Modifier.testTag("vector-switch-goto"),
                ) { Text("去建档", color = GreenText) }
            },
        )
    }
}

@Composable private fun PurposeGroupCard(
    state: ModelConfigState, purposes: List<ModelPurpose>, selecting: (ModelPurpose) -> Unit,
    onChatPurposeBounds: ((Rect) -> Unit)? = null,
    selectedImageGen: ImageGenService? = null,
    showImageGenRow: Boolean = false,
    onSelectImageGen: (() -> Unit)? = null,
) {
    val alertRev by BackgroundModelAlerts.revision.collectAsState()
    val alerts = remember(state.alertStore, alertRev) { BackgroundModelAlerts.forPurposeMap(state.alertStore) }
    val shape = RoundedCornerShape(UiSpace.radius)
    Column(Modifier.fillMaxWidth().clip(shape).background(Paper).border(.5.dp, Line, shape)) {
        purposes.forEachIndexed { index, purpose ->
            if (index > 0) ModelCardDivider(start = 16)
            PurposeRow(state, purpose, alerts[purpose], if (purpose == ModelPurpose.CHAT) onChatPurposeBounds else null) { selecting(purpose) }
        }
        if (showImageGenRow && onSelectImageGen != null) {
            ModelCardDivider(start = 16)
            ImageGenPurposeRow(selectedImageGen, enabled = !state.busy, onOpen = onSelectImageGen)
        }
    }
}

@Composable private fun ImageGenPurposeRow(selected: ImageGenService?, enabled: Boolean, onOpen: () -> Unit) {
    Row(Modifier.fillMaxWidth()
        .clickable(enabled = enabled, role = Role.Button, onClick = onOpen)
        .testTag("purpose-select-image_gen").padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        Box(Modifier.padding(top = 2.dp)) { DirectoryBadge("design") }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("画图", color = Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    Text(selected?.name ?: "未选择", Modifier.weight(1f, fill = false), color = if (selected != null) Ink else Muted,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (selected != null) {
                        Spacer(Modifier.width(6.dp))
                        Spacer(Modifier.size(6.dp).background(ContactTone.Sage.ink, CircleShape).testTag("purpose-dot-image_gen"))
                    }
                }
            }
            Text("聊天时按需生成图片", color = Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (selected != null && selected.modelId.isNotBlank()) {
                Text(selected.modelId, color = Muted, fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable private fun PurposeRow(
    state: ModelConfigState, purpose: ModelPurpose, alert: BackgroundModelAlert?, onBounds: ((Rect) -> Unit)? = null, onOpen: () -> Unit,
) {
    val chosen = state.configs.firstOrNull { it.id == state.purposes[purpose] }
    val inheritedFrom = when (purpose) {
        ModelPurpose.RESEARCH, ModelPurpose.MEMORY, ModelPurpose.QIZHI -> ModelPurpose.CHAT
        ModelPurpose.REVIEW -> reviewPurposeFor(null, state.purposes[ModelPurpose.MEMORY])
        else -> null
    }
    val inherited = if (state.purposes[purpose].isNullOrBlank() && inheritedFrom != null) {
        state.configs.firstOrNull { it.id == state.purposes[inheritedFrom] }
    } else null
    val effective = chosen ?: inherited
    val value = when {
        chosen != null -> chosen.name
        inherited != null -> if (inheritedFrom == ModelPurpose.MEMORY) "↳ 沿用记忆" else "↳ 沿用聊天"
        else -> "未选择"
    }
    val detail = when (purpose) {
        ModelPurpose.CHAT -> "日常对话与主动发消息"
        ModelPurpose.RESEARCH -> "后台搜索与阅读网页"
        ModelPurpose.MEMORY -> "把长对话整理成长期记忆存档"
        ModelPurpose.REVIEW -> "停聊后后台回味心境与默契"
        ModelPurpose.EMBEDDING -> "帮助更准确地翻找旧记忆，不配也能正常用"
        ModelPurpose.QIZHI -> "独立用于栖枝答疑与看图排查"
        ModelPurpose.AUX_VISION -> if (state.auxiliaryVision) "用辅助模型看图，再交聊天模型" else "直接把图片发给聊天模型"
    }
    Row(Modifier.fillMaxWidth()
        .then(if (onBounds == null) Modifier else Modifier.onGloballyPositioned { onBounds(it.boundsInRoot()) })
        .clickable(enabled = !state.busy, role = Role.Button, onClick = onOpen)
        .testTag("purpose-select-${purpose.key}").padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        Box(Modifier.padding(top = 2.dp)) { DirectoryBadge(purpose.badge()) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(purpose.rowTitle(), color = Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    Text(value, Modifier.weight(1f, fill = false), color = if (chosen != null) Ink else Muted,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (alert != null) {
                        Spacer(Modifier.width(6.dp))
                        Text(BackgroundModelAlerts.shortLabel(alert.failure),
                            Modifier.testTag("purpose-alert-${purpose.key}"),
                            color = ContactTone.Plum.ink, style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold, maxLines = 1)
                    } else if (chosen != null) {
                        Spacer(Modifier.width(6.dp))
                        Spacer(Modifier.size(6.dp).background(ContactTone.Sage.ink, CircleShape).testTag("purpose-dot-${purpose.key}"))
                    }
                }
            }
            Text(detail, color = Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (effective != null && effective.modelId.isNotBlank()) {
                Text(effective.modelId, color = Muted, fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private fun ModelPurpose.badge()=when(this){
    ModelPurpose.CHAT->"chat"
    ModelPurpose.MEMORY->"memory"
    ModelPurpose.REVIEW->"review"
    ModelPurpose.RESEARCH->"research"
    ModelPurpose.EMBEDDING->"embedding"
    ModelPurpose.QIZHI->"qizhi"
    ModelPurpose.AUX_VISION->"purposes"
}

internal fun ModelPurpose.rowTitle()=when(this){
    ModelPurpose.RESEARCH->"查资料"
    ModelPurpose.REVIEW->"回顾"
    ModelPurpose.QIZHI->"栖枝"
    ModelPurpose.AUX_VISION->"看图模型"
    ModelPurpose.EMBEDDING->"向量模型"
    else->title.substringBefore("（")
}

private fun ModelPurpose.sheetTitle()=when(this){
    ModelPurpose.AUX_VISION->"选择看图模型"
    else->"选择${rowTitle()}模型"
}

@Composable private fun PurposeOption(
    label: String, selected: Boolean, tag: String, dark: Boolean, modelId: String? = null, click: () -> Unit
) {
    val selectedInk = if (dark) Color(0xFFC2E5CE) else Color(0xFF285139)
    val selectedPaper = if (dark) Color(0xFF223228) else Color(0xFFE9F1EC)
    val radioInk = if (selected) selectedInk else Muted
    val checkInk = if (dark) selectedPaper else Color.White
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(if (selected) selectedPaper else Color.Transparent)
        .selectable(selected, role = Role.RadioButton, onClick = click).testTag(tag)
        .heightIn(min = UiSpace.action).padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, color = if (selected) selectedInk else Ink, style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
            if (modelId != null) Text(modelId, color = Muted, fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall)
        }
        Canvas(Modifier.size(20.dp)) {
            val stroke = 1.5.dp.toPx()
            if (selected) {
                drawCircle(radioInk)
                val corner = Offset(size.width * .44f, size.height * .64f)
                drawLine(checkInk, Offset(size.width * .27f, size.height * .49f), corner, stroke, StrokeCap.Round)
                drawLine(checkInk, corner, Offset(size.width * .73f, size.height * .36f), stroke, StrokeCap.Round)
            } else {
                drawCircle(radioInk, radius = (size.minDimension - stroke) / 2, style = Stroke(stroke))
            }
        }
    }
}
