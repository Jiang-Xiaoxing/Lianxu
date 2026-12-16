package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/** v131 Part 2B: v123 same-turn research budget, candidate isolation, live recovery and cold restore receipts. */
class V131ResearchP2BAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName="v131-research-p2b-"+System.nanoTime()+".db"
    private lateinit var store:Store
    private lateinit var vault:ModelVault
    private lateinit var config:ModelConfig
    private lateinit var scope:CoroutineScope
    private var previousSource:ResearchSource?=null
    private var previousClient:(()->TextChatClient)?=null
    private val role="reader"

    @Before fun setup()=runBlocking {
        store=Store(context,dbName)
        store.add(listOf(Friend(role,"读者","合成角色")),false)
        vault=ModelVault(context,"p2b-"+System.nanoTime(),store)
        config=ModelConfig("model","资料","custom","https://example.invalid/v1","fixture",64_000,4096)
        vault.save(config,"synthetic-key-only")
        vault.setPurpose(ModelPurpose.CHAT,config.id)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        previousSource=AppServices.researchSource
        previousClient=AppServices.createTextClient
        ResearchDepot.purge()
    }

    @After fun close():Unit=runBlocking {
        scope.coroutineContext[Job]?.cancelAndJoin()
        AppServices.researchSource=previousSource
        previousClient?.let{AppServices.createTextClient=it}
        ResearchDepot.purge()
        runCatching{vault.list().forEach{vault.delete(it.id)}}
        store.close();context.deleteDatabase(dbName)
        Unit
    }

    private fun pack(export:BackupRepository.Export)=BackupArchive.Package(export.root,export.files,"p2b-${System.nanoTime()}")

    private suspend fun verifyRestored(export:BackupRepository.Export,legacy:Boolean) {
        val targetName="p2b-target-${System.nanoTime()}.db"
        val target=Store(context,targetName)
        val targetVault=ModelVault(context,"p2b-target-"+System.nanoTime(),target)
        try {
            target.add(listOf(Friend("existing","原有角色","原有简介")),false)
            val files=if(legacy){
                val copy=export.files.toMutableMap()
                val assets=export.root["roles"].asJsonArray.flatMap{r->r.asJsonObject["assets"].asJsonArray.map{it.asJsonObject}}
                    .filter(ResearchBackup::matches)
                assertTrue("inline export should carry a research receipt",assets.isNotEmpty())
                for(asset in assets){
                    val entry=asset["entry"].asString
                    val obj=JSONObject(String(copy.getValue(entry),Charsets.UTF_8))
                    assertTrue("new receipt marks inline",obj.optBoolean("inline")&&obj.getString("state")=="done")
                    obj.remove("inline")
                    copy[entry]=obj.toString().toByteArray(Charsets.UTF_8)
                }
                copy
            } else export.files
            val backup=BackupRepository(target,targetVault)
            val pkg=BackupArchive.Package(export.root,files,"p2b")
            val all=export.root["scope"].asString=="all"
            val plan=backup.preview(pkg,if(all)"REPLACE" else "ADD")
            val roles=backup.commit(plan,all)
            val restored=ResearchTasks(target).list().single()
            assertEquals("done",restored.state)
            assertEquals("read",restored.backend)
            assertEquals(5,restored.steps)
            assertEquals(14,ResearchTasks.budgetOf(restored))
            assertEquals("九点开门。",target.message(restored.message)?.text)
            assertEquals(listOf("https://museum.example/hours"),ResearchEvidence.decode(restored.evidence).map{it.url})
            assertTrue(ResearchTasks(target).recover("restored-check").isEmpty())
            if(!all)assertEquals(1,roles.size)
        } finally {
            runCatching{targetVault.list().forEach{targetVault.delete(it.id)}}
            target.close();context.deleteDatabase(targetName)
        }
    }

    @Test fun crossBackendInlineFiveStepsSurvivesRoleAndFullBackupAndLegacyPackages()=runBlocking {
        val ledger=ChatLedger(store);val tasks=ResearchTasks(store)
        val turn=ledger.begin(role,"跨后端备份测试","model")
        val id=requireNotNull(tasks.submitInline(turn,"问题A","search","stamp","inline-owner"){true})
        repeat(3){assertTrue(tasks.step(id))}
        assertEquals(id,requireNotNull(tasks.submitInline(turn,"问题B","read","stamp","inline-owner"){true}))
        val live=tasks.one(id)!!
        assertTrue(live.inline);assertTrue(live.notified)
        assertEquals(14,ResearchTasks.budgetOf(live))
        repeat(2){assertTrue(tasks.step(id))}
        assertEquals(5,tasks.one(id)!!.steps)
        val row=tasks.one(id)!!
        val evidence=listOf(ResearchEvidence("公告","https://museum.example/hours","九点开门"))
        val progress=ResearchProgress(actions=listOf(
            ResearchAction(ResearchStage.SEARCH,"问题A",2,1L),
            ResearchAction(ResearchStage.READ,"问题B",1,2L,"museum.example"),
        ))
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,"九点开门。",onCompleted={db->
            assertNotNull(ResearchTasks.linkInline(db,turn.id,turn.attempt,id,evidence,progress,5,"read","问题B","stamp",row.revision))
        }))
        val done=tasks.one(id)!!
        assertEquals("done",done.state);assertEquals("read",done.backend);assertEquals(5,done.steps)
        assertTrue(done.inline);assertEquals(14,ResearchTasks.budgetOf(done))
        val backup=BackupRepository(store,vault)
        backup.export(role).use{export->
            verifyRestored(export,legacy=false)
            verifyRestored(export,legacy=true)
        }
        val full=backup.export()
        try {
            verifyRestored(full,legacy=false)
            verifyRestored(full,legacy=true)
        } finally { full.close() }
    }

    @Test fun backgroundReadTaskStaysCappedAtFourSteps()=runBlocking {
        val ledger=ChatLedger(store);val tasks=ResearchTasks(store)
        val turn=ledger.begin(role,"后台读取预算","model")
        val id=requireNotNull(tasks.submit(turn,"https://example.invalid/page","read","stamp"){true})
        assertTrue(tasks.claim(id,"background-owner"))
        repeat(4){assertTrue(tasks.step(id))}
        assertFalse("background read must stop at 4 steps",tasks.step(id))
        val row=tasks.one(id)!!
        assertFalse(row.inline);assertEquals(4,ResearchTasks.budgetOf(row))
        assertTrue(ledger.finish(turn.id,turn.attempt,"我去查"))
    }

    private fun scriptedInlineSource(searches:MutableList<String>,reviewCalls:AtomicInteger,dynamic:()->List<ResearchEvidence>) {
        AppServices.researchSource=object:ResearchSource {
            override val id="search"
            override suspend fun read(question:String,observeImage:suspend(WireImage)->String):List<ResearchEvidence> {
                searches+=question
                return when(question){
                    "A问题"->listOf(ResearchEvidence("A来源","https://a.example/doc","A摘要",body="A正文",layer="网页正文"))
                    "B问题"->emptyList()
                    "刷新问题"->dynamic()
                    else->emptyList()
                }
            }
        }
        AppServices.createTextClient={object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                if(request.messages.firstOrNull()?.content?.startsWith("[research.review]")==true){
                    reviewCalls.incrementAndGet()
                    return TextChatResult.Success("资料够了，照实说。")
                }
                return TextChatResult.Success("模型回复")
            }
        }}
    }

    @Test fun inlineQuestionBDoesNotBorrowAAndFreshSkipsOldMaterialAndOnlyRendersCurrentRegistration()=runBlocking {
        val searches=mutableListOf<String>()
        val reviewCalls=AtomicInteger()
        var freshRun=0
        scriptedInlineSource(searches,reviewCalls){freshRun++;"新鲜资料$freshRun".let{n->when(n){
            "新鲜资料1"->listOf(ResearchEvidence("新鲜来源一","https://fresh.example/one","新鲜摘要一",body="新鲜正文一",layer="网页正文"))
            else->listOf(ResearchEvidence("新鲜来源二","https://fresh.example/two","新鲜摘要二",body="新鲜正文二",layer="网页正文"))
        }}}
        val ledger=ChatLedger(store);val tasks=ResearchTasks(store)
        val input="合成提问"
        val turn=ledger.begin(role,input,"model")
        val target=ResearchRuntime.targets(store).single()
        val a=ResearchRuntime.inline(store,vault,turn,input,"A问题",target,null){true}
        assertEquals("ok",a.status);assertTrue(a.sources.any{it.url=="https://a.example/doc"})
        val reviewsAfterA=reviewCalls.get()
        val b=ResearchRuntime.inline(store,vault,turn,input,"B问题",target,null){true}
        assertEquals("empty",b.status);assertTrue(b.sources.isEmpty())
        assertFalse(b.material.contains("A摘要"));assertFalse(b.material.contains("https://a.example/doc"))
        assertEquals("B empty must not trigger review with A candidates",reviewsAfterA,reviewCalls.get())
        val id=tasks.list().single().id
        val revision=tasks.one(id)!!.revision
        val old=ResearchDepot.register(store.databaseName,role,"search",turn.userMessageId,revision,"刷新问题",
            listOf(ResearchEvidence("旧标题","https://old.example/doc","旧摘要",body="旧正文",layer="网页正文")),
            stamp="",taskId=id)
        assertEquals(1,old.size)
        val plan=ResearchReadPlan(mode=ResearchReadMode.PAGE,material=old.single().id,page=0,fresh=true)
        val fresh=ResearchRuntime.inline(store,vault,turn,input,"刷新问题",target,plan){true}
        assertEquals("ok",fresh.status)
        assertTrue("fresh=true must hit the source",searches.count{it=="刷新问题"}==1)
        assertTrue(fresh.material.contains("新鲜来源一"))
        assertFalse(fresh.material.contains("旧标题"));assertFalse(fresh.material.contains("https://old.example/doc"))
        val repeated=ResearchRuntime.inline(store,vault,turn,input,"刷新问题",target,plan){true}
        assertEquals("ok",repeated.status)
        assertEquals(2,searches.count{it=="刷新问题"})
        assertTrue(repeated.material.contains("新鲜来源二"))
        assertFalse("this call must not render older registered material",repeated.material.contains("新鲜来源一"))
        assertFalse(repeated.material.contains("旧标题"))
        val row=tasks.one(id)!!
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,"最终回复",onCompleted={db->
            assertNotNull(ResearchTasks.linkInline(db,turn.id,turn.attempt,id,listOf(ResearchEvidence("新鲜来源二","https://fresh.example/two","新鲜摘要二")),ResearchProgress(),row.steps,"search","刷新问题","stamp",row.revision))
        }))
    }

    @Test fun liveInlineSurvivesRecoveryAndRowsWithPendingReceiptAreProtected()=runBlocking {
        val entered=CompletableDeferred<Unit>();val gate=CompletableDeferred<Unit>()
        AppServices.researchSource=object:ResearchSource {
            override val id="search"
            override suspend fun read(question:String,observeImage:suspend(WireImage)->String):List<ResearchEvidence> {
                entered.complete(Unit);gate.await()
                return listOf(ResearchEvidence("来源","https://example.invalid/live","摘要"))
            }
        }
        AppServices.createTextClient={object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult =
                if(request.messages.firstOrNull()?.content?.startsWith("[research.review]")==true)TextChatResult.Success("资料够了。")
                else TextChatResult.Success("模型回复")
        }}
        val ledger=ChatLedger(store);val tasks=ResearchTasks(store)
        val turn=ledger.begin(role,"运行中的查询","model")
        val target=ResearchRuntime.targets(store).single()
        val job=async(Dispatchers.Default){ResearchRuntime.inline(store,vault,turn,"运行中的查询","运行中的查询",target,null){true}}
        withTimeout(10_000){entered.await()}
        val live=tasks.list().single()
        assertEquals("working",live.state);assertTrue(live.notified);assertTrue(live.inline)
        assertEquals(live.id,requireNotNull(tasks.submitInline(turn,"运行中的查询","search","stamp",ResearchRuntime.process){true}))
        assertTrue(tasks.recover(ResearchRuntime.process).isEmpty())
        assertTrue(tasks.recover("other-process").isEmpty())
        assertEquals("working",tasks.one(live.id)?.state)
        gate.complete(Unit)
        val result=withTimeout(20_000){job.await()}
        assertEquals("ok",result.status)
        val latest=tasks.one(live.id)!!
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,"最终回复",onCompleted={db->
            assertNotNull(ResearchTasks.linkInline(db,turn.id,turn.attempt,live.id,listOf(ResearchEvidence("来源","https://example.invalid/live","摘要")),result.progress,result.steps,"search","运行中的查询","stamp",latest.revision))
        }))

        // A row that already saved its received reply (pending cold delivery) must never be recycled.
        val turn2=ledger.begin(role,"待投递收据行","model")
        val pendingId=requireNotNull(tasks.submitInline(turn2,"待投递","search","stamp","old-process"){true})
        val receipt=ReceivedChatReply(listOf("待投递回复"),"",ledger.context(turn2.id).stamp,"","model",
            CompanionSnapshot(role,0,0,"",emptyList(),"","disabled"),
            ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
            ReceivedMemoryEffects(emptyMap(),0,""),false)
        assertTrue(ledger.saveReceived(turn2,receipt,ChatAttemptLease()){true})
        tasks.recover("new-process")
        assertNotNull("pending receipt protects inline row",tasks.one(pendingId))
        assertEquals("working",tasks.one(pendingId)?.state)
        assertTrue(ledger.fail(turn2.id,turn2.attempt,ChatFailure.NETWORK))

        // Without receipt and with a stale owner, the same orphan inline row is cleaned normally.
        val turn3=ledger.begin(role,"孤儿行","model")
        val orphanId=requireNotNull(tasks.submitInline(turn3,"孤儿","search","stamp","dead-process"){true})
        tasks.recover("new-process")
        assertNull(tasks.one(orphanId))
        assertTrue(ledger.fail(turn3.id,turn3.attempt,ChatFailure.NETWORK))
    }

    private data class ColdCase(val turn:ChatTurn,val rowId:String,val snapshot:ReceivedResearchSnapshot?,val receipt:ReceivedChatReply,val payload:String)

    private suspend fun prepareCold(input:String,session:String,withSnapshot:Boolean,prepareRow:suspend(String)->Unit={}):ColdCase {
        val oldLedger=ChatLedger(store,session)
        val companion=CompanionRepository(store)
        companion.checkContinuity(CompanionRuntime.owner)
        companion.beginInput(role)
        val turn=oldLedger.begin(role,input,"model")
        val tasks=ResearchTasks(store)
        val rowId=requireNotNull(tasks.submitInline(turn,"搜索问题","search","stamp","cold-old-owner"){true})
        repeat(2){assertTrue(tasks.step(rowId))}
        val row=tasks.one(rowId)!!
        val progress=ResearchProgress(actions=listOf(ResearchAction(ResearchStage.SEARCH,"搜索问题",1,1L)))
        val evidence=listOf(
            ResearchEvidence("来源甲","https://a.example/x","摘要甲",body="超大正文".repeat(500),layer="网页正文"),
            ResearchEvidence("来源乙","https://b.example/y","摘要乙",body="正文乙".repeat(500)),
            ResearchEvidence("来源丙","https://c.example/z","摘要丙",body="正文丙".repeat(500)),
        )
        val journal=ResearchInlineJournal()
        journal.add(ResearchInlineResult(task=rowId,backend="search",stamp="stamp",question="搜索问题",asked=input,status="ok",progress=progress,steps=row.steps,evidence=evidence,revision=row.revision))
        val snapshot=if(withSnapshot)journal.snapshot(turn.attempt) else null
        val repo=ProcessingRepository(store)
        val receipt=ReceivedChatReply(listOf("冷恢复第一段","冷恢复第二段"),"",oldLedger.context(turn.id).stamp,
            repo.referenceStamp(store.readableDatabase,role),stableDigest(config.toString()),companion.snapshot(role),
            ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
            ReceivedMemoryEffects(emptyMap(),0,stableDigest(Gson().toJson(repo.memoryRules(store.readableDatabase)))),false,
            research=snapshot)
        assertTrue(oldLedger.saveReceived(turn,receipt,ChatAttemptLease()){true})
        val payload=store.readableDatabase.rawQuery("SELECT payload FROM received_chat_replies WHERE turn_id=?",arrayOf(turn.id)).use{
            check(it.moveToFirst());it.getString(0)
        }
        prepareRow(rowId)
        return ColdCase(turn,rowId,snapshot,receipt,payload)
    }

    private fun runner(scope:CoroutineScope,client:TextChatClient)=ConversationRunner(scope,store,vault,client,
        ProcessingRepository(store),MemoryEngine(scope,ProcessingRepository(store),ModelAccess(vault),client,{}),{}, {})

    private fun noNetwork()=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("unexpected network")
    }

    private suspend fun restoreAndWait(c: ColdCase,client:TextChatClient=noNetwork()) {
        val r=runner(scope,client)
        withContext(Dispatchers.Main){r.restoreReceived()}
        withTimeout(20_000){while(ledgerTurn(c.turn.id)?.let{it==TurnState.PENDING||it==TurnState.INTERRUPTED}==true||withContext(Dispatchers.Main){role in r.sending})delay(20)}
    }

    private fun ledgerTurn(id:String)=store.readableDatabase.rawQuery("SELECT state FROM chat_turns WHERE id=?",arrayOf(id)).use{
        if(it.moveToFirst())TurnState.valueOf(it.getString(0)) else null
    }

    private fun turnAnswer(id:String)=store.readableDatabase.rawQuery(
        "SELECT m.body FROM chat_turns t JOIN messages m ON m.id=t.assistant_message_id WHERE t.id=?",arrayOf(id)
    ).use{if(it.moveToFirst())it.getString(0) else null}

    @Test fun coldRestoreRestoresCompactResearchReceiptOnceWithoutNetwork()=runBlocking {
        val c=prepareCold("冷恢复问题","cold-session-1",withSnapshot=true)
        val snapshot=requireNotNull(c.snapshot)
        assertEquals(3,snapshot.sources.size)
        assertTrue("snapshot only keeps short source summaries",snapshot.sources.all{it.body.isEmpty()})
        val payloadObj=JSONObject(c.payload)
        val research=payloadObj.getJSONObject("research")
        assertEquals(c.rowId,research.getString("taskId"))
        assertEquals(3,research.getJSONArray("sources").length())
        assertFalse("snapshot must not carry accumulated material",research.has("material"))
        assertFalse(c.payload.contains("超大正文"))
        val parsed=Gson().fromJson(c.payload,ReceivedChatReply::class.java)
        assertNotNull(parsed.research)
        assertEquals(3,parsed.research!!.sources.size)
        val tasks=ResearchTasks(store)
        tasks.recover(ResearchRuntime.process)
        assertNotNull("receipt-protected row survives startup recovery",tasks.one(c.rowId))
        assertEquals("working",tasks.one(c.rowId)?.state)
        val networkCalls=AtomicInteger()
        restoreAndWait(c,object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult { networkCalls.incrementAndGet();error("unexpected network") }
        })
        assertEquals(TurnState.COMPLETED,ledgerTurn(c.turn.id))
        assertEquals(0,networkCalls.get())
        val done=requireNotNull(tasks.one(c.rowId))
        assertEquals("done",done.state);assertEquals("search",done.backend);assertEquals("搜索问题",done.question)
        val assistant=requireNotNull(store.messagesFor(role).singleOrNull{!it.mine})
        assertEquals("冷恢复第一段\n\n冷恢复第二段",assistant.text)
        assertEquals(assistant.id,done.message)
        assertEquals(snapshot.sources,ResearchEvidence.decode(done.evidence))
        assertEquals(snapshot.progress.records(),ResearchJournal.read(store.readableDatabase,c.rowId)?.records())
        val r2=runner(scope,noNetwork())
        withContext(Dispatchers.Main){r2.restoreReceived()}
        delay(200)
        assertEquals(1,store.messagesFor(role).count{!it.mine})
        assertEquals(1,tasks.list().size)
    }

    @Test fun coldRestoreNeverRevivesCancelledOrDeletedResearchRows()=runBlocking {
        for(mode in listOf("cancelled","released","deleted")){
            val c=prepareCold("冷恢复$mode","cold-session-$mode",withSnapshot=true){id->
                val tasks=ResearchTasks(store)
                when(mode){
                    "cancelled"->assertTrue(tasks.finish(id,"cancelled","已取消"))
                    "released"->tasks.releaseInline(id)
                    "deleted"->store.writableDatabase.delete("research_tasks","id=?",arrayOf(id))
                }
            }
            restoreAndWait(c)
            assertEquals(TurnState.COMPLETED,ledgerTurn(c.turn.id))
            assertEquals("冷恢复第一段\n\n冷恢复第二段",turnAnswer(c.turn.id))
            val row=ResearchTasks(store).one(c.rowId)
            when(mode){
                "cancelled"->assertEquals("cancelled",row?.state)
                "released"->{assertNotNull(row);assertNotEquals("done",row?.state);assertEquals(0L,row?.message)}
                "deleted"->assertNull(row)
            }
            assertTrue("cold restore must never revive a terminal row",ResearchTasks(store).list().none{it.state=="done"})
        }
    }

    @Test fun oldReceiptWithoutResearchFieldKeepsOriginalRestoreBehavior()=runBlocking {
        val c=prepareCold("旧收据兼容","cold-session-old",withSnapshot=false)
        val obj=JSONObject(c.payload)
        assertTrue(!obj.has("research")||obj.isNull("research"))
        assertNull(Gson().fromJson(c.payload,ReceivedChatReply::class.java).research)
        val oldReceipt=Gson().fromJson(c.payload,ReceivedChatReply::class.java)
        assertNull(oldReceipt.research)
        restoreAndWait(c)
        assertEquals(TurnState.COMPLETED,ledgerTurn(c.turn.id))
        assertEquals("冷恢复第一段\n\n冷恢复第二段",store.messagesFor(role).last{!it.mine}.text)
        // Old receipts had no snapshot: the old empty-journal cleanup path remains unchanged.
        assertNull(ResearchTasks(store).one(c.rowId))
    }
}
