package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.Inflater

internal data class ParsedCharacterCard(
    val name: String,
    val characterDefinition: String,
    val initialRelationship: String = "",
    val opening: String = "",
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
 * Pure offline PNG/JSON V1/V2/V3 Character Card codec.
 * Enforces strict byte, chunk, CRC32, IHDR dimension, zlib inflation, JSON depth, and whitelist export bounds.
 */
internal object CharacterCardCodec {
    private val PNG_MAGIC = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    const val MAX_PNG_BYTES = 32 * 1024 * 1024
    const val MAX_JSON_BYTES = 2 * 1024 * 1024
    const val MAX_DECODED_PAYLOAD_BYTES = 6 * 1024 * 1024
    const val MAX_CHUNKS = 4096
    const val MAX_DIMENSION = 8192
    const val MAX_PIXELS = 32_000_000L
    const val MAX_JSON_DEPTH = 32

    fun isPng(bytes: ByteArray): Boolean =
        bytes.size >= PNG_MAGIC.size && PNG_MAGIC.indices.all { bytes[it] == PNG_MAGIC[it] }

    /** Parses either a PNG (with ccv3/chara text chunk) or raw UTF-8 JSON V1/V2/V3 file. */
    fun parseBytes(bytes: ByteArray, isPngHint: Boolean? = null): ParsedCharacterCard {
        val asPng = isPngHint ?: isPng(bytes)
        if (!asPng) {
            require(bytes.size <= MAX_JSON_BYTES) { "角色卡 JSON 超过 2 MB 上限" }
            val raw = String(bytes, Charsets.UTF_8)
            return parseJson(raw, avatarPngBytes = null)
        }
        val payloads = extractPngTextChunks(bytes)
        val encoded = payloads["ccv3"] ?: payloads["chara"]
            ?: throw IllegalArgumentException("PNG 中未找到角色卡信息（ccv3 / chara）")
        val decodedBytes = decodeBase64Bounded(encoded, MAX_DECODED_PAYLOAD_BYTES)
        val json = String(decodedBytes, Charsets.UTF_8)
        return parseJson(json, avatarPngBytes = bytes)
    }

    internal fun extractPngTextChunks(bytes: ByteArray): Map<String, String> {
        require(bytes.size <= MAX_PNG_BYTES) { "PNG 超过 32 MB 上限" }
        require(isPng(bytes)) { "不是有效的 PNG 图片" }
        var pos = PNG_MAGIC.size
        var chunks = 0
        var sawIhdr = false
        var sawIend = false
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
            val expectedCrc = ByteBuffer.wrap(bytes, crcStart, 4).int.toLong() and 0xFFFF_FFFFL
            val crc = CRC32()
            crc.update(bytes, typeStart, 4 + len)
            require(crc.value == expectedCrc) { "PNG 校验和（CRC32）不匹配：$type" }

            if (type == "IHDR") {
                require(len == 13 && !sawIhdr) { "PNG IHDR 格式异常" }
                val w = ByteBuffer.wrap(bytes, dataStart, 4).int
                val h = ByteBuffer.wrap(bytes, dataStart + 4, 4).int
                require(w in 1..MAX_DIMENSION && h in 1..MAX_DIMENSION && w.toLong() * h.toLong() <= MAX_PIXELS) {
                    "PNG 图片尺寸超出安全范围"
                }
                sawIhdr = true
            } else if (type == "tEXt") {
                parsePlainTextChunk(bytes, dataStart, dataEnd)?.let { (k, v) -> out.putIfAbsent(k.lowercase(), v) }
            } else if (type == "zTXt") {
                parseCompressedTextChunk(bytes, dataStart, dataEnd)?.let { (k, v) -> out.putIfAbsent(k.lowercase(), v) }
            } else if (type == "iTXt") {
                parseInternationalTextChunk(bytes, dataStart, dataEnd)?.let { (k, v) -> out.putIfAbsent(k.lowercase(), v) }
            } else if (type == "IEND") {
                sawIend = true
                break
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
        if (key.lowercase() !in setOf("chara", "ccv3")) return null
        val value = String(bytes, nul + 1, end - (nul + 1), Charsets.ISO_8859_1)
        return key to value
    }

    private fun parseCompressedTextChunk(bytes: ByteArray, start: Int, end: Int): Pair<String, String>? {
        val nul = findZero(bytes, start, end)
        if (nul < 0 || nul + 2 > end) return null
        val key = String(bytes, start, nul - start, Charsets.ISO_8859_1)
        if (key.lowercase() !in setOf("chara", "ccv3")) return null
        require(bytes[nul + 1] == 0.toByte()) { "不支持的 zTXt 压缩方式" }
        val inflated = inflateBounded(bytes, nul + 2, end - (nul + 2), MAX_DECODED_PAYLOAD_BYTES)
        return key to String(inflated, Charsets.ISO_8859_1)
    }

    private fun parseInternationalTextChunk(bytes: ByteArray, start: Int, end: Int): Pair<String, String>? {
        val keyEnd = findZero(bytes, start, end)
        if (keyEnd < 0 || keyEnd + 3 > end) return null
        val key = String(bytes, start, keyEnd - start, Charsets.ISO_8859_1)
        if (key.lowercase() !in setOf("chara", "ccv3")) return null
        val compFlag = bytes[keyEnd + 1].toInt() and 0xFF
        val compMethod = bytes[keyEnd + 2].toInt() and 0xFF
        val langEnd = findZero(bytes, keyEnd + 3, end)
        if (langEnd < 0) return null
        val translatedEnd = findZero(bytes, langEnd + 1, end)
        if (translatedEnd < 0) return null
        val textStart = translatedEnd + 1
        val textBytes = if (compFlag == 1) {
            require(compMethod == 0) { "不支持的 iTXt 压缩方式" }
            inflateBounded(bytes, textStart, end - textStart, MAX_DECODED_PAYLOAD_BYTES)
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

    private fun decodeBase64Bounded(encoded: String, maxBytes: Int): ByteArray {
        val compact = encoded.filterNot { it.isWhitespace() }
        // Base64 expands 3 bytes into 4 chars; reject oversized encoded input early.
        require(compact.length.toLong() <= maxBytes.toLong() * 4L / 3L + 16L) { "角色卡编码内容过大" }
        val decoded = Base64.getDecoder().decode(compact)
        require(decoded.size <= maxBytes) { "角色卡解码后超过 6 MB 上限" }
        return decoded
    }

    internal fun verifyJsonDepth(raw: String, maxDepth: Int = MAX_JSON_DEPTH) {
        JsonReader(StringReader(raw)).use { reader ->
            var depth = 0
            while (true) {
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        depth++
                        require(depth <= maxDepth) { "JSON 嵌套层级超过 $maxDepth" }
                    }
                    JsonToken.END_OBJECT -> {
                        reader.endObject()
                        depth--
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        depth++
                        require(depth <= maxDepth) { "JSON 嵌套层级超过 $maxDepth" }
                    }
                    JsonToken.END_ARRAY -> {
                        reader.endArray()
                        depth--
                    }
                    JsonToken.NAME -> { reader.nextName(); Unit }
                    JsonToken.STRING -> { reader.nextString(); Unit }
                    JsonToken.NUMBER -> { reader.nextString(); Unit }
                    JsonToken.BOOLEAN -> { reader.nextBoolean(); Unit }
                    JsonToken.NULL -> reader.nextNull()
                    JsonToken.END_DOCUMENT -> return
                }
            }
        }
    }

    fun parseJson(raw: String, avatarPngBytes: ByteArray? = null): ParsedCharacterCard {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_DECODED_PAYLOAD_BYTES) { "角色卡 JSON 过大" }
        verifyJsonDepth(raw, MAX_JSON_DEPTH)
        val root = JsonParser.parseString(raw).asJsonObject
        val spec = root["spec"]?.takeUnless { it.isJsonNull }?.asString.orEmpty()
        val data = root["data"]?.takeIf { it.isJsonObject }?.asJsonObject ?: root
        val specVersion = when {
            spec.equals("chara_card_v3", ignoreCase = true) -> "v3"
            spec.equals("chara_card_v2", ignoreCase = true) || root.has("data") -> "v2"
            else -> "v1"
        }

        fun str(key: String): String =
            data[key]?.takeIf { it.isJsonPrimitive }?.asString
                ?: root[key]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

        val overflows = mutableListOf<String>()
        val rawName = str("name").trim()
        require(rawName.isNotEmpty()) { "角色卡缺少角色名字" }
        if (rawName.length > 30) overflows += "角色名超过 30 字"

        val description = str("description")
        val personality = str("personality")
        val scenario = str("scenario")
        val definition = listOf(description, personality)
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        if (definition.length > 8000) overflows += "角色设定超过 8000 字"
        if (scenario.length > 4000) overflows += "初始关系超过 4000 字"

        val opening = str("first_mes")
        if (opening.length > 8000) overflows += "开场白超过 8000 字"

        val mesExample = str("mes_example")
        val systemPrompt = str("system_prompt")
        val postHistory = str("post_history_instructions")
        if (systemPrompt.length > 8000) overflows += "原卡系统提示超过 8000 字"
        if (postHistory.length > 8000) overflows += "原卡历史后指令超过 8000 字"
        if (mesExample.length > 8000) overflows += "原卡对话示例超过 8000 字"

        val rawTags = (data["tags"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?: root["tags"]?.takeIf { it.isJsonArray }?.asJsonArray)
            ?.mapNotNull { it.takeIf { e -> e.isJsonPrimitive }?.asString?.trim() }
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
        require(entryObjects.size <= WorldBookStore.MAX_ENTRIES_PER_BOOK) {
            "角色卡附带世界书超过 ${WorldBookStore.MAX_ENTRIES_PER_BOOK} 条上限"
        }
        val entries = entryObjects.mapIndexed { idx, e ->
            fun strList(field: String): List<String> =
                e[field]?.takeIf { it.isJsonArray }?.asJsonArray
                    ?.mapNotNull { it.takeIf(JsonElement::isJsonPrimitive)?.asString?.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()
            val title = listOf("name", "comment", "title")
                .firstNotNullOfOrNull { k -> e[k]?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() } }
                .orEmpty()
                .take(WorldBookStore.MAX_TITLE_CHARS)
            val content = e["content"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                .take(WorldBookStore.MAX_CONTENT_CHARS)
            val order = e["insertion_order"]?.takeIf { it.isJsonPrimitive }?.asInt
                ?: e["order"]?.takeIf { it.isJsonPrimitive }?.asInt
                ?: idx
            WorldBookEntry(
                id = UUID.randomUUID().toString(),
                title = title,
                keys = strList("keys").take(WorldBookStore.MAX_KEYS_PER_ENTRY).map { it.take(WorldBookStore.MAX_KEY_CHARS) },
                secondaryKeys = strList("secondary_keys").ifEmpty { strList("secondaryKeys") }
                    .take(WorldBookStore.MAX_KEYS_PER_ENTRY).map { it.take(WorldBookStore.MAX_KEY_CHARS) },
                selective = e["selective"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                constant = e["constant"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                enabled = e["enabled"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true,
                content = content,
                order = order,
            )
        }
        val bookName = obj["name"]?.takeIf { it.isJsonPrimitive }?.asString?.trim()
            ?.takeIf { it.isNotEmpty() }?.take(WorldBookStore.MAX_NAME_CHARS)
            ?: "${fallbackName}的世界书".take(WorldBookStore.MAX_NAME_CHARS)
        val book = WorldBook(
            id = UUID.randomUUID().toString(),
            name = bookName,
            enabled = true,
            updatedAt = System.currentTimeMillis(),
            revision = 1L,
            entries = entries,
        )
        // Enforce single-book 256 KiB cap on import.
        WorldBookStore.encodeBook(book)
        return book
    }

    internal fun validateExportBooks(books: List<WorldBook>, fallbackName: String): List<WorldBookEntry> {
        val enabledBooks = books.filter { it.enabled }
        val enabledEntries = enabledBooks.flatMap { b -> b.entries.filter { it.enabled } }
        if (enabledEntries.isEmpty()) return emptyList()
        require(enabledEntries.size <= WorldBookStore.MAX_ENTRIES_PER_BOOK) {
            "合并后的启用世界书共 ${enabledEntries.size} 条，超过 ${WorldBookStore.MAX_ENTRIES_PER_BOOK} 条上限，请先精简或取消勾选附带世界书"
        }
        val mergedBook = WorldBook(
            id = "export-check",
            name = (enabledBooks.firstOrNull()?.name ?: "${fallbackName}的世界书").take(WorldBookStore.MAX_NAME_CHARS),
            enabled = true,
            updatedAt = 0L,
            revision = 1L,
            entries = enabledEntries,
        )
        runCatching { WorldBookStore.encodeBook(mergedBook) }.getOrElse {
            throw IllegalArgumentException("合并后的启用世界书超过 256 KiB 上限，请先精简或取消勾选附带世界书")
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
        return JsonObject().apply {
            addProperty("spec", "chara_card_v2")
            addProperty("spec_version", "2.0")
            add("data", data)
        }.toString()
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
