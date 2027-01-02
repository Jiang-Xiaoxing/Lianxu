package app.lianxu.independent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.gson.JsonElement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicReference

internal object OfficialPlugins {
    const val DAILY_DIARY_ID = "official-daily-diary"
    const val DAILY_DIARY_ASSET = "official-plugins/daily-diary.lxplugin.zip"
    const val DAILY_DIARY_DISPLAY_NAME = "daily-diary.lxplugin.zip"
    const val DAILY_DIARY_SHA256 = "ee842dc52523ecc011dd48ac8f8f5c166d9c3b2d1b2142f95b545d3d90a4ece3"

    const val QUOTE_BOOK_ID = "official-quote-book"
    const val QUOTE_BOOK_ASSET = "official-plugins/quote-book.lxplugin.zip"
    const val QUOTE_BOOK_DISPLAY_NAME = "quote-book.lxplugin.zip"
    const val QUOTE_BOOK_SHA256 = "999e1b4203a75464c8737cbd80f297e776552abeb99ad63c86c222564c2a0073"

    const val ANNIVERSARY_ID = "official-anniversary-countdown"
    const val ANNIVERSARY_ASSET = "official-plugins/anniversary-countdown.lxplugin.zip"
    const val ANNIVERSARY_DISPLAY_NAME = "anniversary-countdown.lxplugin.zip"
    const val ANNIVERSARY_SHA256 = "1a620759ce4a5319fb0a06fb11157428ab15fdac8790364f03fcdd7ab8246c07"

    const val MAX_SAF_TEXT_BYTES = 2 * 1024 * 1024
    const val MAX_COPY_TEXT_BYTES = 128 * 1024
}

internal fun readBoundedUtf8FromUri(context: Context, uri: Uri, maxBytes: Int = OfficialPlugins.MAX_SAF_TEXT_BYTES): String? {
    return try {
        val input = context.contentResolver.openInputStream(uri) ?: return null
        val raw = input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(raw)).toString()
    } catch (_: java.io.IOException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: CharacterCodingException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

private fun writeBoundedUtf8ToUri(context: Context, uri: Uri, content: String): Boolean {
    return try {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > OfficialPlugins.MAX_SAF_TEXT_BYTES) return false
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
        } != null
    } catch (_: java.io.IOException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: RuntimeException) {
        false
    }
}

internal fun formatPluginSummaryValue(el: JsonElement?): String {
    if (el == null || el.isJsonNull) return ""
    return when {
        el.isJsonPrimitive -> el.asJsonPrimitive.let { if (it.isString) it.asString else it.toString() }
        el.isJsonObject -> {
            val obj = el.asJsonObject
            for (k in listOf("summary", "label", "text", "title")) {
                val v = obj[k]
                if (v != null && v.isJsonPrimitive && v.asJsonPrimitive.isString) {
                    val s = v.asString.trim()
                    if (s.isNotEmpty()) return s
                }
            }
            ""
        }
        else -> ""
    }.trim().take(28)
}

private data class PendingSafExport(val fileName: String, val content: String, val deferred: CompletableDeferred<Boolean>)
private data class PendingSafImport(val deferred: CompletableDeferred<String?>)

