package app.lianxu.independent

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class MemoryDockTheme { LIGHT, DARK, COSMIC }

/** 色调 B：珍珠母贝香槟棱彩（雾蓝 → 浅丁香紫 → 干枯玫瑰 → 淡香槟金 → 闭环雾蓝）。 */
private val PearlPrismLight = listOf(
    Color(0xFF6B8BC4),
    Color(0xFF9E82BE),
    Color(0xFFCB8DA2),
    Color(0xFFC5A36E),
    Color(0xFF6B8BC4),
)

private val PearlPrismDark = listOf(
    Color(0xFF9BBBF2),
    Color(0xFFC8B0E8),
    Color(0xFFEAB2C4),
    Color(0xFFE8CCA0),
    Color(0xFF9BBBF2),
)

/**
 * 记忆详情页统一单层悬浮岛（普通页浅/深色与星图深空页共用）：
 * - 零内嵌套娃胶囊，整条底岛只有唯一一层圆角容器；
 * - 「核心」采用色调 B 珍珠母贝慢流光（四芒星与文字同步流动，未点亮为默认灰，文字始终为「核心」）；
 * - 「锁定」采用真实机械挂锁 U 形锁环旋转压下 + 锁体轻震落扣与锁眼显现动画；
 * - 「来源」按是否存在原话证据或旧版分类自动显隐，纯手写记忆收成对称 2 按钮。
 */
@Composable
internal fun MemoryDetailFloatingDock(
    core: Boolean,
    locked: Boolean,
    showSource: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    lockEnabled: Boolean = enabled,
    theme: MemoryDockTheme,
    coreTag: String = "memory-detail-core-chip",
    onToggleCore: () -> Unit,
    onToggleLock: () -> Unit,
    onOpenSource: () -> Unit,
) {
    val reduced = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) == 0f
    val islandBg = when (theme) {
        MemoryDockTheme.LIGHT -> Color(0xFAFFFFFF)
        MemoryDockTheme.DARK -> Color(0xF727231F)
        MemoryDockTheme.COSMIC -> Color(0xEA0E152A)
    }
    val islandBorder = when (theme) {
        MemoryDockTheme.LIGHT -> Color(0x1A6B5847)
        MemoryDockTheme.DARK -> Color(0x18FFFFFF)
        MemoryDockTheme.COSMIC -> Color(0x2E9ADBF6)
    }
    val dividerColor = when (theme) {
        MemoryDockTheme.LIGHT -> Color(0x1F6B5847)
        MemoryDockTheme.DARK -> Color(0x1AECE4DE)
        MemoryDockTheme.COSMIC -> Color(0x249ADBF6)
    }
    val idleInk = when (theme) {
        MemoryDockTheme.LIGHT -> Color(0xFF9A9086)
        MemoryDockTheme.DARK -> Color(0xFF867B71)
        MemoryDockTheme.COSMIC -> Color(0xFF768AA9)
    }
    val lockActiveInk = when (theme) {
        MemoryDockTheme.LIGHT -> Color(0xFF241F1B)
        MemoryDockTheme.DARK -> Color(0xFFF2E9E0)
        MemoryDockTheme.COSMIC -> Color(0xFF9ADBF6)
    }
    val keyholeColor = when (theme) {
        MemoryDockTheme.LIGHT -> Color.White
        MemoryDockTheme.DARK -> Color(0xFF27231F)
        MemoryDockTheme.COSMIC -> Color(0xFF0E152A)
    }
    val prismColors = if (theme == MemoryDockTheme.LIGHT) PearlPrismLight else PearlPrismDark
    val shadowSpot = when (theme) {
        MemoryDockTheme.LIGHT -> Color(0x24241D16)
        MemoryDockTheme.DARK -> Color(0x88000000)
        MemoryDockTheme.COSMIC -> Color(0x99000000)
    }
    val shape = RoundedCornerShape(50)
    Box(
        modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .shadow(10.dp, shape, ambientColor = shadowSpot, spotColor = shadowSpot)
                .clip(shape)
                .background(islandBg, shape)
                .border(0.8.dp, islandBorder, shape)
                .height(46.dp)
                .padding(horizontal = 6.dp)
                .testTag("memory-detail-dock"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PearlPrismCoreDockItem(
                core = core,
                enabled = enabled,
                reduced = reduced,
                idleInk = idleInk,
                prismColors = prismColors,
                tag = coreTag,
                onClick = onToggleCore,
            )
            DockDivider(dividerColor)
            MechanicalLockDockItem(
                locked = locked,
                enabled = lockEnabled,
                reduced = reduced,
                idleInk = idleInk,
                activeInk = lockActiveInk,
                keyholeColor = keyholeColor,
                onClick = onToggleLock,
            )
            if (showSource) {
                DockDivider(dividerColor)
                SourceSnapshotDockItem(
                    idleInk = idleInk,
                    onClick = onOpenSource,
                )
            }
        }
    }
}

