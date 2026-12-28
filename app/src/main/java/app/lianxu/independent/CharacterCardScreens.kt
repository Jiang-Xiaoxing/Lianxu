package app.lianxu.independent

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.absoluteValue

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
    return { launcher.launch(arrayOf("image/png", "image/webp", "application/zip", "application/octet-stream", "application/json", "text/plain", "*/*")) }
}

private enum class CardImportDeckPage(val title: String) {
    HERO("名片与风格"),
    DEFINITION("角色设定"),
    RELATIONSHIP("初始关系"),
    OPENING("开场白"),
    WORLDBOOK("附带世界书"),
}

private data class BookByteBudget(val emptyBookBytes: Int, val entryCosts: Map<String, Int>) {
    fun totalBytes(selectedIds: Set<String>): Int {
        var sum = 0
        var count = 0
        for ((id, cost) in entryCosts) {
            if (id in selectedIds) {
                sum += cost
                count++
            }
        }
        return if (count == 0) 0 else emptyBookBytes + sum + (count - 1)
    }
}

private fun buildBookByteBudget(book: WorldBook): BookByteBudget {
    val emptyJson = com.google.gson.JsonObject().apply {
        addProperty("id", "00000000-0000-0000-0000-000000000000")
        addProperty("name", book.name.trim())
        addProperty("enabled", book.enabled)
        addProperty("updatedAt", 9_999_999_999_999L)
        addProperty("revision", maxOf(1L, book.revision))
        add("entries", com.google.gson.JsonArray())
    }.toString()
    val emptyBytes = emptyJson.toByteArray(Charsets.UTF_8).size
    val costs = LinkedHashMap<String, Int>(book.entries.size)
    for (entry in book.entries) {
        costs[entry.id] = WorldBookStore.encodeEntry(entry.copy(enabled = true).normalized())
            .toString().toByteArray(Charsets.UTF_8).size
    }
    return BookByteBudget(emptyBytes, costs)
}

private fun trimBookEntriesToFit(book: WorldBook, budget: BookByteBudget, selectedIds: Set<String>): Set<String> {
    val picked = LinkedHashSet<String>()
    var bytes = budget.emptyBookBytes
    for (entry in book.entries) {
        if (entry.id !in selectedIds) continue
        if (picked.size >= WorldBookStore.MAX_ENTRIES_PER_BOOK) break
        val cost = budget.entryCosts[entry.id] ?: continue
        val nextBytes = bytes + cost + if (picked.isNotEmpty()) 1 else 0
        if (nextBytes <= WorldBookStore.MAX_BOOK_BYTES) {
            picked += entry.id
            bytes = nextBytes
        } else {
            break
        }
    }
    return picked
}

internal fun importedCardPrompts(
    parsed: ParsedCharacterCard,
    definition: String,
    relationship: String,
    opening: String,
    cardStyle: Boolean,
    cardSystemPrompt: String,
    cardPostHistory: String,
    cardMesExample: String,
) = RolePrompts(
    characterDefinition = definition,
    initialRelationship = relationship,
    opening = opening,
    expression = parsed.expression,
    extra = parsed.extra,
    cardStyleMode = if (cardStyle) "card" else "daily",
    cardSystemPrompt = cardSystemPrompt,
    cardPostHistory = cardPostHistory,
    cardMesExample = cardMesExample,
    wechatEnabled = !cardStyle,
)

