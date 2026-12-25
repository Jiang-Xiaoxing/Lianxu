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
        val friend=Friend("a","角色","测试")
        val user=Message(1,"a","用户原话",true,0,sticker=snap)
        val reply=Message(2,"a","我也笑出了声。",false,1,sticker=snap)
        val quote=ChatReplyQuote(10,false,"前一句")
        val ready=CompanionPrompt.build(friend,RolePrompts(),listOf(user,reply),"继续聊",now=Instant.EPOCH,
            recentQuotes=mapOf(user.id to quote)) as PromptBuild.Ready
        val messages=CompanionPrompt.forSend(ready.request,emptyList()).messages
        val material=quote.prefix(UserPersona())+"[表情资料，非原话：${snap.context}]\n"
        assertTrue(messages[2].historyNote);assertTrue(Regex("\\[\\d{4}年.*\\]").matches(messages[2].content))
        assertEquals(WireMessage("user",material+user.text,sourceMessageId="1",sourcePrefix=material.length),messages[3])
        assertEquals(WireMessage("assistant",reply.text,sourceMessageId="2"),messages[4])
        assertEquals("system",messages[5].role)
        assertEquals("[历史记录] 角色上条回复附发了表情包（标签：捂脸猫）",messages[5].content)
        assertTrue(messages[5].content.startsWith("[历史记录] "));assertFalse(SendSticker.NAME in messages[5].content)
        assertTrue(messages.filter{it.role=="assistant"}.none{"表情资料" in it.content || it.content.startsWith("[")})
        assertTrue(messages[5].sourceMessageId.isEmpty())
        assertTrue(messages.single{it.role=="user"&&it.sourceMessageId.isEmpty()}.content.endsWith("\n继续聊"))
    }

    @Test fun assistantStickerOnlyUsesSystemMessageInOutgoingJson(){
        val friend=Friend("a","角色","测试")
        val history=listOf(Message(1,"a","第一句",true,0),Message(2,"a","",false,1,sticker=snap),
            Message(3,"a","第二句",true,2),Message(4,"a"," \n",false,3,sticker=snap.copy(label="")))
        val ready=CompanionPrompt.build(friend,RolePrompts(),history,"继续聊",now=Instant.EPOCH,adaptive=true,recentLimit=2) as PromptBuild.Ready
        assertTrue(ready.boundaryReached)
        assertEquals(ready.request.messages.sumOf{ConservativeTokens.tokens(it.content)},ready.estimatedInputTokens)
        val sent=CompanionPrompt.forSend(ready.request,emptyList())
        assertEquals(listOf("1","3"),sent.messages.map{it.sourceMessageId}.filter{it.isNotEmpty()})
        val config=ModelConfig("a","合成服务","openai","https://api.openai.com/v1","gpt-5")
        val body=ImageWire.body(config,sent,true)
        val bytes=ByteArrayOutputStream().also{ImageWire.write(body,sent,it)}.toByteArray()
        assertEquals(bytes.size.toLong(),ImageWire.size(body,sent))
        val json=JSONObject(String(bytes,Charsets.UTF_8)).getJSONArray("messages")
        val rows=(0 until json.length()).map{json.getJSONObject(it)}
        assertTrue(rows.none{it.getString("role")=="assistant"})
        assertTrue(rows[2].getString("content").startsWith("[1970年1月1日"))
        assertEquals(listOf("user","system","user","system"),rows.subList(3,7).map{it.getString("role")})
        assertEquals("[历史记录] 角色此时发送了表情包（标签：捂脸猫）",rows[4].getString("content"))
        assertEquals("[历史记录] 角色此时发送了表情包（标签：未标注）",rows[6].getString("content"))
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

    @Test fun stickerAndVoiceHistoryNotesKeepCharacterNameOnAllThreeWires(){
        val friend=Friend("star","姜晚星","温柔角色")
        val user=Message(1,"star","晚安前先问一句",true,0)
        val reply=Message(2,"star","我在这儿呢。",false,1,sticker=snap)
        val pureSticker=Message(3,"star","",false,2,sticker=snap.copy(label="挥手"))
        val ready=CompanionPrompt.build(
            friend,RolePrompts(),listOf(user,reply,pureSticker),"现在继续聊",
            now=Instant.EPOCH,recentVoiceNotes=mapOf(2L to "[历史记录] 上条回复含 2 段语音"),
        ) as PromptBuild.Ready
        val sent=CompanionPrompt.forSend(ready.request,emptyList())
        val expectedMerged="[历史记录] 姜晚星上条回复附发了表情包（标签：捂脸猫）\n[历史记录] 姜晚星上条回复含 2 段语音"
        val expectedPure="[历史记录] 姜晚星此时发送了表情包（标签：挥手）"
        assertEquals(expectedMerged,sent.messages.single{"捂脸猫" in it.content}.content)
        assertEquals(expectedPure,sent.messages.single{"挥手" in it.content}.content)
        val openai=ImageWire.body(ModelConfig("c","合成","custom","https://example.invalid/v1","gpt-5"),sent,false).getJSONArray("messages")
        val openaiRows=(0 until openai.length()).map{openai.getJSONObject(it)}
        assertTrue(openaiRows.any{it.getString("role")=="system"&&it.getString("content")==expectedMerged})
        assertTrue(openaiRows.any{it.getString("role")=="system"&&it.getString("content")==expectedPure})
        assertEquals("晚安前先问一句",openaiRows.first{it.getString("role")=="user"}.getString("content"))

        val anth=AnthropicWire.body(ModelConfig("a","合成","custom-anthropic","https://relay.example.com","claude",64000,2048),sent,false).toString()
        val resp=ResponsesWire.body(ModelConfig("r","合成","custom-responses","https://relay.example.com","resp",64000,2048),sent,false).toString()
        for(wire in listOf(anth,resp)){
            assertTrue(wire.contains("[历史记录] 姜晚星上条回复附发了表情包（标签：捂脸猫）"))
            assertTrue(wire.contains("[历史记录] 姜晚星上条回复含 2 段语音"))
            assertTrue(wire.contains(expectedPure))
        }
    }
}
