package app.lianxu.independent

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

@Composable
internal fun QizhiAvatar(size: Dp, large: Boolean = false) {
    val shape = CircleShape
    val imageModifier = if (large) {
        Modifier.size(size).shadow(8.dp, shape, ambientColor = Ink.copy(alpha = .10f), spotColor = Ink.copy(alpha = .12f))
            .clip(shape).border(1.5.dp, Color(0xFFFFFBF6).copy(alpha = if (Paper.luminance() < .5f) .20f else .92f), shape)
            .background(Paper, shape)
    } else {
        Modifier.size(size).clip(shape).background(Paper, shape).border(0.6.dp, Line.copy(alpha = .55f), shape)
    }
    Image(
        painter = painterResource(R.drawable.qizhi_steward_avatar), contentDescription = null,
        modifier = imageModifier, contentScale = ContentScale.Crop,
    )
}

/**
 * Eastern star-pavilion arch portrait: warm paper gradient rim, soft gold hairline,
 * faint warm-jade halo, dashed star orbit and a refined bottom verdict badge.
 */
@Composable
internal fun QizhiArchPortrait() {
    val dark = Paper.luminance() < .5f
    val arch = RoundedCornerShape(topStart = 74.dp, topEnd = 74.dp, bottomStart = 24.dp, bottomEnd = 24.dp)
    val jade = if (dark) Color(0xFF9BBFA4) else Color(0xFF9DBBA4)
    val gold = if (dark) Color(0xFFD8BE8C) else Color(0xFFC7A977)
    val frameStart = if (dark) Color(0xFF3D352D) else Color(0xFFFFFBF4)
    val frameEnd = if (dark) Color(0xFF2B2622) else Color(0xFFEDE1D1)
    val innerPaper = if (dark) Color(0xFF332C26) else Color(0xFFFFF9F1)
    Box(
        Modifier.width(214.dp).height(194.dp).testTag("qizhi-arch-portrait"),
        contentAlignment = Alignment.TopCenter,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height * .46f)
            val glowR = size.minDimension * .49f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(jade.copy(alpha = if (dark) .17f else .21f), Color.Transparent),
                    center = center,
                    radius = glowR,
                ),
                radius = glowR,
                center = center,
            )
            val orbitCx = size.width / 2f
            val orbitCy = size.height * .47f
            val rx = size.width * .465f
            val ry = size.height * .445f
            val dashCount = 46
            for (i in 0 until dashCount step 2) {
                val a0 = (i.toFloat() / dashCount) * 360f + 6f
                val sweep = (360f / dashCount) * 1.15f
                drawArc(
                    color = gold.copy(alpha = if (dark) .34f else .42f),
                    startAngle = a0, sweepAngle = sweep, useCenter = false,
                    topLeft = Offset(orbitCx - rx, orbitCy - ry),
                    size = Size(rx * 2f, ry * 2f),
                    style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
                )
            }
            fun star(x: Float, y: Float, r: Float, alpha: Float) {
                val c = gold.copy(alpha = alpha)
                drawLine(c, Offset(x - r, y), Offset(x + r, y), strokeWidth = 1.1.dp.toPx(), cap = StrokeCap.Round)
                drawLine(c, Offset(x, y - r), Offset(x, y + r), strokeWidth = 1.1.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(c, r * .26f, Offset(x, y))
            }
            star(size.width * .135f, size.height * .30f, 4.dp.toPx(), if (dark) .76f else .80f)
            star(size.width * .875f, size.height * .40f, 3.dp.toPx(), if (dark) .60f else .66f)
        }
        Box(
            Modifier.align(Alignment.TopCenter).width(146.dp).height(172.dp)
                .shadow(9.dp, arch, ambientColor = gold.copy(alpha = if (dark) .14f else .22f), spotColor = Color(0x2E000000))
                .clip(arch)
                .background(Brush.verticalGradient(listOf(frameStart, frameEnd)))
                .border(2.dp, Brush.verticalGradient(listOf(Color(0xFFFFFDF8), gold)), arch)
                .padding(5.dp)
                .clip(arch)
                .background(innerPaper),
        ) {
            Image(
                painter = painterResource(R.drawable.qizhi_steward_avatar), contentDescription = "栖枝",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(arch),
            )
        }
        Box(
            Modifier.align(Alignment.BottomCenter)
                .shadow(3.dp, RoundedCornerShape(50))
                .clip(RoundedCornerShape(50))
                .background(if (dark) Color(0xFF3B332B) else Color(0xFFFFFAF1))
                .border(.6.dp, gold.copy(alpha = .72f), RoundedCornerShape(50))
                .testTag("qizhi-arch-badge")
                .padding(horizontal = 13.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "✦ 栖枝 ✦",
                style = MaterialTheme.typography.labelSmall,
                color = if (dark) Color(0xFFE6D3B2) else Color(0xFF7A6446),
                fontWeight = FontWeight.Medium,
                letterSpacing = 1.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun QizhiTopBar(
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onNewChat: (() -> Unit)? = null,
    newChatEnabled: Boolean = false,
    onSettingsBounds: (Rect) -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SoftIconButton(
            onClick = onBack,
            modifier = Modifier.size(UiSpace.action).testTag("qizhi-back").semantics { contentDescription = "返回" },
        ) { ControlIcon("back", Ink) }
        Text(
            "栖枝",
            Modifier.weight(1f).padding(start = 2.dp),
            style = MaterialTheme.typography.titleLarge,
            color = Ink,
        )
        if (onNewChat != null) {
            val iconInk = if (newChatEnabled) Ink else Ink.copy(alpha = 0.32f)
            SoftIconButton(
                onClick = onNewChat,
                enabled = newChatEnabled,
                modifier = Modifier.size(UiSpace.action).testTag("qizhi-new-chat")
                    .semantics { contentDescription = "开启新对话" },
            ) {
                Canvas(Modifier.size(21.dp)) {
                    val stroke = 1.65.dp.toPx()
                    val w = size.width
                    val h = size.height
                    val bubble = androidx.compose.ui.graphics.Path().apply {
                        val r = 4.dp.toPx()
                        val left = 1.5.dp.toPx()
                        val top = 2.dp.toPx()
                        val right = w - 1.5.dp.toPx()
                        val bottom = h - 5.dp.toPx()
                        moveTo(left + r, top)
                        lineTo(right - r, top)
                        quadraticTo(right, top, right, top + r)
                        lineTo(right, bottom - r)
                        quadraticTo(right, bottom, right - r, bottom)
                        lineTo(left + 7.5.dp.toPx(), bottom)
                        lineTo(left + 3.dp.toPx(), h - 1.5.dp.toPx())
                        lineTo(left + 3.8.dp.toPx(), bottom)
                        lineTo(left + r, bottom)
                        quadraticTo(left, bottom, left, bottom - r)
                        lineTo(left, top + r)
                        quadraticTo(left, top, left + r, top)
                        close()
                    }
                    drawPath(bubble, iconInk, style = Stroke(stroke, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                    val cx = w / 2f
                    val cy = (2.dp.toPx() + (h - 5.dp.toPx())) / 2f
                    val arm = 3.2.dp.toPx()
                    drawLine(iconInk, Offset(cx - arm, cy), Offset(cx + arm, cy), stroke, cap = StrokeCap.Round)
                    drawLine(iconInk, Offset(cx, cy - arm), Offset(cx, cy + arm), stroke, cap = StrokeCap.Round)
                }
            }
        }
        BareDotsButton(
            onClick = onOpenSettings,
            description = "栖枝设置",
            modifier = Modifier.onGloballyPositioned { onSettingsBounds(it.boundsInRoot()) }
                .testTag("qizhi-settings-open"),
        )
    }
}

@Composable
private fun QizhiPrimaryButton(
    text: String,
    tag: String,
    enabled: Boolean = true,
    onBounds: (Rect) -> Unit = {},
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(24.dp))
            .background(if (enabled) colors.primary else colors.primary.copy(alpha = .38f))
            .onGloballyPositioned { onBounds(it.boundsInRoot()) }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = colors.onPrimary.copy(alpha = if (enabled) 1f else .72f),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun QizhiTextLink(text: String, tag: String, onClick: () -> Unit) {
    Text(
        text, Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick)
            .testTag(tag).padding(horizontal = 4.dp, vertical = 8.dp),
        color = Muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
    )
}

@Composable
private fun QizhiStepProgress(needsApi: Boolean) {
    val primary = MaterialTheme.colorScheme.primary
    Row(
        Modifier.testTag("qizhi-step-progress"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (needsApi) {
            Text("● 添加 API", style = MaterialTheme.typography.labelMedium, color = primary, fontWeight = FontWeight.Medium)
            Text(" — ", style = MaterialTheme.typography.labelMedium, color = Muted.copy(alpha = .72f))
            Text("○ 选定用途", style = MaterialTheme.typography.labelMedium, color = Muted)
        } else {
            Text("✓ 已添配置", style = MaterialTheme.typography.labelMedium, color = primary, fontWeight = FontWeight.Medium)
            Text(" — ", style = MaterialTheme.typography.labelMedium, color = Muted.copy(alpha = .72f))
            Text("● 选「聊天」用途", style = MaterialTheme.typography.labelMedium, color = primary, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
internal fun QizhiReadinessPanel(
    style: QizhiStyle,
    readiness: QizhiReadiness,
    onAction: (QizhiAction) -> Unit,
    onGuide: () -> Unit,
    onPrimaryBounds: (Rect) -> Unit = {},
) {
    val needsApi = readiness == QizhiReadiness.NEEDS_API
    Column(
        Modifier.fillMaxSize().testTag(if (needsApi) "qizhi-guide-no-api" else "qizhi-guide-no-purpose")
            .padding(horizontal = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(.14f))
        QizhiArchPortrait()
        Spacer(Modifier.height(8.dp))
        Text(
            if (needsApi) style.noApiLine else style.noPurposeLine,
            Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.bodyLarge, color = Ink, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(14.dp))
        QizhiStepProgress(needsApi)
        Spacer(Modifier.height(20.dp))
        QizhiPrimaryButton(
            if (needsApi) "去添加 API 配置 ›" else "去选择「聊天」用途 ›",
            "qizhi-primary-action",
            onBounds = onPrimaryBounds,
        ) { onAction(if (needsApi) QizhiAction.OPEN_MODELS else QizhiAction.OPEN_PURPOSES) }
        Spacer(Modifier.weight(.16f))
        QizhiTextLink(if (needsApi) "第一次配？看看使用指南 ›" else "用途怎么分？看看使用指南 ›", "qizhi-guide-link", onGuide)
        Spacer(Modifier.height(18.dp))
    }
}

@Composable
internal fun QizhiHomePanel(
    style: QizhiStyle,
    onGuide: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().testTag("qizhi-home-ready"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(.16f))
        QizhiArchPortrait()
        Spacer(Modifier.height(12.dp))
        Text(
            style.readyLine,
            Modifier.padding(horizontal = 30.dp),
            style = MaterialTheme.typography.bodyLarge, color = Ink, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "配置、用法或报错，都可以直接问",
            Modifier.clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = onGuide)
                .testTag("qizhi-home-hint")
                .padding(horizontal = 8.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = Muted.copy(alpha = .86f),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.weight(.22f))
    }
}

@Composable
internal fun QizhiChatList(
    messages: List<QizhiChatMessage>,
    busy: Boolean,
    onAction: (QizhiAction) -> Unit,
    onEvidence: (QizhiChatMessage.Assistant) -> Unit,
    modifier: Modifier = Modifier,
    topClearance: Dp = 0.dp,
    liveStage: QizhiLiveStage = QizhiLiveStage.THINKING,
    reducedMotion: Boolean = false,
    imagePreviews: Map<Long, List<File>> = emptyMap(),
    onPreviewImage: (File) -> Unit = {},
    store: Store? = null,
    onOpenMemory: () -> Unit = {},
    liveReasoning: String = "",
    sessionGeneration: Int = 0,
    requestGeneration: Int = 0,
    claimBubbleEntrance: (Long, Int) -> Boolean = { _, _ -> false },
) {
    val listState = rememberLazyListState()
    val lastUserKey = messages.lastOrNull { it is QizhiChatMessage.User }?.key
    val nearBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            if (total == 0) true
            else (info.visibleItemsInfo.lastOrNull()?.index ?: 0) >= total - 2
        }
    }
    var autoFollow by remember(sessionGeneration) { mutableStateOf(true) }
    LaunchedEffect(nearBottom, listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) autoFollow = nearBottom
    }
    LaunchedEffect(lastUserKey) {
        if (lastUserKey != null) {
            autoFollow = true
            val lastIndex = messages.lastIndex + if (busy) 1 else 0
            if (lastIndex >= 0) listState.animateScrollToItem(lastIndex)
        }
    }
    LaunchedEffect(messages.lastOrNull()?.key, busy, liveStage, liveReasoning.length / 40) {
        if (autoFollow && !listState.isScrollInProgress) {
            val lastIndex = messages.lastIndex + if (busy) 1 else 0
            if (lastIndex >= 0) listState.animateScrollToItem(lastIndex)
        }
    }
    LazyColumn(
        modifier.fillMaxSize().testTag("qizhi-chat-active"),
        state = listState,
        contentPadding = PaddingValues(start = 14.dp, top = 10.dp + topClearance, end = 14.dp, bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        itemsIndexed(messages, key = { _, item -> item.key }) { _, message ->
            when (message) {
                is QizhiChatMessage.User -> QizhiUserBubble(message, imagePreviews[message.key].orEmpty(), onPreviewImage, store)
                is QizhiChatMessage.Assistant -> QizhiAssistantBubble(
                    message = message,
                    onAction = onAction,
                    onEvidence = onEvidence,
                    onOpenMemory = onOpenMemory,
                    sessionGeneration = sessionGeneration,
                    claimBubbleEntrance = claimBubbleEntrance,
                )
            }
        }
        if (busy) {
            item(key = "qizhi-typing-indicator") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (liveReasoning.isNotBlank() && LocalThinkingDisplay.current != ThinkingDisplay.HIDDEN) {
                        ChatReasoningPanel(
                            owner = "qizhi-live-$sessionGeneration-$requestGeneration",
                            text = liveReasoning,
                            inProgress = true,
                            modifier = Modifier.fillMaxWidth().padding(start = 42.dp),
                        )
                    }
                    QizhiTypingBubble(stageText = liveStage.label, reduced = reducedMotion)
                }
            }
        }
    }
}

@Composable
internal fun QizhiTypingBubble(stageText: String, reduced: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top) {
        QizhiAvatar(34.dp)
        Spacer(Modifier.width(8.dp))
        Row(
            Modifier.widthIn(max = 300.dp)
                .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                .background(Paper)
                .testTag("qizhi-typing-bubble")
                .padding(horizontal = 13.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QizhiTypingDots(reduced)
            Spacer(Modifier.width(9.dp))
            Text(
                stageText,
                Modifier.testTag("qizhi-typing-label"),
                style = MaterialTheme.typography.bodyMedium,
                color = Ink,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun QizhiTypingDots(reduced: Boolean) {
    val alphas = if (reduced) {
        listOf(.52f, .52f, .52f)
    } else {
        val transition = rememberInfiniteTransition(label = "栖枝输入呼吸")
        listOf(0, 180, 360).mapIndexed { index, delayMillis ->
            transition.animateFloat(
                initialValue = .3f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(760, easing = CubicBezierEasing(.4f, 0f, .2f, 1f)),
                    repeatMode = RepeatMode.Reverse,
                    initialStartOffset = StartOffset(delayMillis),
                ),
                label = "圆点${index + 1}",
            ).value
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        alphas.forEachIndexed { index, alpha ->
            Box(
                Modifier.size(6.dp).clip(CircleShape)
                    .background(ResearchPine.copy(alpha = alpha))
                    .testTag("qizhi-typing-dot-$index"),
            )
        }
    }
}

@Composable
private fun QizhiUserBubble(
    message: QizhiChatMessage.User,
    previews: List<File> = emptyList(),
    onPreviewImage: (File) -> Unit = {},
    store: Store? = null,
) {
    val dark = Paper.luminance() < .5f
    val beige = if (dark) Color(0xFF3B3128) else Color(0xFFF1E4D4)
    if (message.stickerHash.isNotBlank()) {
        val stickerAvailable by produceState(false, store, message.stickerHash) {
            value = store != null && withContext(Dispatchers.IO) {
                runCatching { Stickers.file(store, message.stickerHash).isFile }.getOrDefault(false)
            }
        }
        val label = message.stickerLabel.ifBlank { "表情" }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            if (stickerAvailable && store != null) {
                Box(
                    Modifier.size(92.dp).clip(RoundedCornerShape(14.dp))
                        .background(Paper).border(.6.dp, Line, RoundedCornerShape(14.dp))
                        .testTag("qizhi-user-sticker-${message.key}")
                        .padding(6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    StickerArt(store, message.stickerHash, label, Modifier.fillMaxSize())
                }
            } else {
                Box(
                    Modifier.clip(RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                        .background(beige).testTag("qizhi-user-sticker-fallback-${message.key}")
                        .padding(horizontal = 13.dp, vertical = 10.dp),
                ) {
                    Text(if (message.stickerLabel.isNotBlank()) "[表情：${message.stickerLabel}]" else "[表情]", style = MaterialTheme.typography.bodyMedium, color = Ink)
                }
            }
        }
        return
    }
    val hasImages = message.imageCount > 0
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        Column(
            Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(topStart = 18.dp, topEnd = 6.dp, bottomStart = 18.dp, bottomEnd = 18.dp))
                .background(beige).testTag("qizhi-user-bubble-${message.key}")
                .padding(horizontal = if (hasImages) 8.dp else 13.dp, vertical = if (hasImages) 8.dp else 10.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (hasImages) {
                val shown = previews.filter { it.isFile }.take(MAX_QIZHI_IMAGES)
                if (shown.isNotEmpty()) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()).testTag("qizhi-user-images-${message.key}"),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        shown.forEachIndexed { index, file ->
                            Box(
                                Modifier.size(if (shown.size == 1) 148.dp else 82.dp).clip(RoundedCornerShape(10.dp))
                                    .clickable(role = Role.Button) { onPreviewImage(file) }
                                    .testTag("qizhi-user-image-${message.key}-$index"),
                            ) {
                                ChatSourcePicture(ImageSource(file), Modifier.fillMaxSize(), "栖枝对话截图，点按放大", ContentScale.Crop)
                            }
                        }
                    }
                } else {
                    Row(
                        Modifier.clip(RoundedCornerShape(10.dp)).background(Paper.copy(alpha = .55f))
                            .testTag("qizhi-user-image-placeholder-${message.key}")
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Text("▣", style = MaterialTheme.typography.labelMedium, color = Ink.copy(alpha = .72f))
                        Text("截图 ×${message.imageCount}", style = MaterialTheme.typography.labelMedium, color = Ink.copy(alpha = .82f))
                    }
                }
            }
            if (message.text.isNotBlank()) {
                Text(message.text, Modifier.padding(horizontal = if (hasImages) 5.dp else 0.dp), style = MaterialTheme.typography.bodyMedium, color = Ink)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QizhiAssistantBubble(
    message: QizhiChatMessage.Assistant,
    onAction: (QizhiAction) -> Unit,
    onEvidence: (QizhiChatMessage.Assistant) -> Unit,
    onOpenMemory: () -> Unit = {},
    sessionGeneration: Int = 0,
    claimBubbleEntrance: (Long, Int) -> Boolean = { _, _ -> false },
) {
    val segments = remember(message.key, message.text) {
        ChatBubbleSegments.split(message.text).ifEmpty { listOf(message.text) }
    }
    val visibleActions = remember(message.actions) { message.actions.filter { it in QizhiAction.CHAT_NAV_ACTIONS } }
    val hasFooter = message.memoryUpdated || message.evidence.isNotEmpty() || visibleActions.isNotEmpty()
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (message.reasoning.isNotBlank()) {
            ChatReasoningPanel(
                owner = "qizhi-msg-$sessionGeneration-${message.key}",
                text = message.reasoning,
                inProgress = false,
                modifier = Modifier.fillMaxWidth().padding(start = 42.dp),
            )
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            segments.forEachIndexed { index, segment ->
                val entrance = bubbleEntrance(
                    owner = "qizhi-$sessionGeneration-${message.key}",
                    index = index,
                ) { claimBubbleEntrance(message.key, index) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top) {
                    QizhiAvatar(34.dp)
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier.widthIn(max = 300.dp)
                            .then(entrance)
                            .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                            .background(Paper)
                            .testTag(if (index == 0) "qizhi-assistant-bubble-${message.key}" else "qizhi-assistant-bubble-${message.key}-$index")
                            .padding(horizontal = 13.dp, vertical = 10.dp),
                    ) { Text(segment, style = MaterialTheme.typography.bodyMedium, color = Ink) }
                }
            }
        }
        if (hasFooter) {
            Column(Modifier.fillMaxWidth().padding(start = 42.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                if (message.memoryUpdated) {
                    QizhiMemoryReceiptChip(onOpenMemory)
                }
                if (message.evidence.isNotEmpty()) {
                    QizhiReceiptChip(message) { onEvidence(message) }
                }
                if (visibleActions.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        visibleActions.forEach { action ->
                            QizhiActionChip(action) { onAction(action) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QizhiMemoryReceiptChip(onClick: () -> Unit) {
    val dark = Paper.luminance() < .5f
    val fill = if (dark) Color(0xFF362E27) else Color(0xFFEFE7DA)
    val ink = if (dark) Color(0xFFD9C3A8) else Color(0xFF6B5847)
    Row(
        Modifier.heightIn(min = 28.dp).clip(RoundedCornerShape(50)).background(fill)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("qizhi-memory-updated")
            .padding(horizontal = 11.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text("✦ 已更新长期记忆", style = MaterialTheme.typography.labelMedium, color = ink, fontWeight = FontWeight.Medium, maxLines = 1)
        Text("›", style = MaterialTheme.typography.labelMedium, color = ink.copy(alpha = .82f), maxLines = 1)
    }
}

@Composable
private fun QizhiReceiptChip(message: QizhiChatMessage.Assistant, onClick: () -> Unit) {
    val dark = Paper.luminance() < .5f
    val ink = if (dark) Color(0xFFD8CEC4) else Color(0xFF574B41)
    val fill = if (dark) Color(0xFF3A332D) else Color(0xFFE8E0D6)
    val pine = ResearchPine
    Row(
        Modifier.heightIn(min = 28.dp).clip(RoundedCornerShape(50)).background(fill)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("qizhi-receipt-${message.key}")
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Canvas(Modifier.size(7.dp)) {
            drawCircle(pine.copy(alpha = .16f), 3.5.dp.toPx())
            drawCircle(pine, 2.2.dp.toPx())
        }
        Text("核对了 ${message.evidence.size} 项记录", style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1)
        Text("›", style = MaterialTheme.typography.labelMedium, color = ink.copy(alpha = .82f), maxLines = 1)
    }
}

@Composable
internal fun QizhiActionChip(action: QizhiAction, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    val colors = MaterialTheme.colorScheme
    Text(
        action.label, Modifier.clip(shape).background(SelectedBackground).border(.6.dp, Line, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("qizhi-action-${action.wire}").padding(horizontal = 12.dp, vertical = 7.dp),
        color = colors.onSecondaryContainer, style = MaterialTheme.typography.labelMedium, maxLines = 1,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QizhiEvidenceSheet(message: QizhiChatMessage.Assistant, dismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        containerColor = Paper,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("qizhi-evidence-sheet"),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("本次核对记录", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = Ink)
                Box(
                    Modifier.size(30.dp).clip(CircleShape).background(Chrome)
                        .clickable(role = Role.Button, onClick = dismiss)
                        .semantics { contentDescription = "关闭核对记录" },
                    contentAlignment = Alignment.Center,
                ) { Text("×", color = Muted, fontSize = 20.sp) }
            }
            Text("以下为本次只读核对到的脱敏摘要，不含密钥与聊天正文；公开网页仅显示来源域名与读取状态。", style = MaterialTheme.typography.bodySmall, color = Muted)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                message.evidence.forEachIndexed { index, entry ->
                    Surface(
                        shape = RoundedCornerShape(14.dp), color = Chrome,
                        border = BorderStroke(.5.dp, Line),
                        modifier = Modifier.fillMaxWidth().testTag("qizhi-evidence-$index"),
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                Box(Modifier.size(6.dp).background(ResearchPine, CircleShape))
                                Text(entry.title, style = MaterialTheme.typography.titleSmall, color = Ink, fontWeight = FontWeight.Medium)
                            }
                            Text(entry.detail, style = MaterialTheme.typography.bodySmall, color = Muted)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun QizhiLiveOverlay(
    steps: List<QizhiLiveStep>,
    busy: Boolean,
    completed: Boolean,
    expanded: Boolean,
    reduced: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (steps.isEmpty()) return
    val pine = ResearchPine
    val allDone = steps.all { it.done }
    val running = steps.lastOrNull { !it.done }
    val last = steps.lastOrNull()
    val settled = completed || (allDone && !busy)
    val title = when {
        allDone && settled -> "查完了 · 共 ${steps.size} 项核对"
        running != null -> "正在${running.label}…"
        allDone && last != null -> "正在${last.label}…"
        else -> "正在核对本机状态…"
    }
    val shape = RoundedCornerShape(if (expanded) 16.dp else 20.dp)
    Surface(
        modifier = modifier.widthIn(max = 320.dp),
        shape = shape,
        color = Paper,
        border = BorderStroke(.5.dp, Line),
        shadowElevation = if (expanded) 2.dp else 1.dp,
    ) {
        if (!expanded) {
            Row(
                Modifier.heightIn(min = 30.dp)
                    .clickable(role = Role.Button, onClick = onToggle)
                    .testTag("qizhi-live-capsule")
                    .padding(start = 11.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (allDone && settled) QizhiDoneDot(pine) else QizhiBreathingDot(pine, reduced)
                Text(
                    title, Modifier.testTag("qizhi-live-title"),
                    color = Ink, style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                QizhiChevron(up = false, color = Muted, size = 10.dp)
            }
        } else {
            Column(
                Modifier.widthIn(max = 300.dp).testTag("qizhi-live-card").padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (allDone && settled) QizhiDoneDot(pine) else QizhiBreathingDot(pine, reduced)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        title, Modifier.weight(1f).testTag("qizhi-live-title"),
                        color = Ink, style = MaterialTheme.typography.labelLarge,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        Modifier.size(28.dp).clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onToggle)
                            .testTag("qizhi-live-collapse"),
                        contentAlignment = Alignment.Center,
                    ) { QizhiChevron(up = true, color = Muted, size = 14.dp) }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Line.copy(alpha = .5f)))
                QizhiLiveSteps(steps, reduced, pine)
            }
        }
    }
}

@Composable
private fun QizhiDoneDot(color: Color) {
    Canvas(Modifier.size(10.dp)) {
        drawCircle(color, size.minDimension / 2f)
        val w = size.width
        val h = size.height
        drawLine(
            Color(0xFFFFFCF8), Offset(w * .24f, h * .52f), Offset(w * .43f, h * .70f),
            strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round,
        )
        drawLine(
            Color(0xFFFFFCF8), Offset(w * .43f, h * .70f), Offset(w * .78f, h * .32f),
            strokeWidth = 1.5.dp.toPx(), cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun QizhiBreathingDot(color: Color, reduced: Boolean) {
    val alpha = if (reduced) 1f else rememberInfiniteTransition(label = "栖枝顶部细丝呼吸").animateFloat(
        .42f, 1f, infiniteRepeatable(tween(900, easing = CubicBezierEasing(.4f, 0f, .2f, 1f)), RepeatMode.Reverse), label = "呼吸",
    ).value
    Canvas(Modifier.size(8.dp)) {
        drawCircle(color.copy(alpha = .16f), 4.dp.toPx())
        drawCircle(color.copy(alpha = alpha), 2.6.dp.toPx())
    }
}

@Composable
private fun QizhiChevron(up: Boolean, color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val stroke = 1.3.dp.toPx()
        val y1 = if (up) this.size.height * .34f else this.size.height * .62f
        val y2 = if (up) this.size.height * .62f else this.size.height * .34f
        drawLine(color, Offset(this.size.width * .22f, y2), Offset(this.size.width * .5f, y1), stroke, StrokeCap.Round)
        drawLine(color, Offset(this.size.width * .78f, y2), Offset(this.size.width * .5f, y1), stroke, StrokeCap.Round)
    }
}

@Composable
private fun QizhiLiveSteps(steps: List<QizhiLiveStep>, reduced: Boolean, pine: Color) {
    val paper = Paper
    val muted = Muted
    val ripple = if (!reduced) rememberInfiniteTransition(label = "栖枝细丝水波").animateFloat(
        0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing)), label = "水波",
    ).value else .35f
    Column(Modifier.fillMaxWidth().testTag("qizhi-live-steps")) {
        steps.forEachIndexed { index, step ->
            key(index) {
                val running = !step.done
                val done = step.done
                val badgeProgress = rememberHollowStepProgress(if (done) StepBadgeKind.DONE else null, reduced)
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).testTag("qizhi-live-step-$index")) {
                    Box(Modifier.width(18.dp).fillMaxHeight()) {
                        Canvas(Modifier.fillMaxSize()) {
                            val cx = size.width / 2f
                            val cy = 9.dp.toPx()
                            val c = Offset(cx, cy)
                            if (index > 0 || index < steps.lastIndex) {
                                drawLine(
                                    pine.copy(alpha = .48f),
                                    Offset(cx, if (index == 0) cy else 0f),
                                    Offset(cx, if (index == steps.lastIndex) cy else size.height),
                                    strokeWidth = 1.dp.toPx(),
                                )
                            }
                            when {
                                done -> drawHollowStepBadge(StepBadgeKind.DONE, pine, paper, badgeProgress, center = c)
                                running -> {
                                    drawCircle(paper, 7.6.dp.toPx(), c)
                                    if (reduced) drawCircle(pine, 3.2.dp.toPx(), c)
                                    else drawQizhiRipple(pine, ripple, c)
                                }
                                else -> {
                                    drawCircle(paper, 7.6.dp.toPx(), c)
                                    drawCircle(muted.copy(alpha = .55f), 3.dp.toPx(), c, style = Stroke(1.5.dp.toPx()))
                                }
                            }
                        }
                    }
                    Spacer(Modifier.width(9.dp))
                    Row(
                        Modifier.weight(1f).heightIn(min = 18.dp)
                            .padding(bottom = if (index < steps.lastIndex) 8.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (done) "已${step.label}" else "正在${step.label}…",
                            Modifier.weight(1f).testTag("qizhi-live-step-label-$index"),
                            color = if (running) Ink else Muted,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (done) Text(
                            "完成", Modifier.testTag("qizhi-live-step-count-$index"),
                            color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawQizhiRipple(color: Color, phase: Float, center: Offset) {
    val base = 3.dp.toPx()
    drawCircle(
        color = color.copy(alpha = .28f * (1f - phase)),
        radius = base + phase * 4.dp.toPx(),
        center = center,
        style = Stroke(width = 1.dp.toPx()),
    )
    drawCircle(color, base, center)
}

private fun formatQizhiImageSize(bytes: Long): String = when {
    bytes >= 1_000_000L -> String.format(java.util.Locale.ROOT, "%.1fM", bytes / 1_000_000.0)
    bytes >= 1_000L -> "${bytes / 1_000L}K"
    else -> "${bytes}B"
}

@Composable
private fun QizhiImageIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(20.dp)) {
        val stroke = 1.5.dp.toPx()
        drawRoundRect(color = color, topLeft = Offset(size.width * .13f, size.height * .20f), size = Size(size.width * .74f, size.height * .62f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(3.dp.toPx()), style = Stroke(stroke))
        drawCircle(color, 1.6.dp.toPx(), Offset(size.width * .37f, size.height * .42f))
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * .20f, size.height * .73f);lineTo(size.width * .43f, size.height * .55f)
            lineTo(size.width * .58f, size.height * .68f);lineTo(size.width * .70f, size.height * .56f);lineTo(size.width * .84f, size.height * .70f)
        }
        drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun QizhiComposer(
    draft: TextFieldValue,
    onDraftChange: (TextFieldValue) -> Unit,
    busy: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    images: List<QizhiDraftImage> = emptyList(),
    onPickImage: (() -> Unit)? = null,
    onRemoveImage: (Int) -> Unit = {},
    onPreviewImage: (File) -> Unit = {},
    onPasteImages: ((List<Uri>) -> Unit)? = null,
    imageNotice: String = "",
    onDismissImageNotice: () -> Unit = {},
    trayOpen: Boolean = false,
    onToggleTray: (() -> Unit)? = null,
    onFocused: (Boolean) -> Unit = {},
    importingImages: Boolean = false,
) {
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val dark = Paper.luminance() < .5f
    val shape = RoundedCornerShape(24.dp)
    val interaction = remember { MutableInteractionSource() }
    val canAdd = !busy && images.size < MAX_QIZHI_IMAGES
    val receiver = remember(onPasteImages) {
        onPasteImages?.let { paste ->
            object : ReceiveContentListener {
                override fun onReceive(content: TransferableContent): TransferableContent? {
                    val clip = content.clipEntry.clipData
                    val uris = mutableListOf<Uri>()
                    var hasText = false
                    for (i in 0 until clip.itemCount) {
                        val item = clip.getItemAt(i)
                        (item.uri ?: item.intent?.data)?.let { uris += it }
                        if (item.text?.toString()?.isNotBlank() == true || item.htmlText?.isNotBlank() == true) hasText = true
                    }
                    if (uris.isEmpty()) return content
                    paste(uris)
                    return if (hasText) content else null
                }
            }
        }
    }
    val receiveModifier = if (receiver != null) Modifier.contentReceiver(receiver) else Modifier
    Column(Modifier.fillMaxWidth()) {
        if (imageNotice.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp).clip(RoundedCornerShape(50))
                    .background(SelectedBackground).clickable(role = Role.Button, onClick = onDismissImageNotice)
                    .testTag("qizhi-image-notice").padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(imageNotice, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall, color = Ink)
                Text("知道了", style = MaterialTheme.typography.labelSmall, color = Muted)
            }
        }
        if (images.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 4.dp).testTag("qizhi-pending-images"),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                images.forEachIndexed { index, image ->
                    Box(Modifier.size(60.dp)) {
                        Box(
                            Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)).background(Line.copy(alpha = .25f))
                                .clickable(enabled = !busy, role = Role.Button) { onPreviewImage(image.file) }
                                .testTag("qizhi-pending-image-$index"),
                        ) {
                            ChatSourcePicture(ImageSource(image.file), Modifier.fillMaxSize(), "待发送截图 ${index + 1}", ContentScale.Crop)
                        }
                        Box(
                            Modifier.align(Alignment.BottomStart).padding(4.dp).clip(RoundedCornerShape(4.dp))
                                .background(Color.Black.copy(alpha = .58f)).padding(horizontal = 4.dp, vertical = 1.dp)
                                .testTag("qizhi-pending-image-size-$index"),
                        ) {
                            Text(formatQizhiImageSize(image.sizeBytes), color = Color.White, fontSize = 9.sp, lineHeight = 10.sp, maxLines = 1)
                        }
                        Box(
                            Modifier.align(Alignment.TopEnd).size(24.dp).clickable(enabled = !busy, role = Role.Button) { onRemoveImage(index) }
                                .testTag("qizhi-pending-image-remove-$index").semantics { contentDescription = "移除待发送截图" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(17.dp).clip(CircleShape).background(Color.Black.copy(alpha = .58f)), contentAlignment = Alignment.Center) {
                                Text("×", color = Color.White, fontSize = 12.sp, lineHeight = 12.sp)
                            }
                        }
                    }
                }
                if (images.size < MAX_QIZHI_IMAGES) {
                    val line = Muted.copy(alpha = .55f)
                    Box(
                        Modifier.size(60.dp).clip(RoundedCornerShape(10.dp)).background(Paper.copy(alpha = .6f))
                            .clickable(enabled = canAdd, role = Role.Button) { onPickImage?.invoke() }
                            .testTag("qizhi-pending-image-add"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(Modifier.fillMaxSize()) {
                            drawRoundRect(color = line, cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                                style = Stroke(1.1.dp.toPx(), pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8f, 6f))))
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("＋", color = Muted, fontSize = 18.sp, lineHeight = 19.sp)
                            Text("${images.size}/$MAX_QIZHI_IMAGES", color = Muted, fontSize = 10.sp, lineHeight = 11.sp)
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().testTag("qizhi-composer").padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).shadow(
                    2.dp, shape,
                    ambientColor = Ink.copy(alpha = if (dark) .22f else .06f),
                    spotColor = Ink.copy(alpha = if (dark) .28f else .10f),
                ).background(Paper, shape).border(1.dp, if (focused) Outline.copy(alpha = .55f) else Line, shape)
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                // Main-chat matching plus button.
                val plusMuted = Muted
                Box(
                    Modifier.size(48.dp).clip(CircleShape)
                        .clickable(enabled = canAdd, role = Role.Button) { onPickImage?.invoke() }
                        .testTag("qizhi-pick-image").semantics { contentDescription = "添加截图" },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(36.dp).clip(CircleShape)
                            .background(plusMuted.copy(alpha = if (canAdd) .07f else .03f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(Modifier.size(18.dp)) {
                            val stroke = 1.8.dp.toPx()
                            val c = if (canAdd) plusMuted else plusMuted.copy(alpha = .36f)
                            drawLine(c, Offset(size.width / 2f, 1.5.dp.toPx()), Offset(size.width / 2f, size.height - 1.5.dp.toPx()), stroke, StrokeCap.Round)
                            drawLine(c, Offset(1.5.dp.toPx(), size.height / 2f), Offset(size.width - 1.5.dp.toPx(), size.height / 2f), stroke, StrokeCap.Round)
                        }
                    }
                }
                BasicTextField(
                    draft, onDraftChange,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).focusRequester(focus)
                        .onFocusChanged {
                            focused = it.hasFocus
                            onFocused(it.hasFocus)
                        }.testTag("qizhi-input")
                        .then(receiveModifier)
                        .semantics { contentDescription = "向栖枝提问" },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    maxLines = 4, singleLine = false, interactionSource = interaction,
                    cursorBrush = SolidColor(GreenText),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { if (!busy && !importingImages && (draft.text.isNotBlank() || images.isNotEmpty())) onSend() }),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 4.dp, end = 4.dp, top = 11.dp, bottom = 11.dp), contentAlignment = Alignment.CenterStart) {
                            if (draft.text.isEmpty()) Text(if (images.isEmpty()) "问问栖枝…" else "说说想问截图的什么…", style = MaterialTheme.typography.bodyLarge, color = Muted.copy(alpha = .58f), maxLines = 1)
                            inner()
                        }
                    },
                )
                if (onToggleTray != null) {
                    val trayInk = if (trayOpen) Ink else Muted
                    Box(
                        Modifier.size(48.dp).clip(CircleShape)
                            .clickable(enabled = !busy, role = Role.Button, onClick = onToggleTray)
                            .testTag("qizhi-stickers").semantics { contentDescription = "表情包" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(36.dp).clip(CircleShape)
                                .background(if (trayOpen) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(22.dp)) {
                                val sx = size.width / 24f
                                val sy = size.height / 24f
                                val pen = 1.75f * sx
                                drawCircle(trayInk, 9.2f * sx, Offset(12f * sx, 12f * sy), style = Stroke(pen))
                                drawCircle(trayInk, 1.05f * sx, Offset(8.8f * sx, 10.2f * sy))
                                drawCircle(trayInk, 1.05f * sx, Offset(15.2f * sx, 10.2f * sy))
                                val smile = androidx.compose.ui.graphics.Path().apply {
                                    moveTo(8.6f * sx, 14.3f * sy)
                                    cubicTo(9.5f * sx, 15.8f * sy, 10.7f * sx, 16.4f * sy, 12f * sx, 16.4f * sy)
                                    cubicTo(13.3f * sx, 16.4f * sy, 14.5f * sx, 15.8f * sy, 15.4f * sx, 14.3f * sy)
                                }
                                drawPath(smile, trayInk, style = Stroke(pen, cap = StrokeCap.Round))
                            }
                        }
                    }
                }
                QizhiSendFace(draft.text.isNotBlank() || images.isNotEmpty(), busy, importingImages, dark, onSend, onStop)
            }
        }
    }
}

@Composable
private fun QizhiSendFace(hasContent: Boolean, busy: Boolean, importingImages: Boolean, dark: Boolean, onSend: () -> Unit, onStop: () -> Unit) {
    val reduced = (rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) == 0f
    val weChat = if (dark) Color(0xFF19B865) else Color(0xFF07C160)
    val stopFace = if (dark) Color(0xFF573A38) else Color(0xFFF1D6D2)
    val stopIcon = if (dark) Color(0xFFE9B6B1) else Color(0xFF915753)
    val enabled = if (busy) true else hasContent && !importingImages
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val faceScale by animateFloatAsState(
        if (pressed && enabled) .94f else 1f,
        if (reduced) snap() else tween(140, easing = CubicBezierEasing(.22f, 1f, .36f, 1f)),
        label = "栖枝发送按钮",
    )
    val faceColor by animateColorAsState(
        when {
            busy && pressed -> stopFace.copy(alpha = .86f)
            busy -> stopFace
            !enabled -> weChat.copy(alpha = if (dark) .32f else .28f)
            pressed -> weChat.copy(alpha = .86f)
            else -> weChat
        },
        if (reduced) snap() else tween(120), label = "栖枝发送底色",
    )
    val fontScale = LocalDensity.current.fontScale
    val sendTextSize = (13.5f * fontScale.coerceAtMost(1.22f) / fontScale).sp
    Box(
        Modifier.then(if (busy) Modifier.size(48.dp) else Modifier.height(48.dp).widthIn(min = 56.dp))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button) {
                if (busy) onStop() else onSend()
            }
            .testTag(if (busy) "qizhi-stop" else "qizhi-send")
            .semantics { contentDescription = if (busy) "停止请求" else "发送" }
            .then(if (busy) Modifier else Modifier.padding(start = 2.dp, end = 6.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            Box(
                Modifier.size(36.dp).scale(faceScale).clip(CircleShape).background(faceColor).testTag("qizhi-send-face"),
                contentAlignment = Alignment.Center,
            ) { Box(Modifier.size(11.dp).clip(RoundedCornerShape(3.dp)).background(stopIcon)) }
        } else {
            Box(
                Modifier.height(36.dp).widthIn(min = 52.dp).scale(faceScale)
                    .clip(RoundedCornerShape(18.dp)).background(faceColor).testTag("qizhi-send-face").padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "发送", fontSize = sendTextSize,
                    lineHeight = (13.5f * fontScale.coerceAtMost(1.22f) / fontScale + 4f).sp,
                    fontWeight = FontWeight.SemiBold, color = Color.White.copy(alpha = if (enabled) 1f else .72f),
                    maxLines = 1, softWrap = false,
                )
            }
        }
    }
}
