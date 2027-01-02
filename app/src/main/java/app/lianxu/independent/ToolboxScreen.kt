package app.lianxu.independent

import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ToolboxCard(val title: String, val icon: String, val tone: String)
private val toolboxCards = mapOf(
    "stickers" to ToolboxCard("表情包", "smile", "default"),
    "image" to ToolboxCard("图片理解", "landscape", "media"),
    "video" to ToolboxCard("视频理解", "camera", "media"),
    "memory" to ToolboxCard("记忆工具", "brain", "diary"),
    "contact" to ToolboxCard("主动联系", "chat", "default"),
)

@Composable internal fun ToolboxScreen(vm: AppState) {
    val context = LocalContext.current
    val pluginEnv = rememberPluginEnv(vm.processing.store)
    val registry = rememberToolSettings(vm.processing.store)
    val openPages by OnDemandBrowser.openPages.collectAsState()
    val plugins = registry.settings?.plugins.orEmpty()
    var openPlugins by remember { mutableStateOf(emptyList<InstalledPlugin>()) }
    var openRoleCounts by remember { mutableStateOf(emptyMap<String, Int>()) }
    var addSheetOpen by rememberSaveable { mutableStateOf(false) }
    var devGuideOpen by rememberSaveable { mutableStateOf(false) }
    var installPreview by remember { mutableStateOf<StagedPluginPreview?>(null) }
    var pluginOrder by remember { mutableStateOf(emptyList<String>()) }
    val pluginKeys = plugins.map { "external:" + it.id }
    LaunchedEffect(pluginKeys) { pluginOrder = pluginKeys }
    LaunchedEffect(registry.busy, registry.error) { if (!registry.busy && registry.error.isNotEmpty()) pluginOrder = pluginKeys }
    LaunchedEffect(vm.pluginRevision, vm.friends) {
        val loaded = withContext(Dispatchers.IO) {
            val list = runCatching { pluginEnv.registry.list() }.getOrDefault(emptyList())
            val counts = list.associate { p ->
                p.id to vm.friends.count { f -> p.id in pluginEnv.registry.roleBindings(f.id).enabledPluginIds }
            }
            list to counts
        }
        openPlugins = loaded.first
        openRoleCounts = loaded.second
    }
    var addingExternal by rememberSaveable { mutableStateOf(false) }
    var order by remember { mutableStateOf(ToolboxPreferences.defaultOrder) }
    var saved by remember { mutableStateOf(order) }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val displayName = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                        ?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "plugin" }
                    val lower = displayName.lowercase(java.util.Locale.ROOT)
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        if (lower.endsWith(".md") || lower.endsWith(".markdown")) pluginEnv.installer.stageMarkdown(stream, displayName)
                        else pluginEnv.installer.stageZip(stream, displayName)
                    } ?: error("无法读取所选文件")
                }
            }
            outcome.onSuccess { installPreview = it }
                .onFailure { Toast.makeText(context, it.message?.takeIf { m -> m.isNotBlank() } ?: "无法解析插件包", Toast.LENGTH_SHORT).show() }
        }
    }
    LaunchedEffect(vm, reload) {
        ready = false
        try {
            val value = ToolboxPreferences.loadOrder(vm.processing.store)
            order = value; saved = value; ready = true; error = ""
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "暂时读不到工具排序，请重试。"
        }
    }
    var badges by remember { mutableStateOf(emptyMap<String, String>()) }
    var activeFlags by remember { mutableStateOf(emptyMap<String, Boolean>()) }
    LaunchedEffect(vm, vm.processingRevision, vm.friends) {
        val store = vm.processing.store
        try {
            val snap = withContext(Dispatchers.IO) {
                val db = store.readableDatabase
                val rules = vm.processing.memoryRules().first
                val enabled = vm.companion.contactPolicies().values.count { it == "enabled" }
                val count = android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM sticker_library", null)
                val imgOn = ChatImages.enabled(db)
                val theaterOn = ToolboxPreferences.theaterEnabled(store)
                mapOf(
                    "image" to if (imgOn) "辅助看图 · 开" else "直连聊天",
                    "video" to if (ToolboxPreferences.videoMode(db) == ToolboxPreferences.VideoMode.FRAMES) "均匀抽帧" else "直传原件",
                    "memory" to ("回查" + (if (rules.proactiveRecall) "开" else "关") + " · 写" + (if (rules.immediateWrite) "开" else "关")),
                    "contact" to "$enabled 位开启",
                    "stickers" to "已藏 $count 张",
                    "theater" to if (theaterOn) "已开启" else "未开启",
                ) to mapOf(
                    "image" to imgOn,
                    "video" to true,
                    "memory" to (rules.proactiveRecall || rules.immediateWrite),
                    "contact" to (enabled > 0),
                    "stickers" to (count > 0L),
                    "theater" to theaterOn,
                )
            }
            badges = snap.first
            activeFlags = snap.second
        } catch (e: CancellationException) {
            throw e
        } catch (_: android.database.SQLException) {
            badges = emptyMap()
            activeFlags = emptyMap()
        }
    }
    fun save() {
        val value = order.toList()
        busy = true
        vm.saveToolboxOrder(value) { success ->
            if (success) { saved = value; error = "" } else { order = saved; error = "排序没能保存，已回到原顺序，请重试。" }
            busy = false
        }
    }
    fun move(id: String, target: Int) {
        val from = order.indexOf(id)
        if (from < 0 || target !in order.indices || from == target) return
        order = order.toMutableList().apply { removeAt(from); add(target, id) }
    }
    fun restoreOrder() {
        order = saved
        pluginOrder = registry.settings?.plugins.orEmpty().map { "external:" + it.id }
    }
    fun movePlugin(id: String, target: String) {
        val from = pluginOrder.indexOf(id)
        val to = pluginOrder.indexOf(target)
        if (from >= 0 && to >= 0 && from != to) pluginOrder = pluginOrder.toMutableList().apply { removeAt(from); add(to, id) }
    }
    fun savePlugins() {
        val ids = pluginOrder.map { it.removePrefix("external:") }
        registry.run("插件顺序未保存，请重试。", { reorderPlugins(ids) })
    }

    val installedTiles = buildList {
        for (p in openPlugins) {
            val count = openRoleCounts[p.id] ?: 0
            val status = when {
                !p.enabled -> "已停用"
                count > 0 -> "$count 位开启"
                else -> "已开启"
            }
            add(
                BentoTileData(
                    key = "open-plugin:${p.id}",
                    title = p.manifest.name,
                    status = status,
                    icon = pluginIcon(p),
                    tone = pluginTone(p),
                    active = p.enabled,
                    testTag = "open-plugin-card-${p.id}",
                    onClick = { vm.open("toolbox-open-plugin", p.id) },
                )
            )
        }
        for (key in pluginOrder) {
            val ext = plugins.firstOrNull { "external:" + it.id == key } ?: continue
            val status = when (ext.status) {
                "connected" -> "已连接"
                "failed" -> "连不上"
                "connecting" -> "连接中…"
                "unverified" -> "待检测"
                else -> "已停用"
            }
            val idx = pluginOrder.indexOf(key)
            add(
                BentoTileData(
                    key = key,
                    title = ext.name,
                    status = status,
                    icon = if (ext.builtIn) "camera" else "plug",
                    tone = "external",
                    active = ext.status == "connected",
                    testTag = "tool-plugin-${ext.id}",
                    semantics = Modifier.semantics {
                        customActions = if (!registry.busy) buildList {
                            if (idx > 0) add(CustomAccessibilityAction("向上移动") { movePlugin(key, pluginOrder[idx - 1]); savePlugins(); true })
                            if (idx < pluginOrder.lastIndex) add(CustomAccessibilityAction("向下移动") { movePlugin(key, pluginOrder[idx + 1]); savePlugins(); true })
                        } else emptyList()
                    },
                    onClick = { vm.open("toolbox-plugin", ext.id) },
                )
            )
        }
    }
    val installedRows = installedTiles.chunked(2)

    val settings = registry.settings
    val browserEnabled = settings?.browser == true
    val browserReady = remember(context, browserEnabled) { browserEnabled && OnDemandBrowser.available(context) }
    val lacksKey = settings != null && settings.search && settings.provider !in settings.keyed
    val availableNet = listOf(settings?.search == true && !lacksKey, settings?.read == true, browserReady).count { it }
    val netBadge = when {
        openPages > 0 -> "已开 $openPages 页"
        settings == null -> "…"
        availableNet > 0 -> "$availableNet 项可用"
        lacksKey -> "待配密钥"
        browserEnabled -> "内核不支持"
        else -> "未开启"
    }
    val builtinTiles = buildList {
        add(
            BentoTileData(
                key = ToolboxPreferences.NETWORK,
                title = "联网",
                status = netBadge,
                icon = "globe",
                tone = "external",
                active = openPages > 0 || availableNet > 0,
                testTag = "tool-card-network",
                onClick = { vm.open("toolbox-network") },
            )
        )
        for (id in order) {
            val card = toolboxCards.getValue(id)
            val idx = order.indexOf(id)
            add(
                BentoTileData(
                    key = id,
                    title = card.title,
                    status = badges[id] ?: "…",
                    icon = card.icon,
                    tone = card.tone,
                    active = activeFlags[id] == true,
                    testTag = "tool-card-$id",
                    semantics = Modifier.semantics {
                        stateDescription = "内置工具第 ${idx + 2} 项"
                        customActions = if (ready && !busy) buildList {
                            if (idx > 0) add(CustomAccessibilityAction("向上移动") { move(id, idx - 1); save(); true })
                            if (idx < order.lastIndex) add(CustomAccessibilityAction("向下移动") { move(id, idx + 1); save(); true })
                        } else emptyList()
                    },
                    onClick = { vm.open("toolbox-$id") },
                )
            )
        }
        add(
            BentoTileData(
                key = "theater",
                title = "小剧场",
                status = badges["theater"] ?: "…",
                icon = "film",
                tone = "eye",
                active = activeFlags["theater"] == true,
                testTag = "tool-card-theater",
                onClick = { vm.open("toolbox-theater") },
            )
        )
    }
    val builtinRows = builtinTiles.chunked(2)

    Column(Modifier.fillMaxSize().background(Chrome).testTag("toolbox-page")) {
        AppTopBar(
            "扩展包",
            { vm.back() },
            extra = { ToolboxAddButton { addSheetOpen = true } },
        )
        if (error.isNotEmpty()) {
            Row(Modifier.padding(horizontal = UiSpace.page), verticalAlignment = Alignment.CenterVertically) {
                Text(error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (!ready) SoftTextButton({ reload++ }) { Text("重试") }
            }
        }
        if (ready) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("toolbox-list"),
                state = list,
                contentPadding = PaddingValues(horizontal = UiSpace.page, vertical = 10.dp),
            ) {
                item("installed-header") {
                    ToolboxSectionHeader("已装扩展", "${installedTiles.size} 项")
                }
                if (installedTiles.isEmpty()) {
                    item("installed-empty") {
                        ToolboxEmptyInstalledTile { addSheetOpen = true }
                    }
                } else {
                    itemsIndexed(installedRows, key = { i, pair -> "inst-${pair.first().key}-$i" }) { _, pair ->
                        ToolboxBentoRow(pair[0], pair.getOrNull(1))
                    }
                }

                item("builtin-header") {
                    ToolboxSectionHeader("内置能力", "${builtinTiles.size} 项")
                }
                itemsIndexed(builtinRows, key = { i, pair -> "bin-${pair.first().key}-$i" }) { _, pair ->
                    ToolboxBentoRow(pair[0], pair.getOrNull(1))
                }

                if (registry.error.isNotBlank()) {
                    item("external-load-error") {
                        SoftTextButton({ registry.run("暂时读不到工具设置，请重试。", {}) { restoreOrder() } }) {
                            Text(registry.error + " 重新读取")
                        }
                    }
                }
            }
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (error.isEmpty()) CircularProgressIndicator()
            }
        }
    }

    if (addSheetOpen) {
        ToolboxAddExtensionSheet(
            installedIds = openPlugins.map { it.id }.toSet(),
            externalEnabled = !registry.busy && registry.settings != null,
            importEnabled = !busy,
            onClose = { addSheetOpen = false },
            onImportFile = {
                addSheetOpen = false
                importer.launch(arrayOf("*/*"))
            },
            onOpenExternal = {
                addSheetOpen = false
                addingExternal = true
            },
            onOpenDevGuide = {
                addSheetOpen = false
                devGuideOpen = true
            },
            onInstallSample = { sample ->
                addSheetOpen = false
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        runCatching {
                            context.assets.open(sample.assetPath).use { input ->
                                pluginEnv.installer.stageVerifiedAsset(input, sample.displayName, sample.sha256)
                            }
                        }
                    }
                    outcome.onSuccess { installPreview = it }
                        .onFailure { Toast.makeText(context, it.message?.takeIf { m -> m.isNotBlank() } ?: "读取样板失败", Toast.LENGTH_SHORT).show() }
                }
            },
            onOpenInstalled = { id ->
                addSheetOpen = false
                vm.open("toolbox-open-plugin", id)
            },
        )
    }

    if (addingExternal) {
        AddExternalToolSheet(registry, openBuiltin = {
            addingExternal = false
            vm.open("toolbox-plugin", ToolRegistry.BILIBILI)
        }) {
            addingExternal = false
            registry.clearError()
        }
    }
    if (devGuideOpen) PluginDevGuideSheet { devGuideOpen = false }
    installPreview?.let { preview ->
        PluginInstallSheet(
            preview = preview,
            installer = pluginEnv.installer,
            onDismiss = { installPreview = null },
            onInstalled = { installed ->
                installPreview = null
                scope.launch {
                    withContext(Dispatchers.IO) { runCatching { PluginScheduler.enqueue(context, vm.processing.store) } }
                }
                vm.bumpPluginRevision()
                Toast.makeText(context, "已安装「${installed.manifest.name}」", Toast.LENGTH_SHORT).show()
            },
        )
    }
}

