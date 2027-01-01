package app.lianxu.independent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun BirthdayFieldRow(
    label: String = "出生日期",
    value: String,
    fieldTag: String,
    ageTag: String,
    onClick: () -> Unit,
) {
    val clean = ProfileBirthday.normalize(value)
    val age = ProfileBirthday.displayAge(clean)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = Ink)
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(14.dp))
                .border(.5.dp, Line, RoundedCornerShape(14.dp))
                .background(Paper)
                .testTag(fieldTag)
                .semantics { contentDescription = label }
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = ProfileBirthday.displayDate(clean),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = if (clean.isNotEmpty()) Ink else Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (age != null) {
                BirthdayAgePill(age, ageTag)
                Spacer(Modifier.width(8.dp))
            }
            Text("›", style = MaterialTheme.typography.titleMedium, color = Muted)
        }
    }
}

@Composable
private fun BirthdayAgePill(text: String, tag: String) {
    Box(
        Modifier.testTag(tag)
            .clip(RoundedCornerShape(999.dp))
            .background(GreenText.copy(alpha = 0.14f))
            .padding(horizontal = 9.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = GreenText, maxLines = 1)
    }
}

@Composable
internal fun BirthdayPickerDialog(
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val initFull = remember(initial) { ProfileBirthday.parseFull(initial) }
    val initMd = remember(initial) { ProfileBirthday.parseMonthDay(initial) }
    var includeYear by rememberSaveable(initial) { mutableStateOf(initMd == null) }
    var year by rememberSaveable(initial) { mutableIntStateOf(initFull?.year ?: 2000) }
    var month by rememberSaveable(initial) { mutableIntStateOf(initFull?.monthValue ?: initMd?.first ?: 1) }
    var day by rememberSaveable(initial) { mutableIntStateOf(initFull?.dayOfMonth ?: initMd?.second ?: 1) }

    val maxDay = ProfileBirthday.maxDay(if (includeYear) year else 2000, month)
    if (day > maxDay) day = maxDay

    val selectedValue = if (includeYear) {
        ProfileBirthday.formatFull(year, month, day)
    } else {
        ProfileBirthday.formatMonthDay(month, day)
    }
    val previewAge = ProfileBirthday.displayAge(selectedValue)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth()
                .padding(horizontal = 24.dp)
                .widthIn(max = 380.dp)
                .testTag("birthday-dialog"),
            shape = RoundedCornerShape(22.dp),
            color = Paper,
            border = BorderStroke(.5.dp, Line),
            tonalElevation = 0.dp,
            shadowElevation = 8.dp,
        ) {
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    "出生日期",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = Ink,
                )
                Row(
                    Modifier.fillMaxWidth()
                        .height(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(3.dp)
                        .selectableGroup(),
                ) {
                    BirthdayModeTab(
                        label = "带年份（自动长岁）",
                        selected = includeYear,
                        tag = "birthday-mode-full",
                        modifier = Modifier.weight(1f),
                    ) {
                        includeYear = true
                        val clamped = ProfileBirthday.maxDay(year, month)
                        if (day > clamped) day = clamped
                    }
                    BirthdayModeTab(
                        label = "仅月日",
                        selected = !includeYear,
                        tag = "birthday-mode-md",
                        modifier = Modifier.weight(1f),
                    ) {
                        includeYear = false
                        val clamped = ProfileBirthday.maxDay(2000, month)
                        if (day > clamped) day = clamped
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (includeYear) {
                        val years = remember { (ProfileBirthday.MIN_YEAR..ProfileBirthday.MAX_YEAR).toList() }
                        BirthdayWheelColumn(
                            items = years,
                            selected = year,
                            label = { "${it}年" },
                            listTag = "birthday-picker-year",
                            itemTag = { "birthday-year-$it" },
                            modifier = Modifier.weight(1.2f),
                        ) { nextYear ->
                            year = nextYear
                            val clamped = ProfileBirthday.maxDay(nextYear, month)
                            if (day > clamped) day = clamped
                        }
                    }
                    val months = remember { (1..12).toList() }
                    BirthdayWheelColumn(
                        items = months,
                        selected = month,
                        label = { "${it}月" },
                        listTag = "birthday-picker-month",
                        itemTag = { "birthday-month-$it" },
                        modifier = Modifier.weight(1f),
                    ) { nextMonth ->
                        month = nextMonth
                        val clamped = ProfileBirthday.maxDay(if (includeYear) year else 2000, nextMonth)
                        if (day > clamped) day = clamped
                    }
                    val days = remember(maxDay) { (1..maxDay).toList() }
                    BirthdayWheelColumn(
                        items = days,
                        selected = day,
                        label = { "${it}日" },
                        listTag = "birthday-picker-day",
                        itemTag = { "birthday-day-$it" },
                        modifier = Modifier.weight(1f),
                    ) { nextDay ->
                        day = nextDay
                    }
                }
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Chrome)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        ProfileBirthday.displayDate(selectedValue),
                        modifier = Modifier.weight(1f).testTag("birthday-dialog-preview"),
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = Ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (previewAge != null) {
                        Spacer(Modifier.width(8.dp))
                        BirthdayAgePill(previewAge, "birthday-dialog-age")
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { onConfirm("") },
                        modifier = Modifier.testTag("birthday-dialog-clear"),
                    ) {
                        Text("清除", color = Muted)
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("birthday-dialog-cancel"),
                    ) {
                        Text("取消", color = Muted)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { onConfirm(selectedValue) },
                        modifier = Modifier.testTag("birthday-dialog-confirm"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text("完成")
                    }
                }
            }
        }
    }
}

@Composable
private fun BirthdayModeTab(
    label: String,
    selected: Boolean,
    tag: String,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier.fillMaxHeight()
            .testTag(tag)
            .clip(RoundedCornerShape(9.dp))
            .background(if (selected) Paper else MaterialTheme.colorScheme.surfaceContainer)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
            color = if (selected) Ink else Muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun BirthdayWheelColumn(
    items: List<Int>,
    selected: Int,
    label: (Int) -> String,
    listTag: String,
    itemTag: (Int) -> String,
    modifier: Modifier,
    onSelect: (Int) -> Unit,
) {
    val selectedIndex = items.indexOf(selected).coerceAtLeast(0)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = (selectedIndex - 1).coerceAtLeast(0))
    LaunchedEffect(items.size, selected) {
        val idx = items.indexOf(selected)
        if (idx >= 0) {
            val visible = state.layoutInfo.visibleItemsInfo.map { it.index }
            if (idx !in visible) state.scrollToItem((idx - 1).coerceAtLeast(0))
        }
    }
    LazyColumn(
        state = state,
        modifier = modifier
            .height(148.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Chrome)
            .border(.5.dp, Line, RoundedCornerShape(14.dp))
            .testTag(listTag),
        contentPadding = PaddingValues(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(items, key = { it }) { value ->
            val isSelected = value == selected
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isSelected) Paper else Chrome)
                    .testTag(itemTag(value))
                    .clickable(role = Role.Button, onClick = { onSelect(value) })
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(value),
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    ),
                    color = if (isSelected) GreenText else Ink,
                    maxLines = 1,
                )
            }
        }
    }
}
