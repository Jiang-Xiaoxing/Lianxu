package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

/** Isolated SQLite and production runner/tool transactions with a synthetic client; never HTTP. */
class CorrectionWriteCommitAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var name:String;private lateinit var store:Store;private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault;private lateinit var scope:CoroutineScope;private lateinit var runner:ConversationRunner
    private var sequence=0
    private lateinit var respond:suspend(TextChatRequest)->TextChatResult
    private val old="我长期喜欢桂花乌龙"
    private val fresh="我其实长期喜欢茉莉白茶"
    private val input="更正旧偏好，$fresh，请停用旧来源并记住新偏好"
    private val client=object:TextChatClient {
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=respond(request)
    }
    @Before fun prepare():Unit=runBlocking {
        name="correction-commit-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store)
        store.add(listOf(Friend("a","合成角色","仅测试")),false)
        store.savePreference(MemoryRules.KEY,MemoryRules(recentRounds=40,summaryRounds=20,immediateWrite=true).json().put("version",1).toString())
        vault=ModelVault(context,name,store)
        vault.save(ModelConfig("fake","Synthetic","custom","https://example.invalid/v1","fake",64000,4096),"synthetic-only")
        vault.setPurpose(ModelPurpose.CHAT,"fake")
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        runner=ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
    }
    @After fun close():Unit=runBlocking {
        scope.cancel();scope.coroutineContext[Job]?.join()
        vault.list().forEach{vault.delete(it.id)};store.close();assertTrue(context.deleteDatabase("$name.db"));assertFalse(context.getDatabasePath("$name.db").exists());Unit
    }
    private fun call(name:String,args:JSONObject):TextChatResult=TextChatResult.Success("",listOf(ChatToolCall("call-${++sequence}",name,args.toString())))
    private fun add(content:String,quote:String=content,evidence:String="S1")=call("agent_memory_update",JSONObject().put("op","add").put("content",content)
        .put("quote",quote).put("evidence",JSONArray().put(evidence)).put("category","PREFERENCE_BOUNDARY").put("about","USER"))
    private fun control(action:String,target:Long,quote:String)=call("companion_memory_control",JSONObject().put("action",action).put("targets",JSONArray().put(target)).put("quote",quote).put("authorization","current_direct_request"))
    private fun result(request:TextChatRequest,name:String)=JSONObject(request.messages.last{it.role=="tool"&&it.name==name}.content)
    private fun staged(request:TextChatRequest){val r=result(request,"agent_memory_update");assertTrue(r.getBoolean("success"));assertEquals("staged_until_reply_commit",r.getString("status"))}
    private suspend fun until(predicate:suspend()->Boolean)=withTimeout(15000){while(!predicate())delay(10)}
    private suspend fun send(text:String):ChatTurn {
        val count=ChatLedger(store).all().size
        withContext(Dispatchers.Main){assertTrue(runner.send("a",text){})}
        until{val turns=ChatLedger(store).all();turns.size==count+1&&turns.last().state!=TurnState.PENDING&&withContext(Dispatchers.Main){"a" !in runner.sending}}
        return ChatLedger(store).all().last()
    }
    private suspend fun seed():Long {
        var step=0;respond={request->if(step++==0)add(old)else{staged(request);TextChatResult.Success("记下了")}}
        val turn=send(old);assertEquals(TurnState.COMPLETED,turn.state)
        assertEquals(old,repo.memories("a").single{it.valid}.text)
        return turn.userMessageId
    }
    private suspend fun reminderFromStage(duplicate:Boolean,fail:Boolean=false){
        val core=CompanionRepository(store)
        core.setPolicy("a",true,CompanionRuntime.owner)
        var step=0
        var provisional:String?=null
        respond={request->
            when{
                step++==0 -> add(old)
                duplicate && step==2 -> add(old,"桂花乌龙")
                step==(if(duplicate) 3 else 2) -> {
                    val ref=result(request,"agent_memory_update").getString("memory_id")
                    call(AppointmentTool.NAME,JSONObject().put("action","set").put("when","1小时后").put("content","泡茶").put("memory_id",ref))
                }
                else -> {
                    assertTrue(result(request,AppointmentTool.NAME).getBoolean("success"))
                    provisional=requireNotNull(core.queued().single{it.kind=="remind"}.memoryId)
                    core.checkContinuity(CompanionRuntime.owner)
                    assertEquals(provisional,core.queued().single{it.kind=="remind"}.memoryId)
                    if(fail)TextChatResult.Failure(ChatFailure.NETWORK) else TextChatResult.Success("安排好了")
                }
            }
        }
        val turn=send(old)
        val reminder=core.queued().single{it.kind=="remind"}
        if(fail){
            assertEquals(TurnState.FAILED,turn.state);assertNull(reminder.memoryId);assertTrue(repo.memories("a").isEmpty())
        }else{
            assertEquals(TurnState.COMPLETED,turn.state)
            val m=repo.memories("a").single()
            assertEquals(m.id,reminder.memoryId)
            if(duplicate)assertNotEquals(provisional,m.id) else assertEquals(provisional,m.id)
            repo.tx{repo.saveMemory(it,m.copy(life=MemoryLife.COMPLETED,version=m.version+1))}
            assertTrue(core.queued().none{it.id==reminder.id})
        }
    }
    @Test fun stagedMemoryBindsAndCompletionCancelsReminder()=runBlocking{reminderFromStage(false)}
    @Test fun repeatedFactBindsToFinalMemory()=runBlocking{reminderFromStage(true)}
    @Test fun failedReplyClearsProvisionalBinding()=runBlocking{reminderFromStage(false,true)}
    @Test fun retiredControlCannotInvalidateAnExistingMemoryOrCommitAPartialWrite():Unit=runBlocking{
        val target=seed()
        var step=0
        respond={request->
            assertFalse("companion_memory_control" in request.tools.toString())
            if(step++==0)add(fresh) else control("correct",target,input)
        }
        val turn=send(input)
        assertEquals(TurnState.FAILED,turn.state)
        assertEquals(ChatFailure.TOOLS_UNAVAILABLE,turn.failure)
        assertEquals(old,repo.memories("a").single{it.valid}.text)
        assertTrue(repo.candidates("a").none{it.valid})
        assertTrue(turn.toolActivities.none{it.tool=="agent_memory_update" && it.state=="success"})
    }
}
