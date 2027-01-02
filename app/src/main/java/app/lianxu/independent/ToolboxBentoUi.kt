package app.lianxu.independent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class OfficialSampleSpec(
    val id: String,
    val name: String,
    val tags: String,
    val icon: String,
    val tone: String,
    val testTag: String,
    val assetPath: String,
    val displayName: String,
    val sha256: String,
)

internal val officialSamples: List<OfficialSampleSpec> = listOf(
    OfficialSampleSpec(
        id = OfficialPlugins.DAILY_DIARY_ID,
        name = "每日日记",
        tags = "全屏手账 · 定时整理",
        icon = "edit",
        tone = "diary",
        testTag = "install-official-daily-diary",
        assetPath = OfficialPlugins.DAILY_DIARY_ASSET,
        displayName = OfficialPlugins.DAILY_DIARY_DISPLAY_NAME,
        sha256 = OfficialPlugins.DAILY_DIARY_SHA256,
    ),
    OfficialSampleSpec(
        id = OfficialPlugins.QUOTE_BOOK_ID,
        name = "心动金句本",
        tags = "长按消息收藏 · 暖纸抽屉",
        icon = "heart",
        tone = "quote",
        testTag = "install-official-quote-book",
        assetPath = OfficialPlugins.QUOTE_BOOK_ASSET,
        displayName = OfficialPlugins.QUOTE_BOOK_DISPLAY_NAME,
        sha256 = OfficialPlugins.QUOTE_BOOK_SHA256,
    ),
    OfficialSampleSpec(
        id = OfficialPlugins.ANNIVERSARY_ID,
        name = "纪念日倒数",
        tags = "资料页摘要 · 零模型纯本地",
        icon = "clock",
        tone = "anniversary",
        testTag = "install-official-anniversary",
        assetPath = OfficialPlugins.ANNIVERSARY_ASSET,
        displayName = OfficialPlugins.ANNIVERSARY_DISPLAY_NAME,
        sha256 = OfficialPlugins.ANNIVERSARY_SHA256,
    ),
)

internal data class BentoTileData(
    val key: String,
    val title: String,
    val status: String,
    val icon: String,
    val tone: String,
    val active: Boolean,
    val testTag: String,
    val semantics: Modifier = Modifier,
    val onClick: () -> Unit,
)

internal fun bentoToneColors(tone: String, dark: Boolean): Pair<Color, Color> = when (tone) {
    "diary" -> if (dark) Color(0xFF26352B) to Color(0xFF8EC29E) else Color(0xFFE5EFE8) to Color(0xFF3F6B4E)
    "quote" -> if (dark) Color(0xFF3B2826) to Color(0xFFE39C94) else Color(0xFFF8E7E4) to Color(0xFFB4564C)
    "anniversary" -> if (dark) Color(0xFF332B3A) to Color(0xFFC7AEE0) else Color(0xFFEEE6F3) to Color(0xFF6F5685)
    "external" -> if (dark) Color(0xFF24313E) to Color(0xFF8CB9E3) else Color(0xFFE4EEF7) to Color(0xFF3D6A96)
    "eye" -> if (dark) Color(0xFF332B36) to Color(0xFFC7AED4) else Color(0xFFEEE6F0) to Color(0xFF6D5478)
    "media" -> if (dark) Color(0xFF2A303A) to Color(0xFFA9BDD9) else Color(0xFFE7EAF1) to Color(0xFF506684)
    else -> if (dark) Color(0xFF3A2E24) to Color(0xFFE2B48D) else Color(0xFFF2E7DC) to Color(0xFF8A5C38)
}

internal fun pluginTone(plugin: InstalledPlugin): String {
    val id = plugin.id.lowercase()
    return when {
        "diary" in id -> "diary"
        "quote" in id -> "quote"
        "anniversary" in id -> "anniversary"
        plugin.sourceKind == PluginSourceKind.MARKDOWN -> "diary"
        else -> "default"
    }
}

internal fun pluginIcon(plugin: InstalledPlugin): String {
    val id = plugin.id.lowercase()
    return when {
        "diary" in id -> "edit"
        "quote" in id -> "heart"
        "anniversary" in id -> "clock"
        plugin.sourceKind == PluginSourceKind.MARKDOWN -> "memory"
        plugin.manifest.ui != null -> "chat"
        else -> "plug"
    }
}

@Composable
internal fun ToolboxAddButton(onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "添加扩展" }
            .testTag("toolbox-add-button"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(34.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            ControlIcon("plus", MaterialTheme.colorScheme.onPrimary, 17.dp)
        }
    }
}

@Composable
internal fun ToolboxSectionHeader(title: String, trailing: String) {
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = Muted)
        Text(trailing, style = MaterialTheme.typography.labelSmall, color = Muted.copy(alpha = .82f))
    }
}

