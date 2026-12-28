package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CharacterCardCodecTest {
    private fun minimalPng(extraChunks: List<Pair<String, ByteArray>> = emptyList(), corruptAncillaryCrc: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            out.write(ByteBuffer.allocate(4).putInt(data.size).array())
            out.write(typeBytes)
            out.write(data)
            var crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
            if (corruptAncillaryCrc && type == "pHYs") crc = crc xor 0xFF
            out.write(ByteBuffer.allocate(4).putInt(crc).array())
        }
        val ihdr = ByteBuffer.allocate(13).putInt(1).putInt(1).put(8).put(6).put(0).put(0).put(0).array()
        chunk("IHDR", ihdr)
        extraChunks.forEach { (t, d) -> chunk(t, d) }
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun textChunk(keyword: String, json: String, urlSafeNoPad: Boolean = false): Pair<String, ByteArray> {
        val raw = json.toByteArray(Charsets.UTF_8)
        val b64 = if (urlSafeNoPad) Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
        else Base64.getEncoder().encodeToString(raw)
        return "tEXt" to ("$keyword\u0000$b64").toByteArray(Charsets.ISO_8859_1)
    }

    private fun makeDeflated(bytes: ByteArray): ByteArray {
        val def = Deflater()
        def.setInput(bytes); def.finish()
        val compOut = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!def.finished()) { val n = def.deflate(buf); compOut.write(buf, 0, n) }
        def.end()
        return compOut.toByteArray()
    }

    private fun makeCharx(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun makeWebp(chunks: List<Pair<String, ByteArray>>): ByteArray {
        val body = ByteArrayOutputStream()
        body.write("WEBP".toByteArray(Charsets.US_ASCII))
        for ((fourCc, data) in chunks) {
            body.write(fourCc.toByteArray(Charsets.US_ASCII))
            body.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array())
            body.write(data)
            if (data.size % 2 == 1) body.write(0)
        }
        val bodyBytes = body.toByteArray()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bodyBytes.size).array())
        out.write(bodyBytes)
        return out.toByteArray()
    }

    private fun makeExifWithUserComment(payload: ByteArray, bigEndian: Boolean = false): ByteArray {
        val order = if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        // Header: Exif\0\0 (6) + TIFF header (8) + IFD0 count(2) + 1 entry(12) + nextIfd(4) + UserComment data
        val out = ByteArrayOutputStream()
        out.write("Exif\u0000\u0000".toByteArray(Charsets.US_ASCII))
        out.write(if (bigEndian) "MM".toByteArray(Charsets.US_ASCII) else "II".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(2).order(order).putShort(42).array())
        out.write(ByteBuffer.allocate(4).order(order).putInt(8).array()) // IFD0 offset
        out.write(ByteBuffer.allocate(2).order(order).putShort(1).array()) // 1 entry
        val dataOffset = 8 + 2 + 12 + 4
        out.write(ByteBuffer.allocate(2).order(order).putShort(0x9286.toShort()).array()) // UserComment
        out.write(ByteBuffer.allocate(2).order(order).putShort(7).array()) // UNDEFINED
        out.write(ByteBuffer.allocate(4).order(order).putInt(payload.size).array())
        out.write(ByteBuffer.allocate(4).order(order).putInt(dataOffset).array())
        out.write(ByteBuffer.allocate(4).order(order).putInt(0).array()) // next IFD
        out.write(payload)
        return out.toByteArray()
    }

    @Test fun pngPrefersCcv3OverCharaAndRejectsBadCrcAndZipBomb() {
        val v2 = """{"spec":"chara_card_v2","data":{"name":"旧名","description":"v2"}}"""
        val v3 = """{"spec":"chara_card_v3","data":{"name":"新名","description":"v3"}}"""
        val png = minimalPng(listOf(textChunk("chara", v2), textChunk("ccv3", v3)))
        val parsed = CharacterCardCodec.parseBytes(png, isPngHint = true)
        assertEquals("新名", parsed.name)
        assertEquals("v3", parsed.specVersion)

        // Corrupt a single byte in the CRC of the tEXt chunk (strictly rejected).
        val corrupted = png.copyOf()
        corrupted[corrupted.size - 13] = (corrupted[corrupted.size - 13].toInt() xor 0xFF).toByte()
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(corrupted, isPngHint = true) }

        // Dirty CRC in unrelated ancillary pHYs chunk is tolerated.
        val dirtyPhys = minimalPng(listOf("pHYs" to ByteArray(9), textChunk("chara", v2)), corruptAncillaryCrc = true)
        assertEquals("旧名", CharacterCardCodec.parseBytes(dirtyPhys).name)

        // Single zTXt bomb inflating past 6 MiB limit.
        val ztxt = ("chara\u0000\u0000".toByteArray(Charsets.ISO_8859_1)) + makeDeflated(ByteArray(7 * 1024 * 1024) { 'A'.code.toByte() })
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(minimalPng(listOf("zTXt" to ztxt))) }

        // Cumulative inflation budget across two zTXt chunks (4 MiB + 3 MiB > 6 MiB).
        val z1 = ("chara\u0000\u0000".toByteArray(Charsets.ISO_8859_1)) + makeDeflated(ByteArray(4 * 1024 * 1024) { 'A'.code.toByte() })
        val z2 = ("ccv3\u0000\u0000".toByteArray(Charsets.ISO_8859_1)) + makeDeflated(ByteArray(3 * 1024 * 1024) { 'B'.code.toByte() })
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(minimalPng(listOf("zTXt" to z1, "zTXt" to z2))) }
    }

    @Test fun magicFirstDispatchRejectsPlainImagesAndSupportsUrlSafeBase64AndBom() {
        val plainPng = minimalPng()
        val errPng = assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(plainPng, isPngHint = false) }
        assertEquals(CharacterCardCodec.NO_CARD_DATA_ERROR, errPng.message)

        val plainJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16)
        val errJpg = assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(plainJpeg) }
        assertEquals(CharacterCardCodec.NO_CARD_DATA_ERROR, errJpg.message)

        val plainWebp = makeWebp(listOf("VP8 " to ByteArray(4)))
        val errWebp = assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(plainWebp) }
        assertEquals(CharacterCardCodec.NO_CARD_DATA_ERROR, errWebp.message)

        // JSON with UTF-8 BOM passes cleanly even with wrong isPngHint=true.
        val bomJson = ("\uFEFF{\"spec\":\"chara_card_v2\",\"data\":{\"name\":\"柠茶\",\"description\":\"清爽\"}}").toByteArray(Charsets.UTF_8)
        assertEquals("柠茶", CharacterCardCodec.parseBytes(bomJson, isPngHint = true).name)

        // URL-safe unpadded base64 inside PNG tEXt.
        val urlSafePng = minimalPng(listOf(textChunk("chara", """{"name":"青梅","description":"酸甜"}""", urlSafeNoPad = true)))
        assertEquals("青梅", CharacterCardCodec.parseBytes(urlSafePng).name)
    }

    @Test fun charxSupportsLocalMainAvatarAndRejectsZipSlipBombAndRemoteUris() {
        val fakeAvatar = minimalPng()
        val cardJson = """{"spec":"chara_card_v3","data":{"name":"云栖","description":"山居茶师","assets":[{"type":"icon","name":"main","uri":"embeded://assets/icon/main.png"}]}}"""
        val charx = makeCharx(listOf("card.json" to cardJson.toByteArray(Charsets.UTF_8), "assets/icon/main.png" to fakeAvatar))
        val parsed = CharacterCardCodec.parseBytes(charx, isPngHint = false)
        assertEquals("云栖", parsed.name)
        assertArrayEquals(fakeAvatar, parsed.avatarPngBytes)

        // Zip-slip rejected.
        val slip = makeCharx(listOf("../evil.txt" to "x".toByteArray(), "card.json" to cardJson.toByteArray()))
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(slip) }

        // Remote https:// avatar URI is safely ignored (no fetch, null avatar when no local fallback exists).
        val remoteJson = """{"spec":"chara_card_v3","data":{"name":"远端","description":"d","assets":[{"type":"icon","name":"main","uri":"https://example.invalid/a.png"}]}}"""
        val remoteCharx = makeCharx(listOf("card.json" to remoteJson.toByteArray()))
        val remoteParsed = CharacterCardCodec.parseBytes(remoteCharx)
        assertEquals("远端", remoteParsed.name)
        assertNull(remoteParsed.avatarPngBytes)

        // When a local fallback icon exists alongside a remote URI, safely ignore remote and use the local icon.
        val remoteWithFallback = makeCharx(listOf("card.json" to remoteJson.toByteArray(), "assets/icon/fallback.png" to fakeAvatar))
        val fallbackParsed = CharacterCardCodec.parseBytes(remoteWithFallback)
        assertEquals("远端", fallbackParsed.name)
        assertArrayEquals(fakeAvatar, fallbackParsed.avatarPngBytes)

        // Skipped-entry total uncompressed bomb (> 48 MiB) rejected even though unused.
        val hugeEntries = (1..7).map { "noise/$it.bin" to ByteArray(8 * 1024 * 1024) { 1 } } + ("card.json" to cardJson.toByteArray())
        val bombCharx = makeCharx(hugeEntries)
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(bombCharx) }
    }

    @Test fun webpReadsExifUtf8CommaDecimalBytesAndXmp() {
        val json = """{"spec":"chara_card_v2","data":{"name":"桂花糕","description":"软糯"}}"""
        val utf8Payload = "UTF-8\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + json.toByteArray(Charsets.UTF_8)
        assertEquals("桂花糕", CharacterCardCodec.parseBytes(makeWebp(listOf("EXIF" to makeExifWithUserComment(utf8Payload)))).name)

        // Legacy SillyTavern comma-separated decimal UTF-8 byte list.
        val decimal = json.toByteArray(Charsets.UTF_8).joinToString(",") { (it.toInt() and 0xFF).toString() }
        val asciiDec = "ASCII\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + decimal.toByteArray(Charsets.ISO_8859_1)
        assertEquals("桂花糕", CharacterCardCodec.parseBytes(makeWebp(listOf("EXIF" to makeExifWithUserComment(asciiDec, bigEndian = true)))).name)

        // XMP attribute containing base64 chara payload.
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        val xmp = """<x:xmpmeta><rdf:Description st:chara="$b64"/></x:xmpmeta>""".toByteArray(Charsets.UTF_8)
        assertEquals("桂花糕", CharacterCardCodec.parseBytes(makeWebp(listOf("XMP " to xmp))).name)
    }

    @Test fun supportsV1AliasesDirtyWorldBookDialectsAlternateGreetingsAndNodeBudget() {
        val v1Alias = """{"char_name":"阿茶","char_persona":"茶馆老板","world_scenario":"雨夜茶馆","char_greeting":"欢迎光临","example_dialogue":"客：喝茶\n茶：请坐。","alternate_greetings":["备选问候二","  ","备选问候三"]}"""
        val p1 = CharacterCardCodec.parseJson(v1Alias)
        assertEquals("v1", p1.specVersion)
        assertEquals("阿茶", p1.name)
        assertEquals("茶馆老板", p1.characterDefinition)
        assertEquals("雨夜茶馆", p1.initialRelationship)
        assertEquals("欢迎光临", p1.opening)
        assertEquals("客：喝茶\n茶：请坐。", p1.cardMesExample)
        assertEquals(listOf("备选问候二", "备选问候三"), p1.alternateGreetings)

        val v2Dialect = """
            {
              "spec": "chara_card_v2",
              "data": {
                "name": "晚星",
                "description": "喜欢看书",
                "character_book": {
                  "name": "书屋设定",
                  "entries": {
                    "2": {"name": "常驻条目", "key": "茶，雨夜", "entry": "{{char}}和{{user}}在书屋", "alwaysActive": 1, "disable": false, "insertion_order": "5.0"},
                    "10": {"comment": "禁用条目", "keys": ["旧灯"], "keysecondary": "窗台,风铃", "selective": "true", "content": "禁用内容", "disable": true, "order": ""}
                  }
                }
              }
            }
        """.trimIndent()
        val parsed = CharacterCardCodec.parseJson(v2Dialect)
        val book = requireNotNull(parsed.book)
        assertEquals(2, book.entries.size)
        assertTrue(book.entries[0].constant)
        assertTrue(book.entries[0].enabled)
        assertEquals(listOf("茶", "雨夜"), book.entries[0].keys)
        assertEquals(5, book.entries[0].order)
        assertFalse(book.entries[1].enabled)
        assertTrue(book.entries[1].selective)
        assertEquals(listOf("窗台", "风铃"), book.entries[1].secondaryKeys)

        // Flat JSON exceeding MAX_JSON_NODES rejected.
        assertThrows(IllegalArgumentException::class.java) {
            CharacterCardCodec.verifyJsonDepth("""{"a":1,"b":2,"c":3,"d":4}""", maxDepth = 32, maxNodes = 5)
        }
    }

    @Test fun whitelistV2PngExportPreservesTemplatesAndRoundTripsCleanly() {
        val draft = CharacterCardExportDraft(
            name = "晚星",
            characterDefinition = "{{char}}记得{{user}}喜欢桂花乌龙。",
            initialRelationship = "同住旧城的邻居",
            opening = "{{user}}，晚上好。",
            cardSystemPrompt = "保持克制温柔的语气。",
            tags = listOf("温柔", "旧城"),
            books = listOf(
                WorldBook(
                    id = "b1",
                    name = "旧城",
                    enabled = true,
                    entries = listOf(
                        WorldBookEntry("e1", "乌龙", keys = listOf("茶"), content = "{{char}}爱煮给{{user}}喝。", enabled = true),
                        WorldBookEntry("e2", "隐藏", keys = listOf("停用"), content = "不应导出", enabled = false),
                    ),
                ),
            ),
        )
        val png = CharacterCardCodec.exportV2Png(minimalPng(), draft, includeBooks = true)
        val roundTrip = CharacterCardCodec.parseBytes(png, isPngHint = true)
        assertEquals("晚星", roundTrip.name)
        assertEquals("{{char}}记得{{user}}喜欢桂花乌龙。", roundTrip.characterDefinition)
        assertEquals("{{user}}，晚上好。", roundTrip.opening)
        assertEquals("保持克制温柔的语气。", roundTrip.cardSystemPrompt)
        assertEquals(1, roundTrip.book?.entries?.size)
        assertEquals("{{char}}爱煮给{{user}}喝。", roundTrip.book?.entries?.single()?.content)
    }

    @Test fun liteBCardStyleKeepsCapabilitiesToolsAndMemoryRulesAndIsolatesProfile() {
        val friend = Friend("r", "晚星", "简介")
        val prompts = RolePrompts(
            characterDefinition = "守书人",
            cardStyleMode = "card",
            cardSystemPrompt = "原卡独有系统风格",
            cardPostHistory = "原卡风格补充",
            cardMesExample = "用户：嗨\n角色：轻声应道。",
        )
        val profile = CompanionPrompt.profile(friend, prompts, UserPersona(name = "阿星"))
        assertFalse("profile() must stay isolated from card style", profile.contains("原卡独有系统风格"))

        val ready = CompanionPrompt.build(
            friend, prompts, emptyList(), "晚上好",
            persona = UserPersona(name = "阿星"),
        ) as PromptBuild.Ready
        val head = ready.request.messages.first()
        assertTrue(head.content.contains("原卡独有系统风格"))
        assertTrue(head.content.contains("原卡风格补充"))
        assertTrue(head.content.contains("原卡对话示例"))
        assertTrue(head.content.contains(CompanionPrompt.FOREGROUND_GUIDELINE))
        assertTrue(head.toolInstructions.isNotEmpty())
        assertTrue(ready.request.messages.any { it.tailSlot })
    }

    @Test fun exportAndStoreSupport1000EntriesAndRejectOver1000Or2MiBWhilePreviewLoadsSoftly() {
        fun makeBook(id: String, count: Int, bodyLen: Int = 20) = WorldBook(
            id = id,
            name = "书-$id",
            enabled = true,
            entries = (1..count).map { i ->
                WorldBookEntry("$id-e$i", "条$i", keys = listOf("k$i"), content = "内".repeat(bodyLen), enabled = true)
            },
        )
        // 300 entries import -> export JSON/PNG -> re-import round-trip.
        val draft300 = CharacterCardExportDraft("晚星", "设定", books = listOf(makeBook("b300", 300)))
        val json300 = CharacterCardCodec.exportV2Json(draft300, includeBooks = true)
        assertEquals(300, CharacterCardCodec.parseJson(json300).book?.entries?.size)
        val png300 = CharacterCardCodec.exportV2Png(minimalPng(), draft300, includeBooks = true)
        assertEquals(300, CharacterCardCodec.parseBytes(png300, isPngHint = true).book?.entries?.size)

        // 1000 entries import -> export JSON/PNG -> re-import round-trip.
        val draft1000 = CharacterCardExportDraft("晚星", "设定", books = listOf(makeBook("b1000", 1000)))
        val json1000 = CharacterCardCodec.exportV2Json(draft1000, includeBooks = true)
        assertEquals(1000, CharacterCardCodec.parseJson(json1000).book?.entries?.size)
        val png1000 = CharacterCardCodec.exportV2Png(minimalPng(), draft1000, includeBooks = true)
        assertEquals(1000, CharacterCardCodec.parseBytes(png1000, isPngHint = true).book?.entries?.size)

        // Two books of 510 enabled entries each = 1020 > 1000 rejected on export.
        val draftOverCount = CharacterCardExportDraft(
            name = "晚星",
            characterDefinition = "设定",
            books = listOf(makeBook("b1", 510), makeBook("b2", 510)),
        )
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.exportV2Json(draftOverCount, includeBooks = true) }
        assertFalse(CharacterCardCodec.exportV2Json(draftOverCount, includeBooks = false).contains("character_book"))

        // Under 1000 entries but > 2 MiB UTF-8 rejected on export.
        val draftOverBytes = CharacterCardExportDraft(
            name = "晚星",
            characterDefinition = "设定",
            books = listOf(makeBook("big1", 150, bodyLen = 5000)),
        )
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.exportV2Json(draftOverBytes, includeBooks = true) }

        // Preview parsing softly loads 1500 entries (<= 2000) without throwing, while WorldBookStore.encodeBook rejects.
        val entriesJson = (1..1500).joinToString(",") { i ->
            """{"name":"e$i","keys":["k$i"],"content":"c$i","enabled":true}"""
        }
        val cardJson = """{"spec":"chara_card_v2","data":{"name":"超限预览","description":"d","character_book":{"name":"b","entries":[$entriesJson]}}}"""
        val preview = CharacterCardCodec.parseJson(cardJson)
        assertEquals(1500, preview.book?.entries?.size)
        assertThrows(IllegalArgumentException::class.java) { WorldBookStore.encodeBook(preview.book!!) }

        // Over MAX_PREVIEW_BOOK_ENTRIES (2001) throws during preview.
        val tooManyEntries = (1..2001).joinToString(",") { i ->
            """{"name":"e$i","keys":["k$i"],"content":"c$i","enabled":true}"""
        }
        val tooManyCard = """{"spec":"chara_card_v2","data":{"name":"超预览","description":"d","character_book":{"name":"b","entries":[$tooManyEntries]}}}"""
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseJson(tooManyCard) }
    }

    @Test fun exportMergedBooksWithDuplicateEntryIdsRoundTrips600DistinctEntries() {
        fun sharedIdBook(bookId: String, prefix: String) = WorldBook(
            id = bookId,
            name = "共享词条ID-$bookId",
            enabled = true,
            entries = (1..300).map { i ->
                WorldBookEntry("dup-e$i", "$prefix-$i", keys = listOf("$prefix$i"), content = "$prefix 正文 $i", enabled = true)
            },
        )
        val draft = CharacterCardExportDraft(
            name = "晚星",
            characterDefinition = "设定",
            books = listOf(sharedIdBook("book-a", "甲"), sharedIdBook("book-b", "乙")),
        )
        val json = CharacterCardCodec.exportV2Json(draft, includeBooks = true)
        val fromJson = CharacterCardCodec.parseBytes(json.toByteArray(Charsets.UTF_8), isPngHint = false)
        val jsonEntries = fromJson.book!!.entries
        assertEquals(600, jsonEntries.size)
        assertEquals(600, jsonEntries.map { it.id }.toSet().size)
        assertEquals("甲 正文 1", jsonEntries[0].content)
        assertEquals("乙 正文 300", jsonEntries[599].content)

        val png = CharacterCardCodec.exportV2Png(minimalPng(), draft, includeBooks = true)
        val fromPng = CharacterCardCodec.parseBytes(png, isPngHint = true)
        val pngEntries = fromPng.book!!.entries
        assertEquals(600, pngEntries.size)
        assertEquals(600, pngEntries.map { it.id }.toSet().size)
        assertEquals(jsonEntries.map { it.content }, pngEntries.map { it.content })
    }
}
