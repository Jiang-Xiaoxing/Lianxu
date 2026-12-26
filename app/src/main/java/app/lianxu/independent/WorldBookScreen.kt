package app.lianxu.independent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import java.util.UUID

@Composable internal fun WorldBookListScreen(vm: AppState) {
    var books by remember { mutableStateOf<List<WorldBook>>(emptyList()) }
    var counts by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var createOpen by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(vm, vm.worldBookRevision) {
        books = vm.worldBooks.list()
        counts = vm.worldBooks.linkCounts()
    }

    if (createOpen) {
        AlertDialog(
            onDismissRequest = { createOpen = false; newName = ""; error = "" },
            title = { Text("新建世界书") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { if (it.length <= WorldBookStore.MAX_NAME_CHARS) newName = it },
                        singleLine = true,
                        placeholder = { Text("例如：旧城档案馆") },
                        modifier = Modifier.fillMaxWidth().testTag("wb-create-name"),
                    )
                    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                SoftTextButton(
                    enabled = newName.trim().isNotEmpty(),
                    modifier = Modifier.testTag("wb-create-confirm"),
                    onClick = {
                        scope.launch {
                            runCatching { vm.worldBooks.createAndLink(newName.trim(), null) }
                                .onSuccess { created ->
                                    vm.bumpWorldBookRevision()
                                    createOpen = false; newName = ""; error = ""
                                    vm.open("worldbook-detail", created.id)
                                }
                                .onFailure { error = it.message ?: "创建失败" }
                        }
                    },
                ) { Text("创建") }
            },
            dismissButton = {
                SoftTextButton(onClick = { createOpen = false; newName = ""; error = "" }) { Text("取消") }
            },
        )
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("wb-list-page")) {
        AppTopBar("世界书", { vm.back() }, "back", "返回") {
            SoftTextButton(onClick = { createOpen = true }, modifier = Modifier.testTag("wb-create")) {
                Text("＋ 新建", color = ContactAccent, fontWeight = FontWeight.SemiBold)
            }
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (books.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = Paper,
                    border = BorderStroke(.5.dp, Line),
                    modifier = Modifier.fillMaxWidth().testTag("wb-list-empty"),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("还没有世界书", style = MaterialTheme.typography.titleMedium, color = Ink)
                        PrimaryAction("新建世界书", modifier = Modifier.testTag("wb-create-empty")) { createOpen = true }
                    }
                }
            } else {
                books.forEach { book ->
                    WorldBookSummaryCard(
                        book = book,
                        boundRoles = counts[book.id] ?: 0,
                        onOpen = { vm.open("worldbook-detail", book.id) },
                        onToggle = { enabled ->
                            scope.launch {
                                runCatching { vm.worldBooks.saveBook(book.copy(enabled = enabled)) }
                                    .onSuccess { vm.bumpWorldBookRevision() }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable private fun WorldBookSummaryCard(
    book: WorldBook,
    boundRoles: Int,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val action = remember { InkAction() }
    val shape = RoundedCornerShape(18.dp)
    Surface(
        shape = shape,
        color = Paper,
        border = BorderStroke(.5.dp, Line),
        modifier = Modifier.fillMaxWidth().clip(shape)
            .clickable(role = Role.Button, onClick = onOpen)
            .testTag("wb-book-${book.id}"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(book.name, color = Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${book.entries.size} 条 · 已绑定 $boundRoles 位角色", color = Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            LianxuInkSwitch(
                checked = book.enabled,
                onCheckedChange = { action.change(it, onToggle) },
                modifier = Modifier.testTag("wb-toggle-${book.id}"),
                action = action,
            )
        }
    }
}

@Composable internal fun WorldBookDetailScreen(vm: AppState, bookId: String) {
    var book by remember(bookId) { mutableStateOf<WorldBook?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var renameOpen by remember { mutableStateOf(false) }
    var deleteOpen by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(vm, bookId, vm.worldBookRevision) {
        book = vm.worldBooks.get(bookId)
    }

    val current = book
    if (renameOpen && current != null) {
        AlertDialog(
            onDismissRequest = { renameOpen = false },
            title = { Text("重命名世界书") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { if (it.length <= WorldBookStore.MAX_NAME_CHARS) renameText = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("wb-rename-input"),
                )
            },
            confirmButton = {
                SoftTextButton(enabled = renameText.trim().isNotEmpty(), onClick = {
                    scope.launch {
                        runCatching { vm.worldBooks.saveBook(current.copy(name = renameText.trim())) }
                            .onSuccess { vm.bumpWorldBookRevision(); renameOpen = false }
                    }
                }) { Text("保存") }
            },
            dismissButton = { SoftTextButton(onClick = { renameOpen = false }) { Text("取消") } },
        )
    }

    if (deleteOpen && current != null) {
        AlertDialog(
            onDismissRequest = { deleteOpen = false },
            title = { Text("删除「${current.name}」？") },
            text = { Text("将同时解除所有角色对此世界书的绑定。") },
            confirmButton = {
                SoftTextButton(modifier = Modifier.testTag("wb-delete-confirm"), onClick = {
                    scope.launch {
                        runCatching { vm.worldBooks.deleteBook(current.id) }
                            .onSuccess { vm.bumpWorldBookRevision(); deleteOpen = false; vm.back() }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { SoftTextButton(onClick = { deleteOpen = false }) { Text("取消") } },
        )
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("wb-detail-page")) {
        AppTopBar(current?.name ?: "世界书", { vm.back() }, "back", "返回") {
            if (current != null) {
                SoftTextButton(onClick = { vm.openWorldBookEntry(current.id, null) }, modifier = Modifier.testTag("wb-entry-create")) {
                    Text("＋ 新建", color = ContactAccent, fontWeight = FontWeight.SemiBold)
                }
                Box {
                    SoftIconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("wb-detail-menu").semantics { contentDescription = "更多操作" }) {
                        Text("•••", color = Ink, fontWeight = FontWeight.Bold)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text("重命名") }, onClick = { menuOpen = false; renameText = current.name; renameOpen = true })
                        DropdownMenuItem(text = { Text("删除世界书", color = MaterialTheme.colorScheme.error) }, onClick = { menuOpen = false; deleteOpen = true })
                    }
                }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize().testTag("wb-detail-list"),
            contentPadding = PaddingValues(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (current == null) {
                item(key = "missing") {
                    Text("未找到该世界书", color = Muted, modifier = Modifier.padding(16.dp))
                }
            } else if (current.entries.isEmpty()) {
                item(key = "empty") {
                    Surface(shape = RoundedCornerShape(18.dp), color = Paper, border = BorderStroke(.5.dp, Line), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("还没有词条", style = MaterialTheme.typography.titleMedium, color = Ink)
                            PrimaryAction("新建词条", modifier = Modifier.testTag("wb-entry-create-empty")) { vm.openWorldBookEntry(current.id, null) }
                        }
                    }
                }
            } else {
                items(current.entries, key = { it.id }) { entry ->
                    WorldBookEntryCard(
                        entry = entry,
                        onOpen = { vm.openWorldBookEntry(current.id, entry) },
                        onToggle = { enabled ->
                            scope.launch {
                                runCatching { vm.worldBooks.toggleEntry(current.id, entry.id, enabled) }
                                    .onSuccess { if (it != null) vm.bumpWorldBookRevision() }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable private fun WorldBookEntryCard(
    entry: WorldBookEntry,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val action = remember { InkAction() }
    val shape = RoundedCornerShape(16.dp)
    Surface(
        shape = shape,
        color = Paper,
        border = BorderStroke(.5.dp, Line),
        modifier = Modifier.fillMaxWidth().clip(shape)
            .clickable(role = Role.Button, onClick = onOpen)
            .testTag("wb-entry-${entry.id}"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    entry.title.ifBlank { entry.content.trim().take(24).ifBlank { "未命名词条" } },
                    color = Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (entry.constant) {
                        WorldBookBadge("常驻", ContactTone.Sage)
                    } else if (entry.keys.isNotEmpty()) {
                        entry.keys.take(3).forEach { key -> WorldBookBadge(key, ContactTone.Walnut) }
                    }
                }
            }
            LianxuInkSwitch(
                checked = entry.enabled,
                onCheckedChange = { action.change(it, onToggle) },
                modifier = Modifier.testTag("wb-entry-toggle-${entry.id}"),
                action = action,
            )
        }
    }
}

@Composable internal fun WorldBookBadge(text: String, tone: ContactTone) {
    Text(
        text,
        Modifier.background(tone.fill, RoundedCornerShape(8.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
        color = tone.ink,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun WorldBookEntryEditScreen(vm: AppState, bookId: String) {
    val existing = vm.editingWorldBookEntry
    var title by remember(existing?.id) { mutableStateOf(existing?.title.orEmpty()) }
    var constant by remember(existing?.id) { mutableStateOf(existing?.constant ?: false) }
    var keys by remember(existing?.id) { mutableStateOf(existing?.keys ?: emptyList()) }
    var keyDraft by remember(existing?.id) { mutableStateOf("") }
    val showSecondary = remember(existing?.id) { existing?.selective == true && existing.secondaryKeys.isNotEmpty() }
    var secondaryKeys by remember(existing?.id) { mutableStateOf(existing?.secondaryKeys ?: emptyList()) }
    var secondaryDraft by remember(existing?.id) { mutableStateOf("") }
    var content by remember(existing?.id) { mutableStateOf(existing?.content.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun commitKeys(raw: String, target: List<String>): Pair<List<String>, String> {
        val parts = raw.split(',', '，', '\n', '\r')
        if (parts.size == 1) return target to raw
        val added = parts.dropLast(1).map { it.trim() }.filter { it.isNotEmpty() }.map { it.take(WorldBookStore.MAX_KEY_CHARS) }
        return (target + added).distinct().take(WorldBookStore.MAX_KEYS_PER_ENTRY) to parts.last()
    }

    fun flushDraft(draft: String, target: List<String>): List<String> {
        val extra = draft.split(',', '，', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }.map { it.take(WorldBookStore.MAX_KEY_CHARS) }
        return (target + extra).distinct().take(WorldBookStore.MAX_KEYS_PER_ENTRY)
    }

    fun save() {
        if (saving) return
        val finalKeys = flushDraft(keyDraft, keys)
        val finalSecondary = flushDraft(secondaryDraft, secondaryKeys)
        if (content.isBlank()) { error = "请填写设定内容"; return }
        if (!constant && finalKeys.isEmpty()) { error = "请至少添加一个触发关键词"; return }
        saving = true; error = ""
        scope.launch {
            runCatching {
                val book = vm.worldBooks.get(bookId) ?: error("世界书不存在")
                val entry = WorldBookEntry(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    title = title.trim().take(WorldBookStore.MAX_TITLE_CHARS),
                    keys = finalKeys,
                    secondaryKeys = if (showSecondary) finalSecondary else emptyList(),
                    selective = showSecondary && finalSecondary.isNotEmpty(),
                    constant = constant,
                    enabled = existing?.enabled ?: true,
                    content = content,
                    order = existing?.order ?: book.entries.size,
                )
                val nextEntries = if (existing == null) book.entries + entry
                else book.entries.map { if (it.id == existing.id) entry else it }
                vm.worldBooks.saveBook(book.copy(entries = nextEntries))
            }.onSuccess {
                vm.bumpWorldBookRevision()
                saving = false
                vm.back()
            }.onFailure {
                error = it.message ?: "保存失败"
                saving = false
            }
        }
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("wb-entry-edit-page")) {
        AppTopBar(if (existing == null) "新建词条" else "编辑词条", { vm.back() }, "back", "返回") {
            SoftTextButton(enabled = !saving && content.isNotBlank(), onClick = ::save, modifier = Modifier.testTag("wb-entry-save")) {
                Text("保存", color = if (content.isNotBlank()) ContactAccent else Muted, fontWeight = FontWeight.SemiBold)
            }
        }
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            EntryFieldCard("词条名") {
                BasicTextField(
                    value = title,
                    onValueChange = { if (it.length <= WorldBookStore.MAX_TITLE_CHARS) title = it },
                    singleLine = true,
                    textStyle = TextStyle(color = Ink, fontSize = 15.sp),
                    cursorBrush = SolidColor(ContactAccent),
                    modifier = Modifier.fillMaxWidth().testTag("wb-entry-title"),
                    decorationBox = { inner -> if (title.isEmpty()) Text("例如：旧书店位置", color = Muted, fontSize = 15.sp); inner() },
                )
            }
            EntryTriggerSwitch(constant) { constant = it }
            if (!constant) {
                EntryFieldCard("触发关键词") {
                    if (keys.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            keys.forEach { k ->
                                Text(
                                    "$k ×",
                                    Modifier.clip(RoundedCornerShape(8.dp)).background(ContactTone.Walnut.fill)
                                        .clickable { keys = keys - k }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    color = ContactTone.Walnut.ink, style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    BasicTextField(
                        value = keyDraft,
                        onValueChange = { raw ->
                            val (next, rest) = commitKeys(raw, keys)
                            keys = next; keyDraft = rest
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { keys = flushDraft(keyDraft, keys); keyDraft = "" }),
                        textStyle = TextStyle(color = Ink, fontSize = 15.sp),
                        cursorBrush = SolidColor(ContactAccent),
                        modifier = Modifier.fillMaxWidth().testTag("wb-entry-keys-input"),
                        decorationBox = { inner -> if (keyDraft.isEmpty()) Text("输入关键词，用逗号或回车添加", color = Muted, fontSize = 14.sp); inner() },
                    )
                }
                if (showSecondary) {
                    EntryFieldCard("次关键词") {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            secondaryKeys.forEach { k ->
                                Text(
                                    "$k ×",
                                    Modifier.clip(RoundedCornerShape(8.dp)).background(ContactTone.Sage.fill)
                                        .clickable { secondaryKeys = secondaryKeys - k }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                    color = ContactTone.Sage.ink, style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        BasicTextField(
                            value = secondaryDraft,
                            onValueChange = { raw ->
                                val (next, rest) = commitKeys(raw, secondaryKeys)
                                secondaryKeys = next; secondaryDraft = rest
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { secondaryKeys = flushDraft(secondaryDraft, secondaryKeys); secondaryDraft = "" }),
                            textStyle = TextStyle(color = Ink, fontSize = 15.sp),
                            cursorBrush = SolidColor(ContactAccent),
                            modifier = Modifier.fillMaxWidth().testTag("wb-entry-secondary-keys"),
                            decorationBox = { inner -> if (secondaryDraft.isEmpty()) Text("输入次关键词", color = Muted, fontSize = 14.sp); inner() },
                        )
                    }
                }
            }
            EntryFieldCard("设定内容") {
                BasicTextField(
                    value = content,
                    onValueChange = { if (it.length <= WorldBookStore.MAX_CONTENT_CHARS) content = it },
                    textStyle = TextStyle(color = Ink, fontSize = 15.sp, lineHeight = 23.sp),
                    cursorBrush = SolidColor(ContactAccent),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp).testTag("wb-entry-content"),
                    decorationBox = { inner -> if (content.isEmpty()) Text("写下背景设定，支持 {{char}} 与 {{user}}", color = Muted, fontSize = 14.sp); inner() },
                )
            }
            if (existing != null) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Paper,
                    border = BorderStroke(.5.dp, Line),
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = !saving, role = Role.Button) {
                            scope.launch {
                                runCatching {
                                    val book = vm.worldBooks.get(bookId) ?: return@runCatching
                                    vm.worldBooks.saveBook(book.copy(entries = book.entries.filterNot { it.id == existing.id }))
                                }.onSuccess { vm.bumpWorldBookRevision(); vm.back() }
                            }
                        }
                        .testTag("wb-entry-delete"),
                ) {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        Text("删除词条", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
        }
    }
}

@Composable private fun EntryFieldCard(label: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, Modifier.padding(horizontal = 4.dp), color = Muted, style = MaterialTheme.typography.labelMedium)
        Surface(shape = RoundedCornerShape(16.dp), color = Paper, border = BorderStroke(.5.dp, Line)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), content = content)
        }
    }
}

@Composable private fun EntryTriggerSwitch(constant: Boolean, onChange: (Boolean) -> Unit) {
    val dark = Paper.luminance() < 0.5f
    val trackBg = if (dark) Color(0xFF2B2621) else Color(0xFFECE5DA)
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(trackBg).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf(false to "关键词触发", true to "始终生效").forEach { (isConstant, label) ->
            val active = constant == isConstant
            Box(
                Modifier.weight(1f).heightIn(min = 42.dp).clip(RoundedCornerShape(9.dp))
                    .background(if (active) Paper else Color.Transparent)
                    .clickable(role = Role.Tab) { onChange(isConstant) }
                    .semantics { selected = active }
                    .testTag(if (isConstant) "wb-mode-constant" else "wb-mode-keys"),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (active) ContactAccent else Muted, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp)
            }
        }
    }
}

@Composable internal fun RoleWorldBookLinkScreen(vm: AppState, friendId: String) {
    var books by remember { mutableStateOf<List<WorldBook>>(emptyList()) }
    var linked by remember { mutableStateOf<List<String>>(emptyList()) }
    var createOpen by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(vm, friendId, vm.worldBookRevision) {
        books = vm.worldBooks.list()
        linked = vm.worldBooks.linkIds(friendId)
    }

    if (createOpen) {
        AlertDialog(
            onDismissRequest = { createOpen = false; newName = "" },
            title = { Text("新建并绑定") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { if (it.length <= WorldBookStore.MAX_NAME_CHARS) newName = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("wb-role-create-name"),
                )
            },
            confirmButton = {
                SoftTextButton(enabled = newName.trim().isNotEmpty(), onClick = {
                    scope.launch {
                        runCatching { vm.worldBooks.createAndLink(newName.trim(), friendId) }
                            .onSuccess { vm.bumpWorldBookRevision(); createOpen = false; newName = "" }
                    }
                }) { Text("创建") }
            },
            dismissButton = { SoftTextButton(onClick = { createOpen = false; newName = "" }) { Text("取消") } },
        )
    }

    fun updateLinks(next: List<String>) {
        linked = next
        scope.launch {
            vm.worldBooks.saveLinks(friendId, next)
            vm.bumpWorldBookRevision()
        }
    }

    val orderedBooks = remember(books, linked) {
        val byId = books.associateBy { it.id }
        linked.mapNotNull { byId[it] } + books.filterNot { it.id in linked }
    }

    Column(Modifier.fillMaxSize().background(Chrome).testTag("wb-role-link-page")) {
        AppTopBar("世界书", { vm.back() }, "back", "返回") {
            SoftTextButton(onClick = { createOpen = true }, modifier = Modifier.testTag("wb-role-create")) {
                Text("新建", color = ContactAccent, fontWeight = FontWeight.SemiBold)
            }
            SoftTextButton(onClick = { vm.open("worldbook-list") }, modifier = Modifier.testTag("wb-manage-all")) {
                Text("管理全部", color = Ink)
            }
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(UiSpace.page),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (orderedBooks.isEmpty()) {
                Surface(shape = RoundedCornerShape(18.dp), color = Paper, border = BorderStroke(.5.dp, Line), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("还没有世界书", style = MaterialTheme.typography.titleMedium, color = Ink)
                        PrimaryAction("新建并绑定", modifier = Modifier.testTag("wb-role-create-empty")) { createOpen = true }
                    }
                }
            } else {
                orderedBooks.forEach { book ->
                    val boundIdx = linked.indexOf(book.id)
                    val isBound = boundIdx >= 0
                    val shape = RoundedCornerShape(16.dp)
                    Surface(
                        shape = shape, color = Paper, border = BorderStroke(.5.dp, Line),
                        modifier = Modifier.fillMaxWidth().clip(shape).testTag("wb-role-item-${book.id}"),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Checkbox(
                                checked = isBound,
                                onCheckedChange = { checked ->
                                    updateLinks(if (checked) linked + book.id else linked - book.id)
                                },
                                modifier = Modifier.testTag("wb-bind-${book.id}"),
                            )
                            Column(
                                Modifier.weight(1f).clickable { vm.open("worldbook-detail", book.id) },
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(book.name, color = Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${book.entries.size} 条" + if (!book.enabled) " · 已停用" else "", color = Muted, style = MaterialTheme.typography.bodySmall)
                            }
                            if (isBound && linked.size > 1) {
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    SoftIconButton(
                                        enabled = boundIdx > 0,
                                        modifier = Modifier.size(36.dp).testTag("wb-move-up-${book.id}").semantics { contentDescription = "上移" },
                                        onClick = {
                                            val next = linked.toMutableList()
                                            val tmp = next[boundIdx - 1]; next[boundIdx - 1] = next[boundIdx]; next[boundIdx] = tmp
                                            updateLinks(next)
                                        },
                                    ) { Text("↑", color = if (boundIdx > 0) Ink else Muted) }
                                    SoftIconButton(
                                        enabled = boundIdx < linked.lastIndex,
                                        modifier = Modifier.size(36.dp).testTag("wb-move-down-${book.id}").semantics { contentDescription = "下移" },
                                        onClick = {
                                            val next = linked.toMutableList()
                                            val tmp = next[boundIdx + 1]; next[boundIdx + 1] = next[boundIdx]; next[boundIdx] = tmp
                                            updateLinks(next)
                                        },
                                    ) { Text("↓", color = if (boundIdx < linked.lastIndex) Ink else Muted) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
