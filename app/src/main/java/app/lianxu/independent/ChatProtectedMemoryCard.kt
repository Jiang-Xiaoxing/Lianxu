package app.lianxu.independent

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun buildProposedDiffAnnotated(
    original: String,
    proposed: String,
    highlightBg: Color,
    highlightInk: Color,
): AnnotatedString {
    if (original.isEmpty() || proposed.isEmpty() || original == proposed) return AnnotatedString(proposed)
    val minLen = minOf(original.length, proposed.length)
    var prefix = 0
    while (prefix < minLen) {
        val cpA = original.codePointAt(prefix)
        val cpB = proposed.codePointAt(prefix)
        if (cpA != cpB) break
        prefix += Character.charCount(cpA)
    }
    var suffix = 0
    val maxSuffix = minLen - prefix
    while (suffix < maxSuffix) {
        val cpA = original.codePointBefore(original.length - suffix)
        val cpB = proposed.codePointBefore(proposed.length - suffix)
        if (cpA != cpB) break
        suffix += Character.charCount(cpA)
    }
    val diffEnd = proposed.length - suffix
    if ((prefix == 0 && suffix == 0) || diffEnd <= prefix) return AnnotatedString(proposed)
    return buildAnnotatedString {
        append(proposed)
        addStyle(
            SpanStyle(background = highlightBg, color = highlightInk),
            start = prefix,
            end = diffEnd,
        )
    }
}

private data class ProtectedMemoryItem(
    val candidate: ProcessingRepository.Candidate,
    val target: StoredMemory,
)

/**
 * 聊天顶栏轻悬浮信笺（排版 2C 去噪版 ＋ 按钮 C 清透水晶呼吸珠）：
 * 仅在当前角色存在有效且目标为锁定或核心记忆的待确认提案时显示，独立组件避免膨胀 ChatScreenKt::Chat DEX 寄存器。
 */
@Composable
internal fun ChatProtectedMemoryOverlay(
    vm: AppState,
    friend: Friend,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var items by remember(friend.id) { mutableStateOf<List<ProtectedMemoryItem>>(emptyList()) }
    var localRefresh by remember(friend.id) { mutableIntStateOf(0) }
    var acting by remember(friend.id) { mutableStateOf(false) }

    LaunchedEffect(friend.id, vm.processingRevision, vm.turns, localRefresh) {
        val loaded = try {
            withContext(Dispatchers.IO) {
                vm.processing.read { db ->
                    vm.processing.candidates(db, friend.id).mapNotNull { candidate ->
                        if (!candidate.valid) return@mapNotNull null
                        val targetId = candidate.targetId ?: return@mapNotNull null
                        val target = vm.processing.memory(db, friend.id, targetId) ?: return@mapNotNull null
                        if (!target.valid || (!target.locked && !target.core)) return@mapNotNull null
                        ProtectedMemoryItem(candidate, target)
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyList()
        }
        items = loaded
    }

    val motionScale = scope.coroutineContext[MotionDurationScale]?.scaleFactor
    val animationsEnabled = (motionScale?.let { it > 0f } ?: true) && ValueAnimator.areAnimatorsEnabled()
    val current = items.firstOrNull()

    AnimatedVisibility(
        visible = current != null,
        modifier = modifier,
        enter = if (animationsEnabled) fadeIn(tween(180)) + expandVertically(tween(220)) else fadeIn(tween(0)),
        exit = if (animationsEnabled) fadeOut(tween(150)) + shrinkVertically(tween(180)) else fadeOut(tween(0)),
    ) {
        val item = current ?: return@AnimatedVisibility
        ChatProtectedMemoryCard(
            friendId = friend.id,
            friendName = friend.name,
            item = item,
            total = items.size,
            acting = acting,
            animationsEnabled = animationsEnabled,
            onResolve = { accept ->
                if (acting) return@ChatProtectedMemoryCard
                acting = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            vm.processing.resolveCandidate(
                                friendId = friend.id,
                                id = item.candidate.id,
                                accept = accept,
                                expectedTargetVersion = if (accept) item.target.version else null,
                            )
                        }
                        localRefresh++
                        vm.refreshProcessing()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        localRefresh++
                    } finally {
                        acting = false
                    }
                }
            },
        )
    }
}

