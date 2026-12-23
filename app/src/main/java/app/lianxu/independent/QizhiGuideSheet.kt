package app.lianxu.independent

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QizhiGuideSheet(
    copied: Boolean = false,
    onCopy: () -> Unit = {},
    dismiss: () -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = dismiss,
        containerColor = Paper,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        modifier = Modifier.testTag("qizhi-guide-sheet"),
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.88f)) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("使用指南", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = Ink)
                Spacer(Modifier.weight(1f))
                SoftIconButton(onClick = dismiss, modifier = Modifier.semantics { contentDescription = "关闭使用指南" }) {
                    Text("×", style = MaterialTheme.typography.titleLarge, color = Muted)
                }
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f).testTag("qizhi-guide-list"),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item("guide-intro") {
                    Text("离线手册，按主题随时查看；无需配置 API 也能读懂每个入口。", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                items(QizhiManual.topics, key = { it.id }) { topic ->
                    QizhiGuideCard(topic)
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "复制排查摘要（不含密钥与聊天）",
                    Modifier.clip(RoundedCornerShape(50))
                        .background(Chrome)
                        .border(.5.dp, Line, RoundedCornerShape(50))
                        .clickable(role = Role.Button, onClick = onCopy)
                        .testTag("qizhi-copy-summary")
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    color = Muted, style = MaterialTheme.typography.bodySmall,
                )
                if (copied) {
                    Text(
                        "已复制排查摘要", Modifier.padding(top = 6.dp).testTag("qizhi-copied"),
                        color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun QizhiGuideCard(topic: QizhiManualTopic) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Chrome,
        border = BorderStroke(.5.dp, Line.copy(alpha = .65f)),
        modifier = Modifier.fillMaxWidth().testTag("qizhi-guide-${topic.id}"),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(topic.title, style = MaterialTheme.typography.titleSmall, color = Ink, fontWeight = FontWeight.Medium)
            Text(topic.summary, style = MaterialTheme.typography.bodySmall, color = Muted)
            topic.sections.forEach { section ->
                Column(Modifier.fillMaxWidth().heightIn(min = 0.dp).padding(top = 3.dp)) {
                    Text(section.heading, style = MaterialTheme.typography.labelSmall, color = GreenText)
                    Text(section.body, style = MaterialTheme.typography.bodySmall, color = Ink)
                }
            }
        }
    }
}
