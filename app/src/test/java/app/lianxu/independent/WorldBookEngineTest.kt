package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class WorldBookEngineTest {
    private val persona = UserPersona(name = "阿星")
    private val friend = Friend("r1", "晚星", "温柔的角色")

    @Test fun matchesConstantPrimarySelectiveCaseInsensitiveAndDisabled() {
        val constant = WorldBookEntry("e1", "常驻", constant = true, content = "世界是蒸汽时代。")
        val disabled = WorldBookEntry("e2", "禁用", keys = listOf("书店"), enabled = false, content = "不应触发")
        val emptyKeys = WorldBookEntry("e3", "空键", keys = emptyList(), content = "不应触发")
        val primary = WorldBookEntry("e4", "主词", keys = listOf("Archive"), content = "档案馆位于北街。")
        val selective = WorldBookEntry(
            "e5", "组合",
            keys = listOf("咖啡"),
            secondaryKeys = listOf("雨天", "拿铁"),
            selective = true,
            content = "下雨天咖啡馆会放黑胶。",
        )
        val book = WorldBook("b1", "测试书", enabled = true, entries = listOf(constant, disabled, emptyKeys, primary, selective))

        val recent = listOf(Message(1L, "r1", "昨天去了 archive", true, 1000L))
        val missSecondary = WorldBookEngine.select(listOf(book), "我想喝咖啡", recent, friend.name, persona)
        assertEquals(listOf("e1", "e4"), missSecondary.entries.map { it.id })

        val hitSecondary = WorldBookEngine.select(listOf(book), "雨天想喝咖啡", recent, friend.name, persona)
        assertEquals(listOf("e1", "e4", "e5"), hitSecondary.entries.map { it.id })

        val offBook = book.copy(enabled = false)
        assertTrue(WorldBookEngine.select(listOf(offBook), "雨天想喝咖啡", recent, friend.name, persona).entries.isEmpty())
    }

    @Test fun identicalContentWithDifferentKeysIsNotDeduplicatedAndExpandsOnlyInPrompt() {
        val shared = "{{char}}陪{{user}}住在旧城。"
        val e1 = WorldBookEntry("e1", "旧城A", keys = listOf("旧城"), content = shared, order = 1)
        val e2 = WorldBookEntry("e2", "旧城B", keys = listOf("钟楼"), content = shared, order = 2)
        val book = WorldBook("b1", "设定", entries = listOf(e1, e2))

        val picked = WorldBookEngine.select(listOf(book), "旧城的钟楼", emptyList(), "晚星", persona)
        assertEquals(listOf("e1", "e2"), picked.entries.map { it.id })
        assertTrue(picked.text.contains("晚星陪阿星住在旧城。"))
        assertEquals(2, Regex("晚星陪阿星住在旧城。").findAll(picked.text).count())
        // Stored template must remain untouched.
        assertEquals("{{char}}陪{{user}}住在旧城。", e1.content)
        assertEquals("{{char}}陪{{user}}住在旧城。", e2.content)
    }

    @Test fun enforces2000TokenCapAndNeverBlocksTight4kChatAndIsolatesFromProfile() {
        val bigEntries = (1..12).map { i ->
            WorldBookEntry("e$i", "设定$i", constant = true, content = "世界观历史档案记录内容".repeat(25), order = i)
        }
        val book = WorldBook("b1", "大书", entries = bigEntries)
        val picked = WorldBookEngine.select(listOf(book), "你好", emptyList(), "晚星", persona)
        assertTrue("picked tokens must stay <= 2000, got ${picked.tokens}", picked.tokens <= WorldBookEngine.MAX_WORLD_BOOK_TOKENS)
        assertTrue(picked.entries.size < bigEntries.size)

        val base = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(characterDefinition = "简短角色"),
            recent = listOf(Message(1L, "r1", "嗨", true, 1000L)),
            input = "今天好吗",
            now = Instant.ofEpochMilli(2000L),
            zone = ZoneId.of("UTC"),
            capacity = 4096,
            outputLimit = 512,
        ) as PromptBuild.Ready
        val profile = CompanionPrompt.profile(friend, RolePrompts(characterDefinition = "简短角色"), persona)
        assertFalse(profile.contains(WorldBookEngine.HEADER))

        val withBook = WorldBookEngine.fitIntoRequest(
            base.request, listOf(book), "今天好吗", emptyList(), "晚星", persona,
            capacity = 4096, outputLimit = 512,
        )
        assertTrue(withBook.messages.sumOf { ConservativeTokens.tokens(it.content) } <= 4096 - 512)
        assertFalse(WorldBookEngine.strip(withBook).messages.any { it.worldBook })

        // Tight budget that already fills inputLimit leaves request intact (never throws or blocks).
        val hugeInput = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(characterDefinition = "甲".repeat(1200)),
            recent = emptyList(),
            input = "乙".repeat(900),
            now = Instant.ofEpochMilli(2000L),
            zone = ZoneId.of("UTC"),
            capacity = 4096,
            outputLimit = 512,
        )
        if (hugeInput is PromptBuild.Ready) {
            val tight = WorldBookEngine.fitIntoRequest(
                hugeInput.request, listOf(book), "乙", emptyList(), "晚星", persona,
                capacity = 4096, outputLimit = 512,
            )
            assertEquals(hugeInput.request.messages.size, tight.messages.size)
        }
    }

    @Test fun forSendKeepsWorldBookStandaloneAndParsedResearchStampPreservesBrowserAndWorldBook() {
        val base = CompanionPrompt.build(
            friend = friend,
            prompts = RolePrompts(characterDefinition = "角色设定"),
            recent = emptyList(),
            input = "你好",
            now = Instant.ofEpochMilli(2000L),
            zone = ZoneId.of("UTC"),
            capacity = 8192,
            outputLimit = 512,
        ) as PromptBuild.Ready
        val withDynamicAndBook = base.request.copy(
            messages = listOf(
                base.request.messages.first(),
                WireMessage("system", "动态一"),
                WireMessage("system", "动态二"),
                WireMessage("system", "${WorldBookEngine.HEADER}\n书内容", worldBook = true),
                WireMessage("system", "动态三"),
            ) + base.request.messages.drop(1),
        )
        val sent = CompanionPrompt.forSend(withDynamicAndBook, emptyList())
        val wbMessages = sent.messages.filter { it.worldBook }
        assertEquals(1, wbMessages.size)
        assertTrue(wbMessages.single().content.contains("书内容"))
        assertTrue(sent.messages.any { !it.worldBook && it.content.contains("动态一") && it.content.contains("动态二") })
        val stripped = WorldBookEngine.strip(sent)
        assertTrue(stripped.messages.none { it.worldBook })
        assertTrue(stripped.messages.any { it.content.contains("动态三") })

        // P0-6: ParsedResearchStamp preserves base, browserPermit, worldBook and rendering independently.
        val initial = ParsedResearchStamp(
            base = "chat:m1#rev2",
            browserPermit = "bRev:proc1:7",
            worldBook = "wb-hash-abc",
            rendering = false,
        )
        val formatted = initial.format()
        assertEquals("chat:m1#rev2|browser=bRev:proc1:7|wb=wb-hash-abc", formatted)
        val rendering = initial.withRendering().format()
        assertEquals("chat:m1#rev2|browser=bRev:proc1:7|wb=wb-hash-abc|rendering", rendering)
        val parsed = ParsedResearchStamp.parse(rendering)
        assertEquals("chat:m1#rev2", parsed.base)
        assertEquals("bRev:proc1:7", parsed.browserPermit)
        assertEquals("wb-hash-abc", parsed.worldBook)
        assertTrue(parsed.rendering)
        val noBrowser = ParsedResearchStamp.parse("chat:m1#rev2|wb=onlywb|rendering")
        assertEquals("chat:m1#rev2", noBrowser.base)
        assertEquals("", noBrowser.browserPermit)
        assertEquals("onlywb", noBrowser.worldBook)
        assertTrue(noBrowser.rendering)
    }
}