/** Unified 3-container host (sheet / fullscreen / dialog) for plugins with DataBridge, LLM proxy, CSS vars, and SAF bridge. */
@Composable
internal fun PluginUiContainer(
    plugin: InstalledPlugin,
    store: Store,
    rootDir: java.io.File,
    vault: PluginVault?,
    registry: PluginRegistry,
    roleId: String?,
    roleName: String = "",
    initialParams: Map<String, Any?> = emptyMap(),
    onDismiss: () -> Unit,
    onProposeDraft: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dark = Paper.luminance() < .5f
    var renderGone by remember(plugin.id, roleId, dark) { mutableStateOf(false) }
    var reloadKey by remember(plugin.id, roleId, dark) { mutableIntStateOf(0) }
    val pendingExport = remember { AtomicReference<PendingSafExport?>(null) }
    val pendingImport = remember { AtomicReference<PendingSafImport?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val req = pendingExport.getAndSet(null) ?: return@rememberLauncherForActivityResult
        if (uri == null) {
            req.deferred.complete(false)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            var ok = false
            try {
                ok = withContext(Dispatchers.IO) { writeBoundedUtf8ToUri(context, uri, req.content) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                ok = false
            } finally {
                if (!req.deferred.isCompleted) req.deferred.complete(ok)
            }
            Toast.makeText(context, if (ok) "已导出" else "导出失败", Toast.LENGTH_SHORT).show()
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val req = pendingImport.getAndSet(null) ?: return@rememberLauncherForActivityResult
        if (uri == null) {
            req.deferred.complete(null)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            var text: String? = null
            try {
                text = withContext(Dispatchers.IO) { readBoundedUtf8FromUri(context, uri) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                text = null
            } finally {
                if (!req.deferred.isCompleted) req.deferred.complete(text)
            }
            if (text == null) Toast.makeText(context, "文件无效或超过 2 MB", Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingExport.getAndSet(null)?.deferred?.complete(false)
            pendingImport.getAndSet(null)?.deferred?.complete(null)
        }
    }

    val frozenGen = plugin.installGen
    val frozenRoleGen = remember(plugin.id, roleId, reloadKey) {
        roleId?.let { registry.roleBindings(it).roleBindingGen } ?: 0L
    }
    val guard: () -> Boolean = remember(plugin.id, roleId, frozenGen, frozenRoleGen) {
        {
            val live = runCatching { registry.get(plugin.id) }.getOrNull()
            val roleOk = roleId == null || runCatching {
                registry.roleBindings(roleId).let {
                    it.roleBindingGen == frozenRoleGen && plugin.id in it.enabledPluginIds
                }
            }.getOrDefault(false)
            live != null && live.enabled && live.installGen == frozenGen && roleOk
        }
    }
    val dataBridge = remember(store) { PluginDataBridge(SqlitePluginDataSource(store)) }
    val llmProxy = remember(store, registry) {
        PluginLlmProxy(registry, VaultPluginLlmCredentialProvider(ModelVault(context, AppServices.vaultNamespace, store), registry))
    }

    val openMode = plugin.manifest.ui?.openMode ?: if (plugin.manifest.ui?.mode == "page") "fullscreen" else "sheet"
    val title = plugin.manifest.ui?.title?.ifBlank { plugin.manifest.name } ?: plugin.manifest.name
    val mainHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    val webBody: @Composable () -> Unit = {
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
                        dataBridge = dataBridge,
                        llmProxy = llmProxy,
                        initialParams = initialParams,
                        onCopyText = { text ->
                            val bytes = text.toByteArray(Charsets.UTF_8)
                            if (bytes.size > OfficialPlugins.MAX_COPY_TEXT_BYTES) {
                                false
                            } else {
                                val done = CompletableDeferred<Boolean>()
                                mainHandler.post {
                                    val ok = runCatching {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText(title, text))
                                    }.isSuccess
                                    done.complete(ok)
                                }
                                runBlocking { done.await() }
                            }
                        },
                        onExportTextFile = { fileName, content ->
                            val bytes = content.toByteArray(Charsets.UTF_8)
                            if (bytes.size > OfficialPlugins.MAX_SAF_TEXT_BYTES) {
                                false
                            } else {
                                val safeName = fileName.trim().replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").ifBlank { "export.txt" }.take(80)
                                val deferred = CompletableDeferred<Boolean>()
                                val req = PendingSafExport(safeName, content, deferred)
                                val prev = pendingExport.getAndSet(req)
                                prev?.deferred?.complete(false)
                                mainHandler.post {
                                    runCatching { exportLauncher.launch(safeName) }.onFailure {
                                        pendingExport.compareAndSet(req, null)
                                        deferred.complete(false)
                                    }
                                }
                                runBlocking { deferred.await() }
                            }
                        },
                        onImportTextFile = {
                            val deferred = CompletableDeferred<String?>()
                            val req = PendingSafImport(deferred)
                            val prev = pendingImport.getAndSet(req)
                            prev?.deferred?.complete(null)
                            mainHandler.post {
                                runCatching { importLauncher.launch(arrayOf("application/json", "text/plain", "text/markdown", "*/*")) }.onFailure {
                                    pendingImport.compareAndSet(req, null)
                                    deferred.complete(null)
                                }
                            }
                            runBlocking { deferred.await() }
                        },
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

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = true),
    ) {
        when (openMode) {
            "fullscreen" -> Column(
                Modifier.fillMaxSize().background(Chrome).testTag("plugin-ui-fullscreen"),
            ) {
                Row(
                    Modifier.fillMaxWidth().background(Paper).padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SoftTextButton(onClick = onDismiss, modifier = Modifier.testTag("plugin-chat-sheet-close")) {
                        Text("‹ 返回", color = Ink, style = MaterialTheme.typography.titleSmall)
                    }
                    Text(
                        title,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (roleName.isNotBlank()) {
                        Text(
                            roleName,
                            Modifier.background(Chrome, CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                HorizontalDivider(color = Line, thickness = .5.dp)
                Box(Modifier.weight(1f).fillMaxWidth()) { webBody() }
            }
            "dialog" -> Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = if (dark) .46f else .24f))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp).fillMaxHeight(.76f)
                        .clip(RoundedCornerShape(22.dp))
                        .background(Chrome)
                        .clickable(enabled = false) {}
                        .testTag("plugin-ui-dialog"),
                ) {
                    Row(
                        Modifier.fillMaxWidth().background(Paper).padding(horizontal = 18.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            title,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            color = Ink,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        SoftTextButton(onClick = onDismiss, modifier = Modifier.testTag("plugin-chat-sheet-close")) {
                            Text("关闭", color = GreenText, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    HorizontalDivider(color = Line, thickness = .5.dp)
                    Box(Modifier.weight(1f).fillMaxWidth()) { webBody() }
                }
            }
            else -> Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = if (dark) .46f else .24f))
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
                            title,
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
                    Box(Modifier.weight(1f).fillMaxWidth()) { webBody() }
                }
            }
        }
    }
}

@Composable
internal fun PluginPickRoleDialog(
    friends: List<Friend>,
    onPick: (Friend) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(22.dp)).background(Paper)
                .padding(horizontal = 18.dp, vertical = 18.dp)
                .testTag("plugin-pick-role-dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("选择角色", style = MaterialTheme.typography.titleMedium, color = Ink)
            Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                friends.forEachIndexed { idx, friend ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 50.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) { onPick(friend) }
                            .testTag("plugin-pick-role-${friend.id}")
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Avatar(friend, 34)
                        Text(friend.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("›", color = Muted, fontSize = 18.sp)
                    }
                    if (idx < friends.lastIndex) HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = Line, thickness = .5.dp)
                }
            }
            SoftTextButton(onDismiss, Modifier.align(Alignment.End)) { Text("取消", color = Muted) }
        }
    }
}

