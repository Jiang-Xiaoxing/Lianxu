package app.lianxu.independent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val DEMO_THOUGHT = "窗外风一下子大起来了，乌云压得很低，看样子待会儿这场雨会下挺急。记得他早上出门只穿了件薄外套，包里好像也没带折叠伞，要是淋湿着凉就不好了。先轻声提醒一下记得带伞，别念叨太长显得啰嗦，语气暖一点就好。"
private const val DEMO_REPLY = "刚看窗外飘雨了，出门记得带把伞呀。"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThinkingDisplaySheet(
    current: ThinkingDisplay,
    dismiss: () -> Unit,
    save: suspend (ThinkingDisplay) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(current) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    ModalBottomSheet(
        onDismissRequest = dismiss,
        containerColor = Paper,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("thinking-display-sheet"),
    ) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(start = 22.dp, end = 22.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("思考显示", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = Ink)
                Spacer(Modifier.weight(1f))
                SoftIconButton(onClick = dismiss, modifier = Modifier.semantics { contentDescription = "关闭" }) {
                    Box(Modifier.size(30.dp).background(Chrome, CircleShape), contentAlignment = Alignment.Center) {
                        Text("×", color = Muted, fontSize = 20.sp)
                    }
                }
            }
            ThinkingDemoCard(selected)
            ThinkingModeTrack(selected) { next ->
                if (next != selected) {
                    selected = next
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
            }
            Text(
                selected.explanation + "只改变本机显示，不影响模型是否思考。",
                style = MaterialTheme.typography.bodySmall, color = Muted,
            )
            if (failure) Text("保存失败，请重试", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            SoftButton(
                shape = RoundedCornerShape(14.dp),
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("thinking-save"),
                onClick = {
                    saving = true
                    failure = false
                    scope.launch {
                        try {
                            save(selected)
                        } catch (_: android.database.SQLException) {
                            failure = true
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text("保存") }
        }
    }
}

@Composable
private fun ThinkingModeTrack(selected: ThinkingDisplay, onSelect: (ThinkingDisplay) -> Unit) {
    val options = ThinkingDisplay.entries
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val reduced = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f ||
        !android.animation.ValueAnimator.areAnimatorsEnabled()
    BoxWithConstraints(Modifier.fillMaxWidth().background(Chrome, CircleShape).padding(4.dp)) {
        val cell = maxWidth / options.size
        val target = cell * selected.ordinal
        val x = if (reduced) target else androidx.compose.animation.core.animateDpAsState(target, tween(180), label = "思考显示档位").value
        Box(Modifier.matchParentSize()) {
            Box(
                Modifier.offset(x = x).width(cell).fillMaxHeight()
                    .background(if (dark) Color(0xFF4A4037) else Paper, CircleShape),
            )
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            options.forEach { option ->
                Box(
                    Modifier.weight(1f).heightIn(min = 46.dp).clip(CircleShape)
                        .selectable(selected = selected == option, role = Role.RadioButton, onClick = { onSelect(option) })
                        .testTag("thinking-mode-${option.key}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(option.label, color = if (selected == option) Ink else Muted, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun ThinkingDemoCard(mode: ThinkingDisplay) {
    val scope = rememberCoroutineScope()
    val reduced = scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f ||
        !android.animation.ValueAnimator.areAnimatorsEnabled()
    var phase by remember { mutableIntStateOf(0) }
    LaunchedEffect(mode, reduced) {
        phase = 0
        if (reduced || mode == ThinkingDisplay.HIDDEN) return@LaunchedEffect
        while (true) {
            delay(if (mode == ThinkingDisplay.EXPAND) 2800 else 1700)
            phase = 1
            delay(2200)
            phase = 0
        }
    }
    val showThoughtBody = mode == ThinkingDisplay.EXPAND && (reduced || phase == 0)
    val showReply = mode == ThinkingDisplay.HIDDEN || reduced || phase == 1
    val pulse = if (!reduced && mode == ThinkingDisplay.COLLAPSED) {
        rememberInfiniteTransition(label = "思考显示呼吸").animateFloat(
            0.48f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "思考呼吸",
        ).value
    } else 1f
    Column(
        Modifier.fillMaxWidth().height(232.dp).clip(RoundedCornerShape(22.dp)).background(Chrome)
            .padding(horizontal = 16.dp, vertical = 14.dp).testTag("thinking-demo-card"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DemoAvatar()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (mode != ThinkingDisplay.HIDDEN) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "思考内容", Modifier.testTag("thinking-demo-collapsed").alpha(pulse),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp), color = Muted,
                        )
                        Box(Modifier.alpha(pulse).testTag("thinking-demo-chevron")) { ThinkingChevron(expanded = showThoughtBody, color = Muted) }
                    }
                }
                AnimatedVisibility(
                    visible = showThoughtBody,
                    enter = fadeIn(tween(180)) + expandVertically(tween(180)),
                    exit = fadeOut(tween(140)) + shrinkVertically(tween(140)),
                ) {
                    Text(
                        DEMO_THOUGHT, Modifier.testTag("thinking-demo-thought"),
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp), color = Muted,
                    )
                }
                AnimatedVisibility(visible = showReply, enter = fadeIn(tween(180)), exit = fadeOut(tween(120))) {
                    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Spacer(Modifier.width(2.dp))
                        Box(
                            Modifier.clip(RoundedCornerShape(topStart = 5.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                                .background(Paper).padding(horizontal = 12.dp, vertical = 9.dp)
                                .testTag("thinking-demo-reply"),
                        ) {
                            Text(DEMO_REPLY, style = MaterialTheme.typography.bodyMedium, color = Ink)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DemoAvatar() {
    val color = Muted
    Box(
        Modifier.size(30.dp).clip(CircleShape).background(Paper)
            .border(0.6.dp, Line.copy(alpha = 0.65f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            val stroke = 1.6.dp.toPx()
            drawArc(
                color, startAngle = 200f, sweepAngle = 140f, useCenter = false,
                topLeft = Offset(size.width * 0.10f, size.height * 0.12f),
                size = androidx.compose.ui.geometry.Size(size.width * 0.80f, size.height * 0.72f),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
            drawLine(color, Offset(size.width * 0.50f, size.height * 0.46f), Offset(size.width * 0.50f, size.height * 0.82f), stroke, StrokeCap.Round)
            drawArc(
                color, startAngle = 0f, sweepAngle = 180f, useCenter = false,
                topLeft = Offset(size.width * 0.50f, size.height * 0.68f),
                size = androidx.compose.ui.geometry.Size(size.width * 0.22f, size.height * 0.24f),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
    }
}