@Composable
private fun ChatProtectedMemoryCard(
    friendId: String,
    friendName: String,
    item: ProtectedMemoryItem,
    total: Int,
    acting: Boolean,
    animationsEnabled: Boolean,
    onResolve: (accept: Boolean) -> Unit,
) {
    val dark = Paper.luminance() < 0.5f
    val shape = RoundedCornerShape(18.dp)
    val isDelete = item.candidate.proposed.life == MemoryLife.RETRACTED
    var expanded by remember(friendId, item.candidate.id) { mutableStateOf(false) }
    var originalOverflow by remember(friendId, item.candidate.id) { mutableStateOf(false) }
    var proposedOverflow by remember(friendId, item.candidate.id) { mutableStateOf(false) }
    val hasOverflow = if (isDelete) originalOverflow else (originalOverflow || proposedOverflow)
    val scrollState = rememberScrollState()
    LaunchedEffect(friendId, item.candidate.id, expanded) {
        scrollState.scrollTo(0)
    }
    val kindLabel = when {
        item.target.locked && item.target.core -> "已锁定核心记忆"
        item.target.locked -> "已锁定记忆"
        else -> "核心记忆"
    }
    val title = "${friendName}想${if (isDelete) "删除" else "修改"}这条$kindLabel"
    val diffBg = if (dark) Color(0xFF3D3120) else Color(0xFFFBF0DC)
    val diffInk = if (dark) Color(0xFFF7E8D0) else Color(0xFF3B2D1E)
    val proposedText = remember(item.target.text, item.candidate.proposed.text, diffBg, diffInk, isDelete) {
        if (isDelete) AnnotatedString(item.candidate.proposed.text)
        else buildProposedDiffAnnotated(item.target.text, item.candidate.proposed.text, diffBg, diffInk)
    }

    val breath = if (animationsEnabled) {
        val transition = rememberInfiniteTransition(label = "protected-memory-breath")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "bead-pulse",
        ).value
    } else {
        0.5f
    }

    val keepColor = if (dark) Color(0xFF72BA8C) else Color(0xFF4E8C65)
    val acceptColor = when {
        isDelete && dark -> Color(0xFFE2766C)
        isDelete -> Color(0xFFC9554A)
        dark -> Color(0xFFE0AC62)
        else -> Color(0xFFCE913E)
    }
    val acceptLabel = if (isDelete) "删除" else "同意修改"

    val shadowTint = Color(0xFF4A3D2F).copy(alpha = if (dark) 0.42f else 0.14f)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp)
            .shadow(elevation = 6.dp, shape = shape, clip = false, ambientColor = shadowTint, spotColor = shadowTint)
            .clip(shape)
            .background(Paper, shape)
            .border(width = 0.75.dp, color = Line, shape = shape)
            .testTag("chat-protected-memory-card")
            .padding(horizontal = 15.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                modifier = Modifier.weight(1f).testTag("protected-memory-title"),
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 14.sp, lineHeight = 20.sp),
                fontWeight = FontWeight.Medium,
                color = Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (total > 1) {
                Text(
                    text = "1 / $total",
                    modifier = Modifier.testTag("protected-memory-counter"),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 12.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Muted,
                )
            }
        }

        val bodyModifier = Modifier
            .fillMaxWidth()
            .then(if (expanded) Modifier.heightIn(max = 220.dp).verticalScroll(scrollState).testTag("protected-memory-body-scroll") else Modifier)
            .then(if (hasOverflow || expanded) Modifier.clickable { expanded = !expanded } else Modifier)
        Box(bodyModifier) {
            Row(
                modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(Line, RoundedCornerShape(1.dp)),
                )
                Spacer(Modifier.width(10.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (isDelete) {
                        Text(
                            text = item.target.text,
                            modifier = Modifier.testTag("protected-memory-original"),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                            color = Ink,
                            maxLines = if (expanded) Int.MAX_VALUE else 3,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded) originalOverflow = it.hasVisualOverflow },
                        )
                    } else {
                        Text(
                            text = item.target.text,
                            modifier = Modifier.testTag("protected-memory-original"),
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                textDecoration = TextDecoration.LineThrough,
                            ),
                            color = Muted,
                            maxLines = if (expanded) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded) originalOverflow = it.hasVisualOverflow },
                        )
                        Text(
                            text = proposedText,
                            modifier = Modifier.testTag("protected-memory-proposed"),
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 19.sp),
                            color = Ink,
                            maxLines = if (expanded) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis,
                            onTextLayout = { if (!expanded) proposedOverflow = it.hasVisualOverflow },
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasOverflow || expanded) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .testTag("protected-memory-expand")
                        .heightIn(min = 36.dp)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (expanded) "收起 ∧" else "展开全文 ∨",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                        color = Muted,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CrystalBreathPill(
                    label = "保留",
                    beadColor = keepColor,
                    dark = dark,
                    enabled = !acting,
                    breath = breath,
                    tag = "protected-memory-keep",
                    onClick = { onResolve(false) },
                )
                CrystalBreathPill(
                    label = acceptLabel,
                    beadColor = acceptColor,
                    dark = dark,
                    enabled = !acting,
                    breath = breath,
                    tag = "protected-memory-accept",
                    onClick = { onResolve(true) },
                )
            }
        }
    }
}