private data class RolePluginSlotItem(val plugin: InstalledPlugin, val label: String, val summary: String)

/** Role detail declarative slot rows with O(1) sidecar summary reads (zero WebView cost). */
@Composable
internal fun RolePluginSlotsSection(vm: AppState, friend: Friend) {
    val env = rememberPluginEnv(vm.processing.store)
    val context = LocalContext.current
    var items by remember(friend.id) { mutableStateOf<List<RolePluginSlotItem>>(emptyList()) }
    var active by remember(friend.id) { mutableStateOf<InstalledPlugin?>(null) }

    LaunchedEffect(friend.id, vm.pluginRevision, vm.page) {
        items = withContext(Dispatchers.IO) {
            val enabledIds = runCatching { env.registry.roleBindings(friend.id).enabledPluginIds }.getOrDefault(emptySet())
            runCatching { env.registry.list() }.getOrDefault(emptyList())
                .filter { it.enabled && it.id in enabledIds && it.manifest.ui != null && "roleDetail" in it.manifest.ui.slots }
                .map { p ->
                    val ui = p.manifest.ui!!
                    val label = ui.slotLabel?.takeIf { it.isNotBlank() } ?: p.manifest.name
                    val summaryKey = ui.roleSummaryKey
                    val raw = if (!summaryKey.isNullOrBlank()) PluginStore.readSummary(env.rootDir, p.id, friend.id) else null
                    val summary = if (raw != null && raw.key == summaryKey) formatPluginSummaryValue(raw.value) else ""
                    RolePluginSlotItem(p, label, summary)
                }
        }
    }

    if (items.isNotEmpty()) {
        DirectoryGroup {
            items.forEachIndexed { idx, item ->
                DirectoryRow(
                    icon = "book",
                    title = item.label,
                    tag = "role-plugin-slot-${item.plugin.id}",
                    value = item.summary,
                    chevron = true,
                ) { active = item.plugin }
                if (idx < items.lastIndex) DirectoryDivider()
            }
        }
    }

    active?.let { plugin ->
        PluginUiContainer(
            plugin = plugin,
            store = vm.processing.store,
            rootDir = env.rootDir,
            vault = env.vault,
            registry = env.registry,
            roleId = friend.id,
            roleName = friend.name,
            onDismiss = { active = null; vm.bumpPluginRevision() },
            onProposeDraft = { text -> Toast.makeText(context, text.take(40), Toast.LENGTH_SHORT).show() },
        )
    }
}