@Composable internal fun ToolboxTheaterScreen(vm: AppState) {
    var enabled by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val action = remember { InkAction() }
    LaunchedEffect(vm) {
        try { enabled = ToolboxPreferences.theaterEnabled(vm.processing.store) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "暂时读不到小剧场设置，请返回重试。" }
    }
    ToolboxPage("小剧场", { vm.back() }, "toolbox-theater-page") {
        val interactive = enabled != null && !saving
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Paper)
                .toggleable(enabled == true, enabled = interactive, role = Role.Switch) { next ->
                    if (saving) return@toggleable
                    saving = true
                    action.change(next) { value ->
                        vm.saveTheaterEnabled(value) { saved ->
                            if (saved) enabled = value
                            error = if (saved) "" else "小剧场开关未能保存，请重试。"
                            saving = false
                        }
                    }
                }.testTag("theater-enabled").padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ToolIcon("film")
            Column(Modifier.weight(1f)) {
                Text("开启小剧场", style = MaterialTheme.typography.titleSmall, color = Ink)
                Text("在聊天页右上角显示「剧场」入口", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            LianxuInkSwitch(enabled == true, null, enabled = interactive, action = action)
        }
        if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        ToolNotes("开戏走独立戏台，不会打乱平时的聊天与日常记忆。", "关掉入口后，没演完的戏台草稿仍保留在本机，不会丢失。")
    }
}

