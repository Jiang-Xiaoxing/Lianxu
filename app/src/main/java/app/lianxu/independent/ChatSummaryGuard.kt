package app.lianxu.independent

internal data class ChatSummaryGuard(
    val state: State = State.Hidden,
    val sendBlocked: Boolean = false,
    val title: String = "",
    val label: String? = null,
    val description: String = "",
    val primary: String = "",
    val reviewOnly: Boolean = false,
) {
    enum class State { Hidden, Running, Warning, Blocked }

    companion object {
        fun evaluate(rules: MemoryRules, unsummarizedRounds: Int, failure: MemoryBatchRepository.Failure?,
                     summarizing: Boolean, hasUnacknowledgedReview: Boolean, showRunning: Boolean,
                     paused: Boolean = false, needsSummary: Boolean = true): ChatSummaryGuard {
            val adaptive = rules.adaptiveContext
            val cap = rules.recentRounds.toLong() + rules.summaryRounds
            val blocked = !adaptive && unsummarizedRounds > cap
            // Adaptive mode never blocks sending; actionable failure/pause notices only appear past its own threshold.
            val actionable = !adaptive || needsSummary || hasUnacknowledgedReview
            val relevantPaused = paused && actionable
            val relevantFailure = failure?.takeIf { actionable }
            val reason = buildString {
                if (hasUnacknowledgedReview) append("有条目被改动，需要核对；")
                if (relevantPaused) append("你之前手动停下了记忆总结；")
                else if (relevantFailure != null && !hasUnacknowledgedReview) append(MemoryRepairFeedback.reason(relevantFailure.code)).append("；")
            }
            val primary = when {
                hasUnacknowledgedReview -> "核对"
                relevantPaused -> "继续"
                relevantFailure != null -> "重试"
                else -> "整理"
            }
            val rounds = relevantFailure?.takeIf { it.firstRound > 0 }?.let { "第 ${it.firstRound}—${it.lastRound} 轮" }
            if (summarizing) {
                if (!showRunning && !blocked && reason.isEmpty()) return ChatSummaryGuard()
                val remaining = ((unsummarizedRounds.toLong() - rules.recentRounds).coerceAtLeast(1) +
                    rules.summaryRounds - 1) / rules.summaryRounds
                val title = if (adaptive) "正在整理记忆" else "整理记忆 · 剩 $remaining 批"
                return ChatSummaryGuard(
                    state = State.Running,
                    sendBlocked = blocked,
                    title = title,
                    label = if (adaptive) "整理中" else "还剩 $remaining 批",
                    description = "正在整理聊天记录",
                )
            }
            if (blocked) {
                val action = if (hasUnacknowledgedReview) "核对" else "整理"
                return ChatSummaryGuard(
                    state = State.Blocked,
                    sendBlocked = true,
                    title = "积压 $unsummarizedRounds 轮 · 先$action",
                    label = rounds?.let { "卡在$it" } ?: "上限 $cap 轮",
                    description = "${reason}上限 $cap 轮",
                    primary = primary,
                    reviewOnly = hasUnacknowledgedReview,
                )
            }
            if (reason.isEmpty()) return ChatSummaryGuard()
            val title = when {
                hasUnacknowledgedReview -> "记忆总结待核对"
                relevantPaused -> "记忆整理已暂停"
                else -> "记忆整理未完成"
            }
            val label = if (relevantPaused) "已攒 $unsummarizedRounds 轮" else rounds
            return ChatSummaryGuard(
                state = State.Warning,
                sendBlocked = false,
                title = title,
                label = label,
                description = "${reason}已攒 $unsummarizedRounds 轮",
                primary = primary,
                reviewOnly = hasUnacknowledgedReview,
            )
        }
    }
}
