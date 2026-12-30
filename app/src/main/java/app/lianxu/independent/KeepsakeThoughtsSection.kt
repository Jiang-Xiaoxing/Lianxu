package app.lianxu.independent

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class KeepsakeThoughtFilter(val tag: String, val label: String) {
    ALL("all", "全部"),
    SETTLED("settled", "已了却"),
    MOMENT("moment", "片刻"),
    FADED("faded", "已淡去"),
}

internal class KeepsakeThoughtsColors(val night: Boolean) {
    val bg = if (night) Color(0xFF241F1C) else Color(0xFFF6F2EC)
    val card = if (night) Color(0xFF2E2623) else Color(0xFFFFFDFB)
    val border = if (night) Color(0xFF473A35) else Color(0xFFECE0DA)
    val ink = if (night) Color(0xFFF4EAE2) else Color(0xFF3A241D)
    val sub = if (night) Color(0xFFBBA99D) else Color(0xFF8B6B60)
    val rose = if (night) Color(0xFFE0B3A2) else Color(0xFF8C5849)
    val roseDot = if (night) Color(0xFFD59688) else Color(0xFFC48272)
    val sage = if (night) Color(0xFF9AC0A6) else Color(0xFF587D64)
    val sageDot = if (night) Color(0xFF8BB096) else Color(0xFF6A9077)
    val line = if (night) Color(0xFF7B5C52) else Color(0xFFD6B4A7)
    val pillBg = if (night) Color(0xFF352C28) else Color(0xFFEFE6DE)
    val deleteRed = if (night) Color(0xFFD98A7E) else Color(0xFFB45A4F)
}

internal class KeepsakeThoughtsState(
    val entries: List<DiaryEntry>,
    val loading: Boolean,
    val failed: Boolean,
    val filter: KeepsakeThoughtFilter,
    val query: String,
    val expandedCardId: String?,
    val expandedMonths: Set<String>,
    val onFilter: (KeepsakeThoughtFilter) -> Unit,
    val onQuery: (String) -> Unit,
    val onToggleCard: (String) -> Unit,
    val onToggleMonth: (String) -> Unit,
    val onCorrect: suspend (String) -> Boolean,
    val onRetry: () -> Unit,
)

