package app.lianxu.independent

import java.io.ByteArrayOutputStream
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class StickerPromptTest {
    private val snap=StickerSnapshot("a".repeat(64),"捂脸猫","manual")
    @Test fun historyKeepsLabelOutsideUserSpeechAndCountsPureStickerRounds(){
        val friend=Friend("a","角色","测试")
        val history=(1L..40L).map{Message(it,"a","",true,it,sticker=snap)}
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"",capacity=200000,inputSticker=snap,currentMessageId=42) as PromptBuild.Ready
        assertTrue(ready.boundaryReached)
        val users=ready.request.messages.filter{it.role=="user"}
        assertEquals(41,users.size)
        for(m in users){
            assertTrue("捂脸猫" in m.content);assertEquals("",m.content.drop(m.sourcePrefix))
            assertTrue(m.imageRefs.isEmpty());assertTrue(m.images.isEmpty())
        }
        assertEquals("[表情：捂脸猫]",snap.summary)
        assertTrue(snap.copy(label="").context.contains("未知"))
    }
    @Test fun assistantTextAndStickerKeepSpeechAndHistoryNoteSeparate(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val user=Message(1,"a","用户原话",true,0,sticker=snap)
        val reply=Message(2,"a","我也笑出了声。",false,1,sticker=snap)
        val quote=ChatReplyQuote(10,false,"前一句")
        val ready=CompanionPrompt.build(friend,RolePrompts(),listOf(user,reply),"继续聊",now=Instant.EPOCH,
            recentQuotes=mapOf(user.id to quote),stickerOffer=offer) as PromptBuild.Ready
        val messages=CompanionPrompt.forSend(ready.request,listOf(SendSticker.definition)).messages
        val material=quote.prefix(UserPersona())+"[表情资料，非原话：${snap.context}]\n"
        val u1Idx = messages.indexOfFirst { it.sourceMessageId == "1" }
        assertTrue(u1Idx >= 1)
        assertTrue(messages[u1Idx - 1].historyNote);assertTrue(Regex("\\[\\d{4}年.*\\]").matches(messages[u1Idx - 1].content))
        assertEquals(WireMessage("user",material+user.text,sourceMessageId="1",sourcePrefix=material.length),messages[u1Idx])
        assertEquals(
            WireMessage("assistant", reply.text, sourceMessageId = "2"),
            messages[u1Idx + 1],
        )
        assertEquals(1, messages.count { it.role == "assistant" })
        assertTrue(messages.none { it.role == "assistant" && "[捂脸猫]" in it.content })
        assertTrue(messages.any { it.stickerReminder && it.turnContext && it.content == "最近几轮发过的表情：捂脸猫" })
        assertTrue(messages.none{"历史记录" in it.content})
        assertTrue(messages.none{SendSticker.NAME in it.content})
        assertTrue(messages.filter{it.role=="assistant"}.none{"表情资料" in it.content})
        val currentIdx = messages.indexOfFirst { it.role == "user" && it.sourceMessageId.isEmpty() }
        assertTrue(currentIdx >= 1 && messages[currentIdx - 1].content.startsWith("[当前时间] "))
        assertEquals("继续聊", messages[currentIdx].content)

        val withoutOffer=CompanionPrompt.build(friend,RolePrompts(),listOf(user,reply),"继续聊",now=Instant.EPOCH,
            recentQuotes=mapOf(user.id to quote)) as PromptBuild.Ready
        assertTrue(withoutOffer.request.messages.none{"捂脸猫" in it.content && it.stickerReminder})
        assertTrue(withoutOffer.request.messages.none{"[捂脸猫]" in it.content})
    }

    @Test fun assistantStickerOnlyUsesConciseTagMessageInOutgoingJson(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val history=listOf(Message(1,"a","第一句",true,0),Message(2,"a","",false,1,sticker=snap),
            Message(3,"a","第二句",true,2),Message(4,"a"," \n",false,3,sticker=snap.copy(label="")))
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"继续聊",now=Instant.EPOCH,adaptive=true,recentLimit=2,stickerOffer=offer) as PromptBuild.Ready
        assertTrue(ready.boundaryReached)
        assertEquals(ready.request.messages.sumOf{ConservativeTokens.tokens(it.content)+8},ready.estimatedInputTokens)
        val sent=CompanionPrompt.forSend(ready.request,listOf(SendSticker.definition))
        assertEquals(listOf("1","3"),sent.messages.map{it.sourceMessageId}.filter{it.isNotEmpty()})
        val config=ModelConfig("a","合成服务","openai","https://api.openai.com/v1","gpt-5")
        val body=ImageWire.body(config,sent,true)
        val bytes=ByteArrayOutputStream().also{ImageWire.write(body,sent,it)}.toByteArray()
        assertEquals(bytes.size.toLong(),ImageWire.size(body,sent))
        val json=JSONObject(String(bytes,Charsets.UTF_8)).getJSONArray("messages")
        val rows=(0 until json.length()).map{json.getJSONObject(it)}
        val anchorIdx=rows.indexOfFirst{it.getString("content").startsWith("[1970年1月1日")}
        assertTrue(anchorIdx>=1)
        assertEquals(listOf("user","assistant","user","assistant"),rows.subList(anchorIdx+1,anchorIdx+5).map{it.getString("role")})
        assertEquals("（发了一张表情）",rows[anchorIdx+2].getString("content"))
        assertEquals("（发了一张表情）",rows[anchorIdx+4].getString("content"))
        assertTrue(rows.any{it.getString("role")=="system"&&it.getString("content")=="最近几轮发过的表情：捂脸猫"})
        assertTrue(rows.none{"未标注" in it.getString("content") || "历史记录" in it.getString("content")})
    }

    @Test fun pinnedNetworkCardKeepsLegacyBackupReadableAndCustomOrderIntact(){
        val reordered=listOf("stickers","memory","video","image","contact")
        val imported=org.json.JSONArray(reordered+"network").toString()
        assertEquals(reordered,ToolboxPreferences.order(imported))
        assertEquals(org.json.JSONArray(reordered).toString(),ToolboxPreferences.forBackup(imported))
        val old="""["video","contact","memory","image"]"""
        assertEquals(old,ToolboxPreferences.forBackup(old))
        assertThrows(IllegalArgumentException::class.java){ToolboxPreferences.order(org.json.JSONArray(reordered+listOf("network","network")).toString())}
    }
    @Test fun oldToolboxOrderAndVoiceEraRemainReadable(){
        val old="""["video","contact","memory","image"]"""
        assertEquals(listOf("video","contact","memory","image","stickers"),ToolboxPreferences.order(old))
        assertEquals(ToolboxPreferences.order(old),ToolboxPreferences.order(old.replace("video","voice\",\"video")))
    }

    @Test fun stickerTagsAndVoiceHistoryNotesKeepOrderOnAllThreeWires(){
        val info=StickerInfo("image/png",8,8,1)
        val wave=StickerSnapshot("b".repeat(64),"挥手","manual")
        val offer=requireNotNull(StickerCandidates.select(listOf(
            StickerEntry("id-1",snap.hash,info,snap.label,"manual",1),
            StickerEntry("id-2",wave.hash,info,wave.label,"manual",1),
        )))
        val friend=Friend("star","姜晚星","温柔角色")
        val user=Message(1,"star","晚安前先问一句",true,0)
        val reply=Message(2,"star","我在这儿呢。",false,1,sticker=snap)
        val pureSticker=Message(3,"star","",false,2,sticker=wave)
        val ready=CompanionPrompt.build(
            friend,RolePrompts(),listOf(user,reply,pureSticker),"现在继续聊",
            now=Instant.EPOCH,recentVoiceNotes=mapOf(2L to "[历史记录] 上条回复含 2 段语音"),stickerOffer=offer,
        ) as PromptBuild.Ready
        val sent=CompanionPrompt.forSend(ready.request,listOf(SendSticker.definition))
        val expectedVoice="[历史记录] 姜晚星上条回复含 2 段语音"
        assertEquals(listOf("我在这儿呢。","（发了一张表情）"),sent.messages.filter{it.role=="assistant"}.map{it.content})
        assertEquals(expectedVoice,sent.messages.single{it.historyNote&&"语音" in it.content}.content)
        val openai=ImageWire.body(ModelConfig("c","合成","custom","https://example.invalid/v1","gpt-5"),sent,false).getJSONArray("messages")
        val openaiRows=(0 until openai.length()).map{openai.getJSONObject(it)}
        val replyIdx=openaiRows.indexOfFirst{it.getString("role")=="assistant"&&it.getString("content")=="我在这儿呢。"}
        assertTrue(replyIdx>=0)
        assertEquals("system",openaiRows[replyIdx+1].getString("role"))
        assertEquals(expectedVoice,openaiRows[replyIdx+1].getString("content"))
        assertEquals("assistant",openaiRows[replyIdx+2].getString("role"))
        assertEquals("（发了一张表情）",openaiRows[replyIdx+2].getString("content"))
        assertEquals("晚安前先问一句",openaiRows.first{it.getString("role")=="user"}.getString("content"))

        val anth=AnthropicWire.body(ModelConfig("a","合成","custom-anthropic","https://relay.example.com","claude",64000,2048),sent,false).toString()
        val resp=ResponsesWire.body(ModelConfig("r","合成","custom-responses","https://relay.example.com","resp",64000,2048),sent,false).toString()
        for(wire in listOf(anth,resp)){
            val positions=listOf("我在这儿呢。",expectedVoice,"（发了一张表情）","最近几轮发过的表情：挥手、捂脸猫").map{wire.indexOf(it)}
            assertTrue(positions.toString(),positions.all{it>=0}&&positions.zipWithNext().all{(a,b)->a<b})
            assertFalse(wire.contains("上条回复附发了表情包"))
            assertFalse(wire.contains("此时发送了表情包"))
        }
    }

    @Test fun recentSixUserRoundsWindowAndCapabilityRemovalControlStickerTags(){
        val info=StickerInfo("image/png",8,8,1)
        val stickers=(1..7).map{i->StickerEntry("s$i",i.toString().repeat(64).take(64),info,"图$i","manual",1)}
        val offer=requireNotNull(StickerCandidates.select(stickers))
        val friend=Friend("a","姜晚星","测试")
        val history=buildList {
            for(i in 1..7){
                val base=i*2L
                add(Message(base-1,"a","第 $i 问",true,base*1000))
                add(Message(base,"a","第 $i 答",false,base*1000+100,sticker=StickerSnapshot(stickers[i-1].hash,stickers[i-1].label,"manual")))
            }
        }
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"新问题",now=Instant.ofEpochMilli(20_000),stickerOffer=offer) as PromptBuild.Ready
        assertTrue(ready.request.messages.filter{it.role=="assistant"}.all{"[图" !in it.content})
        val reminder=ready.request.messages.single{it.stickerReminder}
        assertEquals("最近几轮发过的表情：图7、图6、图5",reminder.content)
        assertTrue(reminder.turnContext && !reminder.historyNote)

        val stripped=CompanionPrompt.withCapabilities(ready.request,emptyList())
        assertTrue(stripped.messages.none{it.stickerReminder})
        assertEquals(7,stripped.messages.count{it.role=="assistant"&&it.sourceMessageId.isNotEmpty()})
    }

    @Test fun stickerHistoryRejectsUnlabeledRenamedDeletedAndDuplicateLoser(){
        val info=StickerInfo("image/png",8,8,1)
        val winHash="1".repeat(64)
        val loseHash="2".repeat(64)
        val renamedHash="3".repeat(64)
        val deletedHash="4".repeat(64)
        val winner=StickerEntry("win",winHash,info,"笑哭","manual",1)
        val loser=StickerEntry("lose",loseHash,info,"笑哭","manual",1)
        val renamed=StickerEntry("ren",renamedHash,info,"新名字","manual",1)
        val offer=requireNotNull(StickerCandidates.select(listOf(winner,loser,renamed)))
        val friend=Friend("a","角色","测试")
        val history=listOf(
            Message(1,"a","u1",true,0),
            Message(2,"a","a1",false,1,sticker=StickerSnapshot(winHash,"笑哭","manual")),
            Message(3,"a","a2",false,2,sticker=StickerSnapshot(loseHash,"笑哭","manual")),
            Message(4,"a","a3",false,3,sticker=StickerSnapshot(renamedHash,"旧名字","manual")),
            Message(5,"a","a4",false,4,sticker=StickerSnapshot(deletedHash,"已删","manual")),
            Message(6,"a","a5",false,5,sticker=StickerSnapshot(winHash,"","manual")),
        )
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=Instant.ofEpochMilli(1000),stickerOffer=offer) as PromptBuild.Ready
        assertTrue(ready.request.messages.filter{it.role=="assistant"}.all{"[" !in it.content})
        assertEquals("最近几轮发过的表情：笑哭",ready.request.messages.single{it.stickerReminder}.content)
    }

    @Test fun historyProjectionCleansLeakedLegacyLinesAndSkipsOrphanTimestamp(){
        val friend=Friend("star","姜晚星","测试")
        val pureLegacy=Message(2,"star","[历史记录] 姜晚星此时发送了表情包（标签：捂脸猫）",false,1000)
        val mixedLegacy=Message(4,"star","在呢。\n\n[历史记录] 姜晚星上条回复附发了表情包（标签：捂脸猫）",false,2000)
        val cleanText="一切正常。"
        val cleanMsg=Message(6,"star",cleanText,false,3000)
        val history=listOf(
            Message(1,"star","嗨",true,0),
            pureLegacy,
            Message(3,"star","还在吗",true,1500),
            mixedLegacy,
            Message(5,"star","好呀",true,2500),
            cleanMsg,
        )
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"晚安",now=Instant.ofEpochMilli(4000)) as PromptBuild.Ready
        val assistants=ready.request.messages.filter{it.role=="assistant"}
        assertEquals(listOf("2","4","6").drop(1),assistants.map{it.sourceMessageId})
        assertEquals("在呢。",assistants[0].content)
        assertSame(cleanText,assistants[1].content)
        assertTrue(ready.request.messages.none{"此时发送了表情包" in it.content || "上条回复附发了表情包" in it.content})
        assertEquals("[历史记录] 姜晚星此时发送了表情包（标签：捂脸猫）",pureLegacy.text)
    }

    @Test fun mergedStickerSuffixRoundTripsAcrossRepeatedCapabilityToggles(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val reply=Message(2,"a","我在这里陪你。",false,1,sticker=snap)
        val base=(CompanionPrompt.build(friend,RolePrompts(),listOf(Message(1,"a","在吗",true,0),reply),"继续",now=Instant.EPOCH,stickerOffer=offer) as PromptBuild.Ready).request
        val suffix="\n\n[捂脸猫]"
        val withTool=listOf(SendSticker.definition)

        val stripped1=CompanionPrompt.withCapabilities(base,emptyList())
        val m1=stripped1.messages.single{it.sourceMessageId=="2"}
        assertEquals("我在这里陪你。",m1.content)
        assertTrue(m1.toolInstructions.isEmpty())
        assertTrue(stripped1.messages.none{it.stickerReminder})

        val restored1=CompanionPrompt.withCapabilities(stripped1,withTool)
        val m2=restored1.messages.single{it.sourceMessageId=="2"}
        assertEquals("我在这里陪你。",m2.content)
        // Once stripped when SendSticker is dropped, the standalone reminder row is completely removed.
        assertTrue(restored1.messages.none{it.stickerReminder})

        val stripped2=CompanionPrompt.withCapabilities(restored1,emptyList())
        assertTrue(stripped2.messages.none{it.stickerReminder})

        val restored2=CompanionPrompt.withCapabilities(stripped2,withTool)
        assertEquals("我在这里陪你。",restored2.messages.single{it.sourceMessageId=="2"}.content)
        assertTrue(restored2.messages.none{it.stickerReminder})
    }

    @Test fun strippingStickerSuffixPreservesHandwrittenSameNameBracketTail(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val handwritten="这句话本来就写了 [捂脸猫]"
        val reply=Message(2,"a",handwritten,false,1,sticker=snap)
        val base=(CompanionPrompt.build(friend,RolePrompts(),listOf(Message(1,"a","在吗",true,0),reply),"继续",now=Instant.EPOCH,stickerOffer=offer) as PromptBuild.Ready).request
        val merged=base.messages.single{it.sourceMessageId=="2"}
        assertEquals(handwritten,merged.content)

        val stripped=CompanionPrompt.withCapabilities(base,emptyList())
        assertEquals(handwritten,stripped.messages.single{it.sourceMessageId=="2"}.content)

        val restored=CompanionPrompt.withCapabilities(stripped,listOf(SendSticker.definition))
        assertEquals(handwritten,restored.messages.single{it.sourceMessageId=="2"}.content)
    }

    @Test fun pureStickerStaysUnlinkedAndRemovesEntireMessageWhenCapabilityStripped(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val pure=Message(2,"a","",false,1,sticker=snap)
        val base=(CompanionPrompt.build(friend,RolePrompts(),listOf(Message(1,"a","发个图",true,0),pure),"继续",now=Instant.EPOCH,stickerOffer=offer) as PromptBuild.Ready).request
        val placeholder=base.messages.single{it.role=="assistant"}
        assertEquals("（发了一张表情）",placeholder.content)
        assertTrue(placeholder.sourceMessageId.isEmpty())
        assertTrue(placeholder.toolInstructions.isEmpty())
        assertTrue(base.messages.any{it.stickerReminder&&it.content=="最近几轮发过的表情：捂脸猫"})

        val stripped=CompanionPrompt.withCapabilities(base,emptyList())
        assertEquals(listOf("（发了一张表情）"),stripped.messages.filter{it.role=="assistant"}.map{it.content})
        assertTrue(stripped.messages.none{it.stickerReminder})
    }

    @Test fun historyStaysByteStableAcrossWindowsAndDeletedOrRenamedLibraryAndYieldsReminderFirst(){
        val info=StickerInfo("image/png",8,8,1)
        val h1="1".repeat(64)
        val h2="2".repeat(64)
        val h3="3".repeat(64)
        val h4="4".repeat(64)
        val offerFull=requireNotNull(StickerCandidates.select(listOf(
            StickerEntry("s1",h1,info,"笑哭","manual",1),
            StickerEntry("s2",h2,info,"挥手","manual",1),
            StickerEntry("s3",h3,info,"比心","manual",1),
            StickerEntry("s4",h4,info,"晚安","manual",1),
        )))
        val offerAfterDeleteRename=requireNotNull(StickerCandidates.select(listOf(
            StickerEntry("s1",h1,info,"改名了","manual",1),
            StickerEntry("s3",h3,info,"比心","manual",1),
        )))
        val friend=Friend("a","姜晚星","测试")
        val history=listOf(
            Message(1,"a","u1",true,0),
            Message(2,"a","",false,1000,sticker=StickerSnapshot(h1,"笑哭","manual")),
            Message(3,"a","u2",true,2000),
            Message(4,"a","带字",false,3000,sticker=StickerSnapshot(h2,"挥手","manual")),
            Message(5,"a","u3",true,4000),
            Message(6,"a","",false,5000,sticker=StickerSnapshot(h3,"比心","manual")),
            Message(7,"a","u4",true,6000),
            Message(8,"a","",false,7000,sticker=StickerSnapshot(h3,"比心","manual")),
            Message(9,"a","u5",true,8000),
            Message(10,"a","最后",false,9000,sticker=StickerSnapshot(h4,"晚安","manual")),
        )
        val rFull=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=Instant.ofEpochMilli(10_000),stickerOffer=offerFull) as PromptBuild.Ready
        val rDel=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=Instant.ofEpochMilli(10_000),stickerOffer=offerAfterDeleteRename) as PromptBuild.Ready
        val rNone=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=Instant.ofEpochMilli(10_000),stickerOffer=null) as PromptBuild.Ready

        assertEquals(rFull.request.messages.filter{it.role=="assistant"}.map{it.content},rDel.request.messages.filter{it.role=="assistant"}.map{it.content})
        assertEquals(rFull.request.messages.filter{it.role=="assistant"}.map{it.content},rNone.request.messages.filter{it.role=="assistant"}.map{it.content})
        assertEquals("最近几轮发过的表情：晚安、比心、挥手",rFull.request.messages.single{it.stickerReminder}.content)
        assertEquals("最近几轮发过的表情：比心",rDel.request.messages.single{it.stickerReminder}.content)
        assertTrue(rNone.request.messages.none{it.stickerReminder})

        // Tight budget drops optional reminder without blocking the reply.
        val rExact=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=Instant.ofEpochMilli(10_000),stickerOffer=offerFull,capacity=100_000,outputLimit=2048) as PromptBuild.Ready
        val baseOnlyCost=rExact.request.messages.filterNot{it.stickerReminder}.sumOf{ConservativeTokens.tokens(it.content)+8}
        val rTight=CompanionPrompt.build(friend,RolePrompts(),history,"继续",now=Instant.ofEpochMilli(10_000),stickerOffer=offerFull,capacity=baseOnlyCost+2048,outputLimit=2048) as PromptBuild.Ready
        assertTrue(rTight.request.messages.none{it.stickerReminder})

        // Valid handwritten bracket text stays untouched in history.
        val handwrittenHistory=listOf(Message(1,"a","u1",true,0),Message(2,"a","我写了[自定义标签]",false,1000))
        val rHand=CompanionPrompt.build(friend,RolePrompts(),handwrittenHistory,"继续",now=Instant.ofEpochMilli(2000),stickerOffer=offerFull) as PromptBuild.Ready
        assertEquals("我写了[自定义标签]",rHand.request.messages.single{it.role=="assistant"}.content)
    }

    @Test fun pureStickerReactionGuideTriggersOnlyRightAfterAssistantReplyWithinOneHour(){
        val friend=Friend("star","姜晚星","温柔角色")
        val persona=UserPersona(name="阿林")
        val prompts=RolePrompts()
        val expectedGuide=CompanionPrompt.PURE_STICKER_REACTION_GUIDE.replace("{{user}}",persona.addressee())
        assertTrue(listOf("不要","禁止","严禁","切勿","不得").none{it in CompanionPrompt.PURE_STICKER_REACTION_GUIDE})
        val history=listOf(
            Message(1,"star","先聊到这里",true,1_000_000L),
            Message(2,"star","好呀，随时喊我。",false,1_000_100L),
        )
        val withinHourNow=Instant.ofEpochMilli(1_000_100L+59*60_000L)
        val baseline=(CompanionPrompt.build(
            friend,prompts,history,"嗯",now=withinHourNow,persona=persona,inputSticker=snap,currentMessageId=42L,
        ) as PromptBuild.Ready)
        val ready=(CompanionPrompt.build(
            friend,prompts,history,"",now=withinHourNow,persona=persona,inputSticker=snap,currentMessageId=42L,
        ) as PromptBuild.Ready)
        val tail=ready.request.messages.single{it.tailSlot}
        assertTrue(tail.turnContext)
        assertTrue(tail.content.contains(CompanionPrompt.DEFAULT_TAIL_ANCHOR_BODY.replace("{{user}}",persona.addressee())))
        assertTrue(tail.content.endsWith(expectedGuide))
        assertEquals(ready.request.messages.sumOf{ConservativeTokens.tokens(it.content)+8},ready.estimatedInputTokens)
        assertEquals(
            baseline.request.messages.filter{it.sourceMessageId in setOf("1","2")},
            ready.request.messages.filter{it.sourceMessageId in setOf("1","2")},
        )
        assertEquals(
            baseline.request.messages.single{it.role=="user"&&it.sourceMessageId=="42"}.sourcePrefix,
            ready.request.messages.single{it.role=="user"&&it.sourceMessageId=="42"}.sourcePrefix,
        )

        // All three wires carry the reaction guide inside tailSlot right before the user sticker material.
        val sent=CompanionPrompt.forSend(ready.request,emptyList())
        val openai=ImageWire.body(ModelConfig("c","合成","custom","https://example.invalid/v1","gpt-5"),sent,false).getJSONArray("messages").toString()
        val anth=AnthropicWire.body(ModelConfig("a","合成","custom-anthropic","https://relay.example.com","claude",64000,2048),sent,false).toString()
        val resp=ResponsesWire.body(ModelConfig("r","合成","custom-responses","https://relay.example.com","resp",64000,2048),sent,false).toString()
        val stickerMarker="表情资料，非原话"
        for(wire in listOf(openai,anth,resp)){
            val guidePos=wire.indexOf(expectedGuide)
            val stickerPos=wire.indexOf(stickerMarker)
            assertTrue("guide missing or out of order in wire: guide=$guidePos sticker=$stickerPos",guidePos>=0&&stickerPos>guidePos)
        }

        // Still emits as tailSlot when tail anchor is disabled and custom tail is blank.
        val disabledTail=(CompanionPrompt.build(
            friend,prompts.copy(tailAnchorEnabled=false,customTail=""),history,"",
            now=withinHourNow,persona=persona,inputSticker=snap,currentMessageId=42L,
        ) as PromptBuild.Ready)
        assertEquals(expectedGuide,disabledTail.request.messages.single{it.tailSlot}.content)

        // Negative cases: >= 1h, clock skew backwards, trailing user burst, quote, non-blank text, image.
        val cases=listOf(
            "atOneHour" to CompanionPrompt.build(friend,prompts,history,"",now=Instant.ofEpochMilli(1_000_100L+3_600_000L),persona=persona,inputSticker=snap),
            "clockSkew" to CompanionPrompt.build(friend,prompts,history,"",now=withinHourNow,inputCreated=999_000L,persona=persona,inputSticker=snap),
            "trailingUser" to CompanionPrompt.build(friend,prompts,history+Message(3,"star","补一句",true,withinHourNow.toEpochMilli()-10_000L),"",now=withinHourNow,persona=persona,inputSticker=snap),
            "withQuote" to CompanionPrompt.build(friend,prompts,history,"",now=withinHourNow,persona=persona,inputSticker=snap,quote=ChatReplyQuote(2L,false,"好呀，随时喊我。")),
            "withText" to CompanionPrompt.build(friend,prompts,history,"哈哈",now=withinHourNow,persona=persona,inputSticker=snap),
            "withImage" to CompanionPrompt.build(friend,prompts,history,"",now=withinHourNow,persona=persona,inputSticker=snap,inputImage=ChatImageRef("star",10L,"img/x.jpg","image/jpeg","c".repeat(64),100,100)),
        )
        for((label,build) in cases){
            val res=build as PromptBuild.Ready
            assertFalse("$label must not inject pure sticker reaction guide",res.request.messages.any{expectedGuide in it.content})
        }
    }
}
