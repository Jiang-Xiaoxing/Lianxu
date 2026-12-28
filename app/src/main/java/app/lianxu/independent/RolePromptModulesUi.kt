package app.lianxu.independent

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal const val PROMPT_MODULE_LIMIT = 4000

private val SageLight = Color(0xFF4B7158)
private val SageDark = Color(0xFF85B696)

@Composable internal fun promptSageColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) SageDark else SageLight

internal enum class PromptModuleId(
    val title: String,
    val rowTag: String,
    val switchTag: String,
    val hasDefault: Boolean,
    val limit: Int = PROMPT_MODULE_LIMIT,
) {
    LIVING("活人感", "prompt-mod-living", "prompt-sw-living", true),
    WECHAT("微信口吻", "prompt-mod-wechat", "prompt-sw-wechat", true),
    THINKING("内心独白", "prompt-mod-thinking", "prompt-sw-thinking", true, limit = 8000),
    TAIL_ANCHOR("临门回神", "prompt-mod-tail-anchor", "prompt-sw-tail-anchor", true),
    CUSTOM_TAIL("尾部补充", "prompt-mod-custom-tail", "", false),
    LEGACY_EXTRA("旧版附加提示", "prompt-mod-legacy-extra", "", false, limit = 8000),
}

internal data class RolePromptModuleState(
    val livingEnabled: Boolean,
    val livingOverride: String?,
    val wechatEnabled: Boolean,
    val wechatOverride: String?,
    val thinkingEnabled: Boolean,
    val thinkingPrompt: String,
    val thinkingCleared: Boolean,
    val tailAnchorEnabled: Boolean,
    val tailAnchorOverride: String?,
    val customTail: String,
    val extra: String,
)

internal data class RolePromptModuleCallbacks(
    val onToggleLiving: (Boolean) -> Unit,
    val onToggleWechat: (Boolean) -> Unit,
    val onToggleThinking: (Boolean) -> Unit,
    val onToggleTailAnchor: (Boolean) -> Unit,
    val onApplyEditor: (PromptModuleId, String) -> Unit,
    val onResetAll: () -> Unit,
)

