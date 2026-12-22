package app.lianxu.independent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BilibiliToolPage(vm: AppState, id: String, state: ToolSettingsUi, tool: ExternalTool) {
    val store = vm.processing.store
    val registry = remember(store) { ToolRegistry(store) }
    val scope = rememberCoroutineScope()
    var auth by remember(store) { mutableStateOf<BilibiliAuthSnapshot?>(null) }
    var authNonce by remember { mutableIntStateOf(0) }
    var removing by rememberSaveable(id) { mutableStateOf(false) }
    var reconnecting by remember(id) { mutableStateOf(false) }
    var checkedWhileDisabled by remember(id, tool.status) { mutableStateOf(false) }
    var qrOpen by rememberSaveable(id) { mutableStateOf(false) }
    val authRev = auth?.rev.orEmpty()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, registry) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) authNonce++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(store, tool.status, authRev, authNonce) {
        auth = withContext(Dispatchers.IO) { registry.bilibiliAuth() }
    }
    LaunchedEffect(state.busy) { if (!state.busy) reconnecting = false }

    val enabled = tool.status != "disabled"
    val authState = auth?.state ?: "none"
    val amber = if (Paper.luminance() < .5f) Color(0xFFE2B17A) else Color(0xFF8E5B28)
    val error = MaterialTheme.colorScheme.error
    fun reloadAuth() { authNonce++ }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("external-detail")) {
        AppTopBar("哔哩哔哩", { vm.back() }, extra = {
            SoftTextButton({ removing = true }, enabled = !state.busy) {
                Text("移除", color = error)
            }
        })
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BiliStatusLine(tool, auth, authState, amber)
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(UiSpace.radius)).background(Paper),
            ) {
                BiliSwitchRow(enabled, state.busy) { next ->
                    reconnecting = next
                    checkedWhileDisabled = false
                    state.run("设置未保存，请检查连接后重试。", { enablePlugin(id, next) }) { reloadAuth() }
                }
                BiliDivider()
                BiliAuthRow(
                    state = if (enabled) authState else "none",
                    name = auth?.name.orEmpty(),
                    busy = state.busy || !enabled,
                    amber = amber,
                    error = error,
                    onScan = { qrOpen = true },
                    onLogout = {
                        state.run("退出失败，请稍后重试。", { logoutBilibili() }) { reloadAuth() }
                    },
                )
                BiliDivider()
                BiliReconnectRow(tool, state.busy, reconnecting) {
                    reconnecting = true
                    checkedWhileDisabled = false
                    if (tool.status == "disabled") {
                        state.run("B 站暂时连不上，可稍后重试。", { checkDisabledBilibili() }) {
                            checkedWhileDisabled = true
                        }
                    } else {
                        state.run("连接失败，请检查服务后重试。", { reconnect(id) }) { reloadAuth() }
                    }
                }
            }
            if (checkedWhileDisabled) {
                Text("检测通过，插件仍未启用。", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
            if (state.error.isNotBlank()) {
                Text(state.error, color = error, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "仅只读查询，绝不点赞、评论或改号；建议用 B 站小号扫码，登录凭据只在本机加密保存、不进备份，读到的字幕会随对话发给所选模型。",
                color = Muted,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 18.sp),
            )
        }
    }
    if (removing) {
        AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("移除这个插件？") },
            text = { Text("移除 B 站插件会同时清除本机保存的登录凭据，不会删除以前的聊天记录。") },
            confirmButton = {
                SoftTextButton({
                    removing = false
                    state.run("插件未移除，请重试。", { removePlugin(id) }) { vm.back() }
                }, Modifier.testTag("external-confirm-remove")) { Text("确认移除") }
            },
            dismissButton = { SoftTextButton({ removing = false }) { Text("取消") } },
        )
    }
    if (qrOpen && enabled) {
        BilibiliQrLoginSheet(
            store = store,
            onDismiss = { qrOpen = false },
            onLoggedIn = {
                reloadAuth()
                scope.launch { state.reload() }
            },
        )
    }
}

@Composable
private fun BiliStatusLine(tool: ExternalTool, auth: BilibiliAuthSnapshot?, authState: String, amber: Color) {
    val enabled = tool.status != "disabled"
    val failed = tool.status == "failed"
    val label = when {
        !enabled -> "未启用"
        failed -> "连不上"
        authState == "active" -> "已连上 · 只读已登录"
        authState == "expired" -> "已连上 · 登录已过期"
        else -> "已连上 · 匿名访问"
    }
    val dot = when {
        !enabled || failed -> Muted
        authState == "expired" -> amber
        else -> GreenText
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(7.dp))
        Text(
            label,
            Modifier.weight(1f),
            color = Ink,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "搜视频 · 看简介 · 读字幕 · 热门",
            color = Muted,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
            maxLines = 1,
        )
    }
}

@Composable
private fun BiliDivider() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp).height(1.dp).background(Line))
}

@Composable
private fun BiliSwitchRow(checked: Boolean, busy: Boolean, onChange: (Boolean) -> Unit) {
    val action = remember { InkAction() }
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, enabled = !busy, role = Role.Switch) { action.change(it, onChange) }
            .testTag("external-enabled").padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("允许她查 B 站", Modifier.weight(1f), color = Ink, style = MaterialTheme.typography.titleSmall)
        LianxuInkSwitch(checked, null, enabled = !busy, action = action)
    }
}

@Composable
private fun BiliAuthRow(
    state: String,
    name: String,
    busy: Boolean,
    amber: Color,
    error: Color,
    onScan: () -> Unit,
    onLogout: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().testTag("bilibili-auth-row").padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            when (state) {
                "active" -> {
                    Text(name.ifBlank { "B 站小号" }, color = Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("已解锁字幕 · 仅只读", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                "expired" -> {
                    Text("小号登录已过期", color = Ink, style = MaterialTheme.typography.titleSmall)
                    Text("已自动退回匿名访问", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                else -> {
                    Text("小号扫码登录", color = Ink, style = MaterialTheme.typography.titleSmall)
                    Text("解锁需要登录的 B 站字幕", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        when (state) {
            "active" -> BiliTextAction("退出", error, enabled = !busy, tag = "bilibili-logout", onClick = onLogout)
            "expired" -> BiliTextAction("重扫 ›", amber, enabled = !busy, tag = "bilibili-rescan", onClick = onScan)
            else -> BiliTextAction("去扫码 ›", GreenText, enabled = !busy, tag = "bilibili-qr-open", onClick = onScan)
        }
    }
}

@Composable
private fun BiliTextAction(label: String, color: Color, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag).alpha(if (enabled) 1f else .45f).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = color, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun BiliReconnectRow(tool: ExternalTool, busy: Boolean, reconnecting: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp)
            .clickable(enabled = !busy, role = Role.Button, onClick = onClick)
            .testTag("external-reconnect").padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (reconnecting) "正在连接…" else "重新检测连接",
            Modifier.weight(1f),
            color = Ink,
            style = MaterialTheme.typography.titleSmall,
        )
        Text("›", color = Muted, fontSize = 20.sp)
    }
}
