package app.lianxu.independent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private data class PillColors(val surface: Color, val border: Color, val text: Color, val muted: Color, val accent: Color)
private val pillRunningLight = PillColors(Color(0xFFFFFCFA), Color(0xFFE2DBD3), Color(0xFF2B241E), Color(0xFF756B62), Color(0xFF4F7A5D))
private val pillRunningDark = PillColors(Color(0xFF2A2622), Color(0xFF4B423A), Color(0xFFECE4DE), Color(0xFFC1B5AA), Color(0xFF90C19E))
private val pillWarningLight = PillColors(Color(0xFFFBF3E4), Color(0xFFE5C896), Color(0xFF472D0D), Color(0xFF8A6536), Color(0xFFB57224))
private val pillWarningDark = PillColors(Color(0xFF352B1E), Color(0xFF665031), Color(0xFFF7E5C8), Color(0xFFD1B38A), Color(0xFFE0A85B))
private val pillBlockedLight = PillColors(Color(0xFFFAF0EE), Color(0xFFE2B6B0), Color(0xFF4A1E1B), Color(0xFF7A4440), Color(0xFFA7473F))
private val pillBlockedDark = PillColors(Color(0xFF382423), Color(0xFF6E413E), Color(0xFFF9E3E1), Color(0xFFD9B2AE), Color(0xFFDF7B73))