/** Settings declarative slot rows; never opens a plugin with roleId = null. */
@Composable
internal fun SettingsPluginSlotsSection(vm: AppState) {
    val env = rememberPluginEnv(vm.processing.store)
    val context = LocalContext.current
    var slotPlugins by remember { mutableStateOf<List<Pair<InstalledPlugin, List<Friend>>>>(emptyList()) }
    var pickFor by remember { mutableStateOf<Pair<InstalledPlugin, List<Friend>>?>(null) }
    var active by remember { mutableStateOf<Pair<InstalledPlugin, Friend>?>(null) }

    LaunchedEffect(vm.pluginRevision, vm.friends) {
        slotPlugins = withContext(Dispatchers.IO) {
            val all = runCatching { env.registry.list() }.getOrDefault(emptyList())
                .filter { it.enabled && it.manifest.ui != null && "settings" in it.manifest.ui.slots }
            all.map { p ->
                val bound = vm.friends.filter { f ->
                    runCatching { p.id in env.registry.roleBindings(f.id).enabledPluginIds }.getOrDefault(false)
                }
                p to bound
            }
        }
    }

    if (slotPlugins.isNotEmpty()) {
        DirectoryGroup {
            slotPlugins.forEachIndexed { idx, pair ->
                val (p, bound) = pair
                val label = p.manifest.ui?.slotLabel?.takeIf { it.isNotBlank() } ?: p.manifest.name
                DirectoryRow(
                    icon = "chat",
                    title = label,
                    tag = "settings-plugin-slot-${p.id}",
                    value = if (bound.size == 1) bound.first().name else if (bound.isNotEmpty()) "${bound.size} 位角色" else "",
                    chevron = true,
                ) {
                    when {
                        bound.isEmpty() -> Toast.makeText(context, "请先为角色开启此扩展", Toast.LENGTH_SHORT).show()
                        bound.size == 1 -> active = p to bound.first()
                        else -> pickFor = pair
                    }
                }
                if (idx < slotPlugins.lastIndex) DirectoryDivider()
            }
        }
    }

    pickFor?.let { (plugin, bound) ->
        PluginPickRoleDialog(
            friends = bound,
            onPick = { f -> pickFor = null; active = plugin to f },
            onDismiss = { pickFor = null },
        )
    }

    active?.let { (plugin, friend) ->
        PluginUiContainer(
            plugin = plugin,
            store = vm.processing.store,
            rootDir = env.rootDir,
            vault = env.vault,
            registry = env.registry,
            roleId = friend.id,
            roleName = friend.name,
            onDismiss = { active = null; vm.bumpPluginRevision() },
            onProposeDraft = { text -> Toast.makeText(context, text.take(40), Toast.LENGTH_SHORT).show() },
        )
    }
}

