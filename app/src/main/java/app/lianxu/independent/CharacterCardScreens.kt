package app.lianxu.independent

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun rememberCardImportLauncher(
    vm: AppState,
    onError: (String) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
                    val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        val max = CharacterCardCodec.MAX_PNG_BYTES
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            require(out.size() + n <= max) { "文件超过 32 MB 上限" }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: error("无法读取所选文件")
                    val hintPng = if (mime.contains("png")) true else if (mime.contains("json")) false else null
                    val parsed = CharacterCardCodec.parseBytes(raw, hintPng)
                    val cleanAvatar = parsed.avatarPngBytes?.let { CharacterCardAvatars.sanitizePng(it) }
                    parsed.copy(avatarPngBytes = cleanAvatar)
                }
            }.onSuccess { parsed ->
                vm.pendingCardImport = parsed
                vm.open("card-import")
            }.onFailure {
                onError(it.message ?: "角色卡解析失败")
            }
        }
    }
    return { launcher.launch(arrayOf("image/png", "application/json", "text/plain", "*/*")) }
}

@Composable internal fun CharacterCardImportScreen(vm: AppState) {
    val parsed = vm.pendingCardImport ?: return
    var name by remember(parsed) { mutableStateOf(parsed.name) }
    var definition by remember(parsed) { mutableStateOf(parsed.characterDefinition) }
    var relationship by remember(parsed) { mutableStateOf(parsed.initialRelationship) }
    var opening by remember(parsed) { mutableStateOf(parsed.opening) }
    var cardStyle by remember(parsed) { mutableStateOf(parsed.cardSystemPrompt.isNotBlank() || parsed.cardPostHistory.isNotBlank()) }
    var checkedEntries by remember(parsed) {
        mutableStateOf(parsed.book?.entries?.filter { it.enabled }?.map { it.id }?.toSet() ?: emptySet())
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val hasOverflow = name.trim().length > 30 || definition.length > 8000 ||
        relationship.length > 4000 || opening.length > 8000 ||
        parsed.cardSystemPrompt.length > 8000 || parsed.cardPostHistory.length > 8000 || parsed.cardMesExample.length > 8000

    val previewBitmap = remember(parsed.avatarPngBytes) {
        parsed.avatarPngBytes?.let { bytes -> runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull() }
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("card-import-page")) {
        AppTopBar("导入角色卡", { vm.back() }, "back", "返回")
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(shape = RoundedCornerShape(18.dp), color = Paper, border = BorderStroke(.5.dp, Line)) {
                Row(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(Chrome).border(.5.dp, Line, RoundedCornerShape(18.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (previewBitmap != null) {
                            Image(previewBitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        } else {
                            Text(name.trim().firstOrNull()?.toString() ?: "角", fontSize = 26.sp, color = Ink)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("角色名", color = Muted, style = MaterialTheme.typography.labelSmall)
                        BasicTextField(
                            value = name,
                            onValueChange = { name = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                            cursorBrush = SolidColor(ContactAccent),
                            modifier = Modifier.fillMaxWidth().testTag("card-import-name"),
                        )
                    }
                }
            }

            CardStyleToggle(cardStyle) { cardStyle = it }

            if (hasOverflow) {
                Surface(shape = RoundedCornerShape(14.dp), color = ContactTone.Amber.fill, border = BorderStroke(.5.dp, ContactTone.Amber.ink.copy(alpha = .25f))) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("部分内容超出字数上限", Modifier.weight(1f), color = ContactTone.Amber.ink, style = MaterialTheme.typography.bodySmall)
                        SoftTextButton(modifier = Modifier.testTag("card-import-trim"), onClick = {
                            name = name.trim().take(30)
                            definition = definition.take(8000)
                            relationship = relationship.take(4000)
                            opening = opening.take(8000)
                        }) { Text("一键裁切", color = ContactTone.Amber.ink, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }

            CardTextField("角色设定", definition, "card-import-def", minHeight = 120.dp) { definition = it }
            if (relationship.isNotBlank()) {
                CardTextField("初始关系", relationship, "card-import-rel", minHeight = 72.dp) { relationship = it }
            }
            CardTextField("开场白", opening, "card-import-opening", minHeight = 84.dp) { opening = it }

            parsed.book?.takeIf { it.entries.isNotEmpty() }?.let { book ->
                Text("附带世界书 · ${book.name}", Modifier.padding(horizontal = 4.dp), color = Muted, style = MaterialTheme.typography.labelMedium)
                Surface(shape = RoundedCornerShape(16.dp), color = Paper, border = BorderStroke(.5.dp, Line)) {
                    Column(Modifier.fillMaxWidth()) {
                        book.entries.forEachIndexed { idx, entry ->
                            if (idx > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = .5.dp, color = Line)
                            val checked = entry.id in checkedEntries
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    checkedEntries = if (checked) checkedEntries - entry.id else checkedEntries + entry.id
                                }.padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { on ->
                                        checkedEntries = if (on) checkedEntries + entry.id else checkedEntries - entry.id
                                    },
                                    modifier = Modifier.testTag("card-import-entry-${entry.id}"),
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        entry.title.ifBlank { entry.content.trim().take(24).ifBlank { "未命名词条" } },
                                        color = Ink, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                WorldBookBadge(if (entry.constant) "常驻" else "关键词", if (entry.constant) ContactTone.Sage else ContactTone.Walnut)
                            }
                        }
                    }
                }
            }

            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)

            PrimaryAction(if (busy) "正在导入…" else "导入角色", enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("card-import-confirm")) {
                if (name.trim().isEmpty()) { error = "请填写角色名"; return@PrimaryAction }
                if (definition.isBlank()) { error = "请填写角色设定"; return@PrimaryAction }
                if (name.trim().length > 30 || definition.length > 8000 || relationship.length > 4000 || opening.length > 8000) {
                    error = "部分字段超过字数上限，请编辑或点击一键裁切"
                    return@PrimaryAction
                }
                busy = true; error = ""
                scope.launch {
                    val prompts = RolePrompts(
                        characterDefinition = definition,
                        initialRelationship = relationship,
                        opening = opening,
                        expression = parsed.expression,
                        extra = parsed.extra,
                        cardStyleMode = if (cardStyle) "card" else "daily",
                        cardSystemPrompt = parsed.cardSystemPrompt.take(8000),
                        cardPostHistory = parsed.cardPostHistory.take(8000),
                        cardMesExample = parsed.cardMesExample.take(8000),
                    )
                    val selectedBook = parsed.book?.let { b ->
                        val picked = b.entries.filter { it.id in checkedEntries }.map { it.copy(enabled = true) }
                        if (picked.isEmpty()) null else b.copy(entries = picked)
                    }
                    runCatching { vm.commitCharacterCardImport(name.trim(), prompts, parsed.tags, parsed.avatarPngBytes, selectedBook) }
                        .onSuccess { friend ->
                            busy = false
                            vm.pendingCardImport = null
                            vm.open("detail", friend.id)
                        }
                        .onFailure {
                            error = it.message ?: "导入失败"
                            busy = false
                        }
                }
            }
        }
    }
}

@Composable private fun CardStyleToggle(cardMode: Boolean, onChange: (Boolean) -> Unit) {
    val dark = Paper.luminance() < 0.5f
    val trackBg = if (dark) Color(0xFF2B2621) else Color(0xFFECE5DA)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(trackBg).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf(false to "恋叙日常风", true to "原卡风格").forEach { (isCard, label) ->
            val active = cardMode == isCard
            Box(
                Modifier.weight(1f).heightIn(min = 42.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (active) Paper else Color.Transparent)
                    .clickable(role = Role.Tab) { onChange(isCard) }
                    .semantics { selected = active }
                    .testTag(if (isCard) "card-style-card" else "card-style-daily"),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (active) ContactAccent else Muted, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp)
            }
        }
    }
}

@Composable private fun CardTextField(label: String, value: String, tag: String, minHeight: androidx.compose.ui.unit.Dp, onValue: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, Modifier.padding(horizontal = 4.dp), color = Muted, style = MaterialTheme.typography.labelMedium)
        Surface(shape = RoundedCornerShape(16.dp), color = Paper, border = BorderStroke(.5.dp, Line)) {
            BasicTextField(
                value = value,
                onValueChange = onValue,
                textStyle = TextStyle(color = Ink, fontSize = 14.sp, lineHeight = 21.sp),
                cursorBrush = SolidColor(ContactAccent),
                modifier = Modifier.fillMaxWidth().heightIn(min = minHeight).padding(14.dp).testTag(tag),
            )
        }
    }
}

