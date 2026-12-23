package app.lianxu.independent

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Two-step first-run spotlight for Qizhi: step 1 lights Settings in the bottom bar,
 * step 2 lights the Qizhi row on the Settings page. Shown once, stored only in private prefs.
 */
@Composable
internal fun QizhiSpotlightOverlay(
    step: Int,
    tabRect: Rect?,
    rowRect: Rect?,
    onGoStep2: () -> Unit,
    onOpenQizhi: () -> Unit,
    onDone: () -> Unit,
    onSkip: () -> Unit,
) {
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize().testTag("qizhi-spotlight")) {
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val rawTarget = if (step == 1) tabRect else rowRect
        val target = rawTarget?.takeIf {
            it.width > 1f && it.height > 1f && it.bottom > 0f && it.top < heightPx && it.right > 0f && it.left < widthPx
        }
        val stepText = if (step == 1) "1 / 2" else "2 / 2"
        val title = if (step == 1) "嗨，我是栖枝" else "我平时就住在这儿"
        val body = if (step == 1) {
            "怎么配 API、怎么用恋叙，什么都可以问我。点下面亮起来的「设置」就能找到我～"
        } else {
            "新朋友还是老玩家，遇上拿不准的或出了小状况，随时点进来找我聊。这条指引只看一次哦～"
        }
        val display = if (step == 1) "亮起来的「设置」入口：去设置页找栖枝管家" else "亮起来的「栖枝」设置行：打开栖枝只读管家"
        val holeRadius = if (step == 1) 22.dp else 20.dp
        val warmGold = if (Paper.luminance() < .5f) Color(0xFFE6C68C) else Color(0xFFC9A86A)

        // Deep warm scrim with a real cleared hole and a faint jade-gold halo.
        Canvas(
            Modifier.fillMaxSize()
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .pointerInput(Unit) { detectTapGestures { } }
                .testTag("qizhi-spotlight-scrim")
        ) {
            drawRect(Color(0xB8100E0C))
            val t = target ?: return@Canvas
            val inset = 3.dp.toPx()
            val topLeft = Offset(t.left - inset, t.top - inset)
            val holeSize = Size(t.width + inset * 2, t.height + inset * 2)
            val radius = CornerRadius(holeRadius.toPx())
            drawRoundRect(Color.Transparent, topLeft, holeSize, radius, blendMode = BlendMode.Clear)
            // Soft scrim feather ring that stays outside the cleared opening.
            drawRoundRect(
                color = warmGold.copy(alpha = .14f),
                topLeft = Offset(topLeft.x - 4.dp.toPx(), topLeft.y - 4.dp.toPx()),
                size = Size(holeSize.width + 8.dp.toPx(), holeSize.height + 8.dp.toPx()),
                cornerRadius = CornerRadius(holeRadius.toPx() + 4.dp.toPx()),
                style = Stroke(width = 7.dp.toPx()),
            )
            drawRoundRect(
                color = Color(0xFFFFF6E2).copy(alpha = .82f),
                topLeft = topLeft,
                size = holeSize,
                cornerRadius = radius,
                style = Stroke(width = 2.dp.toPx()),
            )
        }

        var bubbleRect by remember(step) { mutableStateOf<Rect?>(null) }
        var bubbleHeight by remember(step) { mutableIntStateOf(0) }
        val gap = with(density) { 30.dp.toPx() }
        val estimateHeight = with(density) { 222.dp.toPx() }
        val topPad = (statusTop + 54.dp).let { with(density) { it.toPx() } }
        val bottomPad = with(density) { 28.dp.toPx() }
        val placeBelow = target != null && target.top < heightPx * .40f
        val resolvedHeight = if (bubbleHeight > 0) bubbleHeight.toFloat() else estimateHeight
        val rawY = when {
            target == null -> heightPx * .30f
            placeBelow -> target.bottom + gap + with(density) { 22.dp.toPx() }
            else -> target.top - resolvedHeight - gap
        }
        val bubbleY = rawY.coerceIn(topPad, (heightPx - resolvedHeight - bottomPad).coerceAtLeast(topPad))
        val bubbleWidth = minOf(maxWidth - 28.dp, 340.dp)

        // Hand-drawn warm white curved arrow from the bubble to the lit target.
        val currentBubble = bubbleRect
        if (target != null && currentBubble != null) {
            Canvas(Modifier.fillMaxSize().testTag("qizhi-spotlight-arrow")) {
                val fromX = currentBubble.center.x +
                    ((target.center.x - currentBubble.center.x) * .16f)
                        .coerceIn(-currentBubble.width * .24f, currentBubble.width * .24f)
                val start: Offset
                val end: Offset
                if (placeBelow) {
                    start = Offset(fromX, currentBubble.top + 2.dp.toPx())
                    end = Offset(target.center.x, target.bottom + 9.dp.toPx())
                } else {
                    start = Offset(fromX, currentBubble.bottom - 2.dp.toPx())
                    end = Offset(target.center.x, target.top - 9.dp.toPx())
                }
                val bend = (end.x - start.x) * .18f
                val control = Offset((start.x + end.x) / 2f + bend, (start.y + end.y) / 2f)
                val ink = Color(0xFFFFF9EE)
                val path = Path().apply {
                    moveTo(start.x, start.y)
                    quadraticBezierTo(control.x, control.y, end.x, end.y)
                }
                drawPath(path, ink, style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round))
                val dx = end.x - control.x
                val dy = end.y - control.y
                val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
                val ux = dx / len
                val uy = dy / len
                val head = 11.dp.toPx()
                val spread = 0.52f
                val angle = kotlin.math.atan2(uy, ux)
                for (sign in listOf(-1f, 1f)) {
                    val a = angle + sign * spread
                    drawLine(
                        ink,
                        end,
                        Offset(end.x - kotlin.math.cos(a) * head, end.y - kotlin.math.sin(a) * head),
                        strokeWidth = 2.4.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }
        }

        // Invisible click target exactly over the lit control.
        if (target != null) {
            val shape = RoundedCornerShape(holeRadius)
            Box(
                Modifier
                    .offset { IntOffset(target.left.roundToInt(), target.top.roundToInt()) }
                    .size(
                        width = with(density) { target.width.toDp() },
                        height = with(density) { target.height.toDp() },
                    )
                    .clip(shape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Button,
                        onClick = if (step == 1) onGoStep2 else onOpenQizhi,
                    )
                    .testTag(if (step == 1) "qizhi-spotlight-hole-step1" else "qizhi-spotlight-hole-step2")
            )
        }

        Column(
            Modifier
                .align(Alignment.TopCenter)
                .offset { IntOffset(0, bubbleY.roundToInt()) }
                .width(bubbleWidth)
                .onGloballyPositioned {
                    bubbleRect = it.boundsInRoot()
                    bubbleHeight = it.size.height
                }
                .testTag("qizhi-spotlight-bubble")
        ) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = Paper,
                border = androidx.compose.foundation.BorderStroke(.5.dp, Line),
                shadowElevation = 12.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QizhiAvatar(34.dp, large = false)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            title,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Ink,
                        )
                        Text(
                            stepText,
                            Modifier
                                .clip(RoundedCornerShape(50))
                                .background(SelectedBackground)
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                .testTag("qizhi-spotlight-step"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    Text(body, style = MaterialTheme.typography.bodyMedium, color = Ink.copy(alpha = .88f))
                    if (step == 1) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clip(RoundedCornerShape(23.dp))
                                .background(MaterialTheme.colorScheme.primary)
                                .clickable(role = Role.Button, onClick = onGoStep2)
                                .testTag("qizhi-spotlight-next"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "带我去看 ›",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(46.dp)
                                    .clip(RoundedCornerShape(23.dp))
                                    .background(SelectedBackground)
                                    .border(.5.dp, Line, RoundedCornerShape(23.dp))
                                    .clickable(role = Role.Button, onClick = onDone)
                                    .testTag("qizhi-spotlight-done"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "知道了",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                            }
                            Box(
                                Modifier
                                    .weight(1.25f)
                                    .height(46.dp)
                                    .clip(RoundedCornerShape(23.dp))
                                    .background(MaterialTheme.colorScheme.primary)
                                    .clickable(role = Role.Button, onClick = onOpenQizhi)
                                    .testTag("qizhi-spotlight-ask"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    "现在问栖枝",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Top-right skip pill stays available on both steps.
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = statusTop + 12.dp, end = 16.dp)
                .shadow(2.dp, RoundedCornerShape(50))
                .clip(RoundedCornerShape(50))
                .background(Paper)
                .border(.5.dp, Line, RoundedCornerShape(50))
                .clickable(role = Role.Button, onClick = onSkip)
                .heightIn(min = 36.dp)
                .testTag("qizhi-spotlight-skip")
                .padding(horizontal = 15.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("跳过", style = MaterialTheme.typography.labelMedium, color = Muted)
        }
    }
}