/** Unified centered floating capsule for all 4 summary guard states (Plan B). */
@Composable internal fun ChatSummaryBanner(guard: ChatSummaryGuard, retry: () -> Unit, details: () -> Unit, models: () -> Unit) {
    val dark = Paper.luminance() < .5f
    val colors = when (guard.state) {
        ChatSummaryGuard.State.Hidden -> return
        ChatSummaryGuard.State.Running -> if (dark) pillRunningDark else pillRunningLight
        ChatSummaryGuard.State.Warning -> if (dark) pillWarningDark else pillWarningLight
        ChatSummaryGuard.State.Blocked -> if (dark) pillBlockedDark else pillBlockedLight
    }
    val shape = CircleShape
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .widthIn(max = 296.dp)
                .shadow(if (dark) 4.dp else 6.dp, shape, ambientColor = Color.Black.copy(alpha = .08f), spotColor = Color.Black.copy(alpha = .10f))
                .clip(shape)
                .background(colors.surface, shape)
                .border(.7.dp, colors.border, shape)
                .testTag("chat-summary-banner"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                guard.state == ChatSummaryGuard.State.Running -> {
                    Row(
                        Modifier.clickable(role = Role.Button, onClick = details)
                            .heightIn(min = 34.dp)
                            .testTag("chat-summary-detail")
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp).testTag("chat-summary-progress"),
                            strokeWidth = 1.6.dp,
                            color = colors.accent,
                            trackColor = colors.accent.copy(alpha = .22f),
                        )
                        Text(
                            "${guard.title} ›",
                            Modifier.testTag("chat-summary-banner-title"),
                            color = colors.text,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                guard.state == ChatSummaryGuard.State.Warning && guard.reviewOnly -> {
                    Row(
                        Modifier.clickable(role = Role.Button, onClick = details)
                            .heightIn(min = 32.dp)
                            .testTag("chat-summary-detail")
                            .padding(horizontal = 14.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Spacer(Modifier.size(6.dp).background(colors.accent, CircleShape))
                        Text(
                            "${guard.title} ›",
                            Modifier.testTag("chat-summary-banner-title"),
                            color = colors.text,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                else -> {
                    Row(
                        Modifier.clickable(role = Role.Button, onClick = details)
                            .heightIn(min = 32.dp)
                            .testTag("chat-summary-detail")
                            .padding(start = 13.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Spacer(Modifier.size(6.dp).background(colors.accent, CircleShape))
                        Text(
                            "${guard.title} ›",
                            Modifier.testTag("chat-summary-banner-title"),
                            color = colors.text,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    Box(Modifier.width(.7.dp).height(14.dp).background(colors.border))
                    Box(
                        Modifier.clickable(
                            role = Role.Button,
                            onClick = if (guard.reviewOnly) details else retry,
                        )
                            .heightIn(min = 32.dp)
                            .testTag("chat-summary-retry")
                            .padding(start = 10.dp, end = 13.dp, top = 5.dp, bottom = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            guard.primary,
                            color = colors.accent,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

/** Single-line composer top hint shown only when fixed-round cap blocks sending. */
@Composable internal fun ChatSummarySendHint(guard: ChatSummaryGuard, models: () -> Unit = {}) {
    val dark = Paper.luminance() < .5f
    val colors = if (dark) pillBlockedDark else pillBlockedLight
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 2.dp)
            .testTag("chat-summary-send-guard"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            if (guard.state == ChatSummaryGuard.State.Running) "整理完自动恢复发送" else "已达轮数上限，整理后可发送",
            Modifier.weight(1f),
            color = colors.muted,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "检查模型 ›",
            Modifier.clip(RoundedCornerShape(8.dp))
                .clickable(role = Role.Button, onClick = models)
                .testTag("chat-summary-model")
                .padding(horizontal = 6.dp, vertical = 4.dp),
            color = colors.accent,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** Pure state gate: only celebrates when this chat screen actually observed the same runId in Running. */
internal class SummaryCompletionTracker {
    var observedRunId: String? = null
        private set
    fun update(guardState: ChatSummaryGuard.State, activeRunId: String?, notice: MemorySummaryGuard.CompletedNotice?): MemorySummaryGuard.CompletedNotice? {
        if (guardState == ChatSummaryGuard.State.Running) {
            if (!activeRunId.isNullOrBlank()) observedRunId = activeRunId
            return null
        }
        val seen = observedRunId ?: return null
        if (guardState == ChatSummaryGuard.State.Hidden && notice != null && notice.runId == seen) {
            observedRunId = null
            return notice
        }
        if (guardState == ChatSummaryGuard.State.Hidden || guardState == ChatSummaryGuard.State.Warning || guardState == ChatSummaryGuard.State.Blocked) {
            observedRunId = null
        }
        return null
    }
}

@Composable internal fun ChatSummaryCompletionHost(summary: MemorySummaryGuard, friendId: String, guard: ChatSummaryGuard) {
    val activeRuns by summary.activeRuns.collectAsState()
    val progress by summary.progress.collectAsState()
    val completed by summary.completed.collectAsState()
    val tracker = remember(friendId) { SummaryCompletionTracker() }
    var shownNotice by remember(friendId) { mutableStateOf<MemorySummaryGuard.CompletedNotice?>(null) }
    val runId = activeRuns[friendId] ?: progress[friendId]?.runId
    val notice = completed[friendId]
    LaunchedEffect(guard.state, runId, notice) {
        tracker.update(guard.state, runId, notice)?.let { matched ->
            shownNotice = matched
        }
    }
    LaunchedEffect(shownNotice) {
        val current = shownNotice ?: return@LaunchedEffect
        delay(3000L)
        if (shownNotice == current) shownNotice = null
        summary.clearCompleted(friendId, current.runId)
    }
    val dark = Paper.luminance() < .5f
    val colors = if (dark) pillRunningDark else pillRunningLight
    AnimatedVisibility(visible = shownNotice != null, enter = fadeIn(), exit = fadeOut()) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier
                    .shadow(if (dark) 4.dp else 6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = .08f), spotColor = Color.Black.copy(alpha = .10f))
                    .background(colors.surface, CircleShape)
                    .border(.7.dp, colors.border, CircleShape)
                    .heightIn(min = 32.dp)
                    .padding(horizontal = 14.dp, vertical = 6.dp)
                    .testTag("chat-summary-completed"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Spacer(Modifier.size(6.dp).background(colors.accent, CircleShape))
                Text("记忆已整理好", color = colors.text, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}