@Composable internal fun RolePromptModulesPage(
    state: RolePromptModuleState,
    callbacks: RolePromptModuleCallbacks,
) {
    val sage = promptSageColor()
    val headAccent = GreenText
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val cardShape = RoundedCornerShape(20.dp)
    var editing by remember { mutableStateOf<PromptModuleId?>(null) }
    var showGuide by remember { mutableStateOf(false) }

    val livingChanged = state.livingOverride != null &&
        state.livingOverride.trim() != CompanionPrompt.DEFAULT_LIVING_BODY.trim()
    val wechatChanged = state.wechatOverride != null &&
        state.wechatOverride.trim() != CompanionPrompt.DEFAULT_WECHAT_BODY.trim()
    val thinkingChanged = state.thinkingPrompt.isNotBlank() || state.thinkingCleared
    val tailAnchorChanged = state.tailAnchorOverride != null &&
        state.tailAnchorOverride.trim() != CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY.trim()

    Column(
        Modifier
            .fillMaxSize()
            .testTag("role-page-3")
            .verticalScroll(rememberScrollState())
            .padding(horizontal = UiSpace.page, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Section 1 header: 对话前 + 图解说明 ›
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "对话前",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = Ink,
            )
            Box(
                Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .clickable { showGuide = true }
                    .testTag("role-prompt-guide-open")
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "图解说明 ›",
                    style = MaterialTheme.typography.labelMedium,
                    color = Ink,
                )
            }
        }

        // Card 1: HEAD modules
        Column(
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(Paper, cardShape)
                .border(0.5.dp, Line, cardShape),
        ) {
            PromptToggleRow(
                title = "活人感",
                subtitle = "有自己的偏爱、脾气与情绪分寸",
                dotColor = headAccent,
                checked = state.livingEnabled,
                changed = livingChanged,
                rowTag = PromptModuleId.LIVING.rowTag,
                switchTag = PromptModuleId.LIVING.switchTag,
                onToggle = callbacks.onToggleLiving,
                onClick = { editing = PromptModuleId.LIVING },
            )
            PromptModuleDivider()
            PromptToggleRow(
                title = "微信口吻",
                subtitle = "短气泡、口语接茬，不学舌复读",
                dotColor = headAccent,
                checked = state.wechatEnabled,
                changed = wechatChanged,
                rowTag = PromptModuleId.WECHAT.rowTag,
                switchTag = PromptModuleId.WECHAT.switchTag,
                onToggle = callbacks.onToggleWechat,
                onClick = { editing = PromptModuleId.WECHAT },
            )
            PromptModuleDivider()
            PromptToggleRow(
                title = "内心独白",
                subtitle = "开口前第一人称自然心声",
                dotColor = headAccent,
                checked = state.thinkingEnabled,
                changed = thinkingChanged,
                chip = "开思考生效",
                rowTag = PromptModuleId.THINKING.rowTag,
                switchTag = PromptModuleId.THINKING.switchTag,
                onToggle = callbacks.onToggleThinking,
                onClick = { editing = PromptModuleId.THINKING },
            )
        }

        // Visual bridge explaining prompt order
        PromptMiddleBridge()

        // Section 2 header: 新消息前
        Text(
            "新消息前",
            Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.titleSmall,
            color = sage,
        )

        // Card 2: TAIL modules (sage green frame)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(Paper, cardShape)
                .border(0.8.dp, sage.copy(alpha = if (isDark) 0.55f else 0.45f), cardShape),
        ) {
            PromptToggleRow(
                title = "临门回神",
                subtitle = "聊久不跑偏，拉回当下状态",
                dotColor = sage,
                checked = state.tailAnchorEnabled,
                changed = tailAnchorChanged,
                switchAccent = sage,
                rowTag = PromptModuleId.TAIL_ANCHOR.rowTag,
                switchTag = PromptModuleId.TAIL_ANCHOR.switchTag,
                onToggle = callbacks.onToggleTailAnchor,
                onClick = { editing = PromptModuleId.TAIL_ANCHOR },
            )
            PromptModuleDivider()
            PromptEntryRow(
                title = "尾部补充",
                subtitle = "贴在最新一句前生效",
                dotColor = sage,
                trailingText = if (state.customTail.isBlank()) "去填写 ›" else "已填 ${state.customTail.trim().length} 字 ›",
                trailingColor = if (state.customTail.isBlank()) Muted else sage,
                rowTag = PromptModuleId.CUSTOM_TAIL.rowTag,
                onClick = { editing = PromptModuleId.CUSTOM_TAIL },
            )
        }

        // Quiet preservation entry only for legacy roles that already carry non-empty `extra`.
        if (state.extra.isNotBlank()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(Paper, cardShape)
                    .border(0.5.dp, Line, cardShape),
            ) {
                PromptEntryRow(
                    title = "旧版附加提示",
                    subtitle = "保存时保留原约定内容",
                    dotColor = Muted,
                    trailingText = "已填 ${state.extra.trim().length} 字 ›",
                    trailingColor = Muted,
                    rowTag = PromptModuleId.LEGACY_EXTRA.rowTag,
                    onClick = { editing = PromptModuleId.LEGACY_EXTRA },
                )
            }
        }

        Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp), contentAlignment = Alignment.Center) {
            SoftTextButton(
                onClick = callbacks.onResetAll,
                modifier = Modifier.testTag("prompt-reset-all"),
            ) {
                Text("恢复全部默认", style = MaterialTheme.typography.labelLarge, color = Muted)
            }
        }
    }

    editing?.let { moduleId ->
        val currentText = when (moduleId) {
            PromptModuleId.LIVING -> state.livingOverride ?: CompanionPrompt.DEFAULT_LIVING_BODY
            PromptModuleId.WECHAT -> state.wechatOverride ?: CompanionPrompt.DEFAULT_WECHAT_BODY
            PromptModuleId.THINKING -> when {
                state.thinkingPrompt.isNotBlank() -> state.thinkingPrompt
                state.thinkingCleared -> ""
                else -> CompanionPrompt.DEFAULT_THINKING_BODY
            }
            PromptModuleId.TAIL_ANCHOR -> state.tailAnchorOverride ?: CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY
            PromptModuleId.CUSTOM_TAIL -> state.customTail
            PromptModuleId.LEGACY_EXTRA -> state.extra
        }
        val defaultText = when (moduleId) {
            PromptModuleId.LIVING -> CompanionPrompt.DEFAULT_LIVING_BODY
            PromptModuleId.WECHAT -> CompanionPrompt.DEFAULT_WECHAT_BODY
            PromptModuleId.THINKING -> CompanionPrompt.DEFAULT_THINKING_BODY
            PromptModuleId.TAIL_ANCHOR -> CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY
            PromptModuleId.CUSTOM_TAIL, PromptModuleId.LEGACY_EXTRA -> null
        }
        PromptModuleEditorSheet(
            moduleId = moduleId,
            initialText = currentText,
            defaultText = defaultText,
            onDismiss = { editing = null },
            onConfirm = { text ->
                callbacks.onApplyEditor(moduleId, text)
                editing = null
            },
        )
    }

    if (showGuide) {
        PromptGuideSheet(onDismiss = { showGuide = false })
    }
}

