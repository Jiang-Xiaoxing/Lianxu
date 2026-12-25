package app.lianxu.independent

internal data class VisibleMemoryTarget(
    val id: String,
    val version: Int,
    val candidateId: String? = null,
    val shownText: String,
    val clarity: Double = 100.0,
)

internal sealed interface MemoryTextResolution {
    data class Unique(val id: String) : MemoryTextResolution
    data class Ambiguous(val options: List<Map<String, Any>>) : MemoryTextResolution
    data object None : MemoryTextResolution
}

/**
 * 纯前台可见文本目标匹配器：
 * 只匹配当前跳实际展示给模型的可见正文/大意/残影；
 * 少于 4 码点的短词只允许整句/主体精确匹配，4 码点及以上支持唯一子串匹配。
 */
internal object MemoryTargetMatcher {
    private val ws = Regex("\\s+")

    fun normalize(raw: String): String = raw.trim().replace(ws, " ")

    fun snippet(shown: String, maxChars: Int = 120): String = normalize(shown).take(maxChars)

    private val categoryPrefixes: List<String> = buildList {
        MemoryCategory.entries.forEach { c ->
            if (c.modern) {
                (MemoryAbout.entries.map { it.label } + "未注明").forEach { a ->
                    add("${c.label} · $a：".lowercase())
                }
            } else {
                add("未归类 · 原分类：${c.label.removePrefix("旧版：")}：".lowercase())
            }
            add("${c.label}：".lowercase())
        }
    }.distinct().sortedByDescending { it.length }

    private fun exactBodies(shown: String): List<String> = buildList {
        val norm = normalize(shown).lowercase()
        if (norm.isNotBlank()) add(norm)
        for (prefix in categoryPrefixes) {
            if (norm.startsWith(prefix)) {
                val body = normalize(norm.removePrefix(prefix))
                if (body.isNotBlank()) add(body)
                break
            }
        }
    }.distinct()

    fun match(query: String, candidates: List<VisibleMemoryTarget>): List<VisibleMemoryTarget> {
        val q = normalize(query).lowercase()
        if (q.isEmpty()) return emptyList()
        val deduped = candidates.distinctBy { it.id to it.candidateId }
        val shortQuery = q.codePointCount(0, q.length) < 4
        val exact = deduped.filter { t -> exactBodies(t.shownText).any { it == q } }
        if (exact.isNotEmpty() || shortQuery) return exact
        return deduped.filter { t -> normalize(t.shownText).lowercase().contains(q) }
    }
}
