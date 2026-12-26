package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class StickerBracketFallbackTest {
    private val info = StickerInfo("image/png", 8, 8, 1)
    private val peek = StickerEntry("id-peek", "a".repeat(64), info, "偷瞄", "manual", 1)
    private val peek2 = StickerEntry("id-peek-2", "b".repeat(64), info, "偷瞄_1", "manual", 1)
    private val giggle = StickerEntry("id-giggle", "c".repeat(64), info, "嘿嘿嘿", "manual", 1)
    private val mua = StickerEntry("id-mua", "d".repeat(64), info, "mua", "manual", 1)
    private val offer = requireNotNull(StickerCandidates.select(listOf(peek, peek2, giggle, mua)))
    private val stickerPart = ReplyPart("", false, true)

    @Test fun convertsMiddleExactBracketAndPreservesOrder() {
        val parsed = requireNotNull(StickerBracketFallback.parse("是在说我吗\n\n[偷瞄]\n\n好啦，下班没呀", offer))
        assertEquals(peek, parsed.entry)
        assertEquals(0, parsed.strippedExtras)
        assertEquals(
            listOf(ReplyPart("是在说我吗", false), stickerPart, ReplyPart("好啦，下班没呀", false)),
            parsed.parts
        )
        assertEquals(
            parsed.parts,
            OrderedChatReply.decode(OrderedChatReply.body(parsed.parts), OrderedChatReply.encode(parsed.parts))
        )
    }

    @Test fun supportsFullwidthCaseInsensitiveSingleNewlineAndStickerOnly() {
        assertNull(StickerBracketFallback.parse("第一句\n［ M U A ］", offer))
        val fullwidth = requireNotNull(StickerBracketFallback.parse("第一句\n［MUA］\n第二句", offer))
        assertEquals(mua, fullwidth.entry)
        assertEquals(
            listOf(ReplyPart("第一句", false), stickerPart, ReplyPart("第二句", false)),
            fullwidth.parts
        )

        val only = requireNotNull(StickerBracketFallback.parse("  [ 偷瞄 ]  ", offer))
        assertEquals(peek, only.entry)
        assertEquals(listOf(stickerPart), only.parts)
        assertEquals("", OrderedChatReply.body(only.parts))
    }

    @Test fun keepsOnlyFirstMatchedStickerAndDropsExtraMatchedBrackets() {
        val parsed = requireNotNull(
            StickerBracketFallback.parse("第一句\n\n[嘿嘿嘿]\n\n第二句\n\n[偷瞄]", offer)
        )
        assertEquals(giggle, parsed.entry)
        assertEquals(1, parsed.strippedExtras)
        assertEquals(
            listOf(ReplyPart("第一句", false), stickerPart, ReplyPart("第二句", false)),
            parsed.parts
        )
    }

    @Test fun leavesUnknownInlineParenthesesAndCodeFencesUntouched() {
        val samples = listOf(
            "你好\n\n[不存在的表情]\n\n晚安",
            "第一条\n\n[1]\n\n[表情:S1]",
            "好啦[偷瞄]",
            "我在看[偷瞄]这个表情",
            "(偷瞄)\n\n（偷瞄）",
            "示例\n```\n[偷瞄]\n```\n\n结束",
            "示例\n```text\n[嘿嘿嘿]\n```",
            "示例\n~~~\n[偷瞄]\n~~~\n\n结束",
            "示例\n  ~~~~md\n```\n[偷瞄]\n~~~~\n\n结束",
            "示例\n````\n```\n[偷瞄]\n````"
        )
        for (sample in samples) {
            assertNull(sample, StickerBracketFallback.parse(sample, offer))
            assertEquals(sample, StickerBracketFallback.streamingPrefix(sample, offer))
            val (bubbles, stripped) = StickerBracketFallback.stripBubbles(sample, offer)
            assertEquals(0, stripped)
            assertEquals(ChatBubbleSegments.split(sample), bubbles)
        }
    }

    @Test fun inlineBackticksDoNotSuppressFollowingBracketAndStrippingDoesNotSplitParagraphs() {
        val afterInline = "这句里有 ```行内代码``` 不算围栏\n\n[偷瞄]\n\n后句"
        val parsed = requireNotNull(StickerBracketFallback.parse(afterInline, offer))
        assertEquals(peek, parsed.entry)
        assertEquals(
            listOf(ReplyPart("这句里有 ```行内代码``` 不算围栏", false), stickerPart, ReplyPart("后句", false)),
            parsed.parts
        )

        val singleLineCode = "```inline```\n\n[偷瞄]"
        val parsedAfterInline = requireNotNull(StickerBracketFallback.parse(singleLineCode, offer))
        assertEquals(peek, parsedAfterInline.entry)

        val (strippedInline, count) = StickerBracketFallback.stripBubbles("第一行\n[嘿嘿嘿]\n第二行", offer)
        assertEquals(1, count)
        assertEquals(listOf("第一行\n第二行"), strippedInline)

        val parsedExtra = requireNotNull(
            StickerBracketFallback.parse("开场\n\n[偷瞄]\n\n第一行\n[嘿嘿嘿]\n第二行", offer)
        )
        assertEquals(1, parsedExtra.strippedExtras)
        assertEquals(
            listOf(ReplyPart("开场", false), stickerPart, ReplyPart("第一行\n第二行", false)),
            parsedExtra.parts
        )
    }

    @Test fun longStickerLabelMatchesWinnerDisplayAndFullLabelButRejectsWrongTailAndLoser() {
        val prefix64 = "长".repeat(64)
        val longEntry = StickerEntry("id-long", "e".repeat(64), info, prefix64 + "尾巴", "manual", 1)
        val loserDup = StickerEntry("id-64", "f".repeat(64), info, prefix64 + "落选", "manual", 1)
        val longOffer = requireNotNull(StickerCandidates.select(listOf(longEntry, loserDup)))
        assertEquals(longEntry, requireNotNull(StickerBracketFallback.parse("[$prefix64]", longOffer)).entry)
        assertEquals(longEntry, requireNotNull(StickerBracketFallback.parse("[${prefix64}尾巴]", longOffer)).entry)
        assertNull(StickerBracketFallback.parse("[${prefix64}落选]", longOffer))
        assertNull(StickerBracketFallback.parse("[${prefix64}错尾]", longOffer))
    }

    @Test fun stripsRedundantBracketsWhenToolAlreadySentASticker() {
        val prose = "盯着屏幕不敢眨眼的又是谁呀\n\n[嘿嘿嘿]\n\n好啦好啦\n\n[偷瞄]"
        val (bubbles, count) = StickerBracketFallback.stripBubbles(prose, offer)
        assertEquals(2, count)
        assertEquals(listOf("盯着屏幕不敢眨眼的又是谁呀", "好啦好啦"), bubbles)

        val ordered = listOf(
            ReplyPart("先说一句\n\n[偷瞄]", false),
            stickerPart,
            ReplyPart("[嘿嘿嘿]", false)
        )
        val (cleanedOrdered, orderedCount) = StickerBracketFallback.stripOrdered(ordered, offer)
        assertEquals(2, orderedCount)
        assertEquals(listOf(ReplyPart("先说一句", false), stickerPart), cleanedOrdered)
    }

    @Test fun stripOrderedPreservesTildeFenceAcrossSplitTextPartsAndStillStripsOutside() {
        val raw = """{"segments":[{"type":"text","text":"~~~text\n\n[偷瞄]\n\n~~~\n\n[嘿嘿嘿]"},{"type":"sticker","label":"偷瞄"}]}"""
        val selection = requireNotNull(SendSticker.parse(raw, offer) { StickerSnapshot(it.hash, it.label, it.origin) })
        val (cleaned, stripped) = StickerBracketFallback.stripOrdered(selection.parts, offer)
        assertEquals(1, stripped)
        assertEquals(
            listOf(ReplyPart("~~~text", false), ReplyPart("[偷瞄]", false), ReplyPart("~~~", false), stickerPart),
            cleaned
        )
        assertEquals("~~~text\n\n[偷瞄]\n\n~~~", OrderedChatReply.body(cleaned))
    }

    @Test fun streamingPrefixHoldsRightBeforeFirstMatchedBracketOutsideCodeFence() {
        assertEquals(
            "第一句\n\n",
            StickerBracketFallback.streamingPrefix("第一句\n\n[偷瞄]\n\n第二句", offer)
        )
        assertEquals(
            "第一句\n",
            StickerBracketFallback.streamingPrefix("第一句\n[偷瞄]\n第二句\n\n", offer)
        )
        assertEquals(
            "",
            StickerBracketFallback.streamingPrefix("[偷瞄]\n\n第二句", offer)
        )
        assertEquals(
            "第一句\n\n[偷",
            StickerBracketFallback.streamingPrefix("第一句\n\n[偷", offer)
        )
        val afterFence = "```\n[偷瞄]\n```\n\n[嘿嘿嘿]\n\n尾句"
        assertEquals(
            "```\n[偷瞄]\n```\n\n",
            StickerBracketFallback.streamingPrefix(afterFence, offer)
        )
    }

    @Test fun legacyTemplateCleaningStripsOnlyExactSpeakerLinesOutsideCodeFences() {
        val clean = "普通正文，提到了历史记录两个字。"
        val same = StickerBracketFallback.stripLegacyHistoryStickerLines(clean, "姜晚星")
        assertSame(clean, same.first)
        assertEquals(0, same.second)

        val generic = "[历史记录] 其他备注\n\n[历史记录] 别人上条回复附发了表情包（标签：偷瞄）\n\n[摸摸头]"
        assertEquals(0, StickerBracketFallback.stripLegacyHistoryStickerLines(generic, "姜晚星").second)
        assertEquals(generic, StickerBracketFallback.stripLegacyHistoryStickerLines(generic, "姜晚星").first)

        val fenced = "```\n[历史记录] 姜晚星上条回复附发了表情包（标签：偷瞄）\n```\n\n保留"
        assertEquals(0, StickerBracketFallback.stripLegacyHistoryStickerLines(fenced, "姜晚星").second)
        assertEquals(fenced, StickerBracketFallback.streamingPrefix(fenced, null, "姜晚星"))

        val mixed = "第一句\n\n[历史记录] 姜晚星上条回复附发了表情包（标签：偷瞄）\n\n第二句\n\n[历史记录] 姜晚星此时发送了表情包(标签:已删)"
        val (stripped, count) = StickerBracketFallback.stripLegacyHistoryStickerLines(mixed, "姜晚星")
        assertEquals(2, count)
        assertEquals("第一句\n\n第二句", stripped)

        val blankSpeaker = "[历史记录] 上条回复附发了表情包（标签：偷瞄）\n\n还在"
        val (blankCleaned, blankCount) = StickerBracketFallback.stripLegacyHistoryStickerLines(blankSpeaker, "")
        assertEquals(1, blankCount)
        assertEquals("还在", blankCleaned)

        // Streaming holds legacy lines and prefixes even when offer == null.
        assertEquals(
            "第一句\n\n",
            StickerBracketFallback.streamingPrefix("第一句\n\n[历史记录] 姜晚星上条回复附发了表情包（标签：偷", null, "姜晚星")
        )
        assertEquals(
            "",
            StickerBracketFallback.streamingPrefix("[历史记录] 姜晚星此时发送了表情包", null, "姜晚星")
        )
        assertEquals(
            "第一句\n\n[历史记录] 其他内容",
            StickerBracketFallback.streamingPrefix("第一句\n\n[历史记录] 其他内容", null, "姜晚星")
        )
    }

    @Test fun legacyTemplateParseConvertsMatchDropsInvalidAndPreservesUnknownBracket() {
        val hit = requireNotNull(
            StickerBracketFallback.parse("先说\n\n[历史记录] 姜晚星上条回复附发了表情包（标签：偷瞄）\n\n[历史记录] 姜晚星此时发送了表情包（标签：已删）\n\n后说", offer, "姜晚星")
        )
        assertEquals(peek, hit.entry)
        assertEquals(1, hit.strippedExtras)
        assertEquals(listOf(ReplyPart("先说", false), stickerPart, ReplyPart("后说", false)), hit.parts)

        // Unresolvable legacy template returns null from parse; stripBubbles/stripOrdered drop it even without offer.
        val unresolvable = "先说\n\n[历史记录] 姜晚星此时发送了表情包（标签：已删）\n\n[摸摸头]"
        assertNull(StickerBracketFallback.parse(unresolvable, offer, "姜晚星"))
        val (bubbles, strippedCount) = StickerBracketFallback.stripBubbles(unresolvable, null, "姜晚星")
        assertEquals(1, strippedCount)
        assertEquals(listOf("先说", "[摸摸头]"), bubbles)

        val ordered = listOf(
            ReplyPart("第一句\n\n[历史记录] 姜晚星上条回复附发了表情包（标签：偷瞄）", false),
            ReplyPart("语音一句", true),
        )
        val (cleanedOrdered, orderedCount) = StickerBracketFallback.stripOrdered(ordered, null, "姜晚星")
        assertEquals(1, orderedCount)
        assertEquals(listOf(ReplyPart("第一句", false), ReplyPart("语音一句", true)), cleanedOrdered)
    }

    @Test fun legacyTemplateSupportsParenthesizedLabelsAndFiltersPureLegacyVoiceParts() {
        val hug = StickerEntry("id-hug", "1".repeat(64), info, "抱抱（安慰）", "manual", 1)
        val warm = StickerEntry("id-warm", "2".repeat(64), info, "hug(warm)", "manual", 1)
        val parenOffer = requireNotNull(StickerCandidates.select(listOf(hug, warm)))

        val cnLegacy = "[历史记录] 姜晚星上条回复附发了表情包（标签：抱抱（安慰））"
        val enLegacy = "[历史记录] 姜晚星此时发送了表情包(标签:hug(warm))"
        val withTail = "$cnLegacy 后面还有普通正文"

        val (cleaned, count) = StickerBracketFallback.stripLegacyHistoryStickerLines(
            "第一句\n\n$cnLegacy\n\n$enLegacy\n\n$withTail",
            "姜晚星",
        )
        assertEquals(2, count)
        assertEquals("第一句\n\n$withTail", cleaned)

        val parsedCn = requireNotNull(StickerBracketFallback.parse("先抱抱\n\n$cnLegacy\n\n在呢", parenOffer, "姜晚星"))
        assertEquals(hug, parsedCn.entry)
        assertEquals(listOf(ReplyPart("先抱抱", false), stickerPart, ReplyPart("在呢", false)), parsedCn.parts)

        val parsedEn = requireNotNull(StickerBracketFallback.parse(enLegacy, parenOffer, "姜晚星"))
        assertEquals(warm, parsedEn.entry)
        assertEquals(listOf(stickerPart), parsedEn.parts)

        val missingOffer = requireNotNull(StickerCandidates.select(listOf(peek)))
        assertNull(StickerBracketFallback.parse(cnLegacy, missingOffer, "姜晚星"))
        assertEquals(
            "" to 1,
            StickerBracketFallback.stripLegacyHistoryStickerLines(cnLegacy, "姜晚星"),
        )
        assertEquals(
            "第一句\n\n",
            StickerBracketFallback.streamingPrefix("第一句\n\n$cnLegacy\n\n尾巴", null, "姜晚星"),
        )
        assertEquals(
            "第一句\n\n",
            StickerBracketFallback.streamingPrefix("第一句\n\n$enLegacy\n\n尾巴", null, "姜晚星"),
        )

        // Pure legacy voice part is dropped completely.
        val (onlyVoiceCleaned, onlyVoiceDropped) = StickerBracketFallback.stripOrdered(
            listOf(ReplyPart(cnLegacy, voice = true)),
            null,
            "姜晚星",
        )
        assertEquals(1, onlyVoiceDropped)
        assertTrue(onlyVoiceCleaned.isEmpty())

        // Mixed parts drop only the pure legacy voice part and preserve metadata of every other part.
        val keptVoice = ReplyPart("正常语音", voice = true, voiceTone = "轻柔", voiceGuidance = 2.5, audioOrigin = "tts")
        val keptText = ReplyPart("正常文字", voice = false)
        val (mixedCleaned, mixedDropped) = StickerBracketFallback.stripOrdered(
            listOf(keptText, ReplyPart(cnLegacy, voice = true), keptVoice, stickerPart),
            null,
            "姜晚星",
        )
        assertEquals(1, mixedDropped)
        assertEquals(listOf(keptText, keptVoice, stickerPart), mixedCleaned)
    }
}
