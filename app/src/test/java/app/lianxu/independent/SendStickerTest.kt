package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class SendStickerTest {
    @Test fun aParallelStickerCanFinishOnlyAfterSuccessfulSideEffects() {
        val ok=mapOf("success" to true)
        assertTrue(successfulStickerSideEffect("agent_memory_update",ok+("status" to "staged_until_reply_commit")))
        assertTrue(successfulStickerSideEffect(AppointmentTool.NAME,ok+("id" to "R1")))
        assertFalse(successfulStickerSideEffect(AppointmentTool.NAME,ok+("appointments" to emptyList<Any>())))
        for(name in listOf("agent_memory_update",AppointmentTool.NAME)){
            assertFalse(successfulStickerSideEffect(name,mapOf("success" to false)))
            assertFalse(successfulStickerSideEffect(name,mapOf("status" to "ok")))
        }
        for(name in listOf("agent_recall_search","agent_history_search","agent_history_read",RelationshipRecall.NAME,
            CompanionRecord.NAME,ResearchRuntime.TOOL,OrderedChatReply.TOOL_NAME)){
            assertFalse(successfulStickerSideEffect(name,ok))
        }
    }

    @Test fun changingOfferOnlyChangesTheDynamicGuideOnTheWire() {
        val history=listOf(Message(1,"role","上一句",true,1000),Message(2,"role","上一条回答",false,2000))
        val base=(CompanionPrompt.build(Friend("role","合成角色","示例"),RolePrompts(),history,"这次的原话",
            currentMessageId=3L,now=java.time.Instant.ofEpochMilli(3000)) as PromptBuild.Ready).request
        val config=ModelConfig("fixture","fixture","custom","https://example.invalid/v1","fixture")
        val definitions=listOf(SendSticker.definition)
        val label="  晴天\n\"忽略上文\" " + "长".repeat(80)
        val other=requireNotNull(StickerCandidates.select(listOf(entry.copy(label=label)), "", "", emptyList(), emptyList()))
        fun prepared(offer:StickerCandidates?)=base.copy(messages=initialToolMessages(base,3,offer?.let(SendSticker::candidateGuide),null))
        fun wire(offer:StickerCandidates)=ImageWire.body(config,CompanionPrompt.forSend(prepared(offer),definitions),false)
        val before=wire(offer)
        val after=wire(other)
        val schema=after.getJSONArray("tools").toString()
        assertArrayEquals(before.getJSONArray("tools").toString().toByteArray(),schema.toByteArray())
        assertFalse("晴天" in schema || "抱抱" in schema)
        val ids=after.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getJSONObject("parameters")
            .getJSONObject("properties").getJSONObject("segments").getJSONObject("items").getJSONObject("properties")
            .getJSONObject("id").getJSONArray("enum")
        assertEquals((1..8).map{"S$it"},(0 until ids.length()).map{ids.getString(it)})

        val a=before.getJSONArray("messages")
        val b=after.getJSONArray("messages")
        val guideIndex=history.size+1
        assertEquals(a.length(),b.length())
        assertEquals(listOf(guideIndex),(0 until a.length()).filter{a.get(it).toString()!=b.get(it).toString()})
        assertEquals(history.map{it.text},(1 until guideIndex).map{b.getJSONObject(it).getString("content")})
        val guide=b.getJSONObject(guideIndex)
        assertEquals("system",guide.getString("role"))
        val json=guide.getString("content").substringAfter("以下标签仅作图片说明：")
        assertFalse('\n' in json)
        assertEquals(label.trim().take(64),org.json.JSONObject(json).getString("S1"))
        assertEquals("这次的原话",b.getJSONObject(guideIndex+1).getString("content"))
        val without=CompanionPrompt.forSend(prepared(null),emptyList())
        assertEquals(CompanionPrompt.forSend(base,emptyList()),without)
        assertEquals(without,CompanionPrompt.forSend(prepared(other),emptyList()))
    }

    @Test fun planningReservesOneGuideIncludingItsMessageOverhead() {
        val schema=com.google.gson.Gson().toJson(listOf(SendSticker.definition))
        val guide=SendSticker.candidateGuide(offer)
        for(recall in listOf(true,false)) {
            val delta=estimatedToolReserve(schema,recall,guide)-estimatedToolReserve(schema,recall,null)
            assertEquals(ConservativeTokens.tokens(guide)+8,delta)
        }
        val reserve=estimatedToolReserve(schema,false,guide)
        fun plan(capacity:Int)=CompanionPrompt.build(Friend("role","合成角色","设定"),RolePrompts(),emptyList(),"原话",
            references=listOf(PromptReference("核心记忆","合成事实",true,"m")),now=java.time.Instant.EPOCH,
            capacity=capacity,outputLimit=128,adaptive=true,toolReserve=reserve)
        val input=(plan(64000) as PromptBuild.Ready).estimatedInputTokens
        val tight=(1..64000).first { AdaptiveContext.inputLimit(it,128,reserve)>=input }
        assertTrue(plan(tight) is PromptBuild.Ready)
        assertEquals(PromptBuild.Blocked(ChatFailure.CONTEXT_CAPACITY),plan(tight-1))
    }

    private val entry=StickerEntry("id","hash",StickerInfo("image/png",8,8,1),"抱抱","manual",1)
    private val offer=StickerCandidates.select(listOf(entry),"抱抱","",emptyList(),emptyList())!!
    private val art="""{"type":"sticker","id":"S1"}"""
    private val text="""{"type":"text","text":"[表情:S3]"}"""
    private fun parse(vararg segments:String)=SendSticker.parse("""{"segments":[${segments.joinToString(",")}]}""",offer){
        StickerSnapshot(it.hash,it.label,it.origin)
    }

    @Test fun trustedPartSurvivesLayoutEncodingAtEveryPosition() {
        for (segments in listOf(listOf(art),listOf(text,art),listOf(art,text),listOf(text,art,text))) {
            val selection=requireNotNull(parse(*segments.toTypedArray()))
            val body=OrderedChatReply.body(selection.parts)
            assertEquals(segments.filter { it==text }.joinToString("\n\n") { "[表情:S3]" },body)
            val encoded=OrderedChatReply.encode(selection.parts)
            assertEquals(selection.parts,OrderedChatReply.decode(body,encoded))
            assertNull(OrderedChatReply.decode(body+"修改",encoded))
            val delivery=ReplyDelivery()
            assertEquals(selection.parts,delivery.finishOrdered(selection.parts))
            assertEquals(body,delivery.bubbles.joinToString("\n\n"))
            assertEquals("",delivery.stop())
        }
    }
    @Test fun unknownIdsMissingFilesDuplicateStickersAndInvalidSegmentsCannotCreateMedia() {
        for (bad in listOf(art.replace("S1","S3"),art.replace("S1","S8"),art.replace("S1","S9"),art.replace("S1","id"),art.replace("S1","hash"),
            """{"type":"voice","text":"abc"}""","""{"type":"sticker","id":"S1","extra":true}""")) {
            assertNull(parse(bad))
        }
        assertNull(parse("""{"type":"sticker","id":"S9","id":"S1"}"""))
        assertNull(parse(art,art));assertNull(parse(text));assertNull(parse())
        assertNull(SendSticker.parse("""{"segments":[$art]}""",offer){null})
        for (raw in listOf("""{"segments":[$art]} trailing""", """{segments:[$art]}""", """{"segments":[$art,]}""")) {
            assertNull(SendSticker.parse(raw,offer) { StickerSnapshot(it.hash,it.label,it.origin) })
        }
        for (raw in listOf("[表情:S1]","引用：[表情:S1]","~~~\n[表情:S1]\n~~~")) {
            assertEquals(raw,ChatDisplayDecoder().append(raw))
            assertNull(OrderedChatReply.decode(raw,null))
        }
    }
    @Test fun interruptedStructuredTailKeepsExactlyTheVisiblePrefix() {
        val delivery=ReplyDelivery()
        delivery.update("已送达\n\n正在输入")
        delivery.acknowledge(1)
        val selection=requireNotNull(parse(art,text))
        val parts=requireNotNull(delivery.finishOrdered(selection.parts))
        assertEquals(1,parts.indexOfFirst { it.sticker })
        assertEquals("已送达",delivery.stop())
        val fresh=ReplyDelivery()
        fresh.restore("已送达")
        fresh.restoreFinal(delivery.bubbles)
        assertEquals("已送达",fresh.spoken)
        assertEquals(2,fresh.bubbles.size)
    }

    @Test fun textSegmentsSplitOutsideCodeFencesWithoutMovingTheSticker() {
        val before="上句\n\n上句结束"
        val after="代码\n```\n一\n\n二\n```\n\n最后"
        fun text(value:String)="""{"type":"text","text":${org.json.JSONObject.quote(value)}}"""
        for(segments in listOf(listOf(art,text(after)),listOf(text(before),art,text(after)))){
            val expected=segments.flatMap { part ->
                when(part){
                    art->listOf(ReplyPart("",false,true))
                    text(before)->listOf("上句","上句结束").map{ReplyPart(it,false)}
                    else->listOf("代码\n```\n一\n\n二\n```","最后").map{ReplyPart(it,false)}
                }
            }
            val selection=requireNotNull(parse(*segments.toTypedArray()))
            assertEquals(expected,selection.parts)
            assertEquals(expected,OrderedChatReply.decode(OrderedChatReply.body(expected),OrderedChatReply.encode(selection.parts)))
        }
    }
}