@Composable private fun PromptModuleDivider() {
    HorizontalDivider(
        Modifier.padding(start = 34.dp, end = 16.dp),
        thickness = 0.5.dp,
        color = Line,
    )
}

@Composable private fun PromptMiddleBridge() {
    val lineColor = Line
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        DashedBridgeSegment(Modifier.weight(1f), lineColor)
        Text(
            "世界书 · 记忆 · 历史聊天",
            style = MaterialTheme.typography.labelMedium,
            color = Muted,
        )
        DashedBridgeSegment(Modifier.weight(1f), lineColor)
    }
}

@Composable private fun DashedBridgeSegment(modifier: Modifier, color: Color) {
    Canvas(modifier.height(2.dp)) {
        drawLine(
            color = color,
            start = Offset(0f, size.height / 2f),
            end = Offset(size.width, size.height / 2f),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx()), 0f),
        )
    }
}

@Composable private fun PromptToggleRow(
    title: String,
    subtitle: String,
    dotColor: Color,
    checked: Boolean,
    changed: Boolean,
    chip: String? = null,
    switchAccent: Color = MaterialTheme.colorScheme.primary,
    rowTag: String,
    switchTag: String,
    onToggle: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val dim = if (checked) 1f else 0.42f
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag(rowTag)
            .padding(start = 16.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .alpha(dim)
                .clip(CircleShape)
                .background(dotColor),
        )
        Column(Modifier.weight(1f).alpha(dim), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = Ink)
                if (chip != null) PromptTinyPill(chip, MaterialTheme.colorScheme.surfaceContainer, Muted)
                if (changed) PromptTinyPill("已改", Accent, Ink)
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        LianxuInkSwitch(
            checked = checked,
            onCheckedChange = onToggle,
            accentColor = switchAccent,
            modifier = Modifier.testTag(switchTag),
        )
    }
}

@Composable private fun PromptEntryRow(
    title: String,
    subtitle: String,
    dotColor: Color,
    trailingText: String,
    trailingColor: Color,
    rowTag: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag(rowTag)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = Ink)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Text(trailingText, style = MaterialTheme.typography.labelLarge, color = trailingColor)
    }
}

@Composable private fun PromptTinyPill(text: String, bg: Color, fg: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = fg)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PromptModuleEditorSheet(
    moduleId: PromptModuleId,
    initialText: String,
    defaultText: String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by remember(moduleId) { mutableStateOf(initialText) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val style = MaterialTheme.typography.bodyMedium.copy(color = Ink)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Paper,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .testTag("prompt-editor-sheet")
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    moduleId.title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    color = Ink,
                )
                SoftTextButton(
                    onClick = { draft = "" },
                    modifier = Modifier.testTag("prompt-editor-clear"),
                ) {
                    Text("清空", style = MaterialTheme.typography.labelLarge, color = Muted)
                }
                if (defaultText != null) {
                    SoftTextButton(
                        onClick = { draft = defaultText },
                        modifier = Modifier.testTag("prompt-editor-reset"),
                    ) {
                        Text("恢复默认", style = MaterialTheme.typography.labelLarge, color = Muted)
                    }
                }
                SoftTextButton(
                    onClick = { onConfirm(draft) },
                    modifier = Modifier.testTag("prompt-editor-done"),
                ) {
                    Text("完成", style = MaterialTheme.typography.labelLarge, color = GreenText)
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 340.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Chrome)
                    .border(0.5.dp, Line, RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = { next -> if (next.length <= moduleId.limit || next.length < draft.length) draft = next },
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .testTag("prompt-editor-input")
                        .semantics { contentDescription = moduleId.title },
                    minLines = 7,
                    textStyle = style,
                    cursorBrush = SolidColor(GreenText),
                )
            }
            Text(
                "${draft.length} / ${moduleId.limit}",
                Modifier.align(Alignment.End),
                style = MaterialTheme.typography.labelSmall,
                color = Muted,
            )
        }
    }
}