@Composable
internal fun ToolboxBentoRow(
    left: BentoTileData,
    right: BentoTileData?,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(bottom = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BentoTile(
            tile = left,
            modifier = Modifier.weight(1f),
        )
        if (right != null) {
            BentoTile(
                tile = right,
                modifier = Modifier.weight(1f),
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
internal fun BentoTile(
    tile: BentoTileData,
    modifier: Modifier = Modifier,
) {
    val dark = Paper.luminance() < .5f
    val shape = RoundedCornerShape(18.dp)
    val (iconBg, iconFg) = bentoToneColors(tile.tone, dark)
    val containerColor = when {
        tile.active -> Paper
        dark -> Paper.copy(alpha = .52f)
        else -> Paper.copy(alpha = .58f)
    }
    val borderColor = if (tile.active) Line else Line.copy(alpha = if (dark) .55f else .65f)
    val borderWidth = if (tile.active) 1.dp else 0.6.dp
    val shadowElev = if (tile.active && !dark) 1.5.dp else 0.dp
    val dotColor = if (tile.active) ConfigSuccess else Muted.copy(alpha = .42f)
    val statusColor = if (tile.active) GreenText else Muted

    Column(
        modifier
            .heightIn(min = 104.dp)
            .shadow(shadowElev, shape, clip = false)
            .clip(shape)
            .background(containerColor)
            .border(borderWidth, borderColor, shape)
            .clickable(role = Role.Button, onClick = tile.onClick)
            .testTag(tile.testTag)
            .then(tile.semantics)
            .padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(iconBg),
                contentAlignment = Alignment.Center,
            ) {
                ControlIcon(tile.icon, iconFg, 18.dp)
            }
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
        }
        Spacer(Modifier.height(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                tile.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (tile.active) Ink else Ink.copy(alpha = .78f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                tile.status,
                style = MaterialTheme.typography.labelSmall,
                color = statusColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun ToolboxEmptyInstalledTile(onClick: () -> Unit) {
    val border = Line
    Box(
        Modifier.fillMaxWidth()
            .padding(bottom = 10.dp)
            .heightIn(min = 76.dp)
            .clip(RoundedCornerShape(18.dp))
            .drawBehind {
                drawRoundRect(
                    border,
                    cornerRadius = CornerRadius(18.dp.toPx()),
                    style = Stroke(1.4.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
                )
            }
            .clickable(role = Role.Button, onClick = onClick)
            .testTag("toolbox-empty-add")
            .padding(horizontal = 16.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ControlIcon("plus", Muted, 16.dp)
            Text("添加扩展或体验官方案例", style = MaterialTheme.typography.bodyMedium, color = Muted)
        }
    }
}

@Composable
internal fun ToolboxAddExtensionSheet(
    installedIds: Set<String>,
    externalEnabled: Boolean,
    importEnabled: Boolean,
    onClose: () -> Unit,
    onImportFile: () -> Unit,
    onOpenExternal: () -> Unit,
    onOpenDevGuide: () -> Unit,
    onInstallSample: (OfficialSampleSpec) -> Unit,
    onOpenInstalled: (String) -> Unit,
) {
    val dark = Paper.luminance() < .5f
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = if (dark) .45f else .22f))
                .clickable(onClick = onClose),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Paper)
                    .clickable(enabled = false) {}
                    .padding(horizontal = 20.dp, vertical = 18.dp)
                    .testTag("toolbox-add-sheet"),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("添加扩展", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink)
                    SoftTextButton(onClose) { Text("关闭", color = Muted) }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AddQuickEntryCard(
                        title = "导入文件",
                        caption = ".zip / .md",
                        icon = "attach",
                        tone = "default",
                        enabled = importEnabled,
                        testTag = "import-open-plugin",
                        modifier = Modifier.weight(1f),
                        onClick = onImportFile,
                    )
                    AddQuickEntryCard(
                        title = "B 站 / MCP",
                        caption = "外部工具",
                        icon = "plug",
                        tone = "external",
                        enabled = externalEnabled,
                        testTag = "add-external-tool",
                        modifier = Modifier.weight(1f),
                        onClick = onOpenExternal,
                    )
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("官方案例", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = Muted)
                    Box(
                        Modifier.clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button, onClick = onOpenDevGuide)
                            .testTag("open-plugin-dev-guide")
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    ) {
                        Text("开发规范 ›", style = MaterialTheme.typography.labelMedium, color = GreenText)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (sample in officialSamples) {
                        val isInstalled = sample.id in installedIds
                        OfficialSampleRow(
                            sample = sample,
                            installed = isInstalled,
                            dark = dark,
                            onClick = {
                                if (isInstalled) onOpenInstalled(sample.id) else onInstallSample(sample)
                            },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

@Composable
private fun AddQuickEntryCard(
    title: String,
    caption: String,
    icon: String,
    tone: String,
    enabled: Boolean,
    testTag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val dark = Paper.luminance() < .5f
    val (bg, fg) = bentoToneColors(tone, dark)
    Row(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Chrome)
            .border(1.dp, Line, RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(testTag)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            ControlIcon(icon, fg, 18.dp)
        }
        Column {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Ink, maxLines = 1)
            Text(caption, style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1)
        }
    }
}

@Composable
private fun OfficialSampleRow(
    sample: OfficialSampleSpec,
    installed: Boolean,
    dark: Boolean,
    onClick: () -> Unit,
) {
    val (bg, fg) = bentoToneColors(sample.tone, dark)
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Chrome)
            .border(1.dp, Line, RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .testTag(sample.testTag)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            ControlIcon(sample.icon, fg, 18.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(sample.name, style = MaterialTheme.typography.titleSmall, color = Ink, maxLines = 1)
            Text(sample.tags, style = MaterialTheme.typography.labelSmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (installed) {
            Box(
                Modifier.clip(CircleShape)
                    .background(Paper)
                    .border(BorderStroke(1.dp, Line), CircleShape)
                    .padding(horizontal = 11.dp, vertical = 5.dp),
            ) {
                Text("已安装", style = MaterialTheme.typography.labelSmall, color = Muted)
            }
        } else {
            Box(
                Modifier.clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text("安装", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary)
            }
        }
    }
}
