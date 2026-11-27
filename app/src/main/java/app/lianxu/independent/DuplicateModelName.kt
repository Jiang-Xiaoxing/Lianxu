package app.lianxu.independent

private val copySuffix = Regex(""" · 副本(?: [0-9]+)?$""")

internal fun duplicateModelName(sourceName: String, existingNames: Collection<String>): String {
    val root = copySuffix.replace(sourceName, "")
    val used = existingNames.toHashSet()
    var number = 1
    while (true) {
        val suffix = if (number == 1) " · 副本" else " · 副本 $number"
        val prefix = root.take(60 - suffix.length).dropLastWhile { it.isHighSurrogate() }
        val candidate = prefix + suffix
        if (candidate !in used) return candidate
        number++
    }
}
