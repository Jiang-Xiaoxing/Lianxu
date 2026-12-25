package app.lianxu.independent

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** 8 款克制清透水晶色系（浅/深双模式精调通透感与柔和光晕）。 */
internal enum class RoleTagTone(
    val id: String,
    val label: String,
    val lightCore: Color,
    val lightText: Color,
    val darkCore: Color,
    val darkText: Color,
) {
    ROSE("rose", "冰透蔷薇", Color(0xFFCF6F84), Color(0xFF3D362F), Color(0xFFDF8B9E), Color(0xFFDED7CC)),
    AMBER("amber", "蜜珀琉璃", Color(0xFFCE913E), Color(0xFF3D362F), Color(0xFFE0AC62), Color(0xFFDED7CC)),
    AZURE("azure", "海盐冰蓝", Color(0xFF5C94C4), Color(0xFF3D362F), Color(0xFF7FAFD8), Color(0xFFDED7CC)),
    JADE("jade", "青提冰釉", Color(0xFF589A74), Color(0xFF3D362F), Color(0xFF78B692), Color(0xFFDED7CC)),
    IRIS("iris", "暮光紫晶", Color(0xFF8978BC), Color(0xFF3D362F), Color(0xFFA798D4), Color(0xFFDED7CC)),
    CORAL("coral", "晚霞赤琉", Color(0xFFD4735E), Color(0xFF3D362F), Color(0xFFE39280), Color(0xFFDED7CC)),
    TEAL("teal", "松石冰泉", Color(0xFF489B9B), Color(0xFF3D362F), Color(0xFF6BB7B7), Color(0xFFDED7CC)),
    SMOKE("smoke", "烟晶月灰", Color(0xFF818691), Color(0xFF3D362F), Color(0xFFA0A5B0), Color(0xFFDED7CC));

    companion object {
        val ids: Set<String> = entries.map { it.id }.toSet()
        fun byId(id: String?): RoleTagTone? = entries.firstOrNull { it.id == id }
        fun defaultFor(tag: String, index: Int): RoleTagTone {
            val seed = (tag.hashCode() + index * 3) and 0x7fffffff
            return entries[(index + seed % 2) % entries.size].let {
                if (index < entries.size && tag.isNotBlank()) entries[seed % entries.size] else it
            }
        }
    }
}

/**
 * 方案 B · 清透水晶 ＋ 流光色珠：
 * 1) 统一清透水玻璃底色与极细中性发丝边；2) 左缘径向柔和色彩晕染 + 顶缘 0.6dp 微光内边；3) 左侧 10dp 柔光圆珠（6dp 实心珠）。
 */
@Composable
internal fun RoleCardTagPill(
    text: String,
    tone: RoleTagTone,
    modifier: Modifier = Modifier,
    selectedRing: Boolean = false,
    onRemove: (() -> Unit)? = null,
    removeTag: String = "",
    onClick: (() -> Unit)? = null,
) {
    val dark = Paper.luminance() < 0.5f
    val core = if (dark) tone.darkCore else tone.lightCore
    val ink = if (dark) tone.darkText else tone.lightText
    val bgColor = if (dark) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.58f)
    val borderColor = when {
        selectedRing -> core.copy(alpha = if (dark) 0.75f else 0.72f)
        dark -> Color.White.copy(alpha = 0.11f)
        else -> Color(0xFF827668).copy(alpha = 0.19f)
    }
    val glowAlpha = if (dark) 0.20f else 0.14f
    val topEdgeColor = if (dark) Color.White.copy(alpha = 0.11f) else Color.White.copy(alpha = 0.85f)

    Row(
        modifier
            .clip(CircleShape)
            .background(bgColor, CircleShape)
            .border(width = if (selectedRing) 1.4.dp else 0.6.dp, color = borderColor, shape = CircleShape)
            .drawWithContent {
                val h = size.height
                val w = size.width
                val cx = 12.dp.toPx()
                val cy = h / 2f
                val glowRadius = maxOf(w * 0.48f, 36.dp.toPx())
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(core.copy(alpha = glowAlpha), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = Offset(cx, cy),
                )
                val insetX = h * 0.32f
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
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 9.dp, end = if (onRemove != null) 8.dp else 11.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.5.dp),
    ) {
        Canvas(Modifier.size(10.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(core.copy(alpha = 0.48f), Color.Transparent),
                    center = center,
                    radius = 5.dp.toPx(),
                ),
                radius = 5.dp.toPx(),
                center = center,
            )
            drawCircle(
                color = core,
                radius = 3.dp.toPx(),
                center = center,
            )
        }
        Text(
            text,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
            color = ink,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onRemove != null) {
            Text(
                "×",
                Modifier.clickable(role = Role.Button, onClick = onRemove)
                    .then(if (removeTag.isNotEmpty()) Modifier.testTag(removeTag) else Modifier)
                    .padding(horizontal = 2.dp),
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                color = ink.copy(alpha = 0.75f),
            )
        }
    }
}

@Composable
internal fun RoleTagToneBead(
    tone: RoleTagTone,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val dark = Paper.luminance() < 0.5f
    val core = if (dark) tone.darkCore else tone.lightCore
    Box(
        modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(if (dark) Color.White.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.72f), CircleShape)
            .border(
                width = if (selected) 1.6.dp else 0.8.dp,
                color = if (selected) core.copy(alpha = 0.85f) else Color.White.copy(alpha = if (dark) 0.24f else 0.88f),
                shape = CircleShape,
            )
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick)
            .testTag("role-tag-tone-${tone.id}"),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(16.dp)) {
            val center = Offset(size.width / 2f, size.height / 2f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(core.copy(alpha = 0.34f), Color.Transparent),
                    center = center,
                    radius = 8.dp.toPx(),
                ),
                radius = 8.dp.toPx(),
                center = center,
            )
            drawCircle(
                color = core.copy(alpha = 0.90f),
                radius = 6.dp.toPx(),
                center = center,
            )
        }
    }
}
