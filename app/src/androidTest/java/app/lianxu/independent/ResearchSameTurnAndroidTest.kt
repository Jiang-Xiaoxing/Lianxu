package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * 同轮查资料：角色在自己的回话里调用工具，程序真的去查，把结构化结果按调用编号交回同一个模型，
 * 由角色决定再查一次还是自己回答。整轮只有一条角色消息、一份来源回执。
 */
class ResearchSameTurnAndroidTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName="research-same-turn-"+System.nanoTime()+".db"
    private lateinit var store:Store
    private lateinit var vault:ModelVault
    private val config=ModelConfig("model","资料","custom","https://example.invalid/v1","fixture",64_000,4096)
    private val role=Friend("reader","读者","合成角色")
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private var previousSource:ResearchSource?=null
    private var previousClient:(()->TextChatClient)?=null
    private val searches=mutableListOf<String>()
    private var sourceFails=false

    @Before fun setup()=runBlocking {
        store=Store(app,dbName);store.add(listOf(role),false)
        vault=ModelVault(app,dbName,store);vault.save(config,"synthetic-key-only")
        vault.setPurpose(ModelPurpose.CHAT,config.id)
        ToolRegistry(store).setSwitch("read",true)
        ResearchDepot.purge()
        previousSource=AppServices.researchSource
        previousClient=AppServices.createTextClient
        AppServices.researchSource=object:ResearchSource {
            override val id="search"
            override suspend fun read(question:String,observeImage:suspend(WireImage)->String):List<ResearchEvidence> {
                searches+=question
                if(sourceFails)throw ResearchTransportFailure("合成断网")
                return listOf(ResearchEvidence("开馆时间","https://museum.example/hours",
                    "搜索结果：每天九点开门，五点半停止入场。",body="每天九点开门，五点半停止入场。",layer="搜索结果"))
            }
        }
    }
    @After fun cleanup(){
        scope.cancel()
        AppServices.researchSource=previousSource
        previousClient?.let{AppServices.createTextClient=it}
        ResearchDepot.purge()
        vault.list().forEach{vault.delete(it.id)}
        store.close();app.deleteDatabase(dbName)
    }

    private fun call(id:String,question:String,source:String="search")=
        ChatToolCall(id,ResearchRuntime.TOOL,JSONObject().put("question",question).put("source",source).toString())
    private fun toolResults(request:TextChatRequest,calls:List<ChatToolCall>):List<JSONObject> {
        val exchange=request.messages.dropWhile{it.toolCalls!=calls}
        assertTrue("模型请求里要带上刚才那次调用",exchange.isNotEmpty())
        val results=exchange.drop(1).takeWhile{it.role=="tool"}
        assertEquals(calls.map{it.id to it.name},results.map{it.toolCallId to it.name})
        return results.map{JSONObject(it.content)}
    }
    private fun offered(request:TextChatRequest)=request.tools.map(::toolNameOf)

    private suspend fun send(answer:suspend(Int,TextChatRequest)->TextChatResult):ChatTurn {
        var turns=0
        val transport=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                val reviewing=request.messages.firstOrNull()?.content?.startsWith("[research.review]")==true
                if(reviewing)return TextChatResult.Success("资料够了，照实说。")
                return answer(++turns,request)
            }
        }
        val runner=ConversationRunner(scope,store,vault,transport,ProcessingRepository(store),
            MemoryEngine(scope,ProcessingRepository(store),ModelAccess(vault),transport,{}),{},{})
        withContext(Dispatchers.Main){assertTrue(runner.send(role.id,input){})}
        withTimeout(30_000){while(withContext(Dispatchers.Main){runner.sending.isNotEmpty()})delay(20)}
        return ChatLedger(store).all().last()
    }
    private var input="今天几点开门"

    /** 角色先查、看过真实结果、再补查一次，然后自己回答：整轮一条消息、一份来源。 */
    @Test fun roleSearchesTwiceThenAnswersInsideOneTurn():Unit=runBlocking {
        val requests=mutableListOf<TextChatRequest>()
        val first=call("c1","国家博物馆今天几点开门")
        val second=call("c2","国家博物馆几点停止入场")
        val turn=send { round,request ->
            requests+=request
            when(round){
                1->TextChatResult.Success("",listOf(first))
                2->{
                    val results=toolResults(request,listOf(first))
                    assertTrue("工具结果里要有真实取到的来源："+results.single(),results.single().getJSONArray("sources").length()>=1)
                    assertEquals(results.single().toString(),"ok",results.single().getString("status"))
                    assertTrue("查过一次以后仍然可以再查",ResearchRuntime.TOOL in offered(request))
                    TextChatResult.Success("",listOf(second))
                }
                else->{
                    val results=toolResults(request,listOf(second))
                    assertEquals(results.single().toString(),"ok",results.single().getString("status"))
                    TextChatResult.Success("九点开门，五点半停止入场。")
                }
            }
        }
        assertEquals("${turn.failure} ${turn.failureDetail}",TurnState.COMPLETED,turn.state)
        assertEquals(3,requests.size)
        assertEquals(listOf("国家博物馆今天几点开门","国家博物馆几点停止入场"),searches)
        // 一条消息一份回执：没有第二条独立的搜索结果消息。
        val replies=store.messagesFor(role.id).filterNot{it.mine}
        assertEquals(1,replies.size)
        assertEquals("九点开门，五点半停止入场。",replies.single().text)
        val task=ResearchTasks(store).list().single()
        assertEquals("done",task.state)
        assertEquals(replies.single().id,task.message)
        assertTrue(ResearchEvidence.decode(task.evidence).isNotEmpty())
        // 这份回执跟着消息走：历史里这条消息只出现一次，来源卡片也指向同一条。
        val history=ChatLedger(store).completedMessages(role.id)
        assertEquals(1,history.count{it.id==replies.single().id})
        // 备份回读后仍是同一条消息、同一份来源。
        val backup=BackupRepository(store,vault)
        backup.export(role.id).use { export ->
            val zip=ByteArrayOutputStream().also { BackupArchive.write(export.root,export.files,it) }
            BackupArchive.read(zip.toByteArray().inputStream(),app.cacheDir).use { pack ->
                val restored=backup.commit(backup.preview(pack,"ADD")).single()
                val again=ResearchTasks(store).list().single{it.role==restored}
                assertEquals("done",again.state)
                assertEquals("九点开门，五点半停止入场。",store.message(again.message)?.text)
            }
        }
    }

    /** 真的查了却没有对得上的内容：工具结果如实说空，角色照自己的话回答。 */
    @Test fun emptyResultIsReportedAsEmptyAndTheRoleStillAnswers():Unit=runBlocking {
        AppServices.researchSource=object:ResearchSource {
            override val id="search"
            override suspend fun read(question:String,observeImage:suspend(WireImage)->String):List<ResearchEvidence> {
                searches+=question
                return emptyList()
            }
        }
        val turn=send { round,request ->
            when(round){
                1->TextChatResult.Success("",listOf(call("c1","今天几点开门")))
                else->{
                    val result=toolResults(request,listOf(call("c1","今天几点开门"))).single()
                    assertEquals(result.toString(),"empty",result.getString("status"))
                    assertTrue("空下也是真的查过、拿到了状态："+result,result.getBoolean("success"))
                    TextChatResult.Success("这次没查到，我晚点再看。")
                }
            }
        }
        assertEquals("${turn.failure} ${turn.failureDetail}",TurnState.COMPLETED,turn.state)
        val replies=store.messagesFor(role.id).filterNot{it.mine}
        assertEquals(1,replies.size)
        assertEquals("这次没查到，我晚点再看。",replies.single().text)
        // 空结果不挂无源回执：临时行直接收掉，不留孤儿行；界面回执照实显示没查到。
        assertTrue(ResearchTasks(store).list().isEmpty())
        val receipts=ChatToolJournal.read(store.readableDatabase,turn.id)
        assertEquals(1,receipts.size)
        assertEquals("failed",receipts.single().state)
        assertEquals("没查到",receipts.single().title)
    }

    /** 断网：工具结果说没连上，角色仍自己开口，不留孤儿消息。 */
    @Test fun offlineSourceStillLeavesOneAnswer():Unit=runBlocking {
        sourceFails=true
        val turn=send { round,request ->
            when(round){
                1->TextChatResult.Success("",listOf(call("c1","今天几点开门")))
                else->{
                    val result=toolResults(request,listOf(call("c1","今天几点开门"))).single()
                    assertEquals(result.toString(),"offline",result.getString("status"))
                    TextChatResult.Success("我这边没连上，等下再帮你查。")
                }
            }
        }
        assertEquals("${turn.failure} ${turn.failureDetail}",TurnState.COMPLETED,turn.state)
        val replies=store.messagesFor(role.id).filterNot{it.mine}
        assertEquals(1,replies.size)
        assertEquals("我这边没连上，等下再帮你查。",replies.single().text)
        // 断网不挂无源回执：临时行直接收掉，不留孤儿行；界面回执照实显示没查到。
        assertTrue(ResearchTasks(store).list().isEmpty())
        val receipts=ChatToolJournal.read(store.readableDatabase,turn.id)
        assertEquals(1,receipts.size)
        assertEquals("failed",receipts.single().state)
        assertEquals("没查到",receipts.single().title)
    }

    /** 进度卡上停下：不等 gate 放行即刻打断整轮，不再发未显示的新答案；随后重试可正常完成。 */
    @Test fun stopDuringTheTurnLeavesNoOrphanResearchMessage():Unit=runBlocking {
        val gate=CompletableDeferred<Unit>()
        AppServices.researchSource=object:ResearchSource {
            override val id="search"
            override suspend fun read(question:String,observeImage:suspend(WireImage)->String):List<ResearchEvidence> {
                searches+=question
                gate.await()
                return emptyList()
            }
        }
        lateinit var runner:ConversationRunner
        var rounds=0
        var retried=false
        var unexpectedModelCalls=0
        var retryModels=0
        var retrySawEmpty=false
        val expectedCalls=listOf(call("c1","今天几点开门"))
        val transport=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                if(request.messages.firstOrNull()?.content?.startsWith("[research.review]")==true)
                    return TextChatResult.Success("资料够了。")
                rounds++
                if(rounds==1)return TextChatResult.Success("",expectedCalls)
                if(!retried){
                    unexpectedModelCalls++
                    return TextChatResult.Success("不该再叫模型。")
                }
                retryModels++
                if(retryModels==1)return TextChatResult.Success("",expectedCalls)
                val exchange=request.messages.dropWhile{it.toolCalls!=expectedCalls}
                val results=if(exchange.isNotEmpty())exchange.drop(1).takeWhile{it.role=="tool"} else emptyList()
                retrySawEmpty=results.size==1 && results.single().toolCallId=="c1" &&
                    results.single().name==ResearchRuntime.TOOL &&
                    JSONObject(results.single().content).optString("status")=="empty"
                return TextChatResult.Success("这次没查到，我晚点再看。")
            }
        }
        runner=ConversationRunner(scope,store,vault,transport,ProcessingRepository(store),
            MemoryEngine(scope,ProcessingRepository(store),ModelAccess(vault),transport,{}),{},{})
        withContext(Dispatchers.Main){assertTrue(runner.send(role.id,input){})}
        withTimeout(20_000){while(searches.isEmpty())delay(20)}
        var taskId=""
        withTimeout(10_000){while(taskId.isEmpty()){
            taskId=ResearchTasks(store).list().firstOrNull()?.id.orEmpty()
            if(taskId.isEmpty())delay(20)
        }}
        // 进度卡上的停止：先停整轮再收查询；gate 不放行。
        withContext(Dispatchers.Main){runner.stop(role.id,"user_stop")}
        ResearchRuntime.cancel(store,vault,taskId)
        withTimeout(30_000){while(withContext(Dispatchers.Main){runner.sending.isNotEmpty()})delay(20)}
        // 即刻打断：模型没有被叫第二次，也没有任何未显示的新答案写出来。
        assertEquals(1,rounds)
        assertEquals(0,unexpectedModelCalls)
        assertTrue("gate 始终没有放行",!gate.isCompleted)
        val stopped=ChatLedger(store).all().single()
        assertTrue("${stopped.state} ${stopped.failure}",stopped.state in setOf(TurnState.CANCELLED,TurnState.SUPERSEDED))
        assertTrue("停下后没有写出新答案",store.messagesFor(role.id).none{!it.mine})
        withTimeout(10_000){while(ResearchTasks(store).list().isNotEmpty())delay(20)}
        // 放行后手动重试同一轮：之前卡住的查询按空结果收尾，角色照自己的话回答。
        gate.complete(Unit)
        retried=true
        withContext(Dispatchers.Main){assertTrue(runner.retry(stopped,allowEmptySuperseded=true))}
        withTimeout(30_000){while(withContext(Dispatchers.Main){runner.sending.isNotEmpty()})delay(20)}
        assertEquals(3,rounds)
        assertEquals(2,retryModels)
        assertTrue("重试轮里应看到空结果",retrySawEmpty)
        val done=ChatLedger(store).all().single()
        assertEquals("${done.failure} ${done.failureDetail}",TurnState.COMPLETED,done.state)
        val replies=store.messagesFor(role.id).filterNot{it.mine}
        assertEquals(1,replies.size)
        assertEquals("这次没查到，我晚点再看。",replies.single().text)
        assertTrue("重试完成后不留孤儿行",ResearchTasks(store).list().isEmpty())
    }
}
