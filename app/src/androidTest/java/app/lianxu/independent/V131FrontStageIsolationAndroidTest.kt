package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** v131: production runner/ledger/MemoryTools with isolated synthetic SQLite and scripted models. */
class V131FrontStageIsolationAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var database:String
    private lateinit var store:Store
    private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault
    private lateinit var scope:CoroutineScope
    private lateinit var configA:ModelConfig
    private lateinit var configB:ModelConfig
    private lateinit var configC:ModelConfig

    @Before fun setup()=runBlocking {
        database="v131-isolation-${System.nanoTime()}.db"
        store=Store(context,database)
        store.add(listOf(Friend("a","甲","合成角色"),Friend("b","乙","合成角色")),false)
        repo=ProcessingRepository(store)
        vault=ModelVault(context,"v131-isolation-${System.nanoTime()}",store)
        configA=ModelConfig("chat-a","合成A","custom","https://example.invalid/v1","model-a",128000,2048)
        configB=ModelConfig("chat-b","合成B","custom","https://example.invalid/v1","model-b",128000,2048)
        configC=ModelConfig("other-c","合成C","custom","https://example.invalid/v1","model-c",128000,2048)
        vault.save(configA,"synthetic-key-a")
        vault.save(configB,"synthetic-key-b")
        vault.save(configC,"synthetic-key-c")
        vault.setPurpose(ModelPurpose.CHAT,configA.id)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    }

    @After fun close():Unit=runBlocking {
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching{vault.list().forEach{vault.delete(it.id)}}
        store.close();context.deleteDatabase(database)
        Unit
    }

    private fun runner(client:TextChatClient,displayReplies:Boolean=false,isReading:((String)->Boolean)?=null)=
        ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{}, {},
            displayReplies=displayReplies,isReadingChat=isReading)

    private suspend fun until(timeout:Long=15_000,predicate:suspend()->Boolean) {
        withTimeout(timeout){while(!predicate())delay(20)}
    }

    private suspend fun send(r:ConversationRunner,role:String,text:String)=withContext(Dispatchers.Main){
        assertTrue(r.send(role,text){})
    }

    private fun scripted(reply:String,onChat:suspend(ModelConfig,TextChatRequest)->Unit={_,_->})=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            syntheticCompanionStage(request)?.let{return it}
            onChat(config,request)
            return TextChatResult.Success(reply)
        }
    }

    @Test fun defaultSwitchDuringDelayedWaitUsesOriginalModelAndCompletes()=runBlocking {
        store.savePreference(ReplyDelay.KEY,"2")
        val seen=Collections.synchronizedList(mutableListOf<String>())
        val r=runner(scripted("延迟后的回复"){c,_->seen+=c.id})
        send(r,"a","延迟等待原话")
        until(5_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.PENDING}
        vault.setPurpose(ModelPurpose.CHAT,configB.id)
        vault.save(configC.copy(modelId="model-c-edited"),"synthetic-key-c-edited")
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.COMPLETED}
        val done=ChatLedger(store).all().single()
        assertEquals(configA.id,done.configId)
        assertTrue("delayed reply must stay on bound config A: $seen",seen.isNotEmpty()&&seen.all{it==configA.id})
        assertEquals("延迟后的回复",store.messages().single{!it.mine}.text)
    }

    @Test fun defaultSwitchAndUnrelatedEditsDuringGenerationCompleteOnOriginalModel()=runBlocking {
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val seen=Collections.synchronizedList(mutableListOf<String>())
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                seen+=config.id;entered.complete(Unit);release.await()
                return TextChatResult.Success("原模型生成回复")
            }
        }
        val r=runner(client)
        send(r,"a","生成中的原话")
        withTimeout(10_000){entered.await()}
        vault.setPurpose(ModelPurpose.CHAT,configB.id)
        vault.save(configC.copy(modelId="model-c-other"),"synthetic-key-c-other")
        vault.save(configC.copy(modelId="model-c-other"),"synthetic-key-c-key-only")
        release.complete(Unit)
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.COMPLETED}
        val done=ChatLedger(store).all().single()
        assertEquals(TurnState.COMPLETED,done.state);assertNull(done.failure)
        assertEquals(configA.id,done.configId)
        assertTrue("generation must keep using A: $seen",seen.isNotEmpty()&&seen.all{it==configA.id})
        assertEquals("原模型生成回复",store.messages().single{!it.mine}.text)
    }

    @Test fun editingUsedModelDuringGenerationStillRejects()=runBlocking {
        val r=runner(scripted("不会保存的回复"){_,_->vault.save(configA.copy(modelId="model-a-edited"),"synthetic-key-a-edited")})
        send(r,"a","生成中编辑 A")
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.FAILED}
        val failed=ChatLedger(store).all().single()
        assertEquals(ChatFailure.SOURCE_CHANGED,failed.failure);assertNull(failed.assistantMessageId)
        assertTrue(store.messages().none{!it.mine})
    }

    @Test fun deletingUsedModelDuringGenerationStillRejects()=runBlocking {
        val r=runner(scripted("不会保存的回复"){_,_->vault.delete(configA.id)})
        send(r,"a","生成中删除 A")
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.FAILED}
        val failed=ChatLedger(store).all().single()
        assertEquals(ChatFailure.SOURCE_CHANGED,failed.failure);assertNull(failed.assistantMessageId)
    }

    @Test fun slowPlaybackSurvivesDefaultSwitchAndUnrelatedModelEdits()=runBlocking {
        val body="慢放第一段\n\n慢放第二段\n\n慢放第三段"
        val r=runner(scripted(body),displayReplies=true)
        send(r,"a","慢放测试原话")
        until(15_000){
            val t=ChatLedger(store).all().singleOrNull()?:return@until false
            ChatLedger(store).hasReceived(t.id,t.attempt)&&withContext(Dispatchers.Main){r.previews["a"]?.bubbles?.size==3}
        }
        val turn=ChatLedger(store).all().single()
        vault.setPurpose(ModelPurpose.CHAT,configB.id)
        vault.save(configC.copy(modelId="model-c-slow"),"synthetic-key-c-slow")
        withContext(Dispatchers.Main){r.acknowledge("a",turn.id,turn.attempt,1)}
        delay(120)
        vault.save(configC.copy(modelId="model-c-slow-2"),"synthetic-key-c-slow-2")
        withContext(Dispatchers.Main){r.acknowledge("a",turn.id,turn.attempt,2)}
        withContext(Dispatchers.Main){r.acknowledge("a",turn.id,turn.attempt,3)}
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.COMPLETED}
        val done=ChatLedger(store).all().single()
        assertEquals(TurnState.COMPLETED,done.state);assertNull(done.failure)
        assertEquals(body,store.messages().single{!it.mine}.text)
    }

    private suspend fun savePendingReceipt(role:String,text:String) {
        val old=ChatLedger(store,"cold-old-session")
        val companion=CompanionRepository(store){System.currentTimeMillis()}
        companion.checkContinuity(CompanionRuntime.owner)
        companion.beginInput(role)
        val turn=old.begin(role,text,configA.id)
        val reply=ReceivedChatReply(listOf("冷恢复第一段","冷恢复第二段"),"",old.context(turn.id).stamp,
            repo.referenceStamp(store.readableDatabase,role),stableDigest(configA.toString()),companion.snapshot(role),
            ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
            ReceivedMemoryEffects(emptyMap(),0,stableDigest(com.google.gson.Gson().toJson(repo.memoryRules(store.readableDatabase)))),false)
        assertTrue(old.saveReceived(turn,reply,ChatAttemptLease()){true})
    }

    @Test fun coldRestoreSurvivesDefaultSwitchAndUnrelatedEdit()=runBlocking {
        savePendingReceipt("a","冷恢复原话")
        vault.setPurpose(ModelPurpose.CHAT,configB.id)
        vault.save(configC.copy(modelId="model-c-cold"),"synthetic-key-c-cold")
        val noNetwork=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=error("unexpected network")}
        val r=runner(noNetwork,displayReplies=false)
        withContext(Dispatchers.Main){r.restoreReceived()}
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.COMPLETED}
        val done=ChatLedger(store).all().single()
        assertEquals(TurnState.COMPLETED,done.state);assertEquals(configA.id,done.configId)
        assertEquals("冷恢复第一段\n\n冷恢复第二段",store.messages().single{!it.mine}.text)
    }

    @Test fun coldRestoreRejectsIncompatibleEditedUsedConfig()=runBlocking {
        savePendingReceipt("a","冷恢复兼容性原话")
        vault.save(configA.copy(modelId="model-a-cold-edited"),"synthetic-key-a-cold-edited")
        val noNetwork=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=error("unexpected network")}
        val r=runner(noNetwork,displayReplies=false)
        withContext(Dispatchers.Main){r.restoreReceived()}
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.FAILED}
        val failed=ChatLedger(store).all().single()
        assertEquals(ChatFailure.SOURCE_CHANGED,failed.failure);assertNull(failed.assistantMessageId)
    }

    @Test fun contactAndMemoryToolSwitchesDuringGenerationAndSlowPlaybackKeepReply()=runBlocking {
        val baseRules=repo.memoryRules().first
        repo.saveMemoryRules(baseRules.copy(proactiveRecall=true,immediateWrite=true))
        val companion=CompanionRepository(store){System.currentTimeMillis()}
        companion.setPolicy("a",true,"test")
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                entered.complete(Unit);release.await()
                return TextChatResult.Success("开关第一段\n\n开关第二段")
            }
        }
        val r=runner(client,displayReplies=true)
        val dataEpoch=AppMutationGate.dataEpoch()
        send(r,"a","开关切换中的原话")
        withTimeout(10_000){entered.await()}
        companion.setPolicy("a",false,"test");companion.setPolicy("a",true,"test")
        repo.saveMemoryTools(recall=false,write=false);repo.saveMemoryTools(recall=true,write=true)
        release.complete(Unit)
        until(15_000){
            val t=ChatLedger(store).all().singleOrNull()?:return@until false
            ChatLedger(store).hasReceived(t.id,t.attempt)&&withContext(Dispatchers.Main){r.previews["a"]?.bubbles?.size==2}
        }
        val turn=ChatLedger(store).all().single()
        companion.setPolicy("a",false,"test");companion.setPolicy("a",true,"test")
        repo.saveMemoryTools(recall=false,write=false);repo.saveMemoryTools(recall=true,write=true)
        withContext(Dispatchers.Main){r.acknowledge("a",turn.id,turn.attempt,1)}
        withContext(Dispatchers.Main){r.acknowledge("a",turn.id,turn.attempt,2)}
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.COMPLETED}
        val done=ChatLedger(store).all().single()
        assertEquals(TurnState.COMPLETED,done.state);assertNull(done.failure)
        assertEquals("开关第一段\n\n开关第二段",store.messages().single{!it.mine}.text)
        assertEquals("model/policy/memory switches must not advance dataEpoch",dataEpoch,AppMutationGate.dataEpoch())
    }

    @Test fun deletingPriorMessageOrRevokingAiDuringGenerationStillRejects()=runBlocking {
        for(mode in listOf("delete","revokeAi")){
            val role=if(mode=="delete")"a" else "b"
            val prior=ChatLedger(store).begin(role,"先前合成原话",configA.id)
            assertTrue(ChatLedger(store).finish(prior.id,prior.attempt,"先前合成回复"))
            val r=runner(scripted("迟到回复"){_,_->
                if(mode=="delete"){
                    val plan=SourceChanges(repo).previewChatDeletion(role,setOf(prior.userMessageId))
                    SourceChanges(repo).confirmChatDeletion(plan,false)
                }else{
                    store.writableDatabase.execSQL("INSERT OR REPLACE INTO companion_blocks(role,source_id) VALUES(?,?)",arrayOf<Any>(role,prior.userMessageId))
                }
            })
            send(r,role,"$mode 当前原话")
            until(15_000){ChatLedger(store).all().firstOrNull{it.friendId==role&&it.userMessageId!=prior.userMessageId}?.state==TurnState.FAILED}
            val failed=ChatLedger(store).all().first{it.friendId==role&&it.userMessageId!=prior.userMessageId}
            assertEquals(mode,ChatFailure.SOURCE_CHANGED,failed.failure);assertNull(failed.assistantMessageId)
        }
    }

    @Test fun writeRevokedBeforeCommitDropsOnlyStagedMemoryAndAppointmentLinkButKeepsReplyAndResearch()=runBlocking {
        val input="我喜欢喝乌龙茶"
        repo.saveMemoryRules(repo.memoryRules().first.copy(proactiveRecall=true,immediateWrite=true))
        val now=System.currentTimeMillis()
        val companion=CompanionRepository(store){now}
        companion.setPolicy("a",true,"test")
        val policyVersion=companion.snapshot("a").policyVersion
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a",input,configA.id)
        val tasks=ResearchTasks(store)
        val target=ResearchTarget("search","搜索","test")
        val write=ChatToolCall("w1","agent_memory_update",JSONObject().put("op","add").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content","喜欢喝乌龙茶").put("quote",input).toString())
        val appointment=ChatToolCall("a1",AppointmentTool.NAME,JSONObject().put("action","set").put("mode","remind").put("repeat","none").put("content","提醒喝茶").put("when","10分钟后").put("memory_id","M1").toString())
        val lookup=ChatToolCall("r1",ResearchRuntime.TOOL,JSONObject().put("question","博物馆几点开门").put("source","search").toString())
        val calls=listOf(write,appointment,lookup)
        val tools=MemoryTools(repo,turn,input,repo.references("a",input,turn.userMessageId),contactChanged={},contactTime=now,contactScheduling=true,contactPolicyVersion=policyVersion,researchTargets={listOf(target)},research={q,t,_->
            val taskId=requireNotNull(tasks.submitInline(turn,q,t.id,"stamp","v131-test-owner"){true})
            ResearchInlineResult(taskId,target.id,"stamp",q,input,"ok",queries=listOf(q),fresh=true,
                sources=listOf(ResearchInlineSource("资料","https://example.invalid/doc","周一闭馆，周二到周日九点开门。")),
                evidence=listOf(ResearchEvidence("资料","https://example.invalid/doc","周一闭馆，周二到周日九点开门。")),
                material="[刚查到的公开资料]\n周一闭馆，周二到周日九点开门。")
        }){true}
        var requests=0
        var stagedWriteOk=false;var stagedAppointmentOk=false;var researchOk=false
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                requests++
                if(requests==1)return TextChatResult.Success("",calls)
                val at=request.messages.indexOfFirst{it.toolCalls==calls}
                assertTrue(at>=0)
                val results=request.messages.drop(at+1).takeWhile{it.role=="tool"}
                assertEquals(calls.map{it.id},results.map{it.toolCallId})
                val outputs=results.map{JSONObject(it.content)}
                stagedWriteOk=outputs[0].getBoolean("success")&&outputs[0].optString("status")=="staged_until_reply_commit"
                stagedAppointmentOk=outputs[1].getBoolean("success")
                researchOk=outputs[2].getBoolean("success")&&outputs[2].optString("status")=="ok"
                return TextChatResult.Success("记下了，也查到了周一闭馆。")
            }
        }
        val result=tools.run(configA,"synthetic",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=2048),transport,onToolActivity={ledger.recordActivity(turn.id,turn.attempt,it)}) as TextChatResult.Success
        assertEquals(2,requests);assertTrue(stagedWriteOk);assertTrue(stagedAppointmentOk);assertTrue(researchOk)
        repo.saveMemoryTools(recall=true,write=false)
        var memorySaved=true
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={db->
            val saved=tools.commit(db);memorySaved=saved
            ChatToolJournal.settle(db,turn.id,turn.attempt,committed=true,recordSaved=false,memorySaved=saved)
        },displayReasoning=""){true})
        assertFalse("withdrawn write switch must report memorySaved=false",memorySaved)
        assertTrue(repo.memories("a").isEmpty())
        val done=ledger.all().single()
        assertEquals("记下了，也查到了周一闭馆。",store.message(requireNotNull(done.assistantMessageId))?.text)
        val appointmentRow=store.readableDatabase.rawQuery("SELECT memory_id,state FROM companion_opportunities WHERE role='a' AND kind='remind'",null).use{
            check(it.moveToFirst());(if(it.isNull(0))null else it.getString(0)) to it.getString(1)
        }
        assertNull("staged appointment must be unlinked from dropped memory",appointmentRow.first)
        val task=tasks.list().single{it.turn==turn.id}
        assertEquals("done",task.state);assertEquals(done.assistantMessageId,task.message)
        val memoryReceipt=done.toolActivities.firstOrNull{it.tool=="agent_memory_update"}
        assertTrue(memoryReceipt!=null&&memoryReceipt.state=="failed")
    }

    @Test fun memoryRecallEnabledMidTurnCannotExpandOfferedTools()=runBlocking {
        repo.saveMemoryRules(repo.memoryRules().first.copy(proactiveRecall=false,immediateWrite=false))
        val input="不许扩权测试"
        val turn=ChatLedger(store).begin("a",input,configA.id)
        val target=ResearchTarget("search","搜索","test")
        val tools=MemoryTools(repo,turn,input,repo.references("a",input,turn.userMessageId),researchTargets={listOf(target)},research={_,_,_->error("research must not run")}){true}
        var calls=0
        val requests=mutableListOf<TextChatRequest>()
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                requests+=request;calls++
                if(calls==1){
                    assertTrue(request.tools.any{toolNameOf(it)==ResearchRuntime.TOOL})
                    assertTrue(request.tools.none{toolNameOf(it) in CompanionRecallBudget.readNames})
                    repo.saveMemoryTools(recall=true,write=false)
                    return TextChatResult.Success("",listOf(ChatToolCall("r1","agent_history_search","{\"query\":\"garden\"}"),ChatToolCall("r2","agent_history_read","{\"message_id\":\"1\"}")))
                }
                assertTrue(request.tools.any{toolNameOf(it)==ResearchRuntime.TOOL})
                assertTrue("enabled later must not expand this turn",request.tools.none{toolNameOf(it) in CompanionRecallBudget.readNames})
                val outputs=request.messages.filter{it.role=="tool"}.map{JSONObject(it.content)}
                assertEquals(2,outputs.size)
                assertTrue(outputs.all{it.optBoolean("success")==false&&it.optString("error")=="tool_unavailable"})
                return TextChatResult.Success("最终正文")
            }
        }
        val result=tools.run(configA,"synthetic",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=2048),transport)
        assertTrue(result is TextChatResult.Success);assertEquals("最终正文",(result as TextChatResult.Success).text)
        assertEquals(2,calls)
        assertEquals(0,tools.completedReads)
    }

    @Test fun policyOffCancelsQueuedContactAndStaleAppointmentOrFollowupCannotBackfill()=runBlocking {
        val now=1_000_000L
        store.savePreference(ContactSchedule.FOLLOW,"1")
        val companion=CompanionRepository(store){now}
        companion.setPolicy("a",true,"test")
        val oldVersion=companion.snapshot("a").policyVersion
        val turn=ChatLedger(store).begin("a","约定合成原话",configA.id)
        val setArgs=JSONObject().put("action","set").put("mode","remind").put("repeat","none").put("content","旧约会").put("when","10分钟后")
        AppointmentTool.run(repo,turn,setArgs,now,{null},emptySet(),oldVersion,active={true})
        fun state(id:String)=store.readableDatabase.rawQuery("SELECT state FROM companion_opportunities WHERE id=?",arrayOf(id)).use{it.moveToFirst();it.getString(0)}
        val queued=store.readableDatabase.rawQuery("SELECT id FROM companion_opportunities WHERE role='a' AND kind='remind' AND state='queued'",null).use{check(it.moveToFirst());it.getString(0)}
        companion.setPolicy("a",false,"test")
        assertEquals("cancelled",state(queued))
        companion.setPolicy("a",true,"test")
        assertEquals("cancelled",state(queued))
        val newVersion=companion.snapshot("a").policyVersion
        assertTrue(newVersion>oldVersion)
        // Old version snapshot must never create appointments or followups after off->on.
        val staleArgs=JSONObject().put("action","set").put("mode","remind").put("repeat","none").put("content","迟到约会").put("when","15分钟后")
        var staleRejected=false
        try{AppointmentTool.run(repo,turn,staleArgs,now,{null},emptySet(),oldVersion,active={true})}catch(_:Exception){staleRejected=true}
        assertTrue("stale policyVersion must reject old appointment",staleRejected)
        repo.tx{db->ContactSchedule.followup(db,turn,25,now,oldVersion)}
        assertEquals(1,store.readableDatabase.rawQuery("SELECT count(*) FROM companion_opportunities WHERE role='a'",null).use{it.moveToFirst();it.getInt(0)})
        // Current version still schedules normally.
        AppointmentTool.run(repo,turn,staleArgs,now,{null},emptySet(),newVersion,active={true})
        repo.tx{db->ContactSchedule.followup(db,turn,25,now,newVersion)}
        assertEquals(1,store.readableDatabase.rawQuery("SELECT count(*) FROM companion_opportunities WHERE role='a' AND kind='followup'",null).use{it.moveToFirst();it.getInt(0)})
        assertEquals(2,store.readableDatabase.rawQuery("SELECT count(*) FROM companion_opportunities WHERE role='a' AND kind='remind'",null).use{it.moveToFirst();it.getInt(0)})
    }
}
