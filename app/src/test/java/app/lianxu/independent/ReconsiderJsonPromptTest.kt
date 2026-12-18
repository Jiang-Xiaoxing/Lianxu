package app.lianxu.independent

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class ReconsiderJsonPromptTest {
    private val now=1_800_000_000_000L
    private val zone=ZoneId.of("UTC")
    private val config=ModelConfig("synthetic","synthetic","opencode-go","https://opencode.ai/inference/go/openai/v1","deepseek-v4.1-flash",1048576,65536,32768)
    private val snapshot=CompanionSnapshot("A",1,1,"stamp",listOf(SourceRef("A",2,1)),"合成原话","enabled")
    private val opportunity=CompanionOpportunity("A:2:1","A",2,1,1,1,now-1000,Long.MAX_VALUE,"合成回访","running",1)
    private val silent="""{"action":"silent","reason":"合成材料暂无需要打扰的新线索","text":"","nextWhen":null,"consideredLearningIds":[],"usedLearningIds":[],"judgmentKind":"uncertain"}"""
    private class Client(private val reply:String):TextChatClient {
        val requests=mutableListOf<TextChatRequest>()
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            requests+=request;return TextChatResult.Success(reply)
        }
    }
    private suspend fun call(client:Client)=CompanionModel(client).reconsider(config,"synthetic-key",opportunity,snapshot,"合成角色",now,"",zone=zone)
    @Test fun completeExamplesFromProductionPromptPassStrictContractAndPreserveAllChoices()=runBlocking {
        val capture=Client(silent);assertEquals("silent",call(capture).action)
        val request=capture.requests.single()
        assertEquals(listOf("system","user"),request.messages.map{it.role})
        val program=request.messages.last()
        assertTrue(program.content.contains("不是用户聊天原话"));assertTrue(program.sourceMessageId.isEmpty())
        assertTrue(program.memoryIds.isEmpty());assertTrue(program.toolCalls.isEmpty())
        assertEquals(65536,request.outputLimit);assertEquals(120000,request.timeoutMillis)
        assertTrue(request.jsonObject);assertFalse(StructuredResponsePolicy.jsonMode(config,request))
        val examples=Regex("(?m)^\\s*(\\{[^\\r\\n]+\\})\\s*$").findAll(request.messages.first().content).map{it.groupValues[1]}.toList()
        assertEquals(2,examples.size)
        assertEquals(setOf("send","silent"),examples.map{JsonParser.parseString(it).asJsonObject.get("action").asString}.toSet())
        for(raw in examples){
            val strict=CompanionContracts.decision(raw,now,Long.MAX_VALUE,emptyList(),zone)
            assertEquals(strict,CompanionContracts.decisionForReply(raw,now,Long.MAX_VALUE,emptyList(),zone))
            val client=Client(raw);assertEquals(strict,call(client));assertEquals(1,client.requests.size)
        }
    }
    @Test fun analysisBeforeJsonIsStillRejectedWithoutAnotherModelRequest()=runBlocking {
        val client=Client("这是分析，不是JSON。 </think>\n$silent")
        try{call(client);fail("Non-JSON prose must not be extracted or accepted")}
        catch(e:CompanionModelFailure){assertEquals(ChatFailure.REPLY_TEXT_INVALID,e.failure)}
        assertEquals(1,client.requests.size)
    }
    private class ReasoningClient(private val reply:String,private val reasoning:String):TextChatClient {
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success(reply,displayReasoning=reasoning)
    }
    private val send="""{"action":"send","reason":"有来源的主动联系","text":"想起你上次说的那件事","nextWhen":null,"consideredLearningIds":[],"usedLearningIds":[],"judgmentKind":"uncertain"}"""
    private suspend fun reasoned(reply:String,reasoning:String,key:String="synthetic-key")=
        CompanionModel(ReasoningClient(reply,reasoning)).reconsider(config,key,opportunity,snapshot,"合成角色",now,"",zone=zone)
    @Test fun promptAddsPositiveGuidanceBeforeOutputProtocol()=runBlocking {
        val capture=Client(silent);call(capture)
        val system=capture.requests.single().messages.first().content
        val guidance="若有独立的思考摘要，用简体中文、以我的口吻简短说说这次联系的缘由。"
        assertTrue(system.contains(guidance))
        assertTrue(system.indexOf(guidance)<system.indexOf("[输出协议]"))
        assertEquals(1,system.split(guidance).size-1)
    }
    @Test fun displayReasoningOnlyAcceptedForValidSendAndNotSerialized()=runBlocking {
        val accepted=reasoned(send,"想问问那件事后来怎么样了。")
        assertEquals("send",accepted.action);assertEquals("想问问那件事后来怎么样了。",accepted.displayReasoning)
        val serialized=com.google.gson.Gson().toJson(accepted)
        assertFalse(serialized.contains("displayReasoning"));assertFalse(serialized.contains("后来怎么样"))
        for((reply,reasoning,key) in listOf(
            Triple(silent,"这次不该展示",  "synthetic-key"),
            Triple(send,"   ","synthetic-key"),
            Triple(send,"含synthetic-key的摘要","synthetic-key"),
            Triple(send,"长".repeat(262_145),"synthetic-key")
        )) assertEquals("", reasoned(reply,reasoning,key).displayReasoning)
        assertEquals("没有密钥时可用",reasoned(send,"没有密钥时可用","").displayReasoning)
        assertEquals("长".repeat(262_144),reasoned(send,"长".repeat(262_144)).displayReasoning)
    }
}
