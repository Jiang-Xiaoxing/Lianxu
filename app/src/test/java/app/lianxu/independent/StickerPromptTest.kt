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
        assertTrue(messages[2].historyNote);assertTrue(Regex("\\[\\d{4}年.*\\]").matches(messages[2].content))
        assertEquals(WireMessage("user",material+user.text,sourceMessageId="1",sourcePrefix=material.length),messages[3])
        assertEquals(
            WireMessage(
                "assistant",
                "${reply.text}\n\n[捂脸猫]",
                sourceMessageId = "2",
                toolInstructions = listOf(ToolInstruction(reply.text.length, "\n\n[捂脸猫]", setOf(SendSticker.NAME))),
            ),
            messages[4],
        )
        assertEquals(1, messages.count { it.role == "assistant" })
        assertTrue(messages.none { it.role == "assistant" && it.content == "[捂脸猫]" && it.sourceMessageId.isEmpty() })
        assertTrue(messages.none{"历史记录" in it.content})
        assertTrue(messages.none{SendSticker.NAME in it.content})
        assertTrue(messages.filter{it.role=="assistant"}.none{"表情资料" in it.content})
        assertTrue(messages.single{it.role=="user"&&it.sourceMessageId.isEmpty()}.content.endsWith("\n继续聊"))

        val withoutOffer=CompanionPrompt.build(friend,RolePrompts(),listOf(user,reply),"继续聊",now=Instant.EPOCH,
            recentQuotes=mapOf(user.id to quote)) as PromptBuild.Ready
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
        assertEquals(ready.request.messages.sumOf{ConservativeTokens.tokens(it.content)},ready.estimatedInputTokens)
        val sent=CompanionPrompt.forSend(ready.request,listOf(SendSticker.definition))
        assertEquals(listOf("1","3"),sent.messages.map{it.sourceMessageId}.filter{it.isNotEmpty()})
        val config=ModelConfig("a","合成服务","openai","https://api.openai.com/v1","gpt-5")
        val body=ImageWire.body(config,sent,true)
        val bytes=ByteArrayOutputStream().also{ImageWire.write(body,sent,it)}.toByteArray()
        assertEquals(bytes.size.toLong(),ImageWire.size(body,sent))
        val json=JSONObject(String(bytes,Charsets.UTF_8)).getJSONArray("messages")
        val rows=(0 until json.length()).map{json.getJSONObject(it)}
        assertTrue(rows[2].getString("content").startsWith("[1970年1月1日"))
        assertEquals(listOf("user","assistant","user"),rows.subList(3,6).map{it.getString("role")})
        assertEquals("[捂脸猫]",rows[4].getString("content"))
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
        assertEquals(listOf("我在这儿呢。\n\n[捂脸猫]","[挥手]"),sent.messages.filter{it.role=="assistant"}.map{it.content})
        assertEquals(expectedVoice,sent.messages.single{it.historyNote&&"语音" in it.content}.content)
        val openai=ImageWire.body(ModelConfig("c","合成","custom","https://example.invalid/v1","gpt-5"),sent,false).getJSONArray("messages")
        val openaiRows=(0 until openai.length()).map{openai.getJSONObject(it)}
        val replyIdx=openaiRows.indexOfFirst{it.getString("role")=="assistant"&&it.getString("content")=="我在这儿呢。\n\n[捂脸猫]"}
        assertTrue(replyIdx>=0)
        assertEquals("system",openaiRows[replyIdx+1].getString("role"))
        assertEquals(expectedVoice,openaiRows[replyIdx+1].getString("content"))
        assertEquals("assistant",openaiRows[replyIdx+2].getString("role"))
        assertEquals("[挥手]",openaiRows[replyIdx+2].getString("content"))
        assertEquals("晚安前先问一句",openaiRows.first{it.getString("role")=="user"}.getString("content"))

        val anth=AnthropicWire.body(ModelConfig("a","合成","custom-anthropic","https://relay.example.com","claude",64000,2048),sent,false).toString()
        val resp=ResponsesWire.body(ModelConfig("r","合成","custom-responses","https://relay.example.com","resp",64000,2048),sent,false).toString()
        for(wire in listOf(anth,resp)){
            val positions=listOf("我在这儿呢。","[捂脸猫]",expectedVoice,"[挥手]").map{wire.indexOf(it)}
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
        val tags=ready.request.messages.filter{it.role=="assistant"&&"\n\n[图" in it.content}.map{it.content.substringAfter("\n\n")}
        assertEquals(listOf("[图2]","[图3]","[图4]","[图5]","[图6]","[图7]"),tags)

        val stripped=CompanionPrompt.withCapabilities(ready.request,emptyList())
        assertTrue(stripped.messages.none{it.role=="assistant"&&"\n\n[图" in it.content})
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
        val tagged=ready.request.messages.filter{it.role=="assistant"&&"\n\n[" in it.content}.map{it.content}
        assertEquals(listOf("a1\n\n[笑哭]"),tagged)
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
        assertEquals(listOf(ToolInstruction("我在这里陪你。".length,suffix,setOf(SendSticker.NAME),shown=false)),m1.toolInstructions)

        val restored1=CompanionPrompt.withCapabilities(stripped1,withTool)
        val m2=restored1.messages.single{it.sourceMessageId=="2"}
        assertEquals("我在这里陪你。$suffix",m2.content)
        assertEquals(listOf(ToolInstruction("我在这里陪你。".length,suffix,setOf(SendSticker.NAME),shown=true)),m2.toolInstructions)

        val stripped2=CompanionPrompt.withCapabilities(restored1,emptyList())
        val m3=stripped2.messages.single{it.sourceMessageId=="2"}
        assertEquals("我在这里陪你。",m3.content)
        assertEquals(false,m3.toolInstructions.single().shown)
        assertTrue(m3.toolInstructions.single().start in 0..m3.content.length)

        val restored2=CompanionPrompt.withCapabilities(stripped2,withTool)
        val m4=restored2.messages.single{it.sourceMessageId=="2"}
        assertEquals("我在这里陪你。$suffix",m4.content)
        assertEquals(true,m4.toolInstructions.single().shown)
    }

    @Test fun strippingStickerSuffixPreservesHandwrittenSameNameBracketTail(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val handwritten="这句话本来就写了 [捂脸猫]"
        val reply=Message(2,"a",handwritten,false,1,sticker=snap)
        val base=(CompanionPrompt.build(friend,RolePrompts(),listOf(Message(1,"a","在吗",true,0),reply),"继续",now=Instant.EPOCH,stickerOffer=offer) as PromptBuild.Ready).request
        val merged=base.messages.single{it.sourceMessageId=="2"}
        assertEquals("$handwritten\n\n[捂脸猫]",merged.content)

        val stripped=CompanionPrompt.withCapabilities(base,emptyList())
        assertEquals(handwritten,stripped.messages.single{it.sourceMessageId=="2"}.content)

        val restored=CompanionPrompt.withCapabilities(stripped,listOf(SendSticker.definition))
        assertEquals("$handwritten\n\n[捂脸猫]",restored.messages.single{it.sourceMessageId=="2"}.content)
    }

    @Test fun pureStickerStaysUnlinkedAndRemovesEntireMessageWhenCapabilityStripped(){
        val info=StickerInfo("image/png",8,8,1)
        val offer=requireNotNull(StickerCandidates.select(listOf(StickerEntry("id-1",snap.hash,info,snap.label,"manual",1))))
        val friend=Friend("a","角色","测试")
        val pure=Message(2,"a","",false,1,sticker=snap)
        val base=(CompanionPrompt.build(friend,RolePrompts(),listOf(Message(1,"a","发个图",true,0),pure),"继续",now=Instant.EPOCH,stickerOffer=offer) as PromptBuild.Ready).request
        val tag=base.messages.single{it.role=="assistant"}
        assertEquals("[捂脸猫]",tag.content)
        assertTrue(tag.sourceMessageId.isEmpty())
        assertEquals(listOf(ToolInstruction(0,"[捂脸猫]",setOf(SendSticker.NAME),shown=true)),tag.toolInstructions)

        val stripped=CompanionPrompt.withCapabilities(base,emptyList())
        assertTrue(stripped.messages.none{it.role=="assistant"})
    }
}
