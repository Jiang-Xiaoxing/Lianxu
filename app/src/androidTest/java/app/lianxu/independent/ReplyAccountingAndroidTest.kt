package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*

/** Isolated SQLite + fake transport. Never opens the user's database or calls a provider. */
class ReplyAccountingAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var name:String
    private lateinit var store:Store
    private lateinit var repo:ProcessingRepository
    private lateinit var core:CompanionRepository
    private lateinit var vault:ModelVault
    @Before fun setup()=runBlocking {
        name="batch-review-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store);core=CompanionRepository(store)
        store.add(listOf(Friend("a","合成甲","角色设定"),Friend("b","合成乙","角色设定")),false)
        vault=ModelVault(context,name);vault.save(ModelConfig("fake","合成模型","custom","https://example.invalid","fake",128000,4096),"synthetic-only");vault.setPurpose(ModelPurpose.CHAT,"fake")
    }
    @After fun close(){vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db")}
    @Test fun contactGuideExampleSchedulesTheSameInstantOnAndroid():Unit=runBlocking {
        core.setPolicy("a",true,CompanionRuntime.owner)
        val now=java.time.Instant.parse("2026-11-13T10:00:00Z").toEpochMilli()
        val zone=java.time.ZoneId.of("Asia/Shanghai")
        val turn=ChatLedger(store).begin("a","明天 18:00 再聊","fake")
        val args=org.json.JSONObject("""{"action":"set","when":"1天后","content":"见面"}""")
        assertEquals("R1",AppointmentTool.run(repo,turn,args,now,{null}){true}["id"])
        assertEquals(now+86400000,core.queued().single().notBefore)
    }
    private suspend fun closed(role:String="a",text:String="合成用户原话",spoken:String="确实显示的正文"):ChatTurn {
        val ledger=ChatLedger(store);val t=ledger.begin(role,text,"fake")
        assertTrue(ledger.finish(t.id,t.attempt,spoken));return ledger.all().single{it.id==t.id}
    }
    private suspend fun failedPrefix():ChatTurn {
        val ledger=ChatLedger(store);val t=ledger.begin("a","合成用户原话","fake")
        assertTrue(ledger.recordSpoken(t.id,t.attempt,"已说出的第一段🙂",AppMutationGate.dataEpoch()))
        ledger.fail(t.id,t.attempt,ChatFailure.NETWORK);return ledger.all().single{it.id==t.id}
    }
    private suspend fun finishRetry(t:ChatTurn):ChatTurn {
        val ledger=ChatLedger(store);val retry=requireNotNull(ledger.retry(t.id,"fake"));val snapshot=core.snapshot("a")
        assertTrue(ledger.finishWithMemory(retry.id,retry.attempt,"已说出的第一段🙂\n\n重试补充的正文",onCompleted={core.finishReply(it,retry,snapshot)}))
        return ledger.all().single{it.id==t.id}
    }
    private suspend fun claim(role:String="a")=repo.tx{db->ReplyAccountingQueue.claimManual(db,role)}
    @Test fun idleClaimsMergeShortRoundsAndManualBypassesWaiting()=runBlocking {
        val quarter=900000L
        val fourHours=4*3600000L
        suspend fun last()=store.messages().maxOf{it.created}
        suspend fun auto(at:Long,minutes:Int=15)=repo.tx{ReplyAccountingQueue.claimIdle(it,"a",minutes,at)}
        val processor=processor{TextChatResult.Success(output(it))}
        val single=closed(text="早上好")
        assertEquals(ReplyAccountingQueue.Idle.Waiting(fourHours-quarter,true),auto(last()+quarter).state)
        assertTrue(processor.status("a",last()+quarter).shortFragmentWaiting)
        val ledger=ChatLedger(store)
        val active=ledger.begin("a","吃饭了","fake")
        assertEquals(ReplyAccountingQueue.Idle.Active,auto(last()+fourHours).state)
        assertTrue(ledger.finish(active.id,active.attempt,"好"))
        val third=closed(text="嗯")
        val group=requireNotNull(auto(last()+quarter).batch)
        assertEquals(listOf(single.id,active.id,third.id),group.members.map{it.task_id})
        assertFalse(group.manual);assertEquals(group,auto(last(),0).batch)
        repo.tx{assertTrue(ReplyAccountingQueue.splitForCapacity(it,"a",group))}
        assertTrue(processor.reviewNow("a"))
        assertEquals(0,processor.status("a").pendingRounds);assertNotNull(processor.status("a").lastReviewedAt)
        closed(text="字".repeat(50))
        assertNull(auto(last()+quarter-1).batch);assertNotNull(auto(last()+quarter).batch)
        assertTrue(processor.reviewNow("a"))
        closed(text="早");assertNull(auto(last()+fourHours-1).batch);assertNotNull(auto(last()+fourHours).batch)
        assertTrue(processor.reviewNow("a"))
        repo.saveMemoryCounts(MemoryRules(reviewIdleMinutes=0))
        closed(text="嗯");assertEquals(ReplyAccountingQueue.Idle.ManualOnly,auto(last()+fourHours,0).state)
        assertEquals(0,processor.status("a").idleMinutes)
        assertTrue(claim()!!.manual);assertTrue(processor.reviewNow("a"))
        assertEquals(0,processor.status("a").pendingRounds)
    }

    @Test fun recoveryReplacesFragmentTimerAndWorkManagerCommitsOnce():Unit=runBlocking {
        val wm=androidx.work.WorkManager.getInstance(context)
        val originalDb=AppServices.databaseName
        val originalVault=AppServices.vaultNamespace
        val originalClock=AppServices.companionClock
        val originalClient=AppServices.createTextClient
        val calls=java.util.concurrent.atomic.AtomicInteger()
        val role="timer-"+System.nanoTime()
        store.add(listOf(Friend(role,"回味测试","测试角色")),false)
        val timer="reply-review-timer:$role"
        val worker="reply-accounting:$role"
        fun jobs(key:String)=wm.getWorkInfosForUniqueWork(key).get()
        try{
            AppServices.databaseName=store.databaseName
            AppServices.vaultNamespace=name
            AppServices.createTextClient={object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                    calls.incrementAndGet()
                    return TextChatResult.Success(output(request))
                }
            }}
            closed(role,text="早安")
            var last=store.messages().maxOf{it.created}
            AppServices.companionClock={last}
            ReplyAccountingScheduler.recover(store)
            assertEquals(4*3600000L,jobs(timer).single{!it.state.isFinished}.initialDelayMillis)
            closed(role,text="好");closed(role,text="嗯")
            last=store.messages().maxOf{it.created}
            ReplyAccountingScheduler.enqueue(store,role)
            assertEquals(900000L,jobs(timer).single{!it.state.isFinished}.initialDelayMillis)
            AppServices.companionClock={last+900000L}
            ReplyAccountingScheduler.recover(store)
            withTimeout(60000){
                while(jobs(worker).none{it.state==androidx.work.WorkInfo.State.SUCCEEDED})delay(100)
            }
            assertEquals(1,calls.get());assertTrue(repo.read{ReplyAccountingQueue.pending(it,role).isEmpty()})
        }finally{
            wm.cancelUniqueWork(timer).result.get();wm.cancelUniqueWork(worker).result.get()
            AppServices.databaseName=originalDb;AppServices.vaultNamespace=originalVault
            AppServices.companionClock=originalClock;AppServices.createTextClient=originalClient
        }
    }

    @Test fun reviewInheritsMemoryAndDetectsRoundTripSelectionChanges()=runBlocking {
        val access=ModelAccess(vault)
        val chat=requireNotNull(access.reviewCredential())
        vault.save(chat.config.copy(id="cheap",name="记忆模型",modelId="memory-1"),"synthetic-only")
        vault.setPurpose(ModelPurpose.MEMORY,"cheap")
        val memory=requireNotNull(access.reviewCredential())
        assertEquals("cheap",memory.config.id);assertFalse(access.reviewCurrent(chat.stamp))
        assertTrue(access.effectiveReviewTarget().contains("记忆模型（memory-1）"))
        vault.setPurpose(ModelPurpose.MEMORY,"");vault.setPurpose(ModelPurpose.MEMORY,"cheap")
        assertFalse(access.reviewCurrent(memory.stamp))
        vault.setPurpose(ModelPurpose.REVIEW,"fake")
        val explicit=requireNotNull(access.reviewCredential())
        vault.setPurpose(ModelPurpose.MEMORY,"")
        assertTrue(access.reviewCurrent(explicit.stamp))
    }
    private fun output(request:TextChatRequest):String {
        val rows=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
        return """{"records":[${rows.joinToString{ """{"source":${it.asJsonObject["source"]},"record":null}""" }}]}"""
    }
    private fun recorded(source:Long):com.google.gson.JsonObject = JsonParser.parseString(RoleModelPayload.json(source)).asJsonObject.apply{
        add("experience",JsonParser.parseString("""{"quote":"合成用户原话","memory":"有原话依据的合成经历","emotion":"unknown","valence":0,"relationship":"none","control":"none","targets":[],"reconsider":null,"claimKind":"interaction","controlIntent":"none","requestQuote":""}"""))
        add("关系输入",JsonParser.parseString("""{"消息":"$source","信息类别":"关于关系","P":"轻","C":"无","V":"无","B":"无"}"""))
    }
    private fun positiveOutput(request:TextChatRequest):String {
        val rows=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
        return """{"records":[${rows.joinToString{val id=it.asJsonObject["source"].asLong;"""{"source":$id,"record":${recorded(id)}}"""}}]}"""
    }
    private fun processor(replyWaitMillis:Long=120_000,reply:suspend(TextChatRequest)->TextChatResult)=ReplyAccounting(store,ModelAccess(vault),object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=reply(request)
    },replyWaitMillis)
    @Test fun explicitReviewSelectionOverridesChatAndInvalidatesFallback()=runBlocking {
        val access=ModelAccess(vault)
        val original=requireNotNull(access.reviewCredential())
        assertEquals("fake",original.config.id);assertTrue(access.reviewCurrent(original.stamp))
        vault.save(original.config.copy(id="review-only",name="回顾模型"),"synthetic-only")
        vault.setPurpose(ModelPurpose.REVIEW,"review-only")
        val explicit=requireNotNull(access.reviewCredential())
        assertEquals("review-only",explicit.config.id);assertFalse(access.reviewCurrent(original.stamp))
        assertEquals("fake",vault.purposeId(ModelPurpose.CHAT))
        vault.setPurpose(ModelPurpose.REVIEW,"")
        assertFalse(access.reviewCurrent(explicit.stamp));assertEquals("fake",access.reviewCredential()?.config?.id)
    }

    @Test fun factOnlyReviewHeatFollowsTheValidMessageAcrossEditsWithdrawalAndForgetting()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        suspend fun review(turn:ChatTurn,phase:String,id:String,content:String){
            val source=1
            val quote=store.message(turn.userMessageId)!!.text
            val response="""{"records":[{"source":$source,"record":{"备注":"附注","learning":{"phase":"$phase","id":"$id","kind":"interest","scope":"读书","content":"$content","basis":"confirm","quote":"$quote","evidence":[{"source":$source,"layer":"fact"}]}}}]}"""
            assertTrue(processor{TextChatResult.Success(response)}.reviewNow("a"))
        }
        review(closed(text="想看这本书"),"propose","","偶尔一起读")
        val original=core.learningRecords("a").single().state
        for(mode in listOf("edit","retract","forget")){
            val turn=closed(text="今天又聊到了这本书")
            review(turn,"revise",original.id,"想继续一起读")
            val revised=core.learningRecords("a").single().state
            assertEquals(60.0,revised.temperature.anchor,.1);assertEquals(28,revised.temperature.days)
            when(mode){
                "forget"->core.forget("a",turn.userMessageId)
                else->SourceChanges(repo).run{confirm(preview("a",turn.userMessageId,"user","聊的是另外一本",mode=="retract"))}
            }
            val restored=core.learningRecords("a").single().state
            assertEquals(original.content,restored.content);assertEquals(original.temperature,restored.temperature)
        }
    }

    @Test fun wakeIncludesConfirmedLearningAndRejectsRevokedEvidence():Unit=runBlocking {
        suspend fun learn(input:String,instant:String,phase:String,id:String,basis:String) {
            val turn=closed(text=input)
            repo.tx{db->
                db.execSQL("UPDATE messages SET created=? WHERE id=?",arrayOf<Any>(java.time.Instant.parse(instant).toEpochMilli(),turn.userMessageId))
                db.execSQL("UPDATE chat_turns SET source_zone='Asia/Shanghai' WHERE id=?",arrayOf(turn.id))
            }
            val json="""{"records":[{"source":1,"record":{"learning":{"phase":"$phase","id":"$id","kind":"interest","scope":"读书","content":"喜欢科幻小说","basis":"$basis","quote":"科幻"}}}],"events":[]}"""
            assertTrue(processor{TextChatResult.Success(json)}.reviewNow("a"))
        }
        val o=CompanionOpportunity("wake","a",0,1,0,0,0,Long.MAX_VALUE,"","queued",0,"wake")
        val zone=java.time.ZoneId.of("Asia/Shanghai")
        val midnight=java.time.LocalDate.now(zone).atStartOfDay(zone).toInstant()
        learn("喜欢科幻",midnight.minusSeconds(300).toString(),"propose","","observe")
        val first=core.learningRecords("a").single().state
        assertEquals("观察中",first.evidenceLabel);assertTrue(core.contactSnapshot(o,"读书",4000).learning.isEmpty())
        learn("还是喜欢科幻",midnight.plusSeconds(300).toString(),"revise",first.id,"confirm")
        val ready=core.contactSnapshot(o,"读书",4000)
        assertEquals(first.id,ready.learning.single().id);assertTrue(first.id in ready.proactivePrompt)
        assertTrue(core.current(ready));assertTrue(core.contactSnapshot(o.copy(kind="remind"),"读书",4000).learning.any{it.id==first.id})
        core.forget("a",ready.learning.single().source.turnId)
        assertFalse(core.current(ready));assertTrue(core.contactSnapshot(o,"读书",4000).learning.isEmpty())
    }
    @Test fun noteOnlyReviewKeepsTheRelationshipEventAcceptedDuringChat()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a","谢谢你陪我看电影","fake")
        val source=core.sourceFor(turn)
        val event=RelationInputContract.reviewEvent(JsonParser.parseString("""{"P":"轻"}""").asJsonObject,source)
        val accepted=requireNotNull(RelationInputContract.parse(event,source,System.currentTimeMillis(),0,emptyList()))
        assertTrue(core.accept(turn,ExperienceProposal(relationInput=accepted),core.snapshot("a")){true})
        assertTrue(ledger.finish(turn.id,turn.attempt,"我也很开心"))
        val response=atmosphere("谢谢你陪我看电影","下次也想一起看")
        assertTrue(processor{TextChatResult.Success(response)}.reviewNow("a"))
        assertEquals(.3,core.relationship("a").inputs.single{it.source==source}.p!!,0.0)
        assertEquals("下次也想一起看",core.innerWorld("a").atmosphere!!.line)
    }
    private fun atmosphere(quote:String,line:String)="""{"records":[{"source":1,"record":null}],"events":[{"kind":"atmosphere","op":"set","tone":"CALM","line":"$line","evidence":[{"source":1,"quote":"$quote"}]}]}"""
    @Test fun committedAtmosphereFollowsSourceEditsWithdrawalAndPermission()=runBlocking {
        for(mode in listOf("edit","retract","forget","dispute")){
            val turn=closed(text="我们明天去看电影")
            val note="我还期待这场电影$mode"
            assertTrue(processor{TextChatResult.Success(atmosphere("去看电影",note))}.reviewNow("a"))
            val event=requireNotNull(core.innerWorld("a").atmosphere)
            assertEquals(note,event.line);assertNull(core.innerWorld("b").atmosphere)
            when(mode){
                "forget"->core.forget("a",turn.userMessageId)
                "dispute"->assertTrue(core.editInner("a",event.id,"correct"))
                else->SourceChanges(repo).run{confirm(preview("a",turn.userMessageId,"user","计划变了",mode=="retract"))}
            }
            assertNull(core.innerWorld("a").atmosphere)
        }
    }
    @Test fun unverifiedLegacyFeelingStaysIsolatedDuringReview()=runBlocking {
        core.relationship("a")
        repo.tx{db->val saved=requireNotNull(RelationFeeling.read(db,"a"));RelationFeeling.write(db,"a",saved.copy(attributionIncomplete=true))}
        val original=repo.read{RelationFeeling.read(it,"a")}
        failedPrefix()
        var calls=0
        assertTrue(processor{calls++;TextChatResult.Success(atmosphere("用户原话","我听进去了"))}.reviewNow("a"))
        assertEquals(1,calls);assertEquals(original,repo.read{RelationFeeling.read(it,"a")})
        assertEquals("我听进去了",core.innerWorld("a").atmosphere!!.line)
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
    }
    @Test fun oversizedBatchPreservesOrderAndFrozenTailAcrossFailureAndRestart()=runBlocking {
        val spoken="实际显示".repeat(5000)
        val turns=(1..5).map{closed(text="来源$it",spoken=spoken)}
        val committed=mutableListOf<Long>();var calls=0
        fun ids(request:TextChatRequest):List<Long>{
            val data=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
            data.forEach{assertEquals(spoken,it.asJsonObject["已实际说过的正文"].asString)}
            return data.map{turns[it.asJsonObject["用户原话"].asString.removePrefix("来源").toInt()-1].userMessageId}
        }
        fun records(chunk:List<Long>):String{
            val proof="""[{"source":1,"quote":"来源"}]"""
            val events=listOf("""{"kind":"atmosphere","op":"set","tone":"CALM","line":"我记下了","evidence":$proof}""",
                """{"kind":"thought","topic":"care","op":"create","line":"挂念","evidence":$proof}""",
                """{"kind":"thought","topic":"spark","op":"create","line":"闪念","evidence":$proof}""",
                """{"kind":"moment","op":"set","line":"留下的一句","evidence":$proof}""")
            return """{"records":[${chunk.indices.joinToString{ """{"source":${it+1},"record":null}""" }}],"events":[${events.joinToString()}]}"""
        }
        assertFalse(processor{request->
            val chunk=ids(request);assertTrue(chunk.size<5);calls++
            if(calls==1){committed.addAll(chunk);TextChatResult.Success(records(chunk))}else TextChatResult.Failure(ChatFailure.NETWORK)
        }.reviewNow("a"))
        assertEquals(2,calls);assertTrue(committed.isNotEmpty());assertTrue(committed.size<5)
        val pendingBefore=repo.read{ReplyAccountingQueue.pending(it,"a").map{row->row.source.turnId}}
        assertEquals(turns.map{it.userMessageId}.drop(committed.size),pendingBefore)
        // The frozen remainder is already due; changing the next batch threshold must not strand it.
        repo.saveMemoryRules(MemoryRules(reviewRounds=9))
        store.close();store=Store(context,"$name.db");repo=ProcessingRepository(store);core=CompanionRepository(store)
        val resume=processor{request->val chunk=ids(request);committed.addAll(chunk);TextChatResult.Success(records(chunk))}
        assertTrue(resume.reviewNow("a"))
        assertEquals(turns.map{it.userMessageId},committed);assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
        assertNull(repo.read{ReplyAccountingQueue.batch(it,"a")})
        assertEquals(9,repo.memoryRules().first.reviewRounds)
        assertEquals(0,repo.read{db->db.rawQuery("SELECT count(*) FROM companion_sources WHERE role='a' AND committed=1",null).use{it.moveToFirst();it.getInt(0)}})
        val inputs=core.relationship("a").inputs;assertTrue(inputs.isEmpty())
        val events=repo.read{InnerEvents.validRows(it,"a")}
        assertEquals(listOf(0,1,2,3),events.map{it.slot}.sorted());assertEquals(1,events.map{it.segment}.distinct().size)
        assertTrue(resume.reviewNow("a"));assertEquals(inputs,core.relationship("a").inputs)
        assertEquals(turns.map{it.userMessageId},committed)
    }
    @Test fun singleOversizedRoundStaysPendingWithoutCallingOrDroppingContent()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1));val spoken="不能删的原话".repeat(30000)
        val turn=closed(spoken=spoken);var calls=0
        assertFalse(processor{calls++;TextChatResult.Success(output(it))}.reviewNow("a"))
        assertEquals(0,calls);assertEquals(spoken,ChatLedger(store).spoken(turn.id))
        val batch=repo.read{ReplyAccountingQueue.batch(it,"a")!!};assertEquals(1,batch.members.size)
        assertEquals(listOf(turn.userMessageId),repo.read{ReplyAccountingQueue.pending(it,"a").map{row->row.source.turnId}})
        assertFalse(processor{calls++;TextChatResult.Success(output(it))}.reviewNow("a"));assertEquals(0,calls)
        assertEquals(batch,repo.read{ReplyAccountingQueue.batch(it,"a")})
    }
    @Test fun withdrawnFrozenTailIsExcludedAfterAPartialCapacityCommit()=runBlocking {
        val turns=(1..5).map{closed(spoken="实际显示".repeat(5000))};var calls=0
        assertFalse(processor{request->calls++;if(calls==1)TextChatResult.Success(positiveOutput(request))else TextChatResult.Failure(ChatFailure.NETWORK)}.reviewNow("a"))
        val before=repo.read{ReplyAccountingQueue.pending(it,"a")};assertTrue(before.size in 1..4)
        val withdrawn=turns.last().userMessageId;core.forget("a",withdrawn)
        var sent=0
        assertTrue(processor{request->
            val rows=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
            sent+=rows.size();TextChatResult.Success(output(request))
        }.reviewNow("a"))
        assertEquals(before.size-1,sent);assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
        assertEquals("合成用户原话",store.messages().single{it.id==withdrawn}.text)
    }
    @Test fun manualBatchFreezesMembershipAndNextMessageStaysOut()=runBlocking {
        repeat(4){closed()};val fifth=closed();val batch=requireNotNull(claim())
        assertEquals(5,batch.members.size);assertEquals(fifth.id,batch.members.last().task_id)
        val next=closed();assertEquals(batch,claim());assertFalse(batch.members.any{it.task_id==next.id})
        assertEquals(6,repo.read{ReplyAccountingQueue.pending(it,"a").size})
    }
    @Test fun interruptedUserOnlyInputTravelsWithShownPrefixButDoesNotCount()=runBlocking {
        val ledger=ChatLedger(store);val first=ledger.begin("a","先发的原话","fake")
        ledger.interrupt(first.id,first.attempt,"");assertNull(claim());repeat(4){closed()}
        closed();val batch=requireNotNull(claim());assertEquals(6,batch.members.size)
        assertEquals(first.id,batch.members.first().task_id)
    }
    @Test fun failedBatchPersistsAcrossReopenAndRetriesExactlyThoseMembers()=runBlocking {
        repeat(5){closed()};var calls=0
        assertFalse(processor{calls++;TextChatResult.Failure(ChatFailure.NETWORK)}.reviewNow("a"))
        val first=requireNotNull(claim());closed()
        store.close();store=Store(context,"$name.db");repo=ProcessingRepository(store);core=CompanionRepository(store)
        assertEquals(first,claim())
        assertTrue(processor{calls++;TextChatResult.Success(output(it))}.reviewNow("a"))
        assertEquals(2,calls);assertEquals(1,repo.read{ReplyAccountingQueue.pending(it,"a").size})
        assertTrue(processor{error("Fresh messages must wait for idle")}.drainIdle("a"))
    }
    @Test fun newChatAndAnotherRoleDoNotWaitForReview()=runBlocking {
        repeat(5){closed()};val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val worker=async(Dispatchers.Default){processor{started.complete(Unit);release.await();TextChatResult.Success(output(it))}.reviewNow("a")}
        started.await();val next=withTimeout(3000){closed()};repeat(5){closed("b")}
        assertTrue(processor{TextChatResult.Success(output(it))}.reviewNow("b"))
        release.complete(Unit);assertTrue(worker.await())
        assertEquals(listOf(next.id),repo.read{ReplyAccountingQueue.pending(it,"a").map{r->r.turn.id}})
    }
    @Test fun sourceWithdrawalDuringRequestRejectsWholeResultThenRetainsTheBatch()=runBlocking {
        val turns=(1..5).map{closed()};var withdrawn=false
        assertFalse(processor{if(!withdrawn){core.forget("a",turns[0].userMessageId);withdrawn=true};TextChatResult.Success(output(it))}.reviewNow("a"))
        assertNotNull(claim());assertEquals(5,repo.read{ReplyAccountingQueue.pending(it,"a").size})
        assertTrue(processor{request->
            assertEquals(4,JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray.size())
            TextChatResult.Success(output(request))
        }.reviewNow("a"))
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
    }
    @Test fun historicalForgetKeepsOriginalsButExcludesBothFromReview()=runBlocking {
        val old=closed(text="合成旧事紫色风筝")
        val input="忘记合成旧事紫色风筝，接着聊别的"
        val turn=closed(text=input,spoken="好，聊别的")
        core.forget("a",old.userMessageId)
        core.forget("a",turn.userMessageId)
        repeat(5){closed()};var calls=0
        assertTrue(processor{request->calls++;assertFalse(request.messages.any{"紫色风筝" in it.content});TextChatResult.Success(output(request))}.reviewNow("a"))
        assertEquals(1,calls);assertEquals(input,store.messages().single{it.id==turn.userMessageId}.text)
        assertTrue(repo.sources("a").none{it.source.turnId in setOf(old.userMessageId,turn.userMessageId)})
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()});assertTrue(core.experiences("a").isEmpty())
    }
    @Test fun revisionChangeRejectsLateBatchWithoutRepeatingOldScore()=runBlocking {
        val turns=(1..5).map{closed()};var changed=false
        assertFalse(processor{request->
            if(!changed){repo.tx{it.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(turns[0].id))};changed=true}
            TextChatResult.Success(output(request))
        }.reviewNow("a"))
        assertEquals(5,repo.read{ReplyAccountingQueue.pending(it,"a").size})
        assertTrue(processor{TextChatResult.Success(output(it))}.reviewNow("a"))
        assertTrue(core.relationship("a").inputs.isEmpty())
    }
    @Test fun invalidLastRecordRollsBackAllStateAndCompletionMarkers()=runBlocking {
        repeat(5){closed()};val batch=requireNotNull(claim());val items=repo.read{ReplyAccountingQueue.frozen(it,"a",batch)}
        val records=items.associate{it.source.turnId to recorded(it.source.turnId)}.toMutableMap<Long,com.google.gson.JsonObject?>()
        records[items.last().source.turnId]=JsonParser.parseString("{}").asJsonObject
        assertTrue(runCatching{core.finishReviewBatch(batch,items,records,core.snapshot("a"),System.currentTimeMillis(),active={true})}.isFailure)
        assertEquals(batch,claim());assertEquals(5,repo.read{ReplyAccountingQueue.pending(it,"a").size})
        assertTrue(core.experiences("a").isEmpty());assertTrue(core.relationship("a").inputs.isEmpty())
    }
    @Test fun repeatedWakeupCannotPublishTheSameEventTwice()=runBlocking {
        closed()
        var requests=0
        val p=processor{requests++;TextChatResult.Success(atmosphere("用户原话","我听进去了"))}
        assertTrue(p.reviewNow("a"));val event=core.innerWorld("a").atmosphere!!
        assertTrue(p.reviewNow("a"));assertEquals(event,core.innerWorld("a").atmosphere);assertEquals(1,requests)
    }
    @Test fun retryDuringReviewPreservesTheFrozenPrefixAndLeavesNewSpeechPending()=runBlocking {
        repeat(4){closed()};val fifth=failedPrefix();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val task=async(Dispatchers.Default){processor{request->
            val body=request.messages.last{it.role=="user"}.content
            assertTrue(body.contains("已说出的第一段"));assertFalse(body.contains("重试补充的正文"))
            entered.complete(Unit);release.await();TextChatResult.Success(output(request))
        }.reviewNow("a")}
        entered.await();finishRetry(fifth);release.complete(Unit);assertTrue(task.await())
        assertEquals(listOf(fifth.id),repo.read{ReplyAccountingQueue.pending(it,"a").map{r->r.turn.id}})
        repeat(4){closed()}
        assertTrue(processor{request->assertTrue(request.messages.last{it.role=="user"}.content.contains("重试补充的正文"));TextChatResult.Success(output(request))}.reviewNow("a"))
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
    }
    @Test fun retryOfPublishedPrefixReviewsOnlyNewCompletedSegment()=runBlocking {
        val first=failedPrefix()
        var calls=0
        val p=processor{calls++;TextChatResult.Success(output(it))}
        assertTrue(p.reviewNow("a"));finishRetry(first)
        assertTrue(p.reviewNow("a"));assertTrue(p.reviewNow("a"));assertEquals(2,calls)
        assertTrue(core.relationship("a").inputs.isEmpty())
    }
    @Test fun retryWithoutNewDisplayedTextSkipsAnotherReviewRequest()=runBlocking {
        repeat(4){closed()};val fifth=failedPrefix()
        assertTrue(processor{TextChatResult.Success(output(it))}.reviewNow("a"))
        val ledger=ChatLedger(store);val retry=requireNotNull(ledger.retry(fifth.id,"fake"));ledger.fail(retry.id,retry.attempt,ChatFailure.NETWORK)
        assertTrue(processor{error("Unchanged actual dialogue must not be reviewed twice")}.reviewNow("a"))
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
    }
    @Test fun successfulContactSurvivesReplyRetryAndIsNotRunAgainByReview()=runBlocking {
        core.setPolicy("a",true,CompanionRuntime.owner)
        val ledger=ChatLedger(store);val t=ledger.begin("a","过会儿再聊聊进展","fake");val source=core.sourceFor(t);val now=System.currentTimeMillis()
        val args=org.json.JSONObject("""{"action":"set","when":"1秒后","content":"回头聊进展"}""")
        assertEquals("R1",AppointmentTool.run(repo,t,args,now,{null}){true}["id"])
        assertEquals(now+1000,core.queued().single().notBefore)
        ledger.fail(t.id,t.attempt,ChatFailure.TIMEOUT);val retry=requireNotNull(ledger.retry(t.id,"fake"))
        assertEquals("R1",AppointmentTool.run(repo,retry,args,now,{null}){true}["id"]);assertEquals(1,core.queued().size)
        assertTrue(ledger.finish(retry.id,retry.attempt,"已安排再考虑"));repeat(4){closed()}
        assertEquals(1,core.queued().size);assertTrue(processor{TextChatResult.Success(output(it))}.reviewNow("a"))
        assertEquals(1,core.queued().size);assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
    }
    @Test fun invalidMemoryAliasCannotCreateAnAppointment()=runBlocking {
        core.setPolicy("a",true,"test")
        val turn=ChatLedger(store).begin("a","明天提醒我","fake")
        val args=org.json.JSONObject("""{"action":"set","when":"1小时后","content":"提醒我","memory_id":"M99"}""")
        assertTrue(runCatching{AppointmentTool.run(repo,turn,args,System.currentTimeMillis(),{null}){true}}.isFailure)
        assertTrue(core.queued().isEmpty())
    }

    @Test fun migratedFrozenPrefixAcceptsNewReviewAndIndependentEvidenceRetracts():Unit=runBlocking {
        val first=closed(text="我打算去旅行");val second=failedPrefix()
        val frozen=requireNotNull(claim())
        val oldDb=store.writableDatabase
        val old=com.google.gson.Gson().toJsonTree(frozen).asJsonObject.apply{remove("segmentId");remove("usedSlots")}
        oldDb.execSQL("UPDATE preferences SET value=? WHERE key=?",arrayOf(old.toString(),ReplyAccountingQueue.batchKey("a")))
        // Materialize the v27 shape before reopening via SQLiteOpenHelper.
        oldDb.execSQL("DROP TABLE inner_evidence");oldDb.execSQL("DROP TABLE inner_events");oldDb.execSQL("DROP TABLE inner_legacy")
        oldDb.execSQL("DROP INDEX inner_use")
        oldDb.legacyTestTable("companion_receipts", """
            message_id INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
            role TEXT NOT NULL REFERENCES friends(id) ON DELETE CASCADE,opportunity_id TEXT UNIQUE,
            delivery TEXT NOT NULL,claim_owner TEXT NOT NULL DEFAULT '',claimed_at INTEGER,
            requested_at INTEGER,observed_at INTEGER,clicked_at INTEGER,read_at INTEGER,
            FOREIGN KEY(role,message_id) REFERENCES messages(friend_id,id) ON DELETE CASCADE
        """, "inner_care_event_id")
        oldDb.version=27;store.close()
        store=Store(context,"$name.db");repo=ProcessingRepository(store);core=CompanionRepository(store)
        assertEquals(28,store.readableDatabase.version)
        assertNull(core.legacyInner("b"));assertEquals(frozen.id,requireNotNull(claim()).segment)
        assertTrue(processor{request->
            assertTrue(request.messages.last().content.contains("已说出的第一段"))
            TextChatResult.Success("""{"records":[{"source":1,"record":null},{"source":2,"record":null}],"events":[{"kind":"thought","topic":"care","op":"create","line":"挂念这次旅行","evidence":[{"source":1,"quote":"旅行"},{"source":2,"quote":"用户原话"}]}]}""")
        }.reviewNow("a"))
        val state=core.innerWorld("a");assertEquals(setOf(first.userMessageId,second.userMessageId),state.thoughts.single().evidence.map{it.ref.turnId}.toSet())
        val db=store.writableDatabase
        db.execSQL("WITH RECURSIVE i(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM i WHERE n<10000) INSERT INTO messages(friend_id,body,mine,created) SELECT 'a','无关历史',1,n FROM i")
        val began=android.os.SystemClock.elapsedRealtime()
        repeat(10){assertEquals(state,core.innerWorld("a"))}
        android.util.Log.i("phase2a-baseline","10000 unrelated messages, 10 projections ms="+(android.os.SystemClock.elapsedRealtime()-began))
        db.execSQL("UPDATE messages SET body='换了去向' WHERE id=?",arrayOf(first.userMessageId))
        assertTrue(core.innerWorld("a").thoughts.isEmpty())
    }
    @Test fun reviewCommitWaitsForActiveReplySoInnerVersionsDoNotCauseSourceChanged():Unit=runBlocking {
        closed(text="第一段原话")
        val seed="""{"records":[{"source":1,"record":null}],"events":[
            {"kind":"atmosphere","op":"set","line":"旧心境","evidence":[{"source":1,"quote":"第一段原话"}]},
            {"kind":"thought","topic":"care","op":"create","line":"旧挂念","evidence":[{"source":1,"quote":"第一段原话"}]}
        ]}"""
        assertTrue(processor{TextChatResult.Success(seed)}.reviewNow("a"))
        val oldAtmosphere=requireNotNull(core.innerWorld("a").atmosphere)
        val oldThought=core.innerWorld("a").thoughts.single()

        closed(text="第二段原话")
        val modelDone=CompletableDeferred<Unit>()
        var held=false
        ReplyGate.enter("a");held=true
        try {
            val liveSnapshot=core.snapshot("a").copy(innerVersions=listOf(oldAtmosphere.id,oldThought.id))
            assertTrue(core.current(liveSnapshot))
            val reviewTask=async(Dispatchers.Default){
                processor{
                    modelDone.complete(Unit)
                    TextChatResult.Success("""{"records":[{"source":1,"record":null}],"events":[
                        {"kind":"atmosphere","op":"set","line":"新心境","evidence":[{"source":1,"quote":"第二段原话"}]},
                        {"kind":"thought","topic":"care","op":"update","target":1,"line":"更新后的挂念","evidence":[{"source":1,"quote":"第二段原话"}]}
                    ]}""")
                }.reviewNow("a")
            }
            withTimeout(3000){modelDone.await()}
            delay(150)
            assertFalse("回话进行中，段后回味不能抢先落库",reviewTask.isCompleted)
            assertEquals(oldAtmosphere.id,core.innerWorld("a").atmosphere?.id)
            assertTrue("主聊天快照里的心境编号应保持有效，不能触发 SOURCE_CHANGED",core.current(liveSnapshot))
            ReplyGate.leave("a");held=false
            assertTrue(withTimeout(3000){reviewTask.await()})
        } finally {
            if(held)ReplyGate.leave("a")
        }
        assertEquals("新心境",core.innerWorld("a").atmosphere?.line)
        assertEquals("更新后的挂念",core.innerWorld("a").thoughts.single().line)
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
    }
    @Test fun reviewCommitSkipsSaveWhenReplyGateTimesOutKeepingQueueAndSnapshot():Unit=runBlocking {
        closed(text="超时测试原话")
        val before=core.snapshot("a")
        ReplyGate.enter("a")
        try {
            val saved=withTimeout(3000){
                processor(replyWaitMillis=120L){
                    TextChatResult.Success(atmosphere("超时测试原话","超时兜兜心境"))
                }.reviewNow("a")
            }
            assertFalse("门外等超时必须安全返回 false，不能硬写心境",saved)
        } finally {
            ReplyGate.leave("a")
        }
        assertNull("超时后不能写入新心境",core.innerWorld("a").atmosphere)
        assertTrue("超时后队列必须保留待下次重试",repo.read{ReplyAccountingQueue.pending(it,"a").isNotEmpty()})
        assertTrue("主聊天快照不能被破坏",core.current(before))
    }
    @Test fun proactiveReferencesAreReadOnlyAndIncludeCoreMemories():Unit=runBlocking {
        val coreMemory=repo.manualSave("a",null,"合成核心复诊安排",MemoryCategory.STATE_FACT,true,true,MemoryAbout.USER)
        val normal=repo.manualSave("a",null,"复诊记得带医保卡",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        repo.tx{db->
            db.delete("memory_recall_state",null,null)
            db.delete("preferences","key=?",arrayOf("memory-core-set:a"))
            db.delete("candidate_injections",null,null)
        }
        val refs=repo.read{db->repo.proactiveReferences(db,"a","复诊",emptyMap(),System.currentTimeMillis(),null)}
        assertTrue(refs.any{it.memoryId==coreMemory.id})
        assertTrue(refs.any{it.memoryId==normal.id})
        repo.read{db->
            assertEquals(0L,android.database.DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM memory_recall_state",null))
            assertEquals(0L,android.database.DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM preferences WHERE key=?",arrayOf("memory-core-set:a")))
            assertEquals(0L,android.database.DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM candidate_injections",null))
        }
    }
    @Test fun proactiveSnapshotConsistencyTracksRulesHistoryTopicsAndAtmosphere():Unit=runBlocking {
        repo.saveMemoryRules(MemoryRules())
        val turn=closed(text="合成复诊安排")
        repo.tx{db->
            db.execSQL("INSERT INTO companion_opportunities(id,role,source_id,revision,epoch,policy_version,not_before,expires_at,reason,state) VALUES('daily:probe','a',NULL,0,0,0,0,0,'已发话题','send')")
            val mid=db.insertOrThrow("messages",null,android.content.ContentValues().apply{put("friend_id","a");put("body","最近发出的主动话题");put("mine",0);put("created",System.currentTimeMillis())})
            db.execSQL("INSERT INTO companion_receipts(message_id,role,opportunity_id,delivery) VALUES(?,?,?,'ready')",arrayOf<Any>(mid,"a","daily:probe"))
        }
        assertTrue(processor{TextChatResult.Success(atmosphere("合成复诊安排","有点惦记明天的复诊"))}.reviewNow("a"))
        val o=CompanionOpportunity("followup","a",0,1,0,0,0,Long.MAX_VALUE,"接着上次的话聊聊","running",1,"followup")
        val snap=core.contactSnapshot(o,"复诊",4000)
        assertTrue(snap.historySources.any{it.turnId==turn.userMessageId})
        assertTrue(snap.recentTopics!!.contains("最近发出的主动话题"))
        assertTrue(snap.proactivePrompt.contains("有点惦记明天的复诊"))
        assertTrue(core.current(snap))
        repo.saveMemoryRules(MemoryRules(recentRounds=41))
        assertFalse(core.current(snap))
        val snap2=core.contactSnapshot(o,"复诊",4000)
        assertTrue(core.current(snap2))
        repo.tx{db->db.execSQL("UPDATE messages SET body='最近话题已被改写' WHERE friend_id='a' AND body='最近发出的主动话题'")}
        assertFalse(core.current(snap2))
        val snap3=core.contactSnapshot(o,"复诊",4000)
        assertTrue(core.current(snap3))
        val event=requireNotNull(core.innerWorld("a").atmosphere)
        assertTrue(core.editInner("a",event.id,"correct"))
        assertFalse(core.current(snap3))
        val snap4=core.contactSnapshot(o,"复诊",4000)
        assertTrue(core.current(snap4))
        SourceChanges(repo).run{confirm(preview("a",turn.userMessageId,"user","复诊安排改了",false))}
        assertFalse(core.current(snap4))
    }

    @Test fun reviewIncludesReadOnlyMemoryRefsRejectsMidFlightEditAndEvictsInOrder():Unit=runBlocking {
        // Seed a core long-term memory.
        val mem=repo.manualSave("a",null,"晚星对芒果严重过敏",MemoryCategory.USER_PROFILE,false,true,MemoryAbout.USER)
        val turn=closed(text="今天买了一杯饮品")
        val seenContents=mutableListOf<String>()
        var editedMidFlight=false
        val model=processor{req->
            val sys=req.messages.joinToString("\n"){it.content}
            seenContents+=sys
            if(!editedMidFlight){
                editedMidFlight=true
                // Edit the referenced long-term memory mid-flight -> commit MUST be discarded and queue kept.
                repo.tx{db->repo.saveMemory(db,mem.copy(text="晚星对花生严重过敏",version=mem.version+1))}
            }
            TextChatResult.Success("""{"records":[{"source":1,"record":null}],"events":[{"kind":"thought","topic":"care","op":"create","line":"担心饮品里有过敏物","evidence":[{"source":1,"quote":"今天买了一杯饮品"}]}]}""")
        }
        assertFalse("Mid-flight memory change must discard review commit",model.reviewNow("a"))
        assertTrue("Expected read-only memory ref field in notes",seenContents.first().contains("已知长期记忆参考"))
        assertTrue("Memory ref must contain text",seenContents.first().contains("晚星对芒果严重过敏"))
        assertFalse("Memory ref must not expose memory id",seenContents.first().contains(mem.id))
        assertEquals(1,model.status("a").pendingRounds)
        assertTrue(core.innerWorld("a").thoughts.isEmpty())

        // Strict quote rule: quote taken only from long-term memory ref (not batch input) is ignored.
        val quoteCheck=ReviewBatchModel.parse(
            """{"records":[{"source":1,"record":null}],"events":[{"kind":"thought","topic":"care","op":"create","line":"提醒避开芒果","evidence":[{"source":1,"quote":"对芒果严重过敏"}]}]}""",
            requireNotNull(claim("a")),
            repo.read{db->ReplyAccountingQueue.frozen(db,"a",requireNotNull(ReplyAccountingQueue.batch(db,"a")))},
            emptyList(),
            AppServices.companionClock(),
        )
        assertTrue("Quote only from memory ref must be ignored",quoteCheck.events.isEmpty())

        // Capacity fallback order: drop memory refs -> drop notes -> rethrow for split.
        val attempts=mutableListOf<String>()
        val cfg=ModelConfig("fake","fake","custom","https://example.invalid","fake",64000,2048)
        val b=requireNotNull(repo.read{db->ReplyAccountingQueue.batch(db,"a")})
        val batchItems=repo.read{db->ReplyAccountingQueue.frozen(db,"a",b)}
        val fakeThought=InnerEvent("t1","seg0",1,"thought","care","create",null,null,"model",null,"旧挂念",1000L,1000L)
        val fakeMem=ReviewMemoryRef("m1",1,"核心参考内容","fp",true)
        val fallbackClient=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                val noteMsg=request.messages.getOrNull(1)?.takeIf{it.role=="system"}?.content.orEmpty()
                attempts+=noteMsg
                return if(attempts.size<=2)TextChatResult.Failure(ChatFailure.CONTEXT_CAPACITY)
                else TextChatResult.Success("""{"records":[{"source":1,"record":null}],"events":[]}""")
            }
        }
        val fbRes=ReviewBatchModel.run(fallbackClient,cfg,"k",b,batchItems,listOf(fakeThought),emptyList(),"p",2000L,active={true},streamAlive={true},memoryRefs=listOf(fakeMem))
        assertEquals(3,attempts.size)
        assertTrue(attempts[0].contains("已知长期记忆参考")&&attempts[0].contains("旧挂念"))
        assertTrue(!attempts[1].contains("已知长期记忆参考")&&attempts[1].contains("旧挂念"))
        assertEquals("",attempts[2])
        assertTrue(fbRes.usedMemoryRefs.isEmpty())
    }

    @Test fun chatCurrentAllowsNaturallyFadedCareWhileChatAndWakeSkipItAndCorrectionInvalidates():Unit=runBlocking {
        val originalClock=AppServices.companionClock
        val base=System.currentTimeMillis()
        var fakeNow=base
        val clockCore=CompanionRepository(store){fakeNow}
        try{
            AppServices.companionClock={fakeNow}
            val t1=closed(text="今晚加班有点累")
            val t2=closed(text="明天还要继续加班")
            val h1=RelationshipBackup.hash("今晚加班有点累")
            val h2=RelationshipBackup.hash("明天还要继续加班")
            repo.tx{db->
                InnerEvents.insert(db,"a",InnerEvent("care-fade-1","sc1",1,"thought","care","create",null,null,"model",null,"担心他今晚加班太累",base,base,listOf(InnerEvidence(SourceRef("a",t1.userMessageId,1),h1))))
                InnerEvents.insert(db,"a",InnerEvent("care-fade-2","sc2",1,"thought","care","create",null,null,"model",null,"担心他明天继续加班",base,base,listOf(InnerEvidence(SourceRef("a",t2.userMessageId,1),h2))))
            }
            val snap1=clockCore.snapshot("a").copy(innerVersions=listOf("care-fade-1"))
            val snap2=clockCore.snapshot("a").copy(innerVersions=listOf("care-fade-2"))
            assertTrue(repo.read{db->clockCore.chatCurrent(db,snap1)})
            assertTrue(repo.read{db->clockCore.chatCurrent(db,snap2)})

            // Advance 14 days so both cares naturally fade.
            fakeNow=base+InnerEvents.CARE_FADE_MS
            assertTrue(repo.read{db->InnerEvents.view(db,"a",InnerPurpose.CHAT,fakeNow).thoughts.isEmpty()})
            assertTrue(repo.read{db->InnerEvents.view(db,"a",InnerPurpose.WAKE,fakeNow).thoughts.isEmpty()})
            assertTrue("自然淡去但证据仍有效的 care 必须允许冷恢复",repo.read{db->clockCore.chatCurrent(db,snap1)})
            assertTrue("自然淡去但证据仍有效的 care 必须允许冷恢复",repo.read{db->clockCore.chatCurrent(db,snap2)})

            // Correcting care-fade-1 invalidates snap1 immediately.
            assertTrue(clockCore.editInner("a","care-fade-1","correct"))
            assertFalse(repo.read{db->clockCore.chatCurrent(db,snap1)})
            assertTrue(repo.read{db->clockCore.chatCurrent(db,snap2)})

            // Retracting/deleting the source message of care-fade-2 invalidates snap2 immediately.
            SourceChanges(repo).run{confirm(preview("a",t2.userMessageId,"user","",true))}
            assertFalse(repo.read{db->clockCore.chatCurrent(db,snap2)})
        }finally{
            AppServices.companionClock=originalClock
        }
    }

    @Test fun reviewWithFadedCareStopsRetryImmediatelyAfterUserCorrectionAndRequeues():Unit=runBlocking {
        val now=AppServices.companionClock()
        val oldTime=now-16*InnerEvents.DAY
        val oldTurn=closed(text="那周连续加班太累了")
        val oldHash=RelationshipBackup.hash("那周连续加班太累了")
        repo.tx{db->
            InnerEvents.insert(db,"a",InnerEvent("faded-rt","sf-rt",1,"thought","care","create",null,null,"model",null,"担心他那周连续加班太累",oldTime,oldTime,listOf(InnerEvidence(SourceRef("a",oldTurn.userMessageId,1),oldHash))))
        }
        // Flush oldTurn from pending review queue so only the new turn is reviewed.
        assertTrue(processor{TextChatResult.Success("""{"records":[{"source":1,"record":null}],"events":[]}""")}.reviewNow("a"))
        closed(text="这周连续加班太累了")
        var calls=0
        val seenNotes=mutableListOf<String>()
        val firstClient=processor{req->
            calls++
            seenNotes+=req.messages.joinToString("\n"){it.content}
            assertTrue(core.editInner("a","faded-rt","correct"))
            TextChatResult.Failure(ChatFailure.TRUNCATED)
        }
        assertFalse("中途纠错装包挂念后必须停发重试且不提交",firstClient.reviewNow("a"))
        assertEquals("不得发出第 2 次重试请求",1,calls)
        assertTrue(seenNotes.first().contains("担心他那周连续加班太累"))
        assertTrue(seenNotes.first().contains("已淡去"))
        assertEquals(1,firstClient.status("a").pendingRounds)

        val secondNotes=mutableListOf<String>()
        val secondClient=processor{req->
            secondNotes+=req.messages.joinToString("\n"){it.content}
            TextChatResult.Success("""{"records":[{"source":1,"record":null}],"events":[]}""")
        }
        assertTrue(secondClient.reviewNow("a"))
        assertFalse(secondNotes.first().contains("担心他那周连续加班太累"))
        assertEquals(0,secondClient.status("a").pendingRounds)
    }
}
