package app.lianxu.independent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** 松烟青：正在查和已经查好。 */
internal val ResearchPine: Color @Composable get() = if (Paper.luminance() < .5f) Color(0xFF9DC5A7) else Color(0xFF4E7058)

/** 暖赭红：这次没查成。 */
internal val ResearchOchre: Color @Composable get() = if (Paper.luminance() < .5f) Color(0xFFE9B6B1) else Color(0xFF915753)

private val ResearchSteps = listOf("查找资料", "核对来源", "整理回复")

@Composable
internal fun visibleResearch(rows: List<ResearchTask>, role: String): ResearchTask? {
    val latest = rows.lastOrNull { it.role == role && it.running } ?: rows.lastOrNull { it.role == role }
    val duration = when (latest?.state) { "done" -> 1500L; "failed", "tool_offline", "offline" -> 4000L; "cancelled" -> 1000L; else -> 0L }
    val end = (latest?.updated ?: 0L) + duration
    var visible by remember(latest?.id, latest?.state, end) { mutableStateOf(latest?.running == true || end > System.currentTimeMillis()) }
    LaunchedEffect(latest?.id, end, latest?.state) {
        if (latest?.running != true) {
            delay((end - System.currentTimeMillis()).coerceAtLeast(0))
            visible = false
        }
    }
    return latest?.takeIf { visible }
}

private fun researchLabel(t: ResearchTask) = when (t.state) {
    "done" -> runCatching { ResearchEvidence.decode(t.evidence) }.getOrDefault(emptyList()).let {
        if (it.isEmpty()) "查好了" else "查好了 · ${it.size} 条来源"
    }
    "failed", "tool_offline", "offline" -> "查询未完成"
    "cancelled" -> "已取消"
    "ready" -> "查好了 · 正在整理"
    else -> "正在查资料…"
}

/** 失败时停在真正卡住的那一步；没走过一步就停在第一步。 */
internal fun researchFailedStep(t: ResearchTask) = (t.steps - 1).coerceIn(0, 2)

internal fun researchFailureReason(t: ResearchTask): String = when (t.state) {
    "offline" -> ResearchRetry.OFFLINE
    "tool_offline" -> "工具暂时连不上"
    else -> t.answer.ifBlank { "查询未完成" }
}

internal fun researchRetryable(t: ResearchTask, newerAttempt: Boolean) = t.failed && t.steps < 4 && !newerAttempt

@Composable
internal fun rememberReducedMotion(): Boolean {
    val scope = rememberCoroutineScope()
    return remember(scope) { scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f }
}

@Composable
internal fun ResearchOverlayHost(task: ResearchTask?, role: String, rows: List<ResearchTask>, vm: AppState, modifier: Modifier) {
    // 卡片开着的时候即使自动隐藏的时间过了也留在原地，等对方自己关掉。
    var kept by remember { mutableStateOf<ResearchTask?>(null) }
    var openTurns by remember { mutableStateOf(setOf<String>()) }
    var closedTurns by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(task?.id, task?.state, task?.steps, task?.answer) { if (task != null) kept = task }
    // 消息被删掉或换了角色，旧失败卡立刻退场，不滞留也不串卡。
    val keptNow = kept?.takeIf { k -> k.role == role && rows.any { it.turn == k.turn } }
    LaunchedEffect(keptNow) {
        if (kept != null && keptNow == null) {
            kept = null
            openTurns = emptySet()
        }
    }
    val current = task?.takeIf { it.role == role }
    val running = current?.running == true
    val live = current != null && (running || current.turn !in closedTurns)
    val sticky = keptNow != null && !live && keptNow.failed &&
        keptNow.turn in openTurns && keptNow.turn !in closedTurns
    val shown = if (live) current else keptNow.takeIf { sticky }
    // 对齐放在 AnimatedVisibility 这一层：它才是 Box 的直接子节点，交给内部 Column 会被丢掉对齐数据。
    AnimatedVisibility(
        visible = shown != null, enter = fadeIn(tween(160)), exit = fadeOut(tween(240)), modifier = modifier,
    ) {
        val t = shown ?: keptNow ?: return@AnimatedVisibility
        val open = t.turn in openTurns
        val newer = rows.any { it.turn == t.turn && it.attempt > t.attempt }
        ResearchOverlay(
            t, open,
            onToggle = { openTurns = if (open) openTurns - t.turn else openTurns + t.turn },
            onCancel = { vm.cancelResearch(t.id) },
            onClose = {
                closedTurns = closedTurns + t.turn
                openTurns = openTurns - t.turn
            },
            collapsible = live,
            retry = if (researchRetryable(t, newer)) ({
                openTurns = openTurns + t.turn
                closedTurns = closedTurns - t.turn
                vm.retryResearch(t.id)
            }) else null,
            modifier = Modifier,
        )
    }
}

