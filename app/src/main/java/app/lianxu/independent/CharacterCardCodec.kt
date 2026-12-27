package app.lianxu.independent

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

internal data class ParsedCharacterCard(
    val name: String,
    val characterDefinition: String,
    val initialRelationship: String = "",
    val opening: String = "",
    val alternateGreetings: List<String> = emptyList(),
    val expression: String = "",
    val extra: String = "",
    val cardSystemPrompt: String = "",
    val cardPostHistory: String = "",
    val cardMesExample: String = "",
    val tags: List<String> = emptyList(),
    val book: WorldBook? = null,
    val avatarPngBytes: ByteArray? = null,
    val specVersion: String = "v2",
    val overflows: List<String> = emptyList(),
)

internal data class CharacterCardExportDraft(
    val name: String,
    val characterDefinition: String,
    val initialRelationship: String = "",
    val opening: String = "",
    val expression: String = "",
    val cardSystemPrompt: String = "",
    val cardPostHistory: String = "",
    val cardMesExample: String = "",
    val tags: List<String> = emptyList(),
    val books: List<WorldBook> = emptyList(),
)

/**
 * Pure offline PNG/WebP/CHARX/JSON V1/V2/V3 Character Card codec.
 * Enforces strict byte, critical-chunk CRC32, IHDR dimension, cumulative zlib/ZIP inflation,
 * zip-slip, no-remote-URI, JSON depth/node budgets, and whitelist export bounds.
 */