@Composable
private fun DockDivider(color: Color) {
    Box(Modifier.width(1.dp).height(15.dp).background(color))
}

@Composable
private fun PearlPrismCoreDockItem(
    core: Boolean,
    enabled: Boolean,
    reduced: Boolean,
    idleInk: Color,
    prismColors: List<Color>,
    tag: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        if (pressed && enabled && !reduced) 0.94f else 1f,
        if (reduced) snap() else tween(140, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
        label = "核心轻按",
    )
    val popScale = remember { Animatable(1f) }
    var initialized by remember { mutableStateOf(false) }
    LaunchedEffect(core) {
        if (!initialized) {
            initialized = true
            return@LaunchedEffect
        }
        if (core && !reduced) {
            popScale.snapTo(0.86f)
            popScale.animateTo(1.14f, tween(160, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)))
            popScale.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 520f))
        } else {
            popScale.snapTo(1f)
        }
    }
    val phase = if (core && !reduced) {
        val transition = rememberInfiniteTransition(label = "珍珠棱彩流光")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 5800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "棱彩相位",
        ).value
    } else 0.12f

    val density = LocalDensity.current
    val textSpanPx = with(density) { 64.dp.toPx() }
    val textShiftPx = phase * textSpanPx
    val textBrush = remember(prismColors, textShiftPx, textSpanPx) {
        Brush.linearGradient(
            colors = prismColors,
            start = Offset(textShiftPx, textShiftPx * 0.24f),
            end = Offset(textShiftPx + textSpanPx, textShiftPx * 0.24f + textSpanPx * 0.24f),
            tileMode = TileMode.Repeated,
        )
    }
    val itemAlpha = if (enabled) 1f else 0.45f
    Row(
        Modifier
            .fillMaxHeight()
            .scale(pressScale)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                contentDescription = if (core) "已为核心，点按改为普通记忆" else "设为核心记忆"
                stateDescription = if (core) "已为核心" else "普通记忆"
            }
            .testTag(tag)
            .padding(horizontal = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.size(18.dp).scale(popScale.value)) {
            val sx = size.width / 24f
            val sy = size.height / 24f
            val star = Path().apply {
                if (core) {
                    moveTo(12f * sx, 2.2f * sy)
                    cubicTo(13.0f * sx, 7.7f * sy, 16.3f * sx, 11.0f * sy, 21.8f * sx, 12f * sy)
                    cubicTo(16.3f * sx, 13.0f * sy, 13.0f * sx, 16.3f * sy, 12f * sx, 21.8f * sy)
                    cubicTo(11.0f * sx, 16.3f * sy, 7.7f * sx, 13.0f * sy, 2.2f * sx, 12f * sy)
                    cubicTo(7.7f * sx, 11.0f * sy, 11.0f * sx, 7.7f * sy, 12f * sx, 2.2f * sy)
                } else {
                    moveTo(12f * sx, 2.8f * sy)
                    cubicTo(12.9f * sx, 7.8f * sy, 16.2f * sx, 11.1f * sy, 21.2f * sx, 12f * sy)
                    cubicTo(16.2f * sx, 12.9f * sy, 12.9f * sx, 16.2f * sy, 12f * sx, 21.2f * sy)
                    cubicTo(11.1f * sx, 16.2f * sy, 7.8f * sx, 12.9f * sy, 2.8f * sx, 12f * sy)
                    cubicTo(7.8f * sx, 11.1f * sy, 11.1f * sx, 7.8f * sy, 12f * sx, 2.8f * sy)
                }
                close()
            }
            if (core) {
                val starSpan = size.width * 1.65f
                val starShift = phase * starSpan
                val starBrush = Brush.linearGradient(
                    colors = prismColors,
                    start = Offset(starShift, starShift * 0.26f),
                    end = Offset(starShift + starSpan, starShift * 0.26f + starSpan * 0.26f),
                    tileMode = TileMode.Repeated,
                )
                drawPath(star, brush = starBrush, alpha = itemAlpha)
            } else {
                drawPath(
                    star,
                    color = idleInk.copy(alpha = itemAlpha),
                    style = Stroke(width = 1.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
        val baseStyle = MaterialTheme.typography.labelLarge.copy(
            fontSize = 13.5.sp,
            fontWeight = if (core) FontWeight.SemiBold else FontWeight.Medium,
        )
        if (core) {
            Text(
                "核心",
                style = baseStyle.merge(TextStyle(brush = textBrush)),
                maxLines = 1,
                softWrap = false,
            )
        } else {
            Text(
                "核心",
                color = idleInk.copy(alpha = itemAlpha),
                style = baseStyle,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun MechanicalLockDockItem(
    locked: Boolean,
    enabled: Boolean,
    reduced: Boolean,
    idleInk: Color,
    activeInk: Color,
    keyholeColor: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        if (pressed && enabled && !reduced) 0.94f else 1f,
        if (reduced) snap() else tween(140, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
        label = "锁定轻按",
    )
    // 0f = open (lifted + tilted), 1f = locked (snapped down straight).
    val lockProgress by animateFloatAsState(
        targetValue = if (locked) 1f else 0f,
        animationSpec = when {
            reduced -> snap()
            locked -> spring(dampingRatio = 0.56f, stiffness = 460f)
            else -> tween(210, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f))
        },
        label = "挂锁落扣",
    )
    val fillAlpha by animateFloatAsState(
        targetValue = if (locked) 1f else 0f,
        animationSpec = if (reduced) snap() else tween(180, easing = FastOutSlowInEasing),
        label = "锁体填实",
    )
    val ink by animateColorAsState(
        targetValue = if (locked) activeInk else idleInk,
        animationSpec = if (reduced) snap() else tween(180),
        label = "锁定色",
    )
    val bodyRecoil = remember { Animatable(0f) }
    var initialized by remember { mutableStateOf(false) }
    LaunchedEffect(locked) {
        if (!initialized) {
            initialized = true
            return@LaunchedEffect
        }
        if (locked && !reduced) {
            bodyRecoil.snapTo(0f)
            bodyRecoil.animateTo(1f, tween(95, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)))
            bodyRecoil.animateTo(0f, spring(dampingRatio = 0.52f, stiffness = 560f))
        } else {
            bodyRecoil.snapTo(0f)
        }
    }
    val itemAlpha = if (enabled) 1f else 0.45f
    Row(
        Modifier
            .fillMaxHeight()
            .scale(pressScale)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics {
                contentDescription = if (locked) "已锁定，点按解锁" else "锁定这条记忆"
                stateDescription = if (locked) "已锁定" else "未锁定"
            }
            .testTag("memory-lock-toggle")
            .padding(horizontal = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.size(17.5.dp)) {
            val sx = size.width / 24f
            val sy = size.height / 24f
            val pen = 1.85f * sx
            val drawInk = ink.copy(alpha = itemAlpha)
            val openFactor = (1f - lockProgress).coerceIn(-0.18f, 1.15f)
            // Shackle U-bar: lifted & rotated open around right leg (15.5, 10.8), clicks straight down when locked.
            val shacklePath = Path().apply {
                moveTo(8.2f * sx, 11.0f * sy)
                lineTo(8.2f * sx, 7.6f * sy)
                cubicTo(8.2f * sx, 5.2f * sy, 15.8f * sx, 5.2f * sy, 15.8f * sx, 7.6f * sy)
                lineTo(15.8f * sx, 11.0f * sy)
            }
            translate(top = -2.4f * sy * openFactor) {
                rotate(degrees = 26f * openFactor, pivot = Offset(15.5f * sx, 10.8f * sy)) {
                    drawPath(shacklePath, color = drawInk, style = Stroke(pen, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
            // Lock body with subtle tactile downward recoil when locking.
            val recoilY = 1.6f * sy * bodyRecoil.value
            val recoilScaleY = 1f - 0.08f * bodyRecoil.value
            translate(top = recoilY) {
                scale(scaleX = 1f, scaleY = recoilScaleY, pivot = Offset(12f * sx, 16f * sy)) {
                    val topLeft = Offset(4.8f * sx, 10.8f * sy)
                    val bodySize = Size(14.4f * sx, 10.2f * sy)
                    val corner = CornerRadius(2.8f * sx, 2.8f * sy)
                    if (fillAlpha > 0.01f) {
                        drawRoundRect(
                            color = drawInk.copy(alpha = fillAlpha * itemAlpha),
                            topLeft = topLeft,
                            size = bodySize,
                            cornerRadius = corner,
                        )
                    }
                    drawRoundRect(
                        color = drawInk,
                        topLeft = topLeft,
                        size = bodySize,
                        cornerRadius = corner,
                        style = Stroke(pen),
                    )
                    if (fillAlpha > 0.2f) {
                        val holeScale = ((fillAlpha - 0.2f) / 0.8f).coerceIn(0f, 1f)
                        drawCircle(
                            color = keyholeColor.copy(alpha = holeScale),
                            radius = 1.45f * sx * (0.55f + 0.45f * holeScale),
                            center = Offset(12f * sx, 15.7f * sy),
                        )
                    }
                }
            }
        }
        Text(
            "锁定",
            color = ink.copy(alpha = itemAlpha),
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 13.5.sp,
                fontWeight = if (locked) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SourceSnapshotDockItem(
    idleInk: Color,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val reduced = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) == 0f
    val pressScale by animateFloatAsState(
        if (pressed && !reduced) 0.94f else 1f,
        if (reduced) snap() else tween(140, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
        label = "来源轻按",
    )
    Row(
        Modifier
            .fillMaxHeight()
            .scale(pressScale)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .semantics { contentDescription = "查看来源快照" }
            .testTag("memory-source-snapshot")
            .padding(horizontal = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.size(16.dp)) {
            val sx = size.width / 24f
            val sy = size.height / 24f
            val pen = 1.85f * sx
            val bubble = Path().apply {
                moveTo(21f * sx, 15f * sy)
                cubicTo(21f * sx, 16.1f * sy, 20.1f * sx, 17f * sy, 19f * sx, 17f * sy)
                lineTo(8f * sx, 17f * sy)
                lineTo(4f * sx, 21f * sy)
                lineTo(4f * sx, 5f * sy)
                cubicTo(4f * sx, 3.9f * sy, 4.9f * sx, 3f * sy, 6f * sx, 3f * sy)
                lineTo(19f * sx, 3f * sy)
                cubicTo(20.1f * sx, 3f * sy, 21f * sx, 3.9f * sy, 21f * sx, 5f * sy)
                close()
            }
            drawPath(bubble, color = idleInk, style = Stroke(pen, cap = StrokeCap.Round, join = StrokeJoin.Round))
            drawLine(idleInk, Offset(8f * sx, 9f * sy), Offset(16f * sx, 9f * sy), pen, StrokeCap.Round)
            drawLine(idleInk, Offset(8f * sx, 13f * sy), Offset(13f * sx, 13f * sy), pen, StrokeCap.Round)
        }
        Text(
            "来源",
            color = idleInk,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 极细 2dp 清晰度光丝：取代整块「记得多清楚」大白表单卡。 */
@Composable
internal fun MemoryDetailClarityLine(
    label: String,
    clarityValue: Double,
    modifier: Modifier = Modifier,
) {
    val fraction = (clarityValue / 100.0).toFloat().coerceIn(0.06f, 1f)
    val trackColor = Line
    val fillColor = GreenText.copy(alpha = 0.60f)
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            label,
            color = Muted.copy(alpha = 0.78f),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
        Canvas(Modifier.weight(1f).height(4.dp)) {
            val cy = size.height * 0.5f
            val stroke = 2.dp.toPx()
            drawLine(trackColor, Offset(0f, cy), Offset(size.width, cy), stroke, StrokeCap.Round)
            drawLine(fillColor, Offset(0f, cy), Offset(size.width * fraction, cy), stroke, StrokeCap.Round)
        }
    }
}