@Composable
private fun ResearchOverlay(
    t: ResearchTask, open: Boolean, onToggle: () -> Unit, onCancel: () -> Unit,
    onClose: () -> Unit, collapsible: Boolean, retry: (() -> Unit)?, modifier: Modifier,
) {
    val reduced = rememberReducedMotion()
    val shape = if (open) RoundedCornerShape(18.dp) else RoundedCornerShape(50)
    Column(modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // 一枚胶囊原地换成同一张卡片：同一层阴影，不叠第二条浮层。
        Surface(
            shape = shape, color = Paper, shadowElevation = if (open) 2.dp else 1.dp,
            modifier = Modifier.widthIn(max = 320.dp)
                .then(if (open) Modifier.fillMaxWidth() else Modifier)
                .then(Modifier.border(.5.dp, Line, shape))
                .animateContentSize(),
        ) {
            Crossfade(open, label = "查资料浮层") { expanded ->
                if (expanded) key(t.id) { ResearchCard(t, onCancel, onClose, retry, reduced, onCollapse = onToggle.takeIf { collapsible }) }
                else ResearchCapsuleRow(t, onToggle, onCancel, retry, reduced)
            }
        }
    }
}

@Composable
private fun ResearchCapsuleRow(
    t: ResearchTask, onToggle: () -> Unit, onCancel: () -> Unit, retry: (() -> Unit)?, reduced: Boolean,
) {
    val failed = t.failed
    Row(Modifier.heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.testTag("research-capsule").clickable(role = Role.Button, onClick = onToggle)
                .semantics { contentDescription = if (failed) "查询未完成，点开看看" else "查资料进度，点开看看" }
                .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                t.running -> ResearchBusyLabel(researchLabel(t))
                failed -> {
                    BeadMark(ResearchOchre, Mark.Cross, 1f, 15.dp)
                    Text("查询未完成", color = Ink, style = MaterialTheme.typography.labelMedium)
                }
                else -> {
                    BeadMark(ResearchPine, Mark.Check, 1f, 15.dp)
                    Text(researchLabel(t), color = Ink, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        when {
            t.running -> Text(
                "取消",
                Modifier.testTag("research-cancel").clickable(role = Role.Button, onClick = onCancel)
                    .minimumInteractiveComponentSize().padding(horizontal = 6.dp),
                color = Muted, style = MaterialTheme.typography.labelMedium,
            )
            failed && retry != null -> Text(
                "重试",
                Modifier.testTag("research-retry-capsule").clickable(role = Role.Button, onClick = retry)
                    .minimumInteractiveComponentSize().padding(horizontal = 6.dp),
                color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun ResearchCard(
    t: ResearchTask, onCancel: () -> Unit, onClose: () -> Unit, retry: (() -> Unit)?, reduced: Boolean,
    onCollapse: (() -> Unit)?,
) {
    val doneAll = t.state == "done" || t.state == "ready"
    val current = (t.steps - 1).coerceIn(0, 2)
    val failedAt = if (t.failed) researchFailedStep(t) else -1
    val tone = if (t.failed) ResearchOchre else ResearchPine
    val hint = Muted
    Column(Modifier.testTag("research-process").padding(horizontal = 16.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(8.dp)) { drawCircle(tone) }
            Spacer(Modifier.width(7.dp))
            Text(
                researchLabel(t),
                Modifier.weight(1f, fill = false),
                color = if (t.failed) tone else Ink,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (onCollapse != null) {
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.testTag("research-collapse")
                        .clickable(role = Role.Button, onClick = onCollapse)
                        .minimumInteractiveComponentSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(14.dp)) {
                        val stroke = 1.4.dp.toPx()
                        drawLine(hint, Offset(size.width * .24f, size.height * .6f), Offset(size.width * .5f, size.height * .34f), stroke, StrokeCap.Round)
                        drawLine(hint, Offset(size.width * .76f, size.height * .6f), Offset(size.width * .5f, size.height * .34f), stroke, StrokeCap.Round)
                    }
                }
            }
        }
        if (t.question.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(Line.copy(alpha = .32f))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Canvas(Modifier.size(11.dp)) {
                    val stroke = 1.2.dp.toPx()
                    val radius = size.minDimension * .3f
                    val center = Offset(size.width * .42f, size.height * .42f)
                    drawCircle(hint, radius, center, style = Stroke(stroke))
                    drawLine(
                        hint, Offset(center.x + radius * .72f, center.y + radius * .72f),
                        Offset(size.width * .94f, size.height * .94f), stroke, StrokeCap.Round,
                    )
                }
                Spacer(Modifier.width(7.dp))
                Text(
                    t.question, Modifier.weight(1f), color = Muted,
                    style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        ResearchSteps.forEachIndexed { index, text ->
            val stage = when {
                failedAt >= 0 && index == failedAt -> StepStage.FAILED
                doneAll -> StepStage.DONE
                index < current -> StepStage.DONE
                index == current && t.running -> StepStage.RUNNING
                else -> StepStage.PENDING
            }
            ResearchStepRow(index, text, stage, connector = index < ResearchSteps.lastIndex, reduced = reduced)
        }
        if (t.failed) {
            Spacer(Modifier.height(4.dp))
            Text(
                researchFailureReason(t), color = Muted,
                style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
        }
        if (t.running || t.failed) {
            Spacer(Modifier.height(2.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (t.failed) {
                    CardAction("关闭", "research-close", onClose, Muted)
                    if (retry != null) CardAction("重试", "research-retry-card", retry, MaterialTheme.colorScheme.onPrimaryContainer, FontWeight.SemiBold)
                } else {
                    CardAction("取消", "research-cancel-card", onCancel, Muted)
                }
            }
        }
    }
}

@Composable
private fun CardAction(label: String, tag: String, action: () -> Unit, color: Color, weight: FontWeight? = null) {
    Text(
        label,
        Modifier.testTag(tag).clickable(role = Role.Button, onClick = action)
            .minimumInteractiveComponentSize().padding(horizontal = 10.dp, vertical = 4.dp),
        color = color, style = MaterialTheme.typography.labelMedium,
        fontWeight = weight ?: FontWeight.Normal,
    )
}

private enum class StepStage { PENDING, RUNNING, DONE, FAILED }
private enum class Mark { Check, Cross }

@Composable
private fun ResearchStepRow(index: Int, text: String, stage: StepStage, connector: Boolean, reduced: Boolean) {
    val pine = ResearchPine
    val ochre = ResearchOchre
    val paper = Paper.copy(alpha = .96f)
    val pending = Muted.copy(alpha = .22f)
    val done = stage == StepStage.DONE
    val failed = stage == StepStage.FAILED
    var seenDone by remember { mutableStateOf(done) }
    var seenFailed by remember { mutableStateOf(failed) }
    val bloom = remember { Animatable(if (done) 1f else .55f) }
    val check = remember { Animatable(if (done) 1f else 0f) }
    val line = remember { Animatable(if (done) 1f else 0f) }
    val cross = remember { Animatable(if (failed) 1f else 0f) }
    val rippleState = if (stage == StepStage.RUNNING && !reduced)
        rememberInfiniteTransition(label = "水波").animateFloat(
            0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing)), label = "涟漪",
        )
    else rememberUpdatedState(.35f)
    LaunchedEffect(stage, reduced) {
        if (done && !seenDone) {
            if (reduced) {
                bloom.snapTo(1f); check.snapTo(1f); line.snapTo(1f)
            } else {
                // 三拍：圆点绽开 → 勾一笔画出来 → 竖线自上而下染青。
                bloom.snapTo(.55f); check.snapTo(0f); line.snapTo(0f)
                bloom.animateTo(1f, tween(220, easing = FastOutSlowInEasing))
                check.animateTo(1f, tween(320, easing = FastOutSlowInEasing))
                line.animateTo(1f, tween(280, easing = LinearEasing))
            }
        } else if (done) {
            bloom.snapTo(1f); check.snapTo(1f); line.snapTo(1f)
        } else if (!seenDone) {
            check.snapTo(0f); line.snapTo(0f); bloom.snapTo(1f)
        }
        if (failed && !seenFailed) {
            if (reduced) cross.snapTo(1f)
            else { cross.snapTo(0f); cross.animateTo(1f, tween(260, easing = FastOutSlowInEasing)) }
        }
        seenDone = done
        seenFailed = failed
    }
    Row(Modifier.fillMaxWidth()) {
        Column(Modifier.width(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.testTag("research-step-$index").size(18.dp)) {
                when (stage) {
                    StepStage.PENDING -> drawCircle(pending, 5.2.dp.toPx(), style = Stroke(1.1.dp.toPx()))
                    StepStage.RUNNING -> drawRipple(pine, rippleState.value)
                    StepStage.DONE -> {
                        drawCircle(pine, 7.4.dp.toPx() * bloom.value)
                        drawMark(Mark.Check, paper, check.value)
                    }
                    StepStage.FAILED -> {
                        drawCircle(ochre, 7.4.dp.toPx())
                        drawMark(Mark.Cross, paper, cross.value)
                    }
                }
            }
            if (connector) {
                Box(Modifier.width(1.4.dp).height(18.dp)) {
                    Box(
                        Modifier.matchParentSize()
                            .background(Line.copy(alpha = .55f), RoundedCornerShape(50)),
                    )
                    Box(
                        Modifier.fillMaxWidth().fillMaxHeight(line.value.coerceIn(0f, 1f))
                            .background(pine, RoundedCornerShape(50)),
                    )
                }
                Spacer(Modifier.height(4.dp))
            }
        }
        Spacer(Modifier.width(10.dp))
        Box(Modifier.height(18.dp), contentAlignment = Alignment.CenterStart) {
            StepText(text, stage, reduced)
        }
    }
}

@Composable
private fun StepText(text: String, stage: StepStage, reduced: Boolean) {
    val running = stage == StepStage.RUNNING
    val base = MaterialTheme.typography.bodySmall
        .copy(fontWeight = if (stage == StepStage.PENDING) FontWeight.Normal else FontWeight.Medium)
    val color = when (stage) {
        StepStage.FAILED -> ResearchOchre
        StepStage.PENDING -> Muted
        else -> Ink
    }
    if (!running || reduced) {
        Text(text, style = base, color = color)
        return
    }
    val shift = rememberInfiniteTransition(label = "当前步骤流光").animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing)), label = "流光",
    )
    val span = with(LocalDensity.current) { 220.dp.toPx() }
    val center = -span + 2 * span * shift.value
    Text(
        text,
        style = base.copy(
            brush = Brush.linearGradient(
                listOf(color.copy(alpha = .38f), color, color.copy(alpha = .38f)),
                start = Offset(center - span / 2, 0f), end = Offset(center + span / 2, 0f),
            ),
        ),
    )
}

/** 双层水波：两圈交错扩散又淡开，中间一颗实心松烟青。 */
private fun DrawScope.drawRipple(color: Color, phase: Float) {
    for (ring in 0..1) {
        val p = (phase + ring * .5f) % 1f
        drawCircle(color.copy(alpha = .32f * (1f - p)), radius = (3.6.dp.toPx() + 5.2.dp.toPx() * p), style = Stroke(1.dp.toPx()))
    }
    drawCircle(color, 3.2.dp.toPx())
}

/** 画勾或画叉：按进度一笔一笔描出来，尺寸跟着画布走，任何直径的圆珠都居中对齐。 */
private fun DrawScope.drawMark(mark: Mark, color: Color, progress: Float) {
    val side = this.size.minDimension
    val stroke = side * (1.7f / 18f)
    if (mark == Mark.Check) {
        val path = Path().apply {
            moveTo(side * .30f, side * .52f)
            lineTo(side * .44f, side * .66f)
            lineTo(side * .70f, side * .35f)
        }
        val measure = PathMeasure().apply { setPath(path, false) }
        val drawn = Path()
        measure.getSegment(0f, measure.length * progress.coerceIn(0f, 1f), drawn, true)
        drawPath(drawn, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    } else {
        val first = (progress * 2f).coerceIn(0f, 1f)
        val second = (progress * 2f - 1f).coerceIn(0f, 1f)
        if (first > 0f) drawLine(
            color, Offset(side * .34f, side * .34f),
            Offset(side * .34f + side * .32f * first, side * .34f + side * .32f * first),
            stroke, StrokeCap.Round,
        )
        if (second > 0f) drawLine(
            color, Offset(side * .66f, side * .34f),
            Offset(side * .66f - side * .32f * second, side * .34f + side * .32f * second),
            stroke, StrokeCap.Round,
        )
    }
}

/** 胶囊上用的小圆牌：完成是青底白勾，失败是赭红底白叉。 */
@Composable
private fun BeadMark(color: Color, mark: Mark, progress: Float, size: Dp) {
    val paper = Paper.copy(alpha = .96f)
    Canvas(Modifier.size(size)) {
        val radius = this.size.minDimension / 2f
        drawCircle(color, radius)
        drawMark(mark, paper, progress)
    }
}

/** 气泡冒完以后，来源卡片和时间轻轻出现，不硬切。 */
@Composable
internal fun SoftReveal(reduced: Boolean = false, content: @Composable () -> Unit) {
    if (reduced) { content(); return }
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) { alpha.animateTo(1f, tween(220, easing = LinearOutSlowInEasing)) }
    Box(Modifier.graphicsLayer { this.alpha = alpha.value }) { content() }
}

@Composable
internal fun ResearchNotice(task: ResearchTask, retry: (() -> Unit)?) {
    val failed = task.failed
    val reason = researchFailureReason(task)
    Row(
        Modifier.fillMaxWidth().testTag("research-notice-" + task.state),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (failed) reason + if (retry != null) " · " else "" else "已取消这次查询",
            Modifier.weight(1f, fill = false), color = Muted, style = MaterialTheme.typography.bodySmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (failed && retry != null) Text(
            "重新查",
            Modifier.testTag("research-retry").clickable(role = Role.Button, onClick = retry).minimumInteractiveComponentSize(),
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
internal fun ResearchBusyLabel(text: String) {
    val reduced = rememberReducedMotion()
    val alpha = if (reduced) rememberUpdatedState(1f) else rememberInfiniteTransition(label = "查资料").animateFloat(
        .45f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "呼吸光点",
    )
    Row(Modifier.testTag("research-busy-label"), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.size(6.dp).graphicsLayer { this.alpha = alpha.value }.background(ResearchPine, RoundedCornerShape(50)))
        TypingLabel(Modifier, MaterialTheme.typography.labelMedium, text)
    }
}
