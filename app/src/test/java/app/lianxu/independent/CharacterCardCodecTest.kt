package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

class CharacterCardCodecTest {
    private fun minimalPng(extraChunks: List<Pair<String, ByteArray>> = emptyList()): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            out.write(ByteBuffer.allocate(4).putInt(data.size).array())
            out.write(typeBytes)
            out.write(data)
            val crc = CRC32().apply { update(typeBytes); update(data) }.value.toInt()
            out.write(ByteBuffer.allocate(4).putInt(crc).array())
        }
        val ihdr = ByteBuffer.allocate(13).putInt(1).putInt(1).put(8).put(6).put(0).put(0).put(0).array()
        chunk("IHDR", ihdr)
        extraChunks.forEach { (t, d) -> chunk(t, d) }
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun textChunk(keyword: String, json: String): Pair<String, ByteArray> {
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        return "tEXt" to ("$keyword\u0000$b64").toByteArray(Charsets.ISO_8859_1)
    }

    @Test fun pngPrefersCcv3OverCharaAndRejectsBadCrcAndZipBomb() {
        val v2 = """{"spec":"chara_card_v2","data":{"name":"旧名","description":"v2"}}"""
        val v3 = """{"spec":"chara_card_v3","data":{"name":"新名","description":"v3"}}"""
        val png = minimalPng(listOf(textChunk("chara", v2), textChunk("ccv3", v3)))
        val parsed = CharacterCardCodec.parseBytes(png, isPngHint = true)
        assertEquals("新名", parsed.name)
        assertEquals("v3", parsed.specVersion)

        // Corrupt a single byte in the CRC of the first tEXt chunk.
        val corrupted = png.copyOf()
        corrupted[corrupted.size - 13] = (corrupted[corrupted.size - 13].toInt() xor 0xFF).toByte()
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(corrupted, isPngHint = true) }

        // Zip bomb in zTXt chunk inflating past 6 MiB limit.
        val big = ByteArray(7 * 1024 * 1024) { 'A'.code.toByte() }
        val def = Deflater()
        def.setInput(big); def.finish()
        val compOut = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!def.finished()) { val n = def.deflate(buf); compOut.write(buf, 0, n) }
        def.end()
        val ztxt = ("chara\u0000\u0000".toByteArray(Charsets.ISO_8859_1)) + compOut.toByteArray()
        val bombPng = minimalPng(listOf("zTXt" to ztxt))
        assertThrows(IllegalArgumentException::class.java) { CharacterCardCodec.parseBytes(bombPng, isPngHint = true) }
    }

    @Test fun supportsV1V2V3AndArrayOrObjectCharacterBooksWithoutDedup() {
        val v1 = """{"name":"阿茶","description":"茶馆老板","first_mes":"欢迎光临"}"""
        assertEquals("v1", CharacterCardCodec.parseJson(v1).specVersion)

        val v2ObjectBook = """
            {
              "spec": "chara_card_v2",
              "data": {
                "name": "晚星",
                "description": "喜欢看书",
                "character_book": {
                  "name": "书屋设定",
                  "entries": {
                    "2": {"name": "常驻条目", "content": "{{char}}和{{user}}在书屋", "constant": true, "enabled": true, "insertion_order": 5},
                    "10": {"comment": "禁用条目", "keys": ["雨夜"], "secondary_keys": ["灯"], "selective": true, "content": "{{char}}和{{user}}在书屋", "enabled": false, "order": 9}
                  }
                }
              }
            }
        """.trimIndent()
        val parsed = CharacterCardCodec.parseJson(v2ObjectBook)
        val book = requireNotNull(parsed.book)
        assertEquals(2, book.entries.size)
        assertTrue(book.entries[0].constant)
        assertTrue(book.entries[0].enabled)
        assertFalse(book.entries[1].enabled)
        assertTrue(book.entries[1].selective)
        assertEquals(listOf("灯"), book.entries[1].secondaryKeys)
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
        assertTrue(head.content.contains("[记忆使用]"))
        assertNotNull(head.capabilityRange)
        assertTrue(head.toolInstructions.isNotEmpty())
    }

    @Test fun exportRejectsMergedBooksOver200EntriesOr256KiBAndImportRejectsOver200WithoutTruncation() {
        fun makeBook(id: String, count: Int, bodyLen: Int = 20) = WorldBook(
            id = id,
            name = "书-$id",
            enabled = true,
            entries = (1..count).map { i ->
                WorldBookEntry("$id-e$i", "条$i", keys = listOf("k$i"), content = "内".repeat(bodyLen), enabled = true)
            },
        )
        // Two books of 110 enabled entries each = 220 > 200.
        val draftOverCount = CharacterCardExportDraft(
            name = "晚星",
            characterDefinition = "设定",
            books = listOf(makeBook("b1", 110), makeBook("b2", 110)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            CharacterCardCodec.exportV2Json(draftOverCount, includeBooks = true)
        }
        // Unchecked books bypasses merge check cleanly.
        val withoutBooks = CharacterCardCodec.exportV2Json(draftOverCount, includeBooks = false)
        assertFalse(withoutBooks.contains("character_book"))

        // Under 200 entries but > 256 KiB UTF-8 rejected on export.
        val draftOverBytes = CharacterCardExportDraft(
            name = "晚星",
            characterDefinition = "设定",
            books = listOf(makeBook("big1", 12, bodyLen = 10_000)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            CharacterCardCodec.exportV2Json(draftOverBytes, includeBooks = true)
        }

        // Importing a card JSON with 201 character_book entries must reject instead of silently dropping entry 201.
        val entriesJson = (1..201).joinToString(",") { i ->
            """{"name":"e$i","keys":["k$i"],"content":"c$i","enabled":true}"""
        }
        val cardJson = """{"spec":"chara_card_v2","data":{"name":"超限","description":"d","character_book":{"name":"b","entries":[$entriesJson]}}}"""
        assertThrows(IllegalArgumentException::class.java) {
            CharacterCardCodec.parseJson(cardJson)
        }
    }
}
