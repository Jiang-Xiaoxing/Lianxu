package app.lianxu.independent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class SourceListState(
    val rows: List<SourceDialogue> = emptyList(),
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val error: String = "",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun MemorySourcesSheet(
    roleName: String,
    state: SourceListState,
    onLoadMore: () -> Unit,
    onEdit: (SourceDialogue) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Paper,
        contentColor = Ink,
        shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().fillMaxHeight(0.88f)
                .navigationBarsPadding()
                .padding(horizontal = 18.dp)
                .padding(bottom = 14.dp)
                .testTag("memory-sources-sheet"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("聊天原话", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = Ink)
                Text("已加载 ${state.rows.size} 条", Modifier.testTag("memory-sources-count"), style = MaterialTheme.typography.labelMedium, color = Muted)
            }
            if (state.error.isNotEmpty()) {
                Text(state.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).testTag("memory-sources-list"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (state.rows.isEmpty() && !state.loading) {
                    item(key = "empty") {
                        Text("还没有聊天原话。", color = Muted, modifier = Modifier.padding(vertical = 12.dp))
                    }
                }
                items(state.rows, key = { it.source.turnId }) { dialogue ->
                    SheetPanel {
                        Text("我", style = MaterialTheme.typography.labelLarge, color = GreenText)
                        Text(dialogue.user.text, color = Ink)
                        dialogue.assistant?.let {
                            HorizontalDivider(color = Line, thickness = .5.dp)
                            Text(roleName, style = MaterialTheme.typography.labelLarge, color = GreenText)
                            Text(it.text, color = Ink)
                        }
                        SoftOutlinedButton(
                            { onEdit(dialogue) },
                            Modifier.align(Alignment.End).testTag("source-edit-${dialogue.source.turnId}"),
                            border = BorderStroke(1.dp, Line),
                        ) {
                            Text("编辑 / 撤回原话", color = Ink)
                        }
                    }
                }
                item(key = "footer") {
                    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                        when {
                            state.loading -> Text("正在加载…", color = Muted, style = MaterialTheme.typography.bodySmall)
                            state.hasMore -> SoftOutlinedButton(
                                onClick = onLoadMore,
                                modifier = Modifier.testTag("memory-sources-load-more"),
                                border = BorderStroke(1.dp, Line),
                            ) { Text("加载更早原话", color = Ink) }
                            state.rows.isNotEmpty() -> Text("已显示全部原话", color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("memory-sources-end"))
                        }
                    }
                }
            }
            BackupCancel(onDismiss, label = "关闭")
        }
    }
}
