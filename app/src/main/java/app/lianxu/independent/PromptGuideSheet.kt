package app.lianxu.independent

import android.animation.ValueAnimator
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Offline native vector animation sheet explaining how HEAD / history / TAIL prompts flow. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PromptGuideSheet(onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sage = promptSageColor()
    val accent = GreenText
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val animEnabled = remember { runCatching { ValueAnimator.areAnimatorsEnabled() }.getOrDefault(false) }

    val progress = if (animEnabled) {
        val transition = rememberInfiniteTransition(label = "promptGuideFlow")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 5200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "promptGuideProgress",
        ).value
    } else 0.88f

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Paper,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .testTag("prompt-guide-sheet")
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("提示词图解", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink)
                SoftTextButton(onClick = onDismiss, modifier = Modifier.testTag("prompt-guide-close")) {
                    Text("收起", style = MaterialTheme.typography.labelLarge, color = Muted)
                }
            }

            PromptFlowCanvasDiagram(
                progress = progress,
                accent = accent,
                sage = sage,
                isDark = isDark,
            )

            Column(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GuidePoint("直接聊就行", "默认已经调好，不改也能自然对话。", accent)
                GuidePoint("换题材一键关", "古风或奇幻角色卡，把「微信口吻」关掉或改字即可。", accent)
                GuidePoint("强规矩写尾部", "「尾部补充」离回复最近，适合放短强规则；长设定放角色设定或说话方式。", sage)
            }
        }
    }
}

private fun stageGlow(progress: Float, start: Float, peak: Float, end: Float): Float {
    if (progress <= start) return 0f
    if (progress <= peak) return ((progress - start) / (peak - start)).coerceIn(0f, 1f)
    if (progress <= end) return 1f - 0.35f * ((progress - peak) / (end - peak)).coerceIn(0f, 1f)
    return 0.65f
}

@Composable private fun PromptFlowCanvasDiagram(
    progress: Float,
    accent: Color,
    sage: Color,
    isDark: Boolean,
) {
    val stage1 = stageGlow(progress, 0.00f, 0.14f, 0.30f)
    val stage2 = stageGlow(progress, 0.22f, 0.38f, 0.56f)
    val stage3 = stageGlow(progress, 0.44f, 0.62f, 0.84f)
    val userIn = ((progress - 0.62f) / 0.12f).coerceIn(0f, 1f)
    val reply1In = ((progress - 0.72f) / 0.11f).coerceIn(0f, 1f)
    val reply2In = ((progress - 0.82f) / 0.11f).coerceIn(0f, 1f)
    val railColor = Line
    val dotYFraction = (progress / 0.76f).coerceIn(0f, 1f)

    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Chrome)
            .border(0.5.dp, Line, RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 16.dp),
    ) {
        // Left thin flow rail + gliding warm glow dot
        Canvas(
            Modifier
                .matchParentSize(),
        ) {
            val railX = 8.dp.toPx()
            val topY = 18.dp.toPx()
            val bottomY = (size.height - 20.dp.toPx()).coerceAtLeast(topY + 1f)
            drawLine(
                color = railColor,
                start = Offset(railX, topY),
                end = Offset(railX, bottomY),
                strokeWidth = 1.5.dp.toPx(),
                cap = StrokeCap.Round,
            )
            val y = topY + (bottomY - topY) * dotYFraction
            val dotColor = if (dotYFraction > 0.58f) sage else accent
            drawLine(
                color = dotColor.copy(alpha = 0.55f),
                start = Offset(railX, topY),
                end = Offset(railX, y),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round,
            )
            drawCircle(dotColor.copy(alpha = 0.22f), 11.dp.toPx(), Offset(railX, y))
            drawCircle(dotColor, 4.5.dp.toPx(), Offset(railX, y))
        }

        Column(
            Modifier.fillMaxWidth().padding(start = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Stage 1: 对话前
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Paper.copy(alpha = 0.72f + 0.28f * stage1))
                    .border(
                        if (stage1 > 0.4f) 0.9.dp else 0.5.dp,
                        if (stage1 > 0.4f) accent.copy(alpha = 0.45f) else Line,
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("对话前 · 定好性格与口吻", style = MaterialTheme.typography.labelLarge, color = Ink)
                Text("活人感 · 微信口吻 · 内心独白", style = MaterialTheme.typography.bodySmall, color = Muted)
            }

            // Stage 2: 中间历史与回忆 silhouettes
            Column(
                Modifier.fillMaxWidth().alpha(0.55f + 0.45f * stage2).padding(horizontal = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("中间 · 几十轮历史与回忆", style = MaterialTheme.typography.labelMedium, color = Muted)
                val silhouetteShape = RoundedCornerShape(999.dp)
                val leftBorder = if (isDark) Line else Outline.copy(alpha = 0.28f)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                    Box(Modifier.width(108.dp).height(9.dp).clip(silhouetteShape).background(Paper).border(0.7.dp, leftBorder, silhouetteShape))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Box(Modifier.width(132.dp).height(9.dp).clip(silhouetteShape).background(SentBubble).border(0.7.dp, leftBorder, silhouetteShape))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                    Box(Modifier.width(88.dp).height(9.dp).clip(silhouetteShape).background(Paper).border(0.7.dp, leftBorder, silhouetteShape))
                }
            }

            // Stage 3: 新消息前 (sage green highlight)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(sage.copy(alpha = (if (isDark) 0.14f else 0.08f) + 0.08f * stage3))
                    .border(
                        if (stage3 > 0.4f) 1.2.dp else 0.8.dp,
                        sage.copy(alpha = 0.45f + 0.45f * stage3),
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("新消息前 · 权重最高", style = MaterialTheme.typography.labelLarge, color = sage)
                Text("临门回神 ＋ 尾部补充（紧贴最新一句）", style = MaterialTheme.typography.bodySmall, color = Ink)
            }

            // Stage 4: Live dialogue ending
            Column(Modifier.fillMaxWidth().padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = userIn
                            translationY = (1f - userIn) * 6.dp.toPx()
                        },
                    horizontalArrangement = Arrangement.End,
                ) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp, 14.dp, 4.dp, 14.dp))
                            .background(ChatUserBubble)
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                    ) {
                        Text("今天好累呀", style = MaterialTheme.typography.bodySmall, color = ChatUserText)
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = reply1In
                            translationY = (1f - reply1In) * 6.dp.toPx()
                        },
                    horizontalArrangement = Arrangement.Start,
                ) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                            .background(Paper)
                            .border(0.5.dp, Line, RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                    ) {
                        Text("怎么啦，又加班了？", style = MaterialTheme.typography.bodySmall, color = Ink)
                    }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .graphicsLayer {
                            alpha = reply2In
                            translationY = (1f - reply2In) * 6.dp.toPx()
                        },
                    horizontalArrangement = Arrangement.Start,
                ) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                            .background(Paper)
                            .border(0.5.dp, Line, RoundedCornerShape(14.dp, 14.dp, 14.dp, 4.dp))
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                    ) {
                        Text("快跟我说说", style = MaterialTheme.typography.bodySmall, color = Ink)
                    }
                }
            }
        }
    }
}

@Composable private fun GuidePoint(title: String, body: String, dotColor: Color) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.padding(top = 7.dp).size(6.dp).clip(CircleShape).background(dotColor))
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium), color = Ink)
            Text(body, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
    }
}