@Composable
internal fun rememberKeepsakeThoughtsState(vm: AppState, role: String): KeepsakeThoughtsState {
    var traces by remember(role) { mutableStateOf<List<DiaryEntry>>(emptyList()) }
    var loading by remember(role) { mutableStateOf(true) }
    var failed by remember(role) { mutableStateOf(false) }
    var refresh by remember(role) { mutableIntStateOf(0) }
    var filterName by rememberSaveable(role) { mutableStateOf(KeepsakeThoughtFilter.ALL.name) }
    var query by rememberSaveable(role) { mutableStateOf("") }
    var expandedCardId by rememberSaveable(role) { mutableStateOf<String?>(null) }
    var toggledMonths by rememberSaveable(role) { mutableStateOf<List<String>>(emptyList()) }
    var userToggled by rememberSaveable(role) { mutableStateOf(false) }
    val revision by CompanionRuntime.revision.collectAsState()

    LaunchedEffect(role, revision, vm.processingRevision, refresh) {
        try {
            traces = vm.companion.diary(role).traces
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }

    val filter = remember(filterName) {
        KeepsakeThoughtFilter.entries.firstOrNull { it.name == filterName } ?: KeepsakeThoughtFilter.ALL
    }
    val zone = ZoneId.systemDefault()
    val filtered = remember(traces, filter, query) {
        val q = query.trim().lowercase()
        traces.filter { entry ->
            val e = entry.event
            val okFilter = when (filter) {
                KeepsakeThoughtFilter.ALL -> true
                KeepsakeThoughtFilter.SETTLED -> e.op == "settle"
                KeepsakeThoughtFilter.MOMENT -> e.kind == "moment" && e.op != "settle" && !e.fadedByAge
                KeepsakeThoughtFilter.FADED -> e.fadedByAge
            }
            val okQuery = q.isEmpty() ||
                entry.line.lowercase().contains(q) ||
                entry.settlement?.text?.lowercase()?.contains(q) == true ||
                entry.quotes.any { it.text.lowercase().contains(q) }
            okFilter && okQuery
        }
    }
    val latestMonthKey = remember(filtered, zone) {
        filtered.maxByOrNull { it.event.at }?.let {
            YearMonth.from(Instant.ofEpochMilli(it.event.at).atZone(zone)).toString()
        }
    }
    val expandedMonths = remember(userToggled, toggledMonths, latestMonthKey, query, filtered) {
        when {
            query.isNotBlank() -> filtered.map {
                YearMonth.from(Instant.ofEpochMilli(it.event.at).atZone(zone)).toString()
            }.toSet()
            userToggled -> toggledMonths.toSet()
            latestMonthKey != null -> setOf(latestMonthKey)
            else -> emptySet()
        }
    }

    return KeepsakeThoughtsState(
        entries = filtered,
        loading = loading,
        failed = failed,
        filter = filter,
        query = query,
        expandedCardId = expandedCardId,
        expandedMonths = expandedMonths,
        onFilter = { filterName = it.name },
        onQuery = { query = it },
        onToggleCard = { id -> expandedCardId = if (expandedCardId == id) null else id },
        onToggleMonth = { key ->
            val current = if (userToggled) toggledMonths.toMutableSet() else expandedMonths.toMutableSet()
            if (!current.add(key)) current.remove(key)
            toggledMonths = current.toList()
            userToggled = true
        },
        onCorrect = { id ->
            try {
                vm.companion.editInner(role, id, "correct").also {
                    if (it) {
                        expandedCardId = null
                        refresh++
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                false
            }
        },
        onRetry = { refresh++ },
    )
}

internal fun LazyListScope.keepsakeThoughtsItems(
    state: KeepsakeThoughtsState,
    colors: KeepsakeThoughtsColors,
    isSearching: Boolean,
) {
    if (isSearching) {
        item("thoughts-search") {
            val shape = RoundedCornerShape(12.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(colors.card)
                    .border(1.dp, colors.border, shape)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ControlIcon("search", colors.sub)
                BasicTextField(
                    value = state.query,
                    onValueChange = state.onQuery,
                    singleLine = true,
                    textStyle = TextStyle(color = colors.ink, fontSize = 13.sp),
                    cursorBrush = SolidColor(colors.rose),
                    modifier = Modifier.weight(1f).testTag("keepsake-thoughts-search-input"),
                    decorationBox = { inner ->
                        if (state.query.isEmpty()) Text("搜索她的心事", color = colors.sub, fontSize = 13.sp)
                        inner()
                    },
                )
                if (state.query.isNotEmpty()) {
                    Text(
                        "清除",
                        Modifier.clickable { state.onQuery("") },
                        color = colors.sub,
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }

    item("thoughts-filters") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            KeepsakeThoughtFilter.entries.forEach { f ->
                val active = state.filter == f
                val shape = RoundedCornerShape(50)
                Text(
                    f.label,
                    Modifier
                        .clip(shape)
                        .background(if (active) colors.card else colors.pillBg)
                        .border(1.dp, if (active) colors.border else Color.Transparent, shape)
                        .clickable(role = Role.Button) { state.onFilter(f) }
                        .testTag("keepsake-filter-${f.tag}")
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                    color = if (active) colors.rose else colors.sub,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    when {
        state.failed -> item("thoughts-error") {
            Text(
                "暂时无法读取心事，点击重试",
                Modifier.clickable { state.onRetry() }.padding(12.dp),
                color = colors.rose,
                fontSize = 13.sp,
            )
        }
        state.loading -> item("thoughts-empty") {
            Spacer(Modifier.height(12.dp))
        }
        state.entries.isEmpty() -> item("thoughts-empty") {
            Text(
                if (state.query.isNotBlank()) "没有找到匹配的心事" else "这一页留给往后的心事",
                Modifier.padding(horizontal = 4.dp, vertical = 14.dp),
                color = colors.sub,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        else -> {
            val zone = ZoneId.systemDefault()
            val monthFmt = DateTimeFormatter.ofPattern("yyyy年 M月")
            val dayFmt = DateTimeFormatter.ofPattern("M月d日")
            val groups = state.entries
                .groupBy { YearMonth.from(Instant.ofEpochMilli(it.event.at).atZone(zone)) }
                .entries
                .sortedByDescending { it.key }
            for ((ym, entries) in groups) {
                val monthKey = ym.toString()
                val expanded = monthKey in state.expandedMonths
                val label = ym.format(monthFmt)
                item("month-$monthKey") {
                    val shape = RoundedCornerShape(12.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .then(
                                if (!expanded) {
                                    Modifier.clip(shape).background(colors.card).border(1.dp, colors.border, shape)
                                        .padding(horizontal = 13.dp, vertical = 11.dp)
                                } else Modifier.padding(horizontal = 2.dp, vertical = 3.dp),
                            )
                            .clickable(role = Role.Button) { state.onToggleMonth(monthKey) }
                            .testTag("keepsake-month-$monthKey"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(label, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, fontSize = 14.5.sp, color = colors.ink)
                        Text("${entries.size} 篇 ${if (expanded) "▾" else "▸"}", fontSize = 12.sp, color = colors.sub)
                    }
                }
                if (expanded) {
                    val sorted = entries.sortedWith(compareByDescending<DiaryEntry> { it.event.at }.thenByDescending { it.event.id })
                    itemsIndexed(sorted, key = { _, item -> "th-${item.event.id}" }) { idx, entry ->
                        KeepsakeThoughtCard(
                            entry = entry,
                            dateText = Instant.ofEpochMilli(entry.event.at).atZone(zone).format(dayFmt),
                            isFirst = idx == 0,
                            isLast = idx == sorted.lastIndex,
                            open = state.expandedCardId == entry.event.id,
                            colors = colors,
                            onToggle = { state.onToggleCard(entry.event.id) },
                            onCorrect = state.onCorrect,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KeepsakeThoughtCard(
    entry: DiaryEntry,
    dateText: String,
    isFirst: Boolean,
    isLast: Boolean,
    open: Boolean,
    colors: KeepsakeThoughtsColors,
    onToggle: () -> Unit,
    onCorrect: suspend (String) -> Boolean,
) {
    val e = entry.event
    val faded = e.fadedByAge
    val moment = e.kind == "moment" && e.op != "settle" && !faded
    val settled = e.op == "settle"
    val kindLabel = when {
        faded -> "已淡去"
        moment -> "片刻"
        else -> "已了却"
    }
    val dotColor = when {
        faded -> colors.sub.copy(alpha = 0.65f)
        moment -> colors.roseDot
        else -> colors.sageDot
    }
    val kindColor = when {
        faded -> colors.sub
        moment -> colors.rose
        else -> colors.sage
    }
    val scope = rememberCoroutineScope()
    var correcting by remember(e.id) { mutableStateOf(false) }

    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .drawBehind {
                val x = 4.5.dp.toPx()
                val top = if (isFirst) 18.dp.toPx() else 0f
                val bottom = if (isLast) 18.dp.toPx() else size.height
                if (bottom > top) {
                    drawLine(
                        color = colors.line,
                        start = Offset(x, top),
                        end = Offset(x, bottom),
                        strokeWidth = 1.4.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                    )
                }
            },
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier
                .padding(top = 14.dp)
                .size(9.dp)
                .clip(CircleShape)
                .background(colors.bg)
                .padding(1.5.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        val shape = RoundedCornerShape(13.dp)
        Column(
            Modifier
                .padding(start = 10.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(colors.card)
                .border(1.dp, colors.border, shape)
                .clickable(role = Role.Button, onClick = onToggle)
                .testTag("keepsake-thought-${e.id}")
                .padding(horizontal = 13.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(dateText, fontSize = 11.5.sp, color = colors.sub)
                Text(kindLabel, fontSize = 11.5.sp, fontWeight = if (faded) FontWeight.Normal else FontWeight.SemiBold, color = kindColor)
            }
            Text(entry.line, fontFamily = FontFamily.Serif, fontSize = 14.5.sp, lineHeight = 23.sp, color = colors.ink)
            if (settled) {
                val reply = if (e.actor == "user") "你手动标记为已了却"
                else entry.settlement?.let { "你说「${it.text}」" } ?: e.line
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.fillMaxWidth().height(.5.dp).drawBehind {
                        drawLine(colors.border, Offset(0f, 0f), Offset(size.width, 0f), 1f,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())))
                    })
                    Text(reply, fontSize = 12.sp, color = colors.sage)
                }
            }
            if (open) {
                val originBg = RoundedCornerShape(9.dp)
                Column(
                    Modifier.fillMaxWidth().clip(originBg).background(colors.bg).padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val sample = entry.quotes.firstOrNull()?.let { " · 「${it.text}」" }.orEmpty()
                    Text("源自 ${entry.quotes.size} 句原话$sample", fontSize = 11.5.sp, color = colors.sub)
                    entry.quotes.drop(1).forEach { q ->
                        Text("「${q.text}」", fontSize = 11.5.sp, color = colors.sub)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Text(
                            "记错了",
                            Modifier
                                .clickable(enabled = !correcting) {
                                    correcting = true
                                    scope.launch {
                                        try { onCorrect(e.id) } finally { correcting = false }
                                    }
                                }
                                .testTag("keepsake-thought-correct-${e.id}")
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.deleteRed,
                        )
                    }
                }
            }
        }
    }
}
