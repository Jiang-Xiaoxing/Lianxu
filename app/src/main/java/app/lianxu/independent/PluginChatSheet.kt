package app.lianxu.independent

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun PluginChatSheet(
    plugin: InstalledPlugin,
    rootDir: java.io.File,
    vault: PluginVault?,
    registry: PluginRegistry,
    roleId: String?,
    onDismiss: () -> Unit,
    onProposeDraft: (String) -> Unit,
) {
    val context = LocalContext.current
    val dark = Paper.luminance() < .5f
    var renderGone by remember(plugin.id, roleId, dark) { mutableStateOf(false) }
    var reloadKey by remember(plugin.id, roleId, dark) { mutableIntStateOf(0) }
    val frozenGen = plugin.installGen
    val frozenRoleGen = remember(plugin.id, roleId, reloadKey) {
        roleId?.let { registry.roleBindings(it).roleBindingGen } ?: 0L
    }
    val guard: () -> Boolean = remember(plugin.id, roleId, frozenGen, frozenRoleGen) {
        {
            val live = registry.get(plugin.id)
            val roleOk = roleId == null || registry.roleBindings(roleId).let {
                it.roleBindingGen == frozenRoleGen && plugin.id in it.enabledPluginIds
            }
            live != null && live.enabled && live.installGen == frozenGen && roleOk
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true),
    ) {
        Box(
            Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = if (dark) .46f else .24f))
                .clickable(onClick = onDismiss),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth().fillMaxHeight(.80f)
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Chrome)
                    .clickable(enabled = false) {}
                    .testTag("plugin-chat-sheet"),
            ) {
                Row(
                    Modifier.fillMaxWidth().background(Paper).padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        plugin.manifest.ui?.title?.ifBlank { plugin.manifest.name } ?: plugin.manifest.name,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SoftTextButton(onClick = onDismiss, modifier = Modifier.testTag("plugin-chat-sheet-close")) {
                        Text("收起", color = GreenText, style = MaterialTheme.typography.labelLarge)
                    }
                }
                HorizontalDivider(color = Line, thickness = .5.dp)

                if (renderGone) {
                    Column(
                        Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("页面已断开", style = MaterialTheme.typography.titleSmall, color = Ink)
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SoftOutlinedButton({ renderGone = false; reloadKey++ }) { Text("重新加载") }
                            SoftTextButton(onDismiss) { Text("关闭") }
                        }
                    }
                } else {
                    key(reloadKey, dark) {
                        val surface = remember(plugin.id, roleId, dark, reloadKey) {
                            PluginWebSurface(
                                context = context,
                                plugin = plugin,
                                rootDir = rootDir,
                                roleId = roleId,
                                darkMode = dark,
                                vault = vault,
                                guard = guard,
                                onProposeDraft = { text ->
                                    onProposeDraft(text)
                                    onDismiss()
                                },
                                onClose = onDismiss,
                                onToast = { msg ->
                                    if (msg.isNotBlank()) Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                },
                                onRenderGone = { renderGone = true },
                            )
                        }
                        DisposableEffect(surface) {
                            onDispose { surface.destroy() }
                        }
                        AndroidView(
                            factory = { surface.view },
                            modifier = Modifier.fillMaxSize().testTag("plugin-chat-webview"),
                        )
                    }
                }
            }
        }
    }
}
