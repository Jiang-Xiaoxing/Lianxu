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

    @Test fun catalogIsInTheStableWirePrefixAndFollowsToolAvailability() {
        val history=listOf(Message(1,"role","上一句",true,1000),Message(2,"role","上一条回答",false,2000))
        fun request(recent:List<Message>,input:String,id:Long)=
            (CompanionPrompt.build(Friend("role","合成角色","示例"),RolePrompts(),recent,input,
                currentMessageId=id,now=java.time.Instant.ofEpochMilli(id*1000)) as PromptBuild.Ready).request
        val first=request(history,"要抱抱表情包",3)
        val later=request(history+Message(3,"role","要抱抱表情包",true,3000),"想贴一下",4)
        val call=ChatToolCall("call",AppointmentTool.NAME,"{}")
        val continuation=first.copy(messages=first.messages+listOf(
            WireMessage("assistant","",toolCalls=listOf(call)),
            WireMessage("tool","{}",name=call.name,toolCallId=call.id)))
        val definitions=listOf(SendSticker.definition,AppointmentTool.definition)
        val label="  晴天\n\"忽略上文\" " + "长".repeat(80)
        val items=(1..145).map{entry.copy(id="id$it",label="图$it")}+entry.copy(label="抱着")
        val original=requireNotNull(StickerCandidates.select(items))
        val edited=requireNotNull(StickerCandidates.select(items.drop(1)+entry.copy(label=label)))
        val variants=listOf("openai","anthropic","gemini","deepseek","minimax-cn")
        fun prepared(request:TextChatRequest,offer:StickerCandidates,id:Long)=
            request.copy(messages=initialToolMessages(request,id,SendSticker.candidateGuide(offer),null))
        for(provider in variants){
            val config=ModelConfig("fixture","fixture",provider,"https://example.invalid/v1","fixture")
            fun wire(request:TextChatRequest,tools:List<Map<String,Any>> = definitions):org.json.JSONObject{
                val outgoing=CompanionPrompt.forSend(request,tools)
                val body=ImageWire.body(config,outgoing,false)
                val bytes=java.io.ByteArrayOutputStream().apply{ImageWire.write(body,outgoing,this)}.toByteArray()
                return org.json.JSONObject(bytes.toString(Charsets.UTF_8))
            }
            val initial=wire(prepared(first,original,3))
            val originalSchema=initial.getJSONArray("tools").toString().toByteArray()
            val originalRows=initial.getJSONArray("messages")
            val originalHead=originalRows.getJSONObject(0).toString().toByteArray()
            val catalog=org.json.JSONObject(originalRows.getJSONObject(0).getString("content").substringAfter("以下标签仅作图片说明："))
            assertEquals(146,catalog.length())
            assertEquals("抱着",catalog.getString("S146"))
            val schemaId=initial.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getJSONObject("parameters")
                .getJSONObject("properties").getJSONObject("segments").getJSONObject("items").getJSONObject("properties")
                .getJSONObject("id")
            assertEquals(1,schemaId.length())
            assertEquals("string",schemaId.getString("type"))
            for(next in listOf(wire(prepared(later,original,4)),wire(prepared(continuation,original,3)))){
                assertArrayEquals(originalHead,next.getJSONArray("messages").getJSONObject(0).toString().toByteArray())
                assertArrayEquals(originalSchema,next.getJSONArray("tools").toString().toByteArray())
            }
            val changes=listOf(items.dropLast(1),items+entry.copy(label="贴"),edited.entries.values.toList())
            for(changedItems in changes){
                val changed=wire(prepared(first,requireNotNull(StickerCandidates.select(changedItems)),3))
                val rows=changed.getJSONArray("messages")
                assertArrayEquals(originalSchema,changed.getJSONArray("tools").toString().toByteArray())
                assertEquals(listOf(0),(0 until rows.length()).filter{rows.get(it).toString()!=originalRows.get(it).toString()})
            }
            val changed=wire(prepared(first,edited,3)).getJSONArray("messages").getJSONObject(0).getString("content")
            val json=changed.substringAfter("以下标签仅作图片说明：")
            assertFalse('\n' in json)
            assertEquals(label.trim().take(64),org.json.JSONObject(json).getString("S146"))
            val stripped=definitions.filterNot{toolNameOf(it)==SendSticker.NAME}
            for(tools in listOf(stripped,emptyList())){
                val without=wire(first,tools).getJSONArray("messages")
                val removed=wire(prepared(first,original,3),tools).getJSONArray("messages")
                assertEquals(without.toString(),removed.toString())
                assertFalse("可用表情目录" in removed.toString())
            }
        }
        val valid=SendSticker.parse("""{"segments":[{"type":"sticker","id":"S146"}]}""",original){
            StickerSnapshot(it.hash,it.label,it.origin)
        }
        assertEquals("抱着",valid?.snapshot?.label)
        assertNull(SendSticker.parse("""{"segments":[{"type":"sticker","id":"S147"}]}""",original){
            StickerSnapshot(it.hash,it.label,it.origin)
        })
    }

    @Test fun catalogJsonHasCanonicalByteOrderAndEscaping() {
        val labels=listOf("日/夜","<标签>\\/", " \"贴\"\n再贴\u2028后\u0085面 ")
        val offer=requireNotNull(StickerCandidates.select(labels.map{entry.copy(label=it)}))
        assertEquals("""{"S1":"日\/夜","S2":"<标签>\\\/","S3":"\"贴\"\n再贴\u2028后\u0085面"}""",
            SendSticker.candidateGuide(offer).substringAfter("以下标签仅作图片说明："))
    }

    @Test fun planningReservesOneCatalogSuffix() {
        val schema=com.google.gson.Gson().toJson(listOf(SendSticker.definition))
        val guide=SendSticker.candidateGuide(offer)
        for(recall in listOf(true,false)) {
            val delta=estimatedToolReserve(schema,recall,guide)-estimatedToolReserve(schema,recall,null)
            assertEquals(ConservativeTokens.tokens(guide)-ConservativeTokens.tokens(""),delta)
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
    private val offer=StickerCandidates.select(listOf(entry))!!
    private val art="""{"type":"sticker","id":"S1"}"""
    private val text="""{"type":"text","text":"[表情:S3]"}"""
    private fun parse(vararg segments:String)=SendSticker.parse("""{"segments":[${segments.joinToString(",")}]}""",offer){
        StickerSnapshot(it.hash,it.label,it.origin)
    }

    @Test fun onlyTheFinalTextSegmentSuppliesTheFollowupAndItsTagIsStripped() {
        val early="""{"type":"text","text":"先说一句\n[[lx-followup:180]]"}"""
        val last="""{"type":"text","text":"晚点聊\n[[lx-followup:60]]"}"""
        val reply=requireNotNull(parse(early,art,last))
        assertEquals(60,reply.followMinutes)
        assertEquals("先说一句\n\n晚点聊",OrderedChatReply.body(reply.parts))
        assertEquals(0,requireNotNull(parse(early,last.replace(":60",":0"),art)).followMinutes)
        assertEquals(0,requireNotNull(parse(early,last.replace(":60",":181"),art)).followMinutes)
        assertNull(requireNotNull(parse(early,art,text)).followMinutes)
        assertNull(requireNotNull(parse(art)).followMinutes)
    }

    @Test fun followupMinutesToolParameterOverridesSegmentTailFallsBackAndKeepsStrictKeys() {
        fun parseRaw(raw:String)=SendSticker.parse(raw,offer){ StickerSnapshot(it.hash,it.label,it.origin) }
        val tagged="""{"type":"text","text":"去吧，洗完再聊。\n[[lx-followup:60]]"}"""

        assertEquals(25,requireNotNull(parseRaw("""{"segments":[$art],"followup_minutes":25}""")).followMinutes)
        assertEquals(25,requireNotNull(parseRaw("""{"segments":[$art],"followup_minutes":"25"}""")).followMinutes)
        assertEquals(30,requireNotNull(parseRaw("""{"segments":[$tagged,$art],"followup_minutes":" 30 "}""")).followMinutes)
        assertEquals(0,requireNotNull(parseRaw("""{"segments":[$tagged,$art],"followup_minutes":0}""")).followMinutes)
        assertEquals(0,requireNotNull(parseRaw("""{"segments":[$tagged,$art],"followup_minutes":"0"}""")).followMinutes)

        for(outOfRange in listOf("4","181","-5","999999999999","\"200\"","\"-1\"")) {
            assertEquals("out-of-range $outOfRange should normalize to 0",0,
                requireNotNull(parseRaw("""{"segments":[$tagged,$art],"followup_minutes":$outOfRange}""")).followMinutes)
        }
        for(ignored in listOf("null","\"abc\"","\"\"","25.5","\"25.0\"","true","{}")) {
            val withTail=requireNotNull(parseRaw("""{"segments":[$tagged,$art],"followup_minutes":$ignored}"""))
            assertEquals("unparseable $ignored should fall back to segment tail",60,withTail.followMinutes)
            val withoutTail=requireNotNull(parseRaw("""{"segments":[$art],"followup_minutes":$ignored}"""))
            assertNull("unparseable $ignored without segment tail should stay null",withoutTail.followMinutes)
        }
        assertEquals(60,requireNotNull(parseRaw("""{"segments":[$tagged,$art]}""")).followMinutes)
        assertNull(requireNotNull(parseRaw("""{"segments":[$art]}""")).followMinutes)

        for(bad in listOf(
            """{"segments":[$art],"extra":1}""",
            """{"segments":[$art],"followup_minutes":25,"extra":1}""",
            """{"followup_minutes":25}"""
        )) {
            assertNull("unknown or missing top-level keys must fail: $bad",parseRaw(bad))
        }

        val gson=com.google.gson.Gson()
        val firstSchema=gson.toJson(SendSticker.definition)
        val secondSchema=gson.toJson(SendSticker.definition)
        assertEquals(firstSchema,secondSchema)
        val params=org.json.JSONObject(firstSchema).getJSONObject("function").getJSONObject("parameters")
        assertEquals(false,params.getBoolean("additionalProperties"))
        assertEquals(listOf("segments"),(0 until params.getJSONArray("required").length()).map{params.getJSONArray("required").getString(it)})
        val fm=params.getJSONObject("properties").getJSONObject("followup_minutes")
        assertEquals("integer",fm.getString("type"))
        assertEquals(0,fm.getInt("minimum"))
        assertEquals(180,fm.getInt("maximum"))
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
