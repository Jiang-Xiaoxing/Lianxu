package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** v131 final counterexamples: frozen aliases, model-record binding, inline research binding, aux isolation, revoke epochs. */
class V131FinalCounterexampleAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var database:String
    private lateinit var store:Store
    private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault
    private lateinit var scope:CoroutineScope
    private lateinit var configA:ModelConfig
    private lateinit var configB:ModelConfig
    private lateinit var configR:ModelConfig
    private lateinit var configV1:ModelConfig
    private lateinit var configV2:ModelConfig
    private lateinit var configE:ModelConfig
    private var previousSource:ResearchSource?=null

    @Before fun setup()=runBlocking {
        database="v131-final-${System.nanoTime()}.db"
        store=Store(context,database)
        store.add(listOf(Friend("a","甲","合成角色"),Friend("b","乙","合成角色")),false)
        repo=ProcessingRepository(store)
        vault=ModelVault(context,"v131-final-${System.nanoTime()}",store)
        configA=ModelConfig("chat-a","合成A","custom","https://example.invalid/v1","model-a",128000,2048)
        configB=ModelConfig("chat-b","合成B","custom","https://example.invalid/v1","model-b",128000,2048)
        configR=ModelConfig("research-r","合成研究","custom","https://example.invalid/v1","model-r",128000,2048)
        configV1=ModelConfig("vision-1","合成看图一","custom","https://example.invalid/v1","vision-1",128000,1024)
        configV2=ModelConfig("vision-2","合成看图二","custom","https://example.invalid/v1","vision-2",128000,1024)
        configE=ModelConfig("embed","合成向量","custom","https://example.invalid/v1","embed",8000,512,embedding=true)
        for(c in listOf(configA,configB,configR,configV1,configV2,configE))vault.save(c,"synthetic-key-${c.id}")
        vault.setPurpose(ModelPurpose.CHAT,configA.id)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        previousSource=AppServices.researchSource
        ResearchDepot.purge()
    }

    @After fun close():Unit=runBlocking {
        scope.coroutineContext[Job]?.cancelAndJoin()
        AppServices.researchSource=previousSource
        ResearchDepot.purge()
        runCatching{vault.list().forEach{vault.delete(it.id)}}
        store.close();context.deleteDatabase(database)
        Unit
    }

    private fun request(input:String)=TextChatRequest(listOf(WireMessage("system","合成设定"),WireMessage("user",input)),outputLimit=2048)
    private fun runner(client:TextChatClient)=ConversationRunner(scope,store,vault,client,repo,
        MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{}, {})
    private suspend fun send(r:ConversationRunner,text:String)=withContext(Dispatchers.Main){assertTrue(r.send("a",text){})}
    private suspend fun until(timeout:Long=15_000,predicate:suspend()->Boolean){withTimeout(timeout){while(!predicate())delay(20)}}
    private suspend fun completed(input:String="蓝色雨伞的历史"):SourceDialogue {
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a",input,configA.id)
        assertTrue(ledger.finish(turn.id,1,"合成回复"))
        return repo.sources("a").last()
    }
    private fun memory(source:SourceDialogue)=StoredMemory("secret","a",MemoryCategory.PREFERENCE_BOUNDARY,
        "蓝色雨伞常备",about=MemoryAbout.USER,
        evidence=listOf(MemoryEvidence(source.source,"user",source.user.text,source.user.text,source.user.created,source.zone)))

    private fun researchCall(id:String="r1")=ChatToolCall(id,ResearchRuntime.TOOL,
        JSONObject().put("question","开馆时间").put("source","search").toString())

    @Test fun sameBatchRecallAliasIsUnknownUntilNextRequest()=runBlocking {
        repo.saveMemoryRules(MemoryRules(proactiveRecall=true,immediateWrite=true))
        val source=completed()
        repo.tx{repo.saveMemory(it,memory(source))}
        val input="今天天气不错"
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a",input,configA.id)
        // Start with no aliases at all, forcing the recall registration to happen in this same batch.
        val refs=repo.references("a",input,turn.userMessageId).copy(valid=emptyList(),pending=emptyList())
        val tools=MemoryTools(repo,turn,input,refs){true}
        var step=0
        val transport=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++step){
                    1->TextChatResult.Success("",listOf(
                        ChatToolCall("recall","agent_recall_search",JSONObject().put("query","蓝色雨伞").toString()),
                        ChatToolCall("retract-text","agent_memory_update",JSONObject().put("op","retract").put("target_text","蓝色雨伞")
                            .put("quote",input).put("category","PREFERENCE_BOUNDARY").put("about","USER").toString()),
                        ChatToolCall("retract-alias","agent_memory_update",JSONObject().put("op","retract").put("target","M1")
                            .put("quote",input).put("category","PREFERENCE_BOUNDARY").put("about","USER").toString()),
                    ))
                    2->{
                        val outputs=request.messages.filter{it.role=="tool"}.map{JSONObject(it.content)}
                        assertEquals(3,outputs.size)
                        assertTrue(outputs[0].optBoolean("success"))
                        val firstRow=outputs[0].getJSONArray("results").getJSONObject(0)
                        assertFalse("recall output must not include memory_ref",firstRow.has("memory_ref"))
                        assertFalse("recall output must not include raw id",firstRow.has("id"))
                        assertFalse("recall output must not mention memory_ref",outputs[0].toString().contains("memory_ref"))
                        assertEquals("UNKNOWN_TARGET",outputs[1].optString("error"))
                        assertEquals("UNKNOWN_TARGET",outputs[2].optString("error"))
                        TextChatResult.Success("",listOf(
                            ChatToolCall("update","agent_memory_update",JSONObject().put("op","update").put("target_text","蓝色雨伞")
                                .put("quote",input).put("content","蓝色雨伞常备").put("category","PREFERENCE_BOUNDARY").put("about","USER").toString()),
                        ))
                    }
                    3->{
                        val last=request.messages.last{it.role=="tool"}
                        assertTrue(JSONObject(last.content).optBoolean("success"))
                        TextChatResult.Success("好了")
                    }
                    else->error("unexpected model request")
                }
            }
        }
        val result=tools.run(configA,"synthetic",request(input),transport)
        assertTrue(result is TextChatResult.Success)
        var saved=false
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,(result as TextChatResult.Success).text,onCompleted={saved=tools.commit(it)}))
        assertTrue(saved)
        val after=repo.memories("a").single{it.id=="secret"}
        assertEquals(2,after.version)
        assertEquals("蓝色雨伞常备",after.text)
    }

    @Test fun delayedWaitRejectsEditedEndpointAndRetryRebinds()=runBlocking {
        store.savePreference(ReplyDelay.KEY,"2")
        val seen=Collections.synchronizedList(mutableListOf<String>())
        val client=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                seen+=config.baseUrl
                return TextChatResult.Success("延迟后的回复")
            }
        }
        val r=runner(client)
        send(r,"延迟原话")
        until(5_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.PENDING}
        vault.save(configA.copy(baseUrl="https://example.invalid/edited"),"synthetic-key-a-edited")
        until(15_000){ChatLedger(store).all().singleOrNull()?.state==TurnState.FAILED}
        val failed=ChatLedger(store).all().single()
        assertEquals(ChatFailure.SOURCE_CHANGED,failed.failure)
        assertTrue("edit during the durable wait must not call the new endpoint: $seen",seen.isEmpty())
        until(5_000){"a" !in r.sending}
        withContext(Dispatchers.Main){assertTrue(r.retry(failed))}
        until(15_000){ChatLedger(store).all().last().state==TurnState.COMPLETED}
        assertEquals("延迟后的回复",store.messages().last{!it.mine}.text)
        assertTrue(seen.isNotEmpty()&&seen.all{it=="https://example.invalid/edited"})
    }

    @Test fun inlineResearchStaysOnAttemptModelAndFailsOnlyItsOwnCallWhenDedicatedModelChanges()=runBlocking {
        val seen=Collections.synchronizedList(mutableListOf<String>())
        var switched=false
        val source=object:ResearchSource {
            override val id="search"
            override suspend fun read(question:String,observeImage:suspend(WireImage)->String)=
                listOf(ResearchEvidence("开馆公告","https://example.invalid/hours","九点开门",body="每天九点开门",layer="网页正文"))
        }
        AppServices.researchSource=source
        ResearchDepot.purge()
        val client=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                seen+=config.id
                if(request.messages.firstOrNull()?.content?.startsWith("[research.review]")==true)
                    return TextChatResult.Success("资料够了，照实说。")
                if(!switched){
                    switched=true
                    vault.setPurpose(ModelPurpose.CHAT,configB.id)
                    return TextChatResult.Success("",listOf(researchCall()))
                }
                return TextChatResult.Success("九点开门。")
            }
        }
        val r=runner(client)
        send(r,"今天几点开门")
        until(20_000){ChatLedger(store).all().lastOrNull()?.state==TurnState.COMPLETED}
        assertEquals("九点开门。",store.messages().last{!it.mine}.text)
        assertTrue("fallback research must stay on A: $seen",seen.isNotEmpty()&&seen.all{it==configA.id})

        // A dedicated RESEARCH selection is bound independently; editing it fails only that tool call.
        val doneBefore=ResearchTasks(store).list().count{it.state=="done"}
        vault.setPurpose(ModelPurpose.CHAT,configA.id)
        vault.save(configR,"synthetic-key-r")
        vault.setPurpose(ModelPurpose.RESEARCH,configR.id)
        AppServices.researchSource=source
        ResearchDepot.purge()
        val seenDedicated=Collections.synchronizedList(mutableListOf<String>())
        var first=true
        val dedicatedClient=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                seenDedicated+=config.id
                if(request.messages.firstOrNull()?.content?.startsWith("[research.review]")==true)
                    return TextChatResult.Success("资料够了，照实说。")
                if(first){
                    first=false
                    vault.save(configR.copy(modelId="model-r-edited"),"synthetic-key-r-edited")
                    return TextChatResult.Success("",listOf(researchCall("r2")))
                }
                val tool=request.messages.lastOrNull{it.role=="tool"}
                if(tool!=null)assertEquals("unavailable",JSONObject(tool.content).optString("status"))
                return TextChatResult.Success("我照自己的话说。")
            }
        }
        val before=ChatLedger(store).all().size
        val r2=runner(dedicatedClient)
        send(r2,"这次再查一下")
        until(20_000){ChatLedger(store).all().size>before&&ChatLedger(store).all().last().state==TurnState.COMPLETED}
        assertEquals("我照自己的话说。",store.messages().last{!it.mine}.text)
        assertTrue("dedicated research must never fall back to the default chat model: $seenDedicated",
            seenDedicated.isNotEmpty()&&seenDedicated.all{it==configA.id})
        assertEquals("failed research call must not add a done receipt",doneBefore,
            ResearchTasks(store).list().count{it.state=="done"})
    }

    @Test fun pureTextTurnIgnoresAuxiliaryVisionEditsAndSelectionChanges()=runBlocking {
        vault.save(configV1,"synthetic-key-v1");vault.save(configV2,"synthetic-key-v2")
        vault.setPurpose(ModelPurpose.AUX_VISION,configV1.id)
        ChatImages.setEnabled(store.writableDatabase,true)
        val input="纯文字问题"
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a",input,configA.id)
        val client=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                // Edit the unused auxiliary record and switch its default while the text reply is generated.
                vault.save(configV1.copy(modelId="vision-1-edited"),"synthetic-key-v1-edited")
                vault.setPurpose(ModelPurpose.AUX_VISION,configV2.id)
                return TextChatResult.Success("纯文字回复")
            }
        }
        val route=ChatImageRoute(store,vault,client,turn,configA,AppMutationGate.dataEpoch()){true}
        val result=route.complete(configA,"synthetic-key-a",request(input)) as TextChatResult.Success
        // Switch again before the final commit; the reply still owns no image observation.
        vault.setPurpose(ModelPurpose.AUX_VISION,configV1.id)
        var committed=false
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={route.commit(it);committed=true}))
        assertTrue(committed)
        assertEquals(TurnState.COMPLETED,ledger.all().single().state)
        assertEquals("纯文字回复",store.messages().single{!it.mine}.text)
    }

    @Test fun recallRevokedWhileAsyncResultIsPendingNeverFeedsTheNextRequest()=runBlocking {
        repo.saveMemoryRules(MemoryRules(proactiveRecall=true,immediateWrite=true))
        val source=completed()
        val m=memory(source)
        repo.tx{repo.saveMemory(it,m)}
        vault.setPurpose(ModelPurpose.EMBEDDING,configE.id)
        val started=CompletableDeferred<Unit>();val gate=CompletableDeferred<Unit>()
        val embeddingCalls=AtomicInteger()
        val embedding=object:MemoryEmbeddingClient {
            override suspend fun embed(credential:ModelCredential,texts:List<String>,timeout:Int):List<DoubleArray>{
                if(embeddingCalls.incrementAndGet()==1)return texts.map{doubleArrayOf(1.0,0.0)}
                started.complete(Unit);gate.await();return texts.map{doubleArrayOf(1.0,0.0)}
            }
        }
        val vectors=MemoryVectorIndex(repo,ModelAccess(vault),embedding)
        // Populate the rebuildable vector cache with the document vector, leaving the query call to block.
        vectors.index("a")
        val input="回查异步"
        val turn=ChatLedger(store).begin("a",input,configA.id)
        val refs=repo.references("a",input,turn.userMessageId).copy(valid=emptyList(),pending=emptyList())
        val epochBefore=repo.recallRevokeEpoch()
        val tools=MemoryTools(repo,turn,input,refs,memoryVectors=vectors){true}
        var step=0
        val transport=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return if(++step==1)TextChatResult.Success("",listOf(
                    ChatToolCall("recall","agent_recall_search",JSONObject().put("query","蓝色雨伞").toString()),
                )) else {
                    assertEquals("embedding must have been released before the next model request",true,gate.isCompleted)
                    val tool=request.messages.last{it.role=="tool"}
                    val output=JSONObject(tool.content)
                    assertEquals("TOOLS_DISABLED: $output", "TOOLS_DISABLED", output.optString("error"))
                    assertFalse("异步返回的旧记忆不能进入下一跳",output.toString().contains("memory_ref"))
                    TextChatResult.Success("不拿旧记忆")
                }
            }
        }
        val job=async(Dispatchers.Default){tools.run(configA,"synthetic",request(input),transport)}
        withTimeout(10_000){started.await()}
        repo.saveMemoryTools(false,true)
        assertEquals("recall revoke must advance its epoch",epochBefore+1,repo.recallRevokeEpoch())
        repo.saveMemoryTools(true,true)
        gate.complete(Unit)
        val result=withTimeout(20_000){job.await()}
        assertTrue(result is TextChatResult.Success)
        assertEquals(0,tools.completedReads)
    }

    @Test fun writeOffThenOnCannotReviveStagedMemoryOrAppointmentLink()=runBlocking {
        repo.saveMemoryRules(MemoryRules(proactiveRecall=true,immediateWrite=true))
        val now=System.currentTimeMillis()
        val companion=CompanionRepository(store){now}
        companion.setPolicy("a",true,"test")
        val policyVersion=companion.snapshot("a").policyVersion
        val input="我喜欢喝乌龙茶"
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a",input,configA.id)
        val write=ChatToolCall("w1","agent_memory_update",JSONObject().put("op","add").put("category","PREFERENCE_BOUNDARY")
            .put("about","USER").put("content","喜欢喝乌龙茶").put("quote",input).toString())
        val tools=MemoryTools(repo,turn,input,repo.references("a",input,turn.userMessageId),contactChanged={},
            contactTime=now,contactScheduling=true,contactPolicyVersion=policyVersion){true}
        var step=0
        var toggled=false
        var boundBeforeRevoke=false
        val transport=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++step){
                    1->TextChatResult.Success("",listOf(write))
                    2->{
                        val memoryId=JSONObject(request.messages.last{it.role=="tool"}.content).getString("memory_id")
                        val appointment=ChatToolCall("a1",AppointmentTool.NAME,JSONObject().put("action","set").put("mode","remind")
                            .put("repeat","none").put("content","提醒喝茶").put("when","10分钟后").put("memory_id",memoryId).toString())
                        TextChatResult.Success("",listOf(appointment))
                    }
                    else->{
                        assertTrue("appointment should bind staged memory_id before revoke",boundBeforeRevoke)
                        TextChatResult.Success("记下了")
                    }
                }
            }
        }
        val result=tools.run(configA,"synthetic",request(input),transport,onToolActivity={activity->
            if(!toggled&&activity.tool==AppointmentTool.NAME&&activity.state=="success"){
                boundBeforeRevoke=store.readableDatabase.rawQuery(
                    "SELECT memory_id FROM companion_opportunities WHERE role='a' AND kind='remind'",null).use{
                    it.moveToFirst()&&!it.isNull(0)
                }
                toggled=true
                // Close and reopen the switch before the next request; the old stage and link must stay dead.
                repo.saveMemoryTools(true,false)
                repo.saveMemoryTools(true,true)
            }
        })
        assertTrue(result is TextChatResult.Success)
        var memorySaved=true
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,(result as TextChatResult.Success).text,onCompleted={memorySaved=tools.commit(it)}))
        assertFalse("off→on must not revive a pre-close stage",memorySaved)
        assertTrue(repo.memories("a").isEmpty())
        assertEquals("记下了",store.messages().single{!it.mine}.text)
        val appointmentRow=store.readableDatabase.rawQuery(
            "SELECT memory_id FROM companion_opportunities WHERE role='a' AND kind='remind'",null).use{
            check(it.moveToFirst());if(it.isNull(0))null else it.getString(0)
        }
        assertNull("staged appointment link must be released",appointmentRow)
    }
}