/** Read-only source browser dialog for staged previews and installed plugins. */
@Composable
internal fun PluginCodeViewerDialog(
    title: String,
    loader: suspend () -> PluginCodeInspection,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var inspection by remember { mutableStateOf<PluginCodeInspection?>(null) }
    var error by remember { mutableStateOf("") }
    var selectedPath by remember { mutableStateOf("") }

    LaunchedEffect(title) {
        runCatching { withContext(Dispatchers.IO) { loader() } }
            .onSuccess { res ->
                inspection = res
                selectedPath = res.files.firstOrNull()?.path.orEmpty()
            }
            .onFailure { err -> error = err.message?.takeIf { it.isNotBlank() } ?: "无法读取源码" }
    }

    val exportAll = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val data = inspection ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) { writeBoundedUtf8ToUri(context, uri, data.formatForExport()) }
            Toast.makeText(context, if (ok) "已导出" else "导出失败", Toast.LENGTH_SHORT).show()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).fillMaxHeight(.82f)
                .clip(RoundedCornerShape(22.dp)).background(Paper)
                .padding(16.dp)
                .testTag("plugin-code-viewer-dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                SoftTextButton(onDismiss, Modifier.testTag("plugin-code-viewer-close")) { Text("关闭", color = Muted) }
            }
            when {
                error.isNotBlank() -> Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                inspection == null -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                else -> {
                    val data = inspection!!
                    if (data.files.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            data.files.forEach { file ->
                                val active = file.path == selectedPath
                                Text(
                                    file.path,
                                    Modifier.clip(CircleShape)
                                        .background(if (active) MaterialTheme.colorScheme.primary else Chrome)
                                        .clickable { selectedPath = file.path }
                                        .testTag("plugin-code-tab-${file.path}")
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (active) MaterialTheme.colorScheme.onPrimary else Ink,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    val currentFile = data.files.firstOrNull { it.path == selectedPath }
                    Box(
                        Modifier.weight(1f).fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Chrome)
                            .border(.5.dp, Line, RoundedCornerShape(14.dp))
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp),
                    ) {
                        if (currentFile == null) {
                            Text("无可预览文本文件", color = Muted, style = MaterialTheme.typography.bodySmall)
                        } else {
                            SelectionContainer {
                                Text(
                                    currentFile.content,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    lineHeight = 17.sp,
                                    color = Ink,
                                )
                            }
                        }
                    }
                    if (data.skippedPaths.isNotEmpty()) {
                        Text(
                            "已跳过 ${data.skippedPaths.size} 个非文本或超限文件",
                            style = MaterialTheme.typography.labelSmall,
                            color = Muted,
                        )
                    }
                    Button(
                        onClick = {
                            if (data.oversizeForClipboard) {
                                exportAll.launch("plugin-source.txt")
                            } else {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText(title, data.formatForExport()))
                                Toast.makeText(context, "已复制全部源码", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).testTag("plugin-code-export-btn"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) { Text(if (data.oversizeForClipboard) "导出源码文件" else "复制全部源码") }
                }
            }
        }
    }
}

@Composable
internal fun PluginModelPickerDialog(
    models: List<ModelConfig>,
    currentModelId: String?,
    onSelect: (ModelConfig?) -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp)
                .clip(RoundedCornerShape(22.dp)).background(Paper)
                .padding(18.dp)
                .testTag("plugin-model-picker-dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("专属模型", style = MaterialTheme.typography.titleMedium, color = Ink)
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { onSelect(null) }
                        .testTag("plugin-model-option-default")
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("跟随回顾 / 总结链", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, color = Ink)
                    if (currentModelId == null) Text("当前", style = MaterialTheme.typography.labelSmall, color = GreenText)
                }
                models.forEach { cfg ->
                    HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = Line, thickness = .5.dp)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onSelect(cfg) }
                            .testTag("plugin-model-option-${cfg.id}")
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(cfg.name.ifBlank { cfg.modelId }, style = MaterialTheme.typography.titleSmall, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(cfg.modelId, style = MaterialTheme.typography.bodySmall, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (currentModelId == cfg.id) Text("当前", style = MaterialTheme.typography.labelSmall, color = GreenText)
                    }
                }
            }
            SoftTextButton(onDismiss, Modifier.align(Alignment.End)) { Text("取消", color = Muted) }
        }
    }
}
