package app.lianxu.independent

import kotlinx.coroutines.flow.MutableStateFlow

/** Local display preference for model thinking; it never changes what is sent to a model. */
internal enum class ThinkingDisplay(val key: String, val label: String, val explanation: String) {
    EXPAND("expand", "思考时展开", "思考时展开查看，开口回复后自动收起。"),
    COLLAPSED("collapsed", "始终收起", "思考中与回复后都保持收起，可随时点「思考内容 ›」展开。"),
    HIDDEN("hidden", "隐藏", "不显示思考正文与「思考内容」入口，工具回执照常保留。"),
    ;

    companion object {
        const val KEY = "thinking-display"
        val DEFAULT = EXPAND
        internal val revision = MutableStateFlow(0L)

        fun parse(value: String?): ThinkingDisplay? = entries.firstOrNull { it.key == value }
        fun from(value: String?): ThinkingDisplay = parse(value) ?: DEFAULT
        suspend fun current(store: Store): ThinkingDisplay = from(store.preference(KEY, DEFAULT.key))

        suspend fun save(store: Store, value: ThinkingDisplay) {
            if (store.savePreference(KEY, value.key) == -1L) throw android.database.SQLException("保存失败")
            revision.value++
        }
    }
}
