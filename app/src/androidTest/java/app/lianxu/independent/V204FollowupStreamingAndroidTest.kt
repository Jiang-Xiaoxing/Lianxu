package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.CopyOnWriteArrayList

/** v2.0.4 inline trailing followup tag through real streaming delivery, switch and storage. */
class V204FollowupStreamingAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store;private lateinit var repo:ProcessingRepository;private lateinit var vault:ModelVault
    private lateinit var scope:CoroutineScope;private lateinit var name:String
    private val config=ModelConfig("fixture","合成模型","custom","https://example.invalid/v1","fixture",64000,4096,streamReplies=true)

    @Before fun setup():Unit=runBlocking{
        name="v204-follow-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store)
        vault=ModelVault(context,name,store);vault.save(config,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        store.add(listOf(Friend("a","合成甲","角色"),Friend("b","合成乙","角色")),false)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        store.savePreference(QuietHours.KEY,QuietHours(enabled=false).encode())
        Unit
    }
    @After fun cleanup():Unit=runBlocking{
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching{vault.list().forEach{vault.delete(it.id)}}
        store.close();context.deleteDatabase("$name.db")
        Unit
    }
    private class StreamClient(private val flow:()->String):TextChatClient {
        val requests=CopyOnWriteArrayList<TextChatRequest>()
        @Volatile var chunks:List<String> = emptyList()
        @Volatile var entered=CompletableDeferred<Unit>()
        @Volatile var release=CompletableDeferred<Unit>()
        fun arm(parts:List<String>){chunks=parts;entered=CompletableDeferred();release=CompletableDeferred()}
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            requests+=request
            return TextChatResult.Success(flow())
        }
        override suspend fun streamEvents(config:ModelConfig,key:String,request:TextChatRequest,onEvent:suspend(TextStreamEvent)->Unit):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            requests+=request
            for(chunk in chunks)onEvent(TextStreamEvent.Content(chunk))
            entered.complete(Unit)
            release.await()
            return TextChatResult.Success(flow())
        }
    }
    private fun runner(client:TextChatClient)=ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
    private suspend fun idle(r:ConversationRunner,role:String){withTimeout(15000){while(role in r.sending)delay(10)}}
    private suspend fun done(role:String)=withTimeout(15000){
        while(true){val t=ChatLedger(store).all().lastOrNull{it.friendId==role};if(t!=null&&t.state!=TurnState.PENDING)return@withTimeout t;delay(10)}
        error("unreachable")
    }

    @Test fun inlineStreamingTagIsStrippedFromPreviewAndSavedSchedulesAndSwitchOffSuppresses()=runBlocking{
        val core=CompanionRepository(store)
        core.setPolicy("a",true,"test");core.setPolicy("b",true,"test")
        store.savePreference(ContactSchedule.FOLLOW,"1")
        var wire="今天有点累 [[lx-followup:30]]"
        val client=StreamClient{wire}
        val r=runner(client)
        client.arm(listOf("今天","有点累 ","[[lx-follow","up:30]]"))
        val start=AppServices.companionClock()
        assertTrue(r.send("a","那你今天先休息一下"){});withTimeout(5000){client.entered.await()}
        assertTrue(r.previews["a"]?.text.orEmpty().contains("今天有点累"))
        assertFalse("preview must not leak protocol marker",r.previews["a"]?.text.orEmpty().contains("lx-followup"))
        client.release.complete(Unit);idle(r,"a")
        val turnA=done("a");assertEquals(TurnState.COMPLETED,turnA.state)
        val savedA=store.messages().single{it.friendId=="a"&&!it.mine}
        assertEquals("今天有点累",savedA.text)
        assertFalse(savedA.text.contains("[[lx-followup"))
        val queued=core.queuedForRole("a").single{it.kind=="followup"}
        assertEquals("queued",queued.state)
        assertTrue(queued.notBefore-30*60_000L in start..AppServices.companionClock())
        assertTrue("enabled followup guide is sent",client.requests.any{request->request.messages.any{FollowupTail.INSTRUCTION in it.content}})

        store.savePreference(ContactSchedule.FOLLOW,"0")
        wire="等会儿再聊[[lx-followup:45]]"
        client.arm(listOf("等会儿再聊","[[lx-followup:45]]"))
        val beforeB=client.requests.size
        assertTrue(r.send("b","我先去忙"){});withTimeout(5000){client.entered.await()}
        client.release.complete(Unit);idle(r,"b")
        val turnB=done("b");assertEquals(TurnState.COMPLETED,turnB.state)
        val savedB=store.messages().single{it.friendId=="b"&&!it.mine}
        assertEquals("等会儿再聊",savedB.text)
        assertTrue(core.queuedForRole("b").none{it.kind=="followup"})
        val requestB=client.requests.drop(beforeB).last()
        assertFalse("disabled followup guide is absent",requestB.messages.any{FollowupTail.INSTRUCTION in it.content})
    }

    @Test fun silentWriteUnshownMultiBubbleRecoveredFromFollowupOnlyHop()=runBlocking{
        val core=CompanionRepository(store)
        core.setPolicy("a",true,"test")
        store.savePreference(ContactSchedule.FOLLOW,"1")
        repo.saveMemoryTools(true,true)
        val input="我最近喜欢喝桂花乌龙"
        val prose="记下啦。\n\n下次聊到茶我肯定记得。"
        var step=0
        val start=AppServices.companionClock()
        val client=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++step){
                    1->TextChatResult.Success(prose,listOf(ChatToolCall("w1","agent_memory_update",
                        """{"op":"add","category":"PREFERENCE_BOUNDARY","about":"USER","content":"$input","quote":"$input"}""")))
                    2->TextChatResult.Success("[[lx-followup:90]]")
                    else->error("unexpected step $step")
                }
            }
            override suspend fun streamEvents(config:ModelConfig,key:String,request:TextChatRequest,onEvent:suspend(TextStreamEvent)->Unit):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++step){
                    1->{
                        // Stream text chunks so previews exist, but do NOT wait for UI confirmation (late-confirm unshown hop).
                        onEvent(TextStreamEvent.Content("记下啦。\n\n"))
                        onEvent(TextStreamEvent.Content("下次聊到茶我肯定记得。"))
                        TextChatResult.Success(prose,listOf(ChatToolCall("w1","agent_memory_update",
                            """{"op":"add","category":"PREFERENCE_BOUNDARY","about":"USER","content":"$input","quote":"$input"}""")))
                    }
                    2->{
                        onEvent(TextStreamEvent.Content("[[lx-follow"))
                        onEvent(TextStreamEvent.Content("up:90]]"))
                        TextChatResult.Success("[[lx-followup:90]]")
                    }
                    else->error("unexpected step $step")
                }
            }
        }
        val r=runner(client)
        assertTrue(r.send("a",input){})
        idle(r,"a")
        val turn=done("a")
        assertEquals(turn.failure.toString()+turn.failureDetail,TurnState.COMPLETED,turn.state)
        val saved=store.messages().single{it.friendId=="a"&&!it.mine}
        assertEquals(prose,saved.text)
        assertFalse(saved.text.contains("[[lx-followup"))
        assertEquals(listOf(input),repo.memories("a").map{it.text})
        val receipt=turn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",receipt.state)
        assertEquals("",receipt.before)
        val queued=core.queuedForRole("a").single{it.kind=="followup"}
        assertEquals("queued",queued.state)
        assertTrue(queued.notBefore-90*60_000L in start..AppServices.companionClock())
    }
}
