package app.lianxu.independent

import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap

/** Standard Bilibili WBI query signing (mixin key table + sorted filtered params + md5). */
internal object BilibiliWbi {
    val mixinKeyEncTab: IntArray = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    fun mixinKey(imgKey: String, subKey: String): String {
        val raw = imgKey + subKey
        require(raw.length >= 64) { "WBI 密钥格式无效" }
        return buildString(32) {
            for (i in 0 until 32) append(raw[mixinKeyEncTab[i]])
        }
    }

    fun md5Hex(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun sanitize(value: String): String = buildString(value.length) {
        for (ch in value) if (ch !in "!'()*") append(ch)
    }

    private fun encode(text: String): String = buildString {
        for (byte in text.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val ch = value.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                append(ch)
            } else {
                append('%')
                append("0123456789ABCDEF"[value ushr 4])
                append("0123456789ABCDEF"[value and 15])
            }
        }
    }

    /** Returns the signed query string (already includes wts and w_rid). */
    fun signQuery(params: Map<String, String>, imgKey: String, subKey: String, wts: Long): String =
        signed(params, imgKey, subKey, wts).entries.joinToString("&") { (key, value) ->
            encode(sanitize(key)) + "=" + encode(sanitize(value))
        }

    /** Returns sorted signed params, including wts and w_rid. */
    fun sign(params: Map<String, String>, imgKey: String, subKey: String, wts: Long): Map<String, String> =
        signed(params, imgKey, subKey, wts)

    private fun signed(params: Map<String, String>, imgKey: String, subKey: String, wts: Long): LinkedHashMap<String, String> {
        val merged = sortedMapOf<String, String>()
        for ((key, value) in params) {
            if (key == "w_rid" || key == "wts") continue
            merged[key] = value
        }
        merged["wts"] = wts.toString()
        val mixin = mixinKey(imgKey, subKey)
        val query = merged.entries.joinToString("&") { (key, value) ->
            encode(sanitize(key)) + "=" + encode(sanitize(value))
        }
        val out = LinkedHashMap<String, String>()
        for ((key, value) in merged) out[sanitize(key)] = sanitize(value)
        out["w_rid"] = md5Hex(query + mixin)
        return out
    }

    fun extractKey(url: String): String =
        url.substringBefore('?').substringAfterLast('/').substringBefore('.')
}

/** Per-store, per-calendar-day WBI key cache. Never stores user credentials. */
internal object BilibiliWbiCache {
    private data class Entry(val day: Long, val imgKey: String, val subKey: String)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun day(nowMillis: Long = System.currentTimeMillis()): Long =
        java.time.Instant.ofEpochMilli(nowMillis).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay()

    fun get(storeKey: String, day: Long = day()): Pair<String, String>? {
        val entry = entries[storeKey] ?: return null
        if (entry.day != day) return null
        return entry.imgKey to entry.subKey
    }

    fun put(storeKey: String, imgKey: String, subKey: String, day: Long = day()) {
        if (imgKey.isNotBlank() && subKey.isNotBlank()) entries[storeKey] = Entry(day, imgKey, subKey)
    }

    fun clear(storeKey: String? = null) {
        if (storeKey == null) entries.clear() else entries.remove(storeKey)
    }
}
