package app.lianxu.independent

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 日常聊天顶栏（风格 1）：左侧干净只留返回与角色名（不画尖括号），
 * 右侧为无框轻字「剧场」（仅开启小剧场时）、「工具」与最右微信风无框三小点「•••」进角色资料页。
 */
@Composable
internal fun ChatTopBar(
    name: String,
    typing: Boolean,
    theaterEnabled: Boolean,
    toolsOpen: Boolean,
    onBack: () -> Unit,
    onOpenRole: () -> Unit,
    onTools: () -> Unit,
    speaking: Boolean = false,
    theater: @Composable (Modifier) -> Unit,
) {
    val statusText = when {
        speaking -> "对方正在说话…"
        typing -> "对方正在输入…"
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).background(ChatBarBackground)
            .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SoftIconButton(
            onClick = onBack,
            modifier = Modifier.size(UiSpace.action).testTag("back").semantics { contentDescription = "返回" },
        ) { ControlIcon("back", Ink) }
        Column(Modifier.weight(1f).padding(start = 2.dp, end = 6.dp)) {
            Text(
                name,
                Modifier.testTag("chat-title"),
                style = MaterialTheme.typography.titleLarge,
                color = Ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusText != null) {
                TypingLabel(
                    Modifier.testTag("chat-status"),
                    MaterialTheme.typography.bodySmall,
                    statusText,
                    maxLines = 2,
                )
            }
        }
        ChatHeaderActionGroup(name, theaterEnabled, toolsOpen, onTools, onOpenRole) { theater(it) }
    }
}

/** 右侧无框轻排版：剧场（可选）、工具、以及统一进资料页的三小点「•••」。 */
@Composable
private fun ChatHeaderActionGroup(
    name: String,
    theaterEnabled: Boolean,
    toolsOpen: Boolean,
    onTools: () -> Unit,
    onOpenRole: () -> Unit,
    theater: @Composable (Modifier) -> Unit,
) {
    val quietInk = chatHeaderQuietInk()
    Row(
        Modifier.heightIn(min = 48.dp).testTag("chat-header-actions"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (theaterEnabled) {
            theater(Modifier.testTag("chat-theater-entry"))
        }
        ChatHeaderButton(
            onClick = onTools,
            modifier = Modifier.testTag("chat-tools")
                .semantics { contentDescription = if (toolsOpen) "收起工具" else "展开工具" },
        ) {
            Text(
                "工具",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (toolsOpen) FontWeight.SemiBold else FontWeight.Medium,
                color = if (toolsOpen) MaterialTheme.colorScheme.primary else quietInk,
                maxLines = 1,
            )
        }
        BareDotsButton(
            onClick = onOpenRole,
            description = "$name，角色资料",
            modifier = Modifier.testTag("chat-role-detail"),
        )
    }
}

/** 右侧无框按钮共用柔和墨色，确保「剧场」与「工具」视觉同色。 */
@Composable
internal fun chatHeaderQuietInk(): Color = if (Paper.luminance() < .5f) Ink.copy(alpha = .86f) else Color(0xFF544A41)

/** 微信风无框水平三小点，全 App 统一用于进入当前会话的资料或设置页。 */
@Composable
internal fun BareDotsButton(
    onClick: () -> Unit,
    description: String,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val depth = pressDepth(source)
    val ink = Ink
    Box(
        modifier.size(48.dp).clip(CircleShape)
            .clickable(source, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(
            Modifier.width(19.dp).height(6.dp).graphicsLayer {
                scaleX = 1f - .08f * depth.value
                scaleY = scaleX
            },
        ) {
            val r = 1.8.dp.toPx()
            val gap = 3.8.dp.toPx()
            val cy = size.height / 2f
            val step = r * 2f + gap
            val startX = (size.width - step * 2f) / 2f
            for (i in 0..2) drawCircle(ink, r, Offset(startX + i * step, cy))
        }
    }
}

/** 单独绘制轻触反馈，触摸范围不小于 48dp。 */
@Composable
internal fun ChatHeaderButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val depth = pressDepth(source)
    val wash = if (Paper.luminance() < .5f) Color.White.copy(alpha = .12f) else Color(0x2E755334)
    Box(
        modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(CircleShape)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .drawBehind { drawRect(wash.copy(alpha = wash.alpha * depth.value.coerceIn(0f, 1f))) },
        contentAlignment = Alignment.Center,
    ) {
        Row(Modifier.padding(horizontal = 10.dp).graphicsLayer {
            scaleX = 1f - .071f * depth.value
            scaleY = scaleX
        }, verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/** 双滑杆图形，和设置里的工具入口一致。 */
@Composable
internal fun SlidersIcon(color: Color, box: Dp = 18.dp) {
    Canvas(Modifier.size(box)) {
        val pen = 1.7.dp.toPx()
        val upper = size.height * .32f
        val lower = size.height * .68f
        drawLine(color, Offset(0f, upper), Offset(size.width, upper), pen, StrokeCap.Round)
        drawLine(color, Offset(0f, lower), Offset(size.width, lower), pen, StrokeCap.Round)
        drawCircle(color, 2.1.dp.toPx(), Offset(size.width * .35f, upper))
        drawCircle(color, 2.1.dp.toPx(), Offset(size.width * .68f, lower))
    }
}