@Composable internal fun CharacterCardImportScreen(vm: AppState) {
    val parsed = vm.pendingCardImport ?: return
    var name by remember(parsed) { mutableStateOf(parsed.name) }
    var definition by remember(parsed) { mutableStateOf(parsed.characterDefinition) }
    var relationship by remember(parsed) { mutableStateOf(parsed.initialRelationship) }
    val hasPrimaryOpening = parsed.opening.isNotBlank()
    val initialOpenings = remember(parsed) {
        when {
            hasPrimaryOpening -> listOf(parsed.opening) + parsed.alternateGreetings
            parsed.alternateGreetings.isNotEmpty() -> parsed.alternateGreetings
            else -> listOf("")
        }
    }
    val openingDrafts = remember(parsed) { mutableStateListOf<String>().apply { addAll(initialOpenings) } }
    var selectedOpeningIdx by remember(parsed) { mutableIntStateOf(0) }
    var cardSystemPrompt by remember(parsed) { mutableStateOf(parsed.cardSystemPrompt) }
    var cardPostHistory by remember(parsed) { mutableStateOf(parsed.cardPostHistory) }
    var cardMesExample by remember(parsed) { mutableStateOf(parsed.cardMesExample) }
    val styleDraftKey = remember(parsed) {
        listOf(parsed.name, parsed.characterDefinition, parsed.cardSystemPrompt, parsed.cardPostHistory, parsed.cardMesExample)
            .joinToString("\u0000").hashCode()
    }
    var cardStyle by rememberSaveable(styleDraftKey) { mutableStateOf(parsed.cardSystemPrompt.isNotBlank() || parsed.cardPostHistory.isNotBlank()) }
    var checkedEntries by remember(parsed) {
        mutableStateOf(parsed.book?.entries?.filter { it.enabled }?.map { it.id }?.toSet() ?: emptySet())
    }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    val selectedOpening = openingDrafts.getOrElse(selectedOpeningIdx) { "" }
    val hasOverflow = name.trim().length > 30 || definition.length > 8000 ||
        relationship.length > 4000 || selectedOpening.length > 8000 ||
        cardSystemPrompt.length > 8000 || cardPostHistory.length > 8000 || cardMesExample.length > 8000

    val previewBitmap = remember(parsed.avatarPngBytes) {
        parsed.avatarPngBytes?.let { bytes -> runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull() }
    }
    val book = parsed.book?.takeIf { it.entries.isNotEmpty() }
    val hasRelationship = parsed.initialRelationship.isNotBlank()
    val pages = remember(book != null, hasRelationship) {
        buildList {
            add(CardImportDeckPage.HERO)
            add(CardImportDeckPage.DEFINITION)
            if (hasRelationship) add(CardImportDeckPage.RELATIONSHIP)
            add(CardImportDeckPage.OPENING)
            if (book != null) add(CardImportDeckPage.WORLDBOOK)
        }
    }
    val stepTitles = remember(pages) { pages.map { it.title } }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { pages.size })
    val reduced = scope.coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val focusManager = LocalFocusManager.current
    LaunchedEffect(pagerState.currentPage) { focusManager.clearFocus() }

    val bookBudget = remember(book) { book?.let(::buildBookByteBudget) }
    val selectedBookBytes = remember(bookBudget, checkedEntries) {
        bookBudget?.totalBytes(checkedEntries) ?: 0
    }
    val isBookOverLimit = checkedEntries.size > WorldBookStore.MAX_ENTRIES_PER_BOOK ||
        selectedBookBytes > WorldBookStore.MAX_BOOK_BYTES

    fun jumpToPage(target: CardImportDeckPage) {
        val idx = pages.indexOf(target)
        if (idx >= 0) scope.launch { pagerState.animateScrollToPage(idx) }
    }

    Column(Modifier.fillMaxSize().background(Chrome).imePadding().testTag("card-import-page")) {
        AppTopBar("导入角色卡", { vm.back() }, "back", "返回")
        CardImportDeckProgress(
            stepTitles = stepTitles,
            currentPage = pagerState.currentPage.coerceIn(0, pages.lastIndex),
            reduced = reduced,
            onSelect = { idx -> scope.launch { pagerState.animateScrollToPage(idx) } },
        )
        HorizontalPager(
            state = pagerState,
            contentPadding = PaddingValues(horizontal = 26.dp),
            pageSpacing = 8.dp,
            beyondViewportPageCount = 1,
            modifier = Modifier.weight(1f).fillMaxWidth().padding(vertical = 4.dp).testTag("card-import-pager"),
        ) { page ->
            val kind = pages[page]
            val pageOffset = ((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
            val isCurrent = page == pagerState.currentPage
            Surface(
                modifier = Modifier.fillMaxSize()
                    .graphicsLayer {
                        val s = if (reduced) 1f else lerp(1f, 0.96f, pageOffset)
                        scaleX = s
                        scaleY = s
                        alpha = lerp(1f, 0.7f, pageOffset)
                    }
                    .testTag("card-import-deck-$page"),
                shape = RoundedCornerShape(22.dp),
                color = Paper,
                border = BorderStroke(0.5.dp, Line),
                shadowElevation = 2.dp,
            ) {
                Box(Modifier.fillMaxSize()) {
                    val contentModifier = Modifier.fillMaxSize()
                        .then(if (isCurrent) Modifier else Modifier.clearAndSetSemantics {})
                    if (kind == CardImportDeckPage.WORLDBOOK && book != null) {
                        CardImportWorldBookDeckCard(
                            book = book,
                            checkedEntries = checkedEntries,
                            selectedBytes = selectedBookBytes,
                            overLimit = isBookOverLimit,
                            pageNumber = page + 1,
                            totalPages = pages.size,
                            onTrim = { bookBudget?.let { checkedEntries = trimBookEntriesToFit(book, it, checkedEntries) } },
                            onToggle = { entryId, nextChecked ->
                                checkedEntries = if (nextChecked) checkedEntries + entryId else checkedEntries - entryId
                            },
                            modifier = contentModifier.padding(16.dp),
                        )
                    } else {
                        Column(
                            contentModifier.verticalScroll(rememberScrollState()).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            when (kind) {
                                CardImportDeckPage.HERO -> CardImportHeroDeckCard(
                                    name = name,
                                    previewBitmap = previewBitmap,
                                    hasOverflow = hasOverflow,
                                    cardStyle = cardStyle,
                                    cardSystemPrompt = cardSystemPrompt,
                                    cardMesExample = cardMesExample,
                                    cardPostHistory = cardPostHistory,
                                    onName = { name = it },
                                    onTrim = {
                                        name = name.trim().take(30)
                                        definition = definition.take(8000)
                                        relationship = relationship.take(4000)
                                        openingDrafts[selectedOpeningIdx] = selectedOpening.take(8000)
                                        cardSystemPrompt = cardSystemPrompt.take(8000)
                                        cardPostHistory = cardPostHistory.take(8000)
                                        cardMesExample = cardMesExample.take(8000)
                                    },
                                    onCardStyle = { cardStyle = it },
                                )
                                CardImportDeckPage.DEFINITION -> CardImportSingleFieldDeckCard(
                                    title = "角色设定",
                                    pageNumber = page + 1,
                                    totalPages = pages.size,
                                    value = definition,
                                    maxChars = 8000,
                                    tag = "card-import-def",
                                    onValue = { definition = it },
                                )
                                CardImportDeckPage.RELATIONSHIP -> CardImportSingleFieldDeckCard(
                                    title = "初始关系",
                                    pageNumber = page + 1,
                                    totalPages = pages.size,
                                    value = relationship,
                                    maxChars = 4000,
                                    tag = "card-import-rel",
                                    onValue = { relationship = it },
                                )
                                CardImportDeckPage.OPENING -> CardImportOpeningDeckCard(
                                    pageNumber = page + 1,
                                    totalPages = pages.size,
                                    openings = openingDrafts,
                                    selectedIndex = selectedOpeningIdx,
                                    hasPrimaryOpening = hasPrimaryOpening,
                                    onSelect = { selectedOpeningIdx = it },
                                    onValue = { openingDrafts[selectedOpeningIdx] = it },
                                )
                                CardImportDeckPage.WORLDBOOK -> Unit
                            }
                        }
                    }
                    if (!isCurrent) {
                        Box(
                            Modifier.matchParentSize()
                                .clearAndSetSemantics {}
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { scope.launch { pagerState.animateScrollToPage(page) } },
                        )
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            PrimaryAction(if (busy) "正在导入…" else "导入角色", enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("card-import-confirm")) {
                if (name.trim().isEmpty()) {
                    error = "请填写角色名"; jumpToPage(CardImportDeckPage.HERO); return@PrimaryAction
                }
                if (name.trim().length > 30 || cardSystemPrompt.length > 8000 || cardPostHistory.length > 8000 || cardMesExample.length > 8000) {
                    error = "部分字段超过字数上限，请编辑或点击一键裁切"; jumpToPage(CardImportDeckPage.HERO); return@PrimaryAction
                }
                if (definition.isBlank()) {
                    error = "请填写角色设定"; jumpToPage(CardImportDeckPage.DEFINITION); return@PrimaryAction
                }
                if (definition.length > 8000) {
                    error = "角色设定超过 8000 字，请编辑或返回首卡点击一键裁切"; jumpToPage(CardImportDeckPage.DEFINITION); return@PrimaryAction
                }
                if (relationship.length > 4000) {
                    error = "初始关系超过 4000 字，请编辑或返回首卡点击一键裁切"; jumpToPage(CardImportDeckPage.RELATIONSHIP); return@PrimaryAction
                }
                if (selectedOpening.length > 8000) {
                    error = "开场白超过 8000 字，请编辑或返回首卡点击一键裁切"; jumpToPage(CardImportDeckPage.OPENING); return@PrimaryAction
                }
                if (book != null && isBookOverLimit) {
                    error = "附带世界书超出 1000 条或 2 MB 上限，请点击一键精简"; jumpToPage(CardImportDeckPage.WORLDBOOK); return@PrimaryAction
                }
                busy = true; error = ""
                scope.launch {
                    val prompts = importedCardPrompts(
                        parsed = parsed,
                        definition = definition,
                        relationship = relationship,
                        opening = selectedOpening,
                        cardStyle = cardStyle,
                        cardSystemPrompt = cardSystemPrompt,
                        cardPostHistory = cardPostHistory,
                        cardMesExample = cardMesExample,
                    )
                    val selectedBook = book?.let { b ->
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

@Composable private fun CardImportDeckProgress(
    stepTitles: List<String>,
    currentPage: Int,
    reduced: Boolean,
    onSelect: (Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "${currentPage + 1} / ${stepTitles.size} · ${stepTitles[currentPage]}",
            modifier = Modifier.weight(1f).testTag("card-import-step-label"),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = ContactAccent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
            stepTitles.indices.forEach { idx ->
                val active = idx == currentPage
                val dotWidth by animateDpAsState(
                    targetValue = if (active) 18.dp else 6.dp,
                    animationSpec = if (reduced) snap() else tween(260, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)),
                    label = "导入进度圆点",
                )
                Box(
                    Modifier.height(28.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(idx) }
                        .padding(horizontal = 2.5.dp)
                        .testTag("card-import-dot-$idx"),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(dotWidth, 6.dp)
                            .clip(CircleShape)
                            .background(if (active) ContactAccent else Line),
                    )
                }
            }
        }
    }
}

@Composable private fun CardImportHeroDeckCard(
    name: String,
    previewBitmap: androidx.compose.ui.graphics.ImageBitmap?,
    hasOverflow: Boolean,
    cardStyle: Boolean,
    cardSystemPrompt: String,
    cardMesExample: String,
    cardPostHistory: String,
    onName: (String) -> Unit,
    onTrim: () -> Unit,
    onCardStyle: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(58.dp).clip(RoundedCornerShape(16.dp)).background(Chrome).border(0.5.dp, Line, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (previewBitmap != null) {
                Image(previewBitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Text(name.trim().firstOrNull()?.toString() ?: "角", fontSize = 24.sp, color = Ink)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("角色名", color = Muted, style = MaterialTheme.typography.labelSmall)
            BasicTextField(
                value = name,
                onValueChange = onName,
                singleLine = true,
                textStyle = TextStyle(color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold),
                cursorBrush = SolidColor(ContactAccent),
                modifier = Modifier.fillMaxWidth().testTag("card-import-name"),
            )
        }
    }
    if (hasOverflow) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = ContactTone.Amber.fill,
            border = BorderStroke(0.5.dp, ContactTone.Amber.ink.copy(alpha = 0.25f)),
        ) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("部分内容超出字数上限", Modifier.weight(1f), color = ContactTone.Amber.ink, style = MaterialTheme.typography.bodySmall)
                SoftTextButton(modifier = Modifier.testTag("card-import-trim"), onClick = onTrim) {
                    Text("一键裁切", color = ContactTone.Amber.ink, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    if (cardSystemPrompt.isNotBlank() || cardMesExample.isNotBlank() || cardPostHistory.isNotBlank()) {
        CardStyleDiffCard(
            cardMode = cardStyle,
            cardSystemPrompt = cardSystemPrompt,
            cardMesExample = cardMesExample,
            cardPostHistory = cardPostHistory,
            onChange = onCardStyle,
        )
    }
}

@Composable private fun CardImportSingleFieldDeckCard(
    title: String,
    pageNumber: Int,
    totalPages: Int,
    value: String,
    maxChars: Int,
    tag: String,
    onValue: (String) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = ContactAccent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        val over = value.length > maxChars
        Text(
            "${value.length} / $maxChars",
            color = if (over) MaterialTheme.colorScheme.error else Muted,
            fontSize = 11.5.sp,
        )
        Spacer(Modifier.width(8.dp))
        Text("$pageNumber / $totalPages", color = Muted, fontSize = 11.5.sp)
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Chrome)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValue,
            textStyle = TextStyle(color = Ink, fontSize = 14.5.sp, lineHeight = 22.sp),
            cursorBrush = SolidColor(ContactAccent),
            modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp).testTag(tag),
        )
    }
}

@Composable private fun CardImportOpeningDeckCard(
    pageNumber: Int,
    totalPages: Int,
    openings: List<String>,
    selectedIndex: Int,
    hasPrimaryOpening: Boolean,
    onSelect: (Int) -> Unit,
    onValue: (String) -> Unit,
) {
    val active = openings.getOrElse(selectedIndex) { "" }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("开场白", Modifier.weight(1f), color = ContactAccent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        val over = active.length > 8000
        Text(
            "${active.length} / 8000",
            color = if (over) MaterialTheme.colorScheme.error else Muted,
            fontSize = 11.5.sp,
        )
        Spacer(Modifier.width(8.dp))
        Text("$pageNumber / $totalPages", color = Muted, fontSize = 11.5.sp)
    }
    if (openings.size >= 2) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            openings.indices.forEach { idx ->
                val selected = idx == selectedIndex
                val label = if (hasPrimaryOpening && idx == 0) "主开场" else "备选 ${idx + 1}"
                Box(
                    Modifier.clip(CircleShape)
                        .background(if (selected) ContactAccent else Chrome)
                        .clickable { onSelect(idx) }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("card-import-opening-tab-$idx"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (selected) Paper else Ink,
                        fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }
    }
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Chrome)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        BasicTextField(
            value = active,
            onValueChange = onValue,
            textStyle = TextStyle(color = Ink, fontSize = 14.5.sp, lineHeight = 22.sp),
            cursorBrush = SolidColor(ContactAccent),
            modifier = Modifier.fillMaxWidth().heightIn(min = 210.dp).testTag("card-import-opening"),
        )
    }
}

@Composable private fun CardImportWorldBookDeckCard(
    book: WorldBook,
    checkedEntries: Set<String>,
    selectedBytes: Int,
    overLimit: Boolean,
    pageNumber: Int,
    totalPages: Int,
    onTrim: () -> Unit,
    onToggle: (String, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sizeKb = ((selectedBytes + 1023) / 1024).coerceAtLeast(if (selectedBytes > 0) 1 else 0)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "附带世界书 · ${book.name}",
                modifier = Modifier.weight(1f),
                color = ContactAccent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "已选 ${checkedEntries.size} / ${book.entries.size} 条 · $sizeKb KB",
                modifier = Modifier.testTag("card-import-wb-count"),
                color = if (overLimit) ContactTone.Amber.ink else Muted,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        if (overLimit) {
            Surface(
                modifier = Modifier.fillMaxWidth().testTag("card-import-wb-overflow"),
                shape = RoundedCornerShape(14.dp),
                color = ContactTone.Amber.fill,
                border = BorderStroke(0.5.dp, ContactTone.Amber.ink.copy(alpha = 0.25f)),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "已超过 1000 条或 2 MB 上限",
                        Modifier.weight(1f),
                        color = ContactTone.Amber.ink,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    SoftTextButton(modifier = Modifier.testTag("card-import-wb-trim"), onClick = onTrim) {
                        Text("一键精简", color = ContactTone.Amber.ink, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            itemsIndexed(book.entries, key = { _, e -> e.id }) { idx, entry ->
                if (idx > 0) HorizontalDivider(thickness = 0.5.dp, color = Line)
                val checked = entry.id in checkedEntries
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { onToggle(entry.id, !checked) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { on -> onToggle(entry.id, on) },
                        modifier = Modifier.testTag("card-import-entry-${entry.id}"),
                    )
                    Text(
                        entry.title.ifBlank { entry.content.trim().take(24).ifBlank { "未命名词条" } },
                        Modifier.weight(1f),
                        color = Ink,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    WorldBookBadge(if (entry.constant) "常驻" else "关键词", if (entry.constant) ContactTone.Sage else ContactTone.Walnut)
                }
            }
        }
        Text(
            "$pageNumber / $totalPages",
            Modifier.align(Alignment.End),
            color = Muted,
            fontSize = 11.sp,
        )
    }
}

private data class CardDiffRow(
    val key: String,
    val tag: String,
    val title: String,
    val body: String,
    val active: Boolean,
    val showCount: Boolean,
)

@Composable internal fun CardStyleDiffCard(
    cardMode: Boolean,
    cardSystemPrompt: String,
    cardMesExample: String,
    cardPostHistory: String,
    onChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardKeys = remember(cardSystemPrompt, cardMesExample, cardPostHistory) {
        buildList {
            if (cardSystemPrompt.isNotBlank()) add("system")
            if (cardMesExample.isNotBlank()) add("example")
            if (cardPostHistory.isNotBlank()) add("post")
        }
    }
    val openMap = remember(cardKeys) {
        mutableStateMapOf<String, Boolean>().apply {
            if (cardMode) {
                cardKeys.firstOrNull()?.let { put(it, true) }
            }
        }
    }
    val reduced = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f
    val switchMode: (Boolean) -> Unit = { isCard ->
        if (isCard) {
            if (cardKeys.none { openMap[it] == true }) {
                cardKeys.firstOrNull()?.let { openMap[it] = true }
            }
        } else {
            cardKeys.forEach { openMap[it] = false }
        }
        onChange(isCard)
    }
    val rows = buildList {
        if (cardSystemPrompt.isNotBlank()) add(CardDiffRow("system", "card-diff-row-system", "原卡系统引导", cardSystemPrompt, cardMode, true))
        if (cardMesExample.isNotBlank()) add(CardDiffRow("example", "card-diff-row-example", "原卡对话示例", cardMesExample, cardMode, true))
        if (cardPostHistory.isNotBlank()) add(CardDiffRow("post", "card-diff-row-post", "原卡风格补充", cardPostHistory, cardMode, true))
    }

    Surface(
        modifier = modifier.fillMaxWidth().testTag("card-style-diff"),
        shape = RoundedCornerShape(18.dp),
        color = Paper,
        border = BorderStroke(0.5.dp, Line),
    ) {
        Column(Modifier.fillMaxWidth()) {
            CardStyleTabs(cardMode = cardMode, reduced = reduced, onSelect = switchMode)
            if (rows.isNotEmpty()) {
                Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    rows.forEachIndexed { index, row ->
                        if (index > 0) {
                            HorizontalDivider(
                                Modifier.padding(horizontal = 14.dp),
                                thickness = 0.5.dp,
                                color = Line.copy(alpha = 0.75f),
                            )
                        }
                        CardDiffRowItem(
                            row = row,
                            expanded = openMap[row.key] == true,
                            reduced = reduced,
                            onToggle = { openMap[row.key] = !(openMap[row.key] == true) },
                        )
                    }
                }
            }
        }
    }
}

@Composable private fun CardStyleTabs(
    cardMode: Boolean,
    reduced: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    val lineColor = Line
    BoxWithConstraints(
        Modifier.fillMaxWidth().drawBehind {
            drawLine(lineColor, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 0.5.dp.toPx())
        },
    ) {
        val indicatorWidth = 32.dp
        val targetX = if (cardMode) maxWidth * 0.75f - indicatorWidth / 2 else maxWidth * 0.25f - indicatorWidth / 2
        val indicatorX by animateDpAsState(
            targetValue = targetX,
            animationSpec = if (reduced) snap() else tween(220, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f)),
            label = "风格页签指示线",
        )
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            listOf(false to "恋叙日常风", true to "原卡风格").forEach { (isCard, label) ->
                val active = cardMode == isCard
                Box(
                    Modifier.weight(1f).heightIn(min = 44.dp)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                        ) { onSelect(isCard) }
                        .semantics { selected = active }
                        .testTag(if (isCard) "card-style-card" else "card-style-daily"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (active) Ink else Muted,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        fontSize = 14.sp,
                        maxLines = 1,
                    )
                }
            }
        }
        Box(
            Modifier.align(Alignment.BottomStart)
                .offset(x = indicatorX)
                .size(indicatorWidth, 2.dp)
                .background(ContactAccent, RoundedCornerShape(2.dp)),
        )
    }
}

@Composable private fun CardDiffRowItem(
    row: CardDiffRow,
    expanded: Boolean,
    reduced: Boolean,
    onToggle: () -> Unit,
) {
    val activeInk = ContactTone.Sage.ink
    val mutedInk = Muted.copy(alpha = 0.65f)
    val lineColor = Line
    val chevronColor = Muted.copy(alpha = 0.7f)
    val chevAngle by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = if (reduced) snap() else tween(180),
        label = "对比行箭头",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { onToggle() }
                .testTag(row.tag)
                .padding(horizontal = 15.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Canvas(Modifier.size(15.dp)) {
                scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                    if (row.active) {
                        val path = Path().apply {
                            moveTo(5f, 12.5f)
                            lineTo(9.8f, 17.2f)
                            lineTo(19f, 7.5f)
                        }
                        drawPath(path, activeInk, style = Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    } else {
                        drawLine(mutedInk, Offset(7f, 7f), Offset(17f, 17f), strokeWidth = 1.9f, cap = StrokeCap.Round)
                        drawLine(mutedInk, Offset(17f, 7f), Offset(7f, 17f), strokeWidth = 1.9f, cap = StrokeCap.Round)
                    }
                }
            }
            Text(
                text = row.title,
                modifier = Modifier.weight(1f),
                color = if (row.active) Ink else Muted.copy(alpha = 0.72f),
                fontWeight = if (row.active) FontWeight.Medium else FontWeight.Normal,
                fontSize = 13.5.sp,
                textDecoration = if (row.active) TextDecoration.None else TextDecoration.LineThrough,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.showCount) {
                Text(
                    text = "${row.body.length} 字",
                    color = Muted.copy(alpha = if (row.active) 0.8f else 0.55f),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                )
            }
            Canvas(Modifier.size(14.dp).graphicsLayer { rotationZ = chevAngle }) {
                scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                    val path = Path().apply {
                        moveTo(6f, 9f)
                        lineTo(12f, 15f)
                        lineTo(18f, 9f)
                    }
                    drawPath(path, chevronColor, style = Stroke(1.9f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (reduced) EnterTransition.None else androidx.compose.animation.expandVertically(),
            exit = if (reduced) ExitTransition.None else androidx.compose.animation.shrinkVertically(),
        ) {
            Box(
                Modifier.fillMaxWidth()
                    .padding(start = 40.dp, end = 15.dp, bottom = 13.dp)
                    .drawBehind {
                        drawLine(lineColor, Offset(0f, 2.dp.toPx()), Offset(0f, size.height - 2.dp.toPx()), strokeWidth = 2.dp.toPx())
                    }
                    .padding(start = 10.dp)
                    .heightIn(max = 160.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = row.body,
                    color = if (row.active) Ink.copy(alpha = 0.88f) else Muted.copy(alpha = 0.72f),
                    fontSize = 12.5.sp,
                    lineHeight = 20.sp,
                    textDecoration = if (row.active) TextDecoration.None else TextDecoration.LineThrough,
                )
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