@Composable internal fun ToolboxImageScreen(vm: AppState, state: ModelConfigState = viewModel()) {
    LaunchedEffect(state.vaultVersion) { state.refresh() }
    val role = vm.activeId
    val pageToken = remember(vm, role) { vm.visionPageToken(role) }
    ToolboxPage("图片理解", { vm.back() }, "toolbox-image-page") {
        PurposeSelection(
            state,
            only = ModelPurpose.AUX_VISION,
            onVisionChoiceStarted = { id -> pageToken?.let { vm.visionChoiceStarted(it, id) } },
            onVisionChoiceSaved = { choice, id -> vm.visionChoiceSaved(choice, id) },
            onVisionChoiceFailed = { choice -> vm.visionChoiceFailed(choice) },
            onAuxVisionDisabled = { vm.cancelVisionAuto() },
        )
        if (state.status.isNotBlank()) Text(state.status, style = MaterialTheme.typography.bodySmall, color = if (state.statusError) MaterialTheme.colorScheme.error else GreenText)
    }
}

@Composable internal fun ToolboxMemoryScreen(vm: AppState) {
    var recall by rememberSaveable { mutableStateOf(true) }
    var write by rememberSaveable { mutableStateOf(false) }
    var initialized by rememberSaveable { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var status by rememberSaveable { mutableStateOf("") }
    var help by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(vm) {
        try {
            val rules = vm.processing.memoryRules().first
            if (!initialized) { recall = rules.proactiveRecall; write = rules.immediateWrite; initialized = true }
            ready = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = true; status = "暂时读不到记忆工具设置，请返回重试。"
        }
    }
    Column(Modifier.fillMaxSize().background(Chrome).testTag("toolbox-memory-page")) {
        AppTopBar("记忆工具", { vm.back() }, extra = {
            CompactSaveAction(ready && !busy, "memory-tools-save", "保存记忆工具设置") {
                busy = true
                scope.launch {
                    try {
                        vm.processing.saveMemoryTools(recall, write); vm.refreshProcessing(); error = false
                        status = "已保存，所有角色共用这两个开关。"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        error = true; status = "保存未完成，请重试。"
                    } finally {
                        busy = false
                    }
                }
            }
        })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            MemoryToolRow("主动回查", recall, ready && !busy, "rules-recall-enabled", { recall = it; status = "" }, { help = if (help == "主动回查") "" else "主动回查" })
            androidx.compose.animation.AnimatedVisibility(help == "主动回查") {
                Row(Modifier.fillMaxWidth().background(SelectedBackground, backupPanel).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("聊天时，她可以主动查找相关记忆和过往聊天。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    SoftTextButton({ help = "" }, Modifier.testTag("rules-help-close")) { Text("知道了") }
                }
            }
            MemoryToolRow("当场写记忆", write, ready && !busy, "rules-write-enabled", { write = it; status = "" }, { help = if (help == "当场写记忆") "" else "当场写记忆" })
            androidx.compose.animation.AnimatedVisibility(help == "当场写记忆") {
                Row(Modifier.fillMaxWidth().background(SelectedBackground, backupPanel).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("聊天时，她可以根据你当下说的话保存或更新记忆，不必等总结；写入成功才算记住，不确定或受保护的内容会留待确认。", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    SoftTextButton({ help = "" }, Modifier.testTag("rules-help-close")) { Text("知道了") }
                }
            }
            ToolNotes("按需自动回查，资料足够即停，无需额外配额度。", "所有角色共用开关，各自记忆独立保存。保存不调用模型。", Modifier.testTag("recall-adaptive-info"))
            if (status.isNotBlank()) Text(status, Modifier.testTag("memory-tools-status"), style = MaterialTheme.typography.bodySmall, color = if (error) MaterialTheme.colorScheme.error else GreenText)
        }
    }
}

@Composable private fun MemoryToolRow(title: String, value: Boolean, enabled: Boolean, tag: String, onValue: (Boolean) -> Unit, help: () -> Unit) {
    val action = remember(tag) { InkAction() }
    Row(Modifier.fillMaxWidth().background(Paper, RoundedCornerShape(16.dp)).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).toggleable(value, enabled = enabled, role = Role.Switch) { action.change(it, onValue) }.testTag(tag).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            ToolIcon(if (tag == "rules-recall-enabled") "search" else "edit")
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(if (tag == "rules-recall-enabled") "聊天时主动翻看相关记忆与原话" else "聊到重点当场记下，不必等总结", style = MaterialTheme.typography.bodySmall, color = Muted)
            }
            LianxuInkSwitch(value, null, enabled = enabled, action = action)
        }
        SoftIconButton(help, Modifier.size(48.dp).testTag(tag.removeSuffix("-enabled") + "-info").semantics { contentDescription = "${title}说明" }) { ControlIcon("info") }
    }
}

