package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

/** Isolated store and fake transport; exercises the real reply/tool loop, never a provider. */
class ForgetReplyAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store;private lateinit var repo:ProcessingRepository;private lateinit var core:CompanionRepository
    private lateinit var vault:ModelVault;private lateinit var scope:CoroutineScope;private lateinit var name:String
    private val oldText="合成旧事：我喜欢紫色风筝"
    private val input="请忘记我喜欢紫色风筝这件事。我们继续聊今天的天气吧。"
    private var target=0L
    @Before fun setup()=runBlocking {
        name="forget-reply-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store);core=CompanionRepository(store)
        store.add(listOf(Friend("a","合成甲","成年合成角色")),false);repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        vault=ModelVault(context,name);vault.save(ModelConfig("fake","合成模型","custom","https://example.invalid","fake",64000,4096),"synthetic-only");vault.setPurpose(ModelPurpose.CHAT,"fake")
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val ledger=ChatLedger(store);val t=ledger.begin("a",oldText,"fake");target=t.userMessageId
        val head=core.snapshot("a");val p=ExperienceProposal(quote=oldText,memory=oldText)
        assertTrue(core.accept(t,p,head){true});assertTrue(ledger.finish(t.id,t.attempt,"听到了"));repo.tx{core.finish(it,t,head,p)}
        val evidence=MemoryEvidence(SourceRef("a",target,1),"user",oldText,oldText,System.currentTimeMillis(),"Asia/Shanghai")
        repo.tx{repo.saveMemory(it,StoredMemory("old","a",MemoryCategory.STATE_FACT,oldText,evidence=listOf(evidence),about=MemoryAbout.USER))}
    }
    @After fun close()=runBlocking {
        scope.coroutineContext.job.cancelAndJoin();vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db");Unit
    }
    private fun runner(reply:suspend(TextChatRequest)->TextChatResult):ConversationRunner {
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=reply(request)}
        return ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
    }
    private fun result(request:TextChatRequest,name:String)=request.messages.lastOrNull{it.role=="tool"&&it.name==name}?.let{JSONObject(it.content)}
    private fun outcome(request:TextChatRequest,success:Boolean):String {
        val system=request.messages.filter{it.role=="system"}.joinToString("\n"){it.content}
        assertEquals(if(success)1 else 0,Regex.fromLiteral(ControlPresentation.LABEL).findAll(system).count())
        assertFalse(system.contains(ControlPresentation.NOT_COMPLETED))
        assertFalse(system.contains("本轮已执行工具回执"));assertFalse(system.contains("\"status\":\"applied\""))
        return system
    }
    @Test fun ordinaryReplyHasNoControlReferenceOrCapsule()=runBlocking {
        val words="今天想聊聊散步的事。";var calls=0
        val r=runner{request->calls++;assertEquals(words,request.latestUserText());outcome(request,false);assertFalse(request.tools.toString().contains("companion_memory_control"));assertNull(result(request,"companion_memory_control"));TextChatResult.Success("好，想去哪里走走？")}
        assertTrue(r.send("a",words){});val t=finished(r)
        assertEquals(TurnState.COMPLETED,t.state);assertEquals(1,calls);assertTrue(t.toolActivities.isEmpty())
        assertEquals(words,store.messages().single{it.id==t.userMessageId}.text)
    }
    private suspend fun finished(r:ConversationRunner,attempt:Int=1)=withTimeout(10000){
        while(true){val t=ChatLedger(store).all().last();if(t.userMessageId!=target&&t.attempt==attempt&&t.state!=TurnState.PENDING&&"a" !in r.sending)return@withTimeout t;delay(10)}
        error("unreachable")
    }
    private suspend fun cachedResult(action:String,words:String,expected:String){
        val ledger=ChatLedger(store);val t=ledger.begin("a",words,"fake")
        val p=ExperienceProposal(control=action,controlChecked=true,controlAuthorized=true,controlIntent=action,requestQuote=words,controlQuote=words,targets=listOf(target))
        repo.tx{db->db.execSQL("INSERT INTO companion_sources(role,source_id,revision,created,proposal,committed) VALUES(?,?,?,?,?,0)",arrayOf<Any>("a",t.userMessageId,1,System.currentTimeMillis(),core.gson.toJson(p)))};ledger.fail(t.id,t.attempt,ChatFailure.NETWORK)
        var calls=0;val r=runner{request->calls++;assertEquals(words,request.latestUserText());assertTrue(outcome(request,true).contains(expected));TextChatResult.Success("好，接着聊。")}
        r.retry(ledger.all().last());assertEquals(TurnState.COMPLETED,finished(r,2).state);assertEquals(1,calls)
    }
    @Test fun cachedCorrectionDoesNotClaimNewMemoryWasWritten()=runBlocking {cachedResult("correct","更正之前那件事，我现在不喜欢了","以实际写入结果为准")}
    @Test fun cachedStopReminderDoesNotClaimTheExperienceWasForgotten()=runBlocking {cachedResult("stop_reminding","别再提醒那件事了","这次没有执行遗忘")}
}