@Composable
private fun CrystalBreathPill(
    label: String,
    beadColor: Color,
    dark: Boolean,
    enabled: Boolean,
    breath: Float,
    tag: String,
    onClick: () -> Unit,
) {
    val bgColor = if (dark) Color.White.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.65f)
    val borderColor = if (dark) Color.White.copy(alpha = 0.13f) else Color(0xFF827668).copy(alpha = 0.22f)
    val textColor = if (dark) Color(0xFFDED7CC) else Color(0xFF3D362F)
    val glowAlpha = if (dark) 0.20f else 0.14f
    val topEdgeColor = if (dark) Color.White.copy(alpha = 0.11f) else Color.White.copy(alpha = 0.85f)

    Row(
        Modifier
            .alpha(if (enabled) 1f else 0.55f)
            .clip(CircleShape)
            .background(bgColor, CircleShape)
            .border(width = 0.65.dp, color = borderColor, shape = CircleShape)
            .drawWithContent {
                val h = size.height
                val w = size.width
                val cx = 12.dp.toPx()
                val cy = h / 2f
                val glowRadius = maxOf(w * 0.52f, 36.dp.toPx())
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(beadColor.copy(alpha = glowAlpha), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = Offset(cx, cy),
                )
                val insetX = h * 0.34f
                if (w > insetX * 2f) {
                    drawLine(
                        color = topEdgeColor,
                        start = Offset(insetX, 0.7.dp.toPx()),
                        end = Offset(w - insetX, 0.7.dp.toPx()),
                        strokeWidth = 0.6.dp.toPx(),
                    )
                }
                drawContent()
            }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag)
            .padding(start = 9.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.5.dp),
    ) {
        Canvas(Modifier.size(13.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val haloRadius = (4.5f + 2.0f * breath).dp.toPx()
            val haloAlpha = 0.22f + 0.34f * breath
            val coreAlpha = 0.86f + 0.14f * breath
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(beadColor.copy(alpha = haloAlpha), Color.Transparent),
                    center = center,
                    radius = haloRadius,
                ),
                radius = haloRadius,
                center = center,
            )
            drawCircle(
                color = beadColor.copy(alpha = coreAlpha),
                radius = 3.dp.toPx(),
                center = center,
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
            color = textColor,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