internal object CharacterCardCodec {
    private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val RIFF_MAGIC = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte())
    private val WEBP_MAGIC = byteArrayOf('W'.code.toByte(), 'E'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte())
    private val JPEG_MAGIC = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
    private val CRITICAL_OR_CARD_CHUNKS = setOf("IHDR", "IDAT", "IEND", "PLTE", "tRNS", "tEXt", "zTXt", "iTXt")
    private val IMAGE_EXTENSIONS = setOf("png", "webp", "jpg", "jpeg")
    private val DECIMAL_BYTE_LIST = Regex("""^[0-9,\s]+$""")
    private val KEY_SPLIT_REGEX = Regex("""[,，]""")
    private val XMP_CCV3_ATTR = Regex("""(?:^|[\s:])ccv3\s*=\s*(?:"([^"]+)"|'([^']+)')""", RegexOption.IGNORE_CASE)
    private val XMP_CHARA_ATTR = Regex("""(?:^|[\s:])chara\s*=\s*(?:"([^"]+)"|'([^']+)')""", RegexOption.IGNORE_CASE)
    private val XMP_CCV3_ELEM = Regex("""<[^>]*?(?:^|:|\s)ccv3(?:\s[^>]*)?>([^<]+)</""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val XMP_CHARA_ELEM = Regex("""<[^>]*?(?:^|:|\s)chara(?:\s[^>]*)?>([^<]+)</""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val XML_ENTITY_REGEX = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|quot|apos|lt|gt|amp);""")
    private val DRIVE_PREFIX_REGEX = Regex("""^[A-Za-z]:""")

    const val MAX_PNG_BYTES = 32 * 1024 * 1024
    const val MAX_JSON_BYTES = 4 * 1024 * 1024
    const val MAX_DECODED_PAYLOAD_BYTES = 6 * 1024 * 1024
    const val MAX_CHUNKS = 4096
    const val MAX_DIMENSION = 8192
    const val MAX_PIXELS = 32_000_000L
    const val MAX_JSON_DEPTH = 32
    const val MAX_JSON_NODES = 180_000
    const val MAX_CHARX_ENTRIES = 512
    const val MAX_CHARX_TOTAL_UNCOMPRESSED_BYTES = 48L * 1024L * 1024L
    const val MAX_CHARX_AVATAR_BYTES = 16 * 1024 * 1024
    const val MAX_PREVIEW_BOOK_ENTRIES = 2000
    const val NO_CARD_DATA_ERROR = "这张图片里没有角色卡数据（被聊天软件压缩转发会清除卡面信息），请改用原图或 .json / .charx 文件"

    fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= ZIP_MAGIC.size && ZIP_MAGIC.indices.all { bytes[it] == ZIP_MAGIC[it] }

    fun isWebp(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            RIFF_MAGIC.indices.all { bytes[it] == RIFF_MAGIC[it] } &&
            WEBP_MAGIC.indices.all { bytes[8 + it] == WEBP_MAGIC[it] }

    fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= JPEG_MAGIC.size && JPEG_MAGIC.indices.all { bytes[it] == JPEG_MAGIC[it] }

    private fun looksLikeJson(bytes: ByteArray): Boolean {
        var i = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            i = 3
        }
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) {
                i++
                continue
            }
            return b == '{'.code
        }
        return false
    }

    private fun stripBom(raw: String): String =
        if (raw.startsWith('\uFEFF')) raw.substring(1) else raw

    /** Parses PNG, CHARX ZIP, WebP, or raw UTF-8 JSON V1/V2/V3 using magic-first dispatch. */
    fun parseBytes(bytes: ByteArray, isPngHint: Boolean? = null): ParsedCharacterCard {
        require(bytes.isNotEmpty() && bytes.size <= MAX_PNG_BYTES) { "角色卡文件为空或超过 32 MB 上限" }
        return when {
            isPng(bytes) -> parsePng(bytes)
            isZip(bytes) -> parseCharx(bytes)
            isWebp(bytes) -> parseWebp(bytes)
            isJpeg(bytes) -> throw IllegalArgumentException(NO_CARD_DATA_ERROR)
            looksLikeJson(bytes) -> parseRawJsonBytes(bytes)
            isPngHint == true -> parsePng(bytes)
            isPngHint == false -> parseRawJsonBytes(bytes)
            else -> throw IllegalArgumentException("不支持的角色卡文件格式，请选择 .png / .webp / .charx / .json 文件")
        }
    }

    private fun parsePng(bytes: ByteArray): ParsedCharacterCard {
        val payloads = extractPngTextChunks(bytes)
        val encoded = payloads["ccv3"] ?: payloads["chara"]
            ?: throw IllegalArgumentException(NO_CARD_DATA_ERROR)
        val decodedBytes = decodeBase64Bounded(encoded, MAX_DECODED_PAYLOAD_BYTES)
        val json = stripBom(String(decodedBytes, Charsets.UTF_8))
        return parseJson(json, avatarPngBytes = bytes)
    }

    private fun parseRawJsonBytes(bytes: ByteArray): ParsedCharacterCard {
        require(bytes.size <= MAX_JSON_BYTES) { "角色卡 JSON 超过 4 MB 上限" }
        val raw = stripBom(String(bytes, Charsets.UTF_8))
        return parseJson(raw, avatarPngBytes = null)
    }

    internal fun extractPngTextChunks(bytes: ByteArray): Map<String, String> {
        require(bytes.size <= MAX_PNG_BYTES) { "PNG 超过 32 MB 上限" }
        require(isPng(bytes)) { "不是有效的 PNG 图片" }
        var pos = PNG_MAGIC.size
        var chunks = 0
        var sawIhdr = false
        var sawIend = false
        val remainingInflate = intArrayOf(MAX_DECODED_PAYLOAD_BYTES)
        val out = LinkedHashMap<String, String>()
        while (pos < bytes.size) {
            require(++chunks <= MAX_CHUNKS) { "PNG 数据块数量超过限制" }
            require(pos + 12 <= bytes.size) { "PNG 结构不完整" }
            val len = ByteBuffer.wrap(bytes, pos, 4).int
            require(len >= 0 && pos.toLong() + 12L + len.toLong() <= bytes.size.toLong()) { "PNG 数据块长度异常" }
            val typeStart = pos + 4
            val dataStart = pos + 8
            val dataEnd = dataStart + len
            val crcStart = dataEnd
            val type = String(bytes, typeStart, 4, Charsets.US_ASCII)
            if (type in CRITICAL_OR_CARD_CHUNKS) {
                val expectedCrc = ByteBuffer.wrap(bytes, crcStart, 4).int.toLong() and 0xFFFF_FFFFL
                val crc = CRC32()
                crc.update(bytes, typeStart, 4 + len)
                require(crc.value == expectedCrc) { "PNG 校验和（CRC32）不匹配：$type" }
            }
            when (type) {
                "IHDR" -> {
                    require(len == 13 && !sawIhdr) { "PNG IHDR 格式异常" }
                    val w = ByteBuffer.wrap(bytes, dataStart, 4).int
                    val h = ByteBuffer.wrap(bytes, dataStart + 4, 4).int
                    require(w in 1..MAX_DIMENSION && h in 1..MAX_DIMENSION && w.toLong() * h.toLong() <= MAX_PIXELS) {
                        "PNG 图片尺寸超出安全范围"
                    }
                    sawIhdr = true
                }
                "tEXt" -> parsePlainTextChunk(bytes, dataStart, dataEnd)?.let { (k, v) -> out.putIfAbsent(k.lowercase(Locale.ROOT), v) }
                "zTXt" -> parseCompressedTextChunk(bytes, dataStart, dataEnd, remainingInflate)?.let { (k, v) -> out.putIfAbsent(k.lowercase(Locale.ROOT), v) }
                "iTXt" -> parseInternationalTextChunk(bytes, dataStart, dataEnd, remainingInflate)?.let { (k, v) -> out.putIfAbsent(k.lowercase(Locale.ROOT), v) }
                "IEND" -> { sawIend = true; break }
            }
            pos = crcStart + 4
        }
        require(sawIhdr && sawIend) { "PNG 缺少必要的 IHDR 或 IEND 块" }
        return out
    }

    private fun findZero(bytes: ByteArray, from: Int, end: Int): Int {
        for (i in from until end) if (bytes[i] == 0.toByte()) return i
        return -1
    }

    private fun parsePlainTextChunk(bytes: ByteArray, start: Int, end: Int): Pair<String, String>? {
        val nul = findZero(bytes, start, end)
        if (nul < 0) return null
        val key = String(bytes, start, nul - start, Charsets.ISO_8859_1)
        if (key.lowercase(Locale.ROOT) !in setOf("chara", "ccv3")) return null
        val value = String(bytes, nul + 1, end - (nul + 1), Charsets.ISO_8859_1)
        return key to value
    }

    private fun parseCompressedTextChunk(bytes: ByteArray, start: Int, end: Int, remainingInflate: IntArray): Pair<String, String>? {
        val nul = findZero(bytes, start, end)
        if (nul < 0 || nul + 2 > end) return null
        val key = String(bytes, start, nul - start, Charsets.ISO_8859_1)
        if (key.lowercase(Locale.ROOT) !in setOf("chara", "ccv3")) return null
        require(bytes[nul + 1] == 0.toByte()) { "不支持的 zTXt 压缩方式" }
        val inflated = inflateBounded(bytes, nul + 2, end - (nul + 2), remainingInflate[0])
        remainingInflate[0] -= inflated.size
        return key to String(inflated, Charsets.ISO_8859_1)
    }

    private fun parseInternationalTextChunk(bytes: ByteArray, start: Int, end: Int, remainingInflate: IntArray): Pair<String, String>? {
        val keyEnd = findZero(bytes, start, end)
        if (keyEnd < 0 || keyEnd + 3 > end) return null
        val key = String(bytes, start, keyEnd - start, Charsets.ISO_8859_1)
        if (key.lowercase(Locale.ROOT) !in setOf("chara", "ccv3")) return null
        val compFlag = bytes[keyEnd + 1].toInt() and 0xFF
        val compMethod = bytes[keyEnd + 2].toInt() and 0xFF
        val langEnd = findZero(bytes, keyEnd + 3, end)
        if (langEnd < 0) return null
        val translatedEnd = findZero(bytes, langEnd + 1, end)
        if (translatedEnd < 0) return null
        val textStart = translatedEnd + 1
        val textBytes = if (compFlag == 1) {
            require(compMethod == 0) { "不支持的 iTXt 压缩方式" }
            val inflated = inflateBounded(bytes, textStart, end - textStart, remainingInflate[0])
            remainingInflate[0] -= inflated.size
            inflated
        } else {
            require(end - textStart <= MAX_DECODED_PAYLOAD_BYTES) { "角色卡文本块超出安全大小" }
            bytes.copyOfRange(textStart, end)
        }
        return key to String(textBytes, Charsets.UTF_8)
    }

    internal fun inflateBounded(data: ByteArray, offset: Int, length: Int, maxOut: Int): ByteArray {
        val inflater = Inflater()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            inflater.setInput(data, offset, length)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    require(out.size() + n <= maxOut) { "解压数据超过安全上限（防压缩炸弹）" }
                    out.write(buf, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    internal fun normalizeCharxPath(raw: String): String {
        require('\u0000' !in raw) { "CHARX 文件路径非法" }
        val slashed = raw.replace('\\', '/')
        require(!slashed.startsWith("/") && !DRIVE_PREFIX_REGEX.containsMatchIn(slashed)) {
            "CHARX 包含不安全的绝对路径"
        }
        val parts = slashed.split('/')
        val clean = mutableListOf<String>()
        for (part in parts) {
            if (part.isEmpty() || part == ".") continue
            require(part != "..") { "CHARX 包含越界路径（..）" }
            clean += part
        }
        require(clean.isNotEmpty()) { "CHARX 文件路径为空" }
        return clean.joinToString("/")
    }

    private fun drainEntryBounded(zin: ZipInputStream, maxEntryBytes: Long, remainingTotal: LongArray, keep: Boolean): ByteArray? {
        val out = if (keep) ByteArrayOutputStream() else null
        val buf = ByteArray(8192)
        var entryRead = 0L
        while (true) {
            val n = zin.read(buf)
            if (n <= 0) break
            entryRead += n.toLong()
            remainingTotal[0] -= n.toLong()
            require(remainingTotal[0] >= 0L) { "CHARX 总解压大小超过 48 MB 安全上限" }
            require(entryRead <= maxEntryBytes) { "CHARX 内单个文件超出安全大小上限" }
            out?.write(buf, 0, n)
        }
        return out?.toByteArray()
    }

    private fun isImagePath(path: String): Boolean =
        path.substringAfterLast('.', "").lowercase(Locale.ROOT) in IMAGE_EXTENSIONS

    private fun parseCharx(bytes: ByteArray): ParsedCharacterCard {
        require(bytes.size <= MAX_PNG_BYTES) { "CHARX 文件超过 32 MB 上限" }
        val remaining = longArrayOf(MAX_CHARX_TOTAL_UNCOMPRESSED_BYTES)
        var entries = 0
        var cardJsonBytes: ByteArray? = null
        val imagePaths = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                require(++entries <= MAX_CHARX_ENTRIES) { "CHARX 压缩包条目超过 $MAX_CHARX_ENTRIES 个上限" }
                if (entry.isDirectory) {
                    drainEntryBounded(zin, 0L, remaining, keep = false)
                    zin.closeEntry()
                    continue
                }
                val norm = normalizeCharxPath(entry.name)
                val isRootCard = norm.equals("card.json", ignoreCase = true)
                if (isRootCard) {
                    require(cardJsonBytes == null) { "CHARX 中存在多个 card.json，无法确认" }
                    cardJsonBytes = drainEntryBounded(zin, MAX_DECODED_PAYLOAD_BYTES.toLong(), remaining, keep = true)
                } else {
                    if (isImagePath(norm)) imagePaths += norm
                    drainEntryBounded(zin, MAX_CHARX_TOTAL_UNCOMPRESSED_BYTES, remaining, keep = false)
                }
                zin.closeEntry()
            }
        }
        val rawCard = cardJsonBytes ?: throw IllegalArgumentException("CHARX 中未找到根目录 card.json")
        val jsonText = stripBom(String(rawCard, Charsets.UTF_8))
        val targetIcon = resolveCharxIconPath(jsonText, imagePaths)
        val avatarBytes = targetIcon?.let { want -> readCharxSingleFile(bytes, want) }
        return parseJson(jsonText, avatarPngBytes = avatarBytes)
    }

    private fun resolveCharxIconPath(jsonText: String, availableImages: List<String>): String? {
        verifyJsonDepth(jsonText, MAX_JSON_DEPTH, MAX_JSON_NODES)
        val root = JsonParser.parseString(jsonText).asJsonObject
        val data = root["data"]?.takeIf { it.isJsonObject }?.asJsonObject ?: root
        val assets = data["assets"]?.takeIf { it.isJsonArray }?.asJsonArray
        val iconCandidates = assets?.mapNotNull { el ->
            val obj = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val type = asSafeString(obj["type"]).lowercase(Locale.ROOT)
            if (type != "icon") return@mapNotNull null
            val name = asSafeString(obj["name"]).lowercase(Locale.ROOT)
            val uri = asSafeString(obj["uri"]).trim()
            if (uri.isEmpty()) return@mapNotNull null
            val lowerUri = uri.lowercase(Locale.ROOT)
            if (lowerUri.startsWith("http://") || lowerUri.startsWith("https://") ||
                lowerUri.startsWith("file://") || lowerUri.startsWith("data:")
            ) {
                return@mapNotNull null
            }
            val stripped = when {
                lowerUri.startsWith("embeded://") -> uri.substring("embeded://".length)
                lowerUri.startsWith("embedded://") -> uri.substring("embedded://".length)
                else -> uri
            }
            val norm = normalizeCharxPath(stripped)
            val rank = when (name) { "main" -> 0; "default" -> 1; else -> 2 }
            rank to norm
        }.orEmpty().sortedBy { it.first }
        for ((_, wanted) in iconCandidates) {
            availableImages.firstOrNull { it.equals(wanted, ignoreCase = true) }?.let { return it }
        }
        return availableImages.firstOrNull { it.lowercase(Locale.ROOT).startsWith("assets/icon/") }
    }

    private fun readCharxSingleFile(bytes: ByteArray, targetPath: String): ByteArray? {
        val remaining = longArrayOf(MAX_CHARX_TOTAL_UNCOMPRESSED_BYTES)
        ZipInputStream(ByteArrayInputStream(bytes)).use { zin ->
            while (true) {
                val entry = zin.nextEntry ?: break
                if (entry.isDirectory) { zin.closeEntry(); continue }
                val norm = normalizeCharxPath(entry.name)
                if (norm.equals(targetPath, ignoreCase = true)) {
                    val data = drainEntryBounded(zin, MAX_CHARX_AVATAR_BYTES.toLong(), remaining, keep = true)
                    zin.closeEntry()
                    return data
                }
                drainEntryBounded(zin, MAX_CHARX_TOTAL_UNCOMPRESSED_BYTES, remaining, keep = false)
                zin.closeEntry()
            }
        }
        return null
    }

    private fun parseWebp(bytes: ByteArray): ParsedCharacterCard {
        require(bytes.size <= MAX_PNG_BYTES && isWebp(bytes)) { "不是有效的 WebP 图片" }
        var pos = 12L
        var chunks = 0
        var ccv3Json: String? = null
        var charaJson: String? = null
        while (pos + 8L <= bytes.size.toLong()) {
            require(++chunks <= MAX_CHUNKS) { "WebP 数据块数量超过限制" }
            val p = pos.toInt()
            val fourCc = String(bytes, p, 4, Charsets.US_ASCII)
            val len = ByteBuffer.wrap(bytes, p + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL
            require(len >= 0L && pos + 8L + len <= bytes.size.toLong()) { "WebP 数据块长度异常" }
            val dataStart = p + 8
            val dataEnd = (pos + 8L + len).toInt()
            if (fourCc == "EXIF" && ccv3Json == null && charaJson == null) {
                val comment = extractExifUserComment(bytes, dataStart, dataEnd)
                if (comment != null) {
                    val decoded = decodeEmbeddedCardText(comment)
                    if (decoded != null) charaJson = decoded
                }
            } else if (fourCc == "XMP " && len <= MAX_DECODED_PAYLOAD_BYTES.toLong()) {
                val xmp = String(bytes, dataStart, dataEnd - dataStart, Charsets.UTF_8)
                if (ccv3Json == null) extractXmpCard(xmp, ccv3 = true)?.let { ccv3Json = it }
                if (charaJson == null) extractXmpCard(xmp, ccv3 = false)?.let { charaJson = it }
            }
            val next = pos + 8L + len + (len and 1L)
            if (next <= pos) break
            pos = next
        }
        val json = ccv3Json ?: charaJson ?: throw IllegalArgumentException(NO_CARD_DATA_ERROR)
        return parseJson(stripBom(json), avatarPngBytes = bytes)
    }

    private fun extractExifUserComment(bytes: ByteArray, start: Int, end: Int): String? {
        var tiffStart = start
        if (end - start >= 6 &&
            bytes[start] == 'E'.code.toByte() && bytes[start + 1] == 'x'.code.toByte() &&
            bytes[start + 2] == 'i'.code.toByte() && bytes[start + 3] == 'f'.code.toByte() &&
            bytes[start + 4] == 0.toByte() && bytes[start + 5] == 0.toByte()
        ) {
            tiffStart = start + 6
        }
        if (end - tiffStart < 8) return null
        val order = when {
            bytes[tiffStart] == 'I'.code.toByte() && bytes[tiffStart + 1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            bytes[tiffStart] == 'M'.code.toByte() && bytes[tiffStart + 1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        fun u16(off: Int): Int = ByteBuffer.wrap(bytes, off, 2).order(order).short.toInt() and 0xFFFF
        fun u32(off: Int): Long = ByteBuffer.wrap(bytes, off, 4).order(order).int.toLong() and 0xFFFF_FFFFL
        if (u16(tiffStart + 2) != 42) return null
        val ifd0Rel = u32(tiffStart + 4)
        var exifIfdRel: Long? = null
        fun scanIfd(rel: Long): ByteArray? {
            val base = tiffStart.toLong() + rel
            if (rel < 0L || base + 2L > end.toLong()) return null
            val count = u16(base.toInt()).coerceAtMost(512)
            for (i in 0 until count) {
                val eOff = base + 2L + i.toLong() * 12L
                if (eOff + 12L > end.toLong()) break
                val e = eOff.toInt()
                val tag = u16(e)
                val type = u16(e + 2)
                val valueCount = u32(e + 4)
                if (tag == 0x8769 && valueCount == 1L) {
                    exifIfdRel = u32(e + 8)
                } else if (tag == 0x9286 && type in setOf(1, 2, 7)) {
                    if (valueCount > MAX_DECODED_PAYLOAD_BYTES.toLong()) return null
                    val len = valueCount.toInt()
                    return if (len <= 4) {
                        bytes.copyOfRange(e + 8, (e + 8 + len).coerceAtMost(end))
                    } else {
                        val valOff = tiffStart.toLong() + u32(e + 8)
                        if (valOff < tiffStart.toLong() || valOff + len.toLong() > end.toLong()) return null
                        bytes.copyOfRange(valOff.toInt(), (valOff + len.toLong()).toInt())
                    }
                }
            }
            return null
        }
        val raw = scanIfd(ifd0Rel) ?: exifIfdRel?.let { scanIfd(it) } ?: return null
        return decodeUserCommentBytes(raw, order)
    }

    private fun decodeUserCommentBytes(raw: ByteArray, order: ByteOrder): String {
        val text = if (raw.size >= 8) {
            val prefix = String(raw, 0, 8, Charsets.ISO_8859_1)
            val body = raw.copyOfRange(8, raw.size)
            when {
                prefix.startsWith("ASCII") -> String(body, Charsets.UTF_8)
                prefix.startsWith("UNICODE") -> when {
                    body.size >= 2 && body[0] == 0xFE.toByte() && body[1] == 0xFF.toByte() -> String(body, 2, body.size - 2, Charsets.UTF_16BE)
                    body.size >= 2 && body[0] == 0xFF.toByte() && body[1] == 0xFE.toByte() -> String(body, 2, body.size - 2, Charsets.UTF_16LE)
                    order == ByteOrder.BIG_ENDIAN -> String(body, Charsets.UTF_16BE)
                    else -> String(body, Charsets.UTF_16LE)
                }
                prefix.startsWith("UTF-8") || prefix.all { it == '\u0000' } -> String(body, Charsets.UTF_8)
                else -> String(raw, Charsets.UTF_8)
            }
        } else String(raw, Charsets.UTF_8)
        val trimmed = text.trimEnd('\u0000').trim()
        if (',' in trimmed && DECIMAL_BYTE_LIST.matches(trimmed)) {
            val parts = trimmed.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isNotEmpty() && parts.size <= MAX_DECODED_PAYLOAD_BYTES) {
                val parsedBytes = ByteArray(parts.size)
                var ok = true
                for (i in parts.indices) {
                    val v = parts[i].toIntOrNull()
                    if (v == null || v !in 0..255) { ok = false; break }
                    parsedBytes[i] = v.toByte()
                }
                if (ok) return String(parsedBytes, Charsets.UTF_8).trimEnd('\u0000').trim()
            }
        }
        return trimmed
    }

    private fun extractXmpCard(xmp: String, ccv3: Boolean): String? {
        val attrMatch = (if (ccv3) XMP_CCV3_ATTR else XMP_CHARA_ATTR).find(xmp)
        val raw = attrMatch?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            ?: (if (ccv3) XMP_CCV3_ELEM else XMP_CHARA_ELEM).find(xmp)?.groupValues?.get(1)
            ?: return null
        val unescaped = unescapeXml(raw).trim()
        return decodeEmbeddedCardText(unescaped)
    }

    private fun unescapeXml(value: String): String = XML_ENTITY_REGEX.replace(value) { m ->
        when (val ent = m.groupValues[1]) {
            "quot" -> "\""
            "apos" -> "'"
            "lt" -> "<"
            "gt" -> ">"
            "amp" -> "&"
            else -> {
                val cp = if (ent.startsWith("#x", ignoreCase = true)) ent.substring(2).toIntOrNull(16)
                else ent.substring(1).toIntOrNull(10)
                if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else m.value
            }
        }
    }

    private fun decodeEmbeddedCardText(text: String): String? {
        val clean = stripBom(text).trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith('{')) return clean
        val decoded = runCatching { decodeBase64Bounded(clean, MAX_DECODED_PAYLOAD_BYTES) }.getOrNull() ?: return null
        val candidate = stripBom(String(decoded, Charsets.UTF_8)).trim()
        return candidate.takeIf { it.startsWith('{') }
    }

    internal fun decodeBase64Bounded(encoded: String, maxBytes: Int): ByteArray {
        val compactNoWs = encoded.filterNot { it.isWhitespace() }
        require(compactNoWs.length.toLong() <= maxBytes.toLong() * 4L / 3L + 16L) { "角色卡编码内容过大" }
        val unpadded = compactNoWs.trimEnd('=')
        require(unpadded.length % 4 != 1) { "角色卡 Base64 编码长度无效" }
        val pad = (4 - unpadded.length % 4) % 4
        val padded = if (pad == 0) unpadded else unpadded + "=".repeat(pad)
        val urlSafe = '-' in padded || '_' in padded
        val decoded = (if (urlSafe) Base64.getUrlDecoder() else Base64.getDecoder()).decode(padded)
        require(decoded.size <= maxBytes) { "角色卡解码后超过 6 MB 上限" }
        return decoded
    }

    internal fun verifyJsonDepth(raw: String, maxDepth: Int = MAX_JSON_DEPTH, maxNodes: Int = MAX_JSON_NODES) {
        JsonReader(StringReader(stripBom(raw))).use { reader ->
            var depth = 0
            var nodes = 0
            while (true) {
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        depth++
                        nodes++
                        require(depth <= maxDepth) { "JSON 嵌套层级超过 $maxDepth" }
                        require(nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" }
                    }
                    JsonToken.END_OBJECT -> { reader.endObject(); depth-- }
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        depth++
                        nodes++
                        require(depth <= maxDepth) { "JSON 嵌套层级超过 $maxDepth" }
                        require(nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" }
                    }
                    JsonToken.END_ARRAY -> { reader.endArray(); depth-- }
                    JsonToken.NAME -> { reader.nextName(); require(++nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" } }
                    JsonToken.STRING -> { reader.nextString(); require(++nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" } }
                    JsonToken.NUMBER -> { reader.nextString(); require(++nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" } }
                    JsonToken.BOOLEAN -> { reader.nextBoolean(); require(++nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" } }
                    JsonToken.NULL -> { reader.nextNull(); require(++nodes <= maxNodes) { "JSON 节点数量超过 $maxNodes 上限" } }
                    JsonToken.END_DOCUMENT -> return
                }
            }
        }
    }

    private fun asSafeString(el: JsonElement?): String =
        if (el != null && el.isJsonPrimitive) runCatching { el.asString }.getOrDefault("") else ""

    private fun asSafeInt(el: JsonElement?, fallback: Int): Int {
        if (el == null || !el.isJsonPrimitive) return fallback
        val prim = el.asJsonPrimitive
        if (prim.isNumber) return runCatching { prim.asDouble.toInt() }.getOrDefault(fallback)
        val s = runCatching { prim.asString.trim() }.getOrDefault("")
        if (s.isEmpty()) return fallback
        return s.toIntOrNull() ?: s.toDoubleOrNull()?.toInt() ?: fallback
    }

    private fun asSafeBool(el: JsonElement?, fallback: Boolean): Boolean {
        if (el == null || !el.isJsonPrimitive) return fallback
        val prim = el.asJsonPrimitive
        if (prim.isBoolean) return prim.asBoolean
        if (prim.isNumber) return runCatching { prim.asDouble != 0.0 }.getOrDefault(fallback)
        return when (runCatching { prim.asString.trim().lowercase(Locale.ROOT) }.getOrDefault("")) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> fallback
        }
    }

    fun parseJson(raw: String, avatarPngBytes: ByteArray? = null): ParsedCharacterCard {
        val cleanRaw = stripBom(raw)
        require(cleanRaw.toByteArray(Charsets.UTF_8).size <= MAX_DECODED_PAYLOAD_BYTES) { "角色卡 JSON 过大" }
        verifyJsonDepth(cleanRaw, MAX_JSON_DEPTH, MAX_JSON_NODES)
        val root = JsonParser.parseString(cleanRaw).asJsonObject
        val spec = asSafeString(root["spec"])
        val data = root["data"]?.takeIf { it.isJsonObject }?.asJsonObject ?: root
        val specVersion = when {
            spec.equals("chara_card_v3", ignoreCase = true) -> "v3"
            spec.equals("chara_card_v2", ignoreCase = true) || root.has("data") -> "v2"
            else -> "v1"
        }

        fun str(key: String, alias: String? = null): String {
            val primary = asSafeString(data[key]).ifBlank { asSafeString(root[key]) }
            if (primary.isNotBlank() || alias == null) return primary
            return asSafeString(data[alias]).ifBlank { asSafeString(root[alias]) }
        }

        val overflows = mutableListOf<String>()
        val rawName = str("name", "char_name").trim()
        require(rawName.isNotEmpty()) { "角色卡缺少角色名字" }
        if (rawName.length > 30) overflows += "角色名超过 30 字"

        val description = str("description", "char_persona")
        val personality = str("personality")
        val scenario = str("scenario", "world_scenario")
        val definition = listOf(description, personality).filter { it.isNotBlank() }.joinToString("\n\n")
        if (definition.length > 8000) overflows += "角色设定超过 8000 字"
        if (scenario.length > 4000) overflows += "初始关系超过 4000 字"

        val opening = str("first_mes", "char_greeting")
        val altGreetings = (data["alternate_greetings"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?: root["alternate_greetings"]?.takeIf { it.isJsonArray }?.asJsonArray)
            ?.map { asSafeString(it) }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (opening.length > 8000) overflows += "开场白超过 8000 字"

        val mesExample = str("mes_example", "example_dialogue")
        val systemPrompt = str("system_prompt")
        val postHistory = str("post_history_instructions")
        if (systemPrompt.length > 8000) overflows += "原卡系统提示超过 8000 字"
        if (postHistory.length > 8000) overflows += "原卡历史后指令超过 8000 字"
        if (mesExample.length > 8000) overflows += "原卡对话示例超过 8000 字"

        val rawTags = (data["tags"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?: root["tags"]?.takeIf { it.isJsonArray }?.asJsonArray)
            ?.map { asSafeString(it).trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()
        if (rawTags.size > 5 || rawTags.any { it.length > 12 }) overflows += "标签超出 5 个 × 12 字限制"
        val tags = rawTags.take(5).map { it.take(12) }

        val bookObj = data["character_book"]?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root["character_book"]?.takeIf { it.isJsonObject }?.asJsonObject
        val book = bookObj?.let { parseCharacterBook(it, rawName.take(30)) }

        return ParsedCharacterCard(
            name = rawName,
            characterDefinition = definition,
            initialRelationship = scenario,
            opening = opening,
            alternateGreetings = altGreetings,
            expression = "",
            extra = "",
            cardSystemPrompt = systemPrompt,
            cardPostHistory = postHistory,
            cardMesExample = mesExample,
            tags = tags,
            book = book,
            avatarPngBytes = avatarPngBytes,
            specVersion = specVersion,
            overflows = overflows,
        )
    }

    internal fun parseCharacterBook(obj: JsonObject, fallbackName: String): WorldBook {
        val rawEntries = obj["entries"]
        val entryObjects: List<JsonObject> = when {
            rawEntries == null || rawEntries.isJsonNull -> emptyList()
            rawEntries.isJsonArray -> rawEntries.asJsonArray.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            rawEntries.isJsonObject -> rawEntries.asJsonObject.entrySet()
                .sortedWith(compareBy({ it.key.toIntOrNull() ?: Int.MAX_VALUE }, { it.key }))
                .mapNotNull { it.value.takeIf(JsonElement::isJsonObject)?.asJsonObject }
            else -> emptyList()
        }
        require(entryObjects.size <= MAX_PREVIEW_BOOK_ENTRIES) {
            "角色卡附带世界书超过 $MAX_PREVIEW_BOOK_ENTRIES 条预览上限"
        }
        val entries = entryObjects.mapIndexed { idx, e ->
            fun keysOf(vararg fields: String): List<String> {
                for (field in fields) {
                    val el = e[field] ?: continue
                    val list = when {
                        el.isJsonArray -> el.asJsonArray.map { asSafeString(it).trim() }.filter { it.isNotEmpty() }
                        el.isJsonPrimitive -> asSafeString(el).split(KEY_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
                        else -> emptyList()
                    }
                    if (list.isNotEmpty()) return list
                }
                return emptyList()
            }
            val title = listOf("name", "comment", "title")
                .firstNotNullOfOrNull { k -> asSafeString(e[k]).trim().takeIf { it.isNotEmpty() } }
                .orEmpty()
                .take(WorldBookStore.MAX_TITLE_CHARS)
            val content = asSafeString(e["content"]).ifEmpty { asSafeString(e["entry"]) }
                .take(WorldBookStore.MAX_CONTENT_CHARS)
            val order = when {
                e["insertion_order"] != null && !e["insertion_order"].isJsonNull -> asSafeInt(e["insertion_order"], idx)
                e["order"] != null && !e["order"].isJsonNull -> asSafeInt(e["order"], idx)
                else -> idx
            }
            val constant = asSafeBool(e["constant"], asSafeBool(e["alwaysActive"], false))
            val selective = asSafeBool(e["selective"], false)
            val enabled = when {
                e["enabled"] != null && !e["enabled"].isJsonNull -> asSafeBool(e["enabled"], true)
                e["disable"] != null && !e["disable"].isJsonNull -> !asSafeBool(e["disable"], false)
                else -> true
            }
            WorldBookEntry(
                id = UUID.randomUUID().toString(),
                title = title,
                keys = keysOf("keys", "key").take(WorldBookStore.MAX_KEYS_PER_ENTRY).map { it.take(WorldBookStore.MAX_KEY_CHARS) },
                secondaryKeys = keysOf("secondary_keys", "secondaryKeys", "keysecondary")
                    .take(WorldBookStore.MAX_KEYS_PER_ENTRY).map { it.take(WorldBookStore.MAX_KEY_CHARS) },
                selective = selective,
                constant = constant,
                enabled = enabled,
                content = content,
                order = order,
            )
        }
        val bookName = asSafeString(obj["name"]).trim()
            .takeIf { it.isNotEmpty() }?.take(WorldBookStore.MAX_NAME_CHARS)
            ?: "${fallbackName}的世界书".take(WorldBookStore.MAX_NAME_CHARS)
        return WorldBook(
            id = UUID.randomUUID().toString(),
            name = bookName,
            enabled = true,
            updatedAt = System.currentTimeMillis(),
            revision = 1L,
            entries = entries,
        )
    }

    internal fun validateExportBooks(books: List<WorldBook>, fallbackName: String): List<WorldBookEntry> {
        val enabledBooks = books.filter { it.enabled }
        val enabledEntries = enabledBooks.flatMap { b -> b.entries.filter { it.enabled } }
        if (enabledEntries.isEmpty()) return emptyList()
        require(enabledEntries.size <= WorldBookStore.MAX_ENTRIES_PER_BOOK) {
            "合并后的启用世界书共 ${enabledEntries.size} 条，超过 ${WorldBookStore.MAX_ENTRIES_PER_BOOK} 条上限，请先精简或取消勾选附带世界书"
        }
        val mergedBook = WorldBook(
            id = "00000000-0000-0000-0000-000000000000",
            name = (enabledBooks.firstOrNull()?.name ?: "${fallbackName}的世界书").take(WorldBookStore.MAX_NAME_CHARS),
            enabled = true,
            updatedAt = 9_999_999_999_999L,
            revision = 1L,
            entries = enabledEntries.mapIndexed { idx, e ->
                e.copy(id = "00000000-0000-0000-0000-%012d".format(Locale.ROOT, idx), enabled = true).normalized()
            },
        )
        runCatching { WorldBookStore.encodeBook(mergedBook) }.getOrElse {
            throw IllegalArgumentException("合并后的启用世界书超过 2 MB 上限，请先精简或取消勾选附带世界书")
        }
        return enabledEntries
    }

    /** Strict V2 whitelist JSON export: never expands UserPersona and never leaks chats/memories. */
    fun exportV2Json(draft: CharacterCardExportDraft, includeBooks: Boolean): String {
        val data = JsonObject().apply {
            addProperty("name", draft.name.trim().take(30))
            addProperty("description", draft.characterDefinition)
            addProperty("personality", "")
            addProperty("scenario", draft.initialRelationship)
            addProperty("first_mes", draft.opening)
            addProperty("mes_example", draft.cardMesExample)
            addProperty("creator_notes", "")
            addProperty("system_prompt", draft.cardSystemPrompt)
            addProperty("post_history_instructions", draft.cardPostHistory)
            add("alternate_greetings", JsonArray())
            add("tags", JsonArray().apply { draft.tags.forEach(::add) })
            addProperty("creator", "")
            addProperty("character_version", "1.0")
            add("extensions", JsonObject())
            if (includeBooks) {
                val enabledEntries = validateExportBooks(draft.books, draft.name)
                if (enabledEntries.isNotEmpty()) {
                    val bookJson = JsonObject().apply {
                        addProperty("name", draft.books.firstOrNull { it.enabled }?.name ?: "${draft.name}的世界书")
                        add("entries", JsonArray().apply {
                            enabledEntries.forEachIndexed { idx, e ->
                                add(JsonObject().apply {
                                    add("keys", JsonArray().apply { e.keys.forEach(::add) })
                                    add("secondary_keys", JsonArray().apply { e.secondaryKeys.forEach(::add) })
                                    addProperty("content", e.content)
                                    add("extensions", JsonObject())
                                    addProperty("enabled", true)
                                    addProperty("insertion_order", e.order)
                                    addProperty("case_sensitive", false)
                                    addProperty("name", e.title)
                                    addProperty("priority", 10)
                                    addProperty("id", idx)
                                    addProperty("comment", e.title)
                                    addProperty("selective", e.selective)
                                    addProperty("constant", e.constant)
                                    addProperty("position", "before_char")
                                })
                            }
                        })
                    }
                    add("character_book", bookJson)
                }
            }
        }
        val json = JsonObject().apply {
            addProperty("spec", "chara_card_v2")
            addProperty("spec_version", "2.0")
            add("data", data)
        }.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_JSON_BYTES) { "导出角色卡 JSON 超过 4 MB 上限，请精简世界书或长文本" }
        verifyJsonDepth(json, MAX_JSON_DEPTH, MAX_JSON_NODES)
        return json
    }

    /** Inserts one standard tEXt chara chunk immediately before IEND, preserving clean image bytes. */
    fun exportV2Png(cleanAvatarPng: ByteArray, draft: CharacterCardExportDraft, includeBooks: Boolean): ByteArray {
        require(isPng(cleanAvatarPng)) { "导出头像不是有效 PNG" }
        val json = exportV2Json(draft, includeBooks)
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        val chunkData = ("chara\u0000" + b64).toByteArray(Charsets.ISO_8859_1)
        return insertChunkBeforeIend(cleanAvatarPng, "tEXt", chunkData)
    }

    internal fun insertChunkBeforeIend(png: ByteArray, type: String, data: ByteArray): ByteArray {
        require(type.length == 4)
        val out = ByteArrayOutputStream(png.size + data.size + 12)
        out.write(png, 0, PNG_MAGIC.size)
        var pos = PNG_MAGIC.size
        var inserted = false
        while (pos < png.size) {
            require(pos + 12 <= png.size) { "PNG 结构不完整" }
            val len = ByteBuffer.wrap(png, pos, 4).int
            val total = 12 + len
            require(len >= 0 && pos + total <= png.size) { "PNG 数据块异常" }
            val chunkType = String(png, pos + 4, 4, Charsets.US_ASCII)
            if (chunkType == "IEND" && !inserted) {
                writeChunk(out, type, data)
                inserted = true
            }
            // Strip any existing chara/ccv3 chunks so exactly one canonical tEXt chara chunk exists.
            val skip = chunkType in setOf("tEXt", "zTXt", "iTXt")
            if (!skip) out.write(png, pos, total)
            pos += total
            if (chunkType == "IEND") break
        }
        require(inserted) { "PNG 缺少 IEND 块" }
        return out.toByteArray()
    }

    private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.write(ByteBuffer.allocate(4).putInt(data.size).array())
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
    }
}