@Composable internal fun CharacterCardExportScreen(vm: AppState, friendId: String) {
    val friend = vm.friends.find { it.id == friendId } ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(friendId) { mutableStateOf(friend.name) }
    var definition by remember(friendId) { mutableStateOf("") }
    var relationship by remember(friendId) { mutableStateOf("") }
    var opening by remember(friendId) { mutableStateOf("") }
    var cardSystem by remember(friendId) { mutableStateOf("") }
    var cardPost by remember(friendId) { mutableStateOf("") }
    var cardExample by remember(friendId) { mutableStateOf("") }
    var tags by remember(friendId) { mutableStateOf<List<String>>(emptyList()) }
    var books by remember(friendId) { mutableStateOf<List<WorldBook>>(emptyList()) }
    var includeBooks by remember(friendId) { mutableStateOf(false) }
    var includeCardDirectives by remember(friendId) { mutableStateOf(false) }
    var loaded by remember(friendId) { mutableStateOf(false) }
    var status by remember(friendId) { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(friendId) {
        val prompts = runCatching { RolePromptStore.decode(vm.processing.store.preference(RolePromptStore.key(friendId), "")) }.getOrDefault(RolePrompts())
        val card = vm.roleCards[friendId]
        val linked = vm.worldBooks.linkedBooks(friendId).filter { it.enabled }
        definition = prompts.characterDefinition.ifBlank { listOf(friend.bio, friend.prompt).filter { it.isNotBlank() }.joinToString("\n") }
        relationship = prompts.initialRelationship
        opening = prompts.opening
        cardSystem = prompts.cardSystemPrompt
        cardPost = prompts.cardPostHistory
        cardExample = prompts.cardMesExample
        tags = card?.tags.orEmpty()
        books = linked
        loaded = true
    }

    val enabledEntryCount = remember(books) { books.sumOf { b -> b.entries.count { it.enabled } } }
    val hasCardDirectives = cardSystem.isNotBlank() || cardPost.isNotBlank() || cardExample.isNotBlank()
    val bookExportError = remember(includeBooks, books, name, enabledEntryCount) {
        if (!includeBooks || enabledEntryCount == 0) null
        else runCatching { CharacterCardCodec.validateExportBooks(books, name) }.exceptionOrNull()?.message
    }
    val draft = CharacterCardExportDraft(
        name = name,
        characterDefinition = definition,
        initialRelationship = relationship,
        opening = opening,
        expression = "",
        cardSystemPrompt = if (includeCardDirectives) cardSystem else "",
        cardPostHistory = if (includeCardDirectives) cardPost else "",
        cardMesExample = if (includeCardDirectives) cardExample else "",
        tags = tags,
        books = books,
    )
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true; status = ""
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val rawAvatar = vm.roleAvatars[friendId]
                    val cleanPng = rawAvatar?.let { CharacterCardAvatars.sanitizePng(it) }
                        ?: CharacterCardAvatars.placeholderPng(name)
                    val pngBytes = CharacterCardCodec.exportV2Png(cleanPng, draft, includeBooks && enabledEntryCount > 0)
                    context.contentResolver.openOutputStream(uri)?.use { it.write(pngBytes) } ?: error("无法写入目标文件")
                }
            }.onSuccess { status = "已导出 PNG 角色卡"; busy = false }
                .onFailure { status = it.message ?: "导出失败"; busy = false }
        }
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("card-export-page")) {
        AppTopBar("导出角色卡", { vm.back() }, "back", "返回")
        if (!loaded) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            Column(
                Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(UiSpace.page),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Surface(shape = RoundedCornerShape(18.dp), color = Paper, border = BorderStroke(.5.dp, Line)) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Avatar(friend, 60)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("角色名", color = Muted, style = MaterialTheme.typography.labelSmall)
                            BasicTextField(
                                value = name,
                                onValueChange = { if (it.length <= 30) name = it },
                                singleLine = true,
                                textStyle = TextStyle(color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                                cursorBrush = SolidColor(ContactAccent),
                                modifier = Modifier.fillMaxWidth().testTag("card-export-name"),
                            )
                        }
                    }
                }
                CardTextField("角色设定", definition, "card-export-def", minHeight = 120.dp) { definition = it }
                if (relationship.isNotBlank()) CardTextField("初始关系", relationship, "card-export-rel", minHeight = 72.dp) { relationship = it }
                if (opening.isNotBlank()) CardTextField("开场白", opening, "card-export-opening", minHeight = 84.dp) { opening = it }
                if (hasCardDirectives) {
                    Surface(
                        shape = RoundedCornerShape(16.dp), color = Paper, border = BorderStroke(.5.dp, Line),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(bottom = if (includeCardDirectives) 12.dp else 0.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                Modifier.fillMaxWidth().clickable { includeCardDirectives = !includeCardDirectives }.padding(horizontal = 10.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(
                                    checked = includeCardDirectives,
                                    onCheckedChange = { includeCardDirectives = it },
                                    modifier = Modifier.testTag("card-export-directives"),
                                )
                                Text("附带原卡高级指令与对话示例", color = Ink, style = MaterialTheme.typography.bodyMedium)
                            }
                            if (includeCardDirectives) {
                                Column(Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (cardSystem.isNotBlank()) CardTextField("原卡系统提示", cardSystem, "card-export-system", minHeight = 72.dp) { cardSystem = it }
                                    if (cardPost.isNotBlank()) CardTextField("原卡后置指令", cardPost, "card-export-post", minHeight = 72.dp) { cardPost = it }
                                    if (cardExample.isNotBlank()) CardTextField("原卡对话示例", cardExample, "card-export-example", minHeight = 72.dp) { cardExample = it }
                                }
                            }
                        }
                    }
                }
                if (books.isNotEmpty() && enabledEntryCount > 0) {
                    Surface(
                        shape = RoundedCornerShape(16.dp), color = Paper, border = BorderStroke(.5.dp, Line),
                        modifier = Modifier.fillMaxWidth().clickable { includeBooks = !includeBooks },
                    ) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Checkbox(
                                checked = includeBooks,
                                onCheckedChange = { includeBooks = it },
                                modifier = Modifier.testTag("card-export-books"),
                            )
                            Text("附带已启用的世界书（${books.size} 本 · $enabledEntryCount 条）", color = Ink, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if (bookExportError != null) Text(bookExportError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("card-export-book-error"))
                if (status.isNotEmpty()) Text(status, color = ContactAccent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("card-export-status"))
                PrimaryAction(if (busy) "正在生成…" else "生成 PNG 角色卡", enabled = !busy && name.isNotBlank() && bookExportError == null, modifier = Modifier.fillMaxWidth().testTag("card-export-confirm")) {
                    val safeName = name.trim().replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "character" }
                    exporter.launch("$safeName.png")
                }
            }
        }
    }
}