@Composable internal fun ToolIcon(kind: String) {
    val dark = Paper.luminance() < .5f
    val (bg, fg) = when (kind) {
        "search" -> if (dark) Color(0xFF26352B) to Color(0xFF8EC29E) else Color(0xFFE5EFE8) to Color(0xFF3F6B4E)
        "eye" -> if (dark) Color(0xFF332B36) to Color(0xFFC7AED4) else Color(0xFFEEE6F0) to Color(0xFF6D5478)
        "camera", "document" -> if (dark) Color(0xFF2A303A) to Color(0xFFA9BDD9) else Color(0xFFE7EAF1) to Color(0xFF506684)
        else -> if (dark) Color(0xFF3A2E24) to Color(0xFFE2B48D) else Color(0xFFF2E7DC) to Color(0xFF8A5C38)
    }
    Box(Modifier.size(38.dp).background(bg, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) { ControlIcon(kind, fg, 21.dp) }
}

@Composable internal fun ToolNotes(first: String, second: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().background(Paper, RoundedCornerShape(14.dp)).padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (line in listOf(first, second)) Text("·  " + line, style = MaterialTheme.typography.bodySmall, color = Muted)
    }
}

@Composable internal fun ToolboxVideoScreen(vm: AppState) {
    var mode by remember { mutableStateOf<ToolboxPreferences.VideoMode?>(null) }
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(vm) {
        try { mode = ToolboxPreferences.videoMode(vm.processing.store); ready = true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "暂时读不到视频设置，请返回重试。" }
    }
    ToolboxPage("视频理解", { vm.back() }, "toolbox-video-page") {
        LianxuPlanPicker(
            ToolboxPreferences.VideoMode.entries.sortedBy { it != ToolboxPreferences.VideoMode.FRAMES },
            mode,
            ready && !busy,
            tag = { "video-mode-${it.name.lowercase()}" },
            select = { value ->
                busy = true
                vm.saveVideoMode(value) { saved -> if (saved) { mode = value; error = "" } else error = "保存视频方式失败，请重试。"; busy = false }
            },
        ) { value ->
            val frames = value == ToolboxPreferences.VideoMode.FRAMES
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ToolIcon(if (frames) "film" else "camera")
                Column {
                    Text(if (frames) "均匀抽帧" else "直传原件", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (frames) "短视频每秒约一帧，长视频均匀抽取。最多 24 张 720p 画面，不含声音。" else "含原声音轨，上限 70 MB，需要接口支持视频。",
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
            }
        }
        ToolNotes("接收方沿用图片理解设置，开启辅助看图时交给辅助模型。", "多数兼容接口限 15～20 MB 或不支持直传，日常建议保持抽帧。")
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable internal fun ToolboxPage(title: String, onBack: () -> Unit, tag: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(Chrome).testTag(tag)) {
        AppTopBar(title, onBack)
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
    }
}
