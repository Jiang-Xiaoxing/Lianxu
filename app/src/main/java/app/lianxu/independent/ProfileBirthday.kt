package app.lianxu.independent

import java.time.LocalDate
import java.time.YearMonth

/** Strict Gregorian birthday helpers supporting empty, full YYYY-MM-DD, or MM-DD. */
internal object ProfileBirthday {
    private val FULL_REGEX = Regex("^([0-9]{4})-([0-9]{2})-([0-9]{2})$")
    private val MD_REGEX = Regex("^([0-9]{2})-([0-9]{2})$")
    const val MIN_YEAR = 1900
    const val MAX_YEAR = 2100

    fun maxDay(year: Int, month: Int): Int =
        if (month !in 1..12) 31 else YearMonth.of(year.coerceIn(MIN_YEAR, MAX_YEAR), month).lengthOfMonth()

    internal fun parseFull(raw: String): LocalDate? {
        val m = FULL_REGEX.matchEntire(raw.trim()) ?: return null
        val y = m.groupValues[1].toIntOrNull() ?: return null
        val mo = m.groupValues[2].toIntOrNull() ?: return null
        val d = m.groupValues[3].toIntOrNull() ?: return null
        if (y !in MIN_YEAR..MAX_YEAR) return null
        return runCatching { LocalDate.of(y, mo, d) }.getOrNull()
    }

    internal fun parseMonthDay(raw: String): Pair<Int, Int>? {
        val m = MD_REGEX.matchEntire(raw.trim()) ?: return null
        val mo = m.groupValues[1].toIntOrNull() ?: return null
        val d = m.groupValues[2].toIntOrNull() ?: return null
        return runCatching { LocalDate.of(2000, mo, d) }.getOrNull()?.let { it.monthValue to it.dayOfMonth }
    }

    fun isFull(raw: String): Boolean = parseFull(raw) != null
    fun isMonthDay(raw: String): Boolean = parseMonthDay(raw) != null

    fun isValid(raw: String): Boolean {
        val clean = raw.trim()
        return clean.isEmpty() || parseFull(clean) != null || parseMonthDay(clean) != null
    }

    fun normalize(raw: String): String {
        val clean = raw.trim()
        return if (isValid(clean)) clean else ""
    }

    fun formatFull(year: Int, month: Int, day: Int): String =
        String.format(java.util.Locale.ROOT, "%04d-%02d-%02d", year.coerceIn(MIN_YEAR, MAX_YEAR), month.coerceIn(1, 12), day.coerceIn(1, maxDay(year, month)))

    fun formatMonthDay(month: Int, day: Int): String =
        String.format(java.util.Locale.ROOT, "%02d-%02d", month.coerceIn(1, 12), day.coerceIn(1, maxDay(2000, month)))

    /** Calculates Gregorian completed years; non-leap Feb 29 rolls to Feb 28 via LocalDate.withYear. */
    fun ageOn(raw: String, today: LocalDate): Int? {
        val birth = parseFull(raw) ?: return null
        if (birth.isAfter(today)) return null
        val birthdayThisYear = birth.withYear(today.year)
        return today.year - birth.year - if (today.isBefore(birthdayThisYear)) 1 else 0
    }

    fun displayDate(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return "未设置"
        parseFull(clean)?.let { return "${it.year} 年 ${it.monthValue} 月 ${it.dayOfMonth} 日" }
        parseMonthDay(clean)?.let { (mo, d) -> return "$mo 月 $d 日" }
        return "未设置"
    }

    fun displayAge(raw: String, today: LocalDate = LocalDate.now()): String? =
        ageOn(raw, today)?.let { "$it 岁" }

    fun promptLine(raw: String, today: LocalDate? = null): String? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        parseFull(clean)?.let { birth ->
            val dateText = "${birth.year}年${birth.monthValue}月${birth.dayOfMonth}日"
            val age = if (today != null) ageOn(clean, today) else null
            return if (age != null) "出生日期：$dateText（当前 $age 周岁）" else "出生日期：$dateText"
        }
        parseMonthDay(clean)?.let { (mo, d) -> return "生日：${mo}月${d}日" }
        return null
    }
}
