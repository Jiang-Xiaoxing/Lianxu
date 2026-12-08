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
        assertTrue(ledger.recordSpoken(t.id,t.attempt,"已说出的第一段🙂",AppMutationGate.epoch()))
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
    private fun processor(reply:suspend(TextChatRequest)->TextChatResult)=ReplyAccounting(store,ModelAccess(vault),object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=reply(request)
    })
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
            val source=turn.userMessageId
            val response="""{"records":[{"source":$source,"record":{"备注":"附注","learning":{"phase":"$phase","id":"$id","kind":"interest","scope":"读书","content":"$content","evidence":[{"source":$source,"layer":"fact"}]}}}]}"""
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

    @Test fun noteOnlyReviewKeepsTheRelationshipEventAcceptedDuringChat()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a","谢谢你陪我看电影","fake")
        val source=core.sourceFor(turn)
        val event=RelationInputContract.reviewEvent(JsonParser.parseString("""{"P":"轻"}""").asJsonObject,source)
        val accepted=requireNotNull(RelationInputContract.parse(event,source,System.currentTimeMillis(),0,emptyList()))
        assertTrue(core.accept(turn,ExperienceProposal(relationInput=accepted),core.snapshot("a")){true})
        assertTrue(ledger.finish(turn.id,turn.attempt,"我也很开心"))
        val response="""{"records":[{"source":${source.turnId},"record":{"关系输入":null,"innerNote":"下次也想一起看"}}]}"""
        assertTrue(processor{TextChatResult.Success(response)}.reviewNow("a"))
        val view=core.relationship("a")
        assertEquals(.3,view.inputs.single{it.source==source}.p!!,0.0)
        assertTrue(view.modelMaterial.contains("下次也想一起看"))
    }
    @Test fun damagedNewerProposalDoesNotHideTheValidNote()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        val turn=closed()
        val response="""{"records":[{"source":${turn.userMessageId},"record":{"关系输入":null,"innerNote":"想他了"}}]}"""
        assertTrue(processor{TextChatResult.Success(response)}.reviewNow("a"))
        repo.tx{db->db.execSQL("""INSERT INTO companion_sources(role,source_id,revision,created,proposal,committed)
            SELECT role,source_id,revision+1,created,?,1 FROM companion_sources WHERE role=? AND source_id=?""",
            arrayOf<Any>("""{"innerNote":""","a",turn.userMessageId))}
        assertTrue(core.relationship("a").modelMaterial.contains("想他了"))
    }

    @Test fun committedNoteFollowsSourceEditsWithdrawalAndPermission()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        for(mode in listOf("edit","retract","forget","dispute")){
            val turn=closed(text="我们明天去看电影")
            val note="我还期待这场电影$mode"
            val response="""{"records":[{"source":${turn.userMessageId},"record":{"关系输入":{"P":"轻"},"innerNote":"$note"}}]}"""
            assertTrue(processor{TextChatResult.Success(response)}.reviewNow("a"))
            assertTrue(core.relationship("a").modelMaterial.contains(note))
            assertFalse(core.relationship("b").modelMaterial.contains(note))
            val source=core.relationship("a").inputs.single{it.source.turnId==turn.userMessageId}.source
            when(mode){
                "forget"->core.forget("a",source.turnId)
                "dispute"->assertTrue(core.correctRelationshipRecord(source))
                else->SourceChanges(repo).run{confirm(preview("a",source.turnId,"user","计划变了",mode=="retract"))}
            }
            assertFalse(core.relationship("a").modelMaterial.contains(note))
        }
    }
    @Test fun unverifiedLegacyFeelingKeepsNewRoundsPendingWithoutCallingTheModel()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        val before=core.relationship("a").state
        repo.tx{db->val saved=requireNotNull(RelationFeeling.read(db,"a"));RelationFeeling.write(db,"a",saved.copy(attributionIncomplete=true))}
        val turn=closed(text="旧状态待核对时的新原话",spoken="已经显示的新回复")
        var calls=0
        assertFalse(processor{calls++;TextChatResult.Success(output(it))}.reviewNow("a"));assertEquals(0,calls)
        val view=core.relationship("a");assertTrue(view.attributionIncomplete);assertEquals(before,view.state)
        assertEquals(RelationshipPrompt.UNVERIFIED,view.modelMaterial);assertFalse(view.modelMaterial.contains("信任="))
        val pending=repo.read{ReplyAccountingQueue.pending(it,"a")};assertEquals(listOf(turn.userMessageId),pending.map{it.source.turnId})
        val batch=repo.read{requireNotNull(ReplyAccountingQueue.batch(it,"a"))}
        val frozen=repo.read{ReplyAccountingQueue.frozen(it,"a",batch)}
        assertFalse(core.finishReviewBatch(batch,frozen,frozen.associate{it.source.turnId to null},core.snapshot("a"),System.currentTimeMillis()){true})
        assertEquals(pending,repo.read{ReplyAccountingQueue.pending(it,"a")})
        assertEquals(TurnState.COMPLETED,ChatLedger(store).all().single().state)
        assertTrue(store.messages().any{it.mine&&it.text=="旧状态待核对时的新原话"})
        assertTrue(store.messages().any{!it.mine&&it.text=="已经显示的新回复"})
        store.close();store=Store(context,"$name.db");repo=ProcessingRepository(store);core=CompanionRepository(store)
        assertTrue(core.relationship("a").attributionIncomplete)
        assertEquals(pending,repo.read{ReplyAccountingQueue.pending(it,"a")})
        assertEquals(batch,repo.read{ReplyAccountingQueue.batch(it,"a")})
    }
    @Test fun attributionFailureDuringCommitRollsBackRecordsAndKeepsTheRetryPending()=runBlocking {
        repo.saveMemoryRules(MemoryRules(reviewRounds=1))
        val first=failedPrefix()
        assertTrue(processor{TextChatResult.Success(positiveOutput(it))}.reviewNow("a"))
        val view=core.relationship("a")
        repo.tx{db->
            val saved=requireNotNull(RelationFeeling.read(db,"a"))
            val cursor=requireNotNull(RelationSnapshotCodec.decode(saved.cursor,view.start,view.parameters))
            cursor.advance(System.currentTimeMillis()+40*RelationshipProjector.DAY);cursor.compact()
            assertTrue(cursor.impacts.keys.any{it.turnId<0})
            RelationFeeling.write(db,"a",saved.copy(cursor=RelationSnapshotCodec.encode(cursor),merged=null,
                fulfillmentSources=null,archivedUndo=null,unverifiableSources=null,unattributedMerged=null))
        }
        finishRetry(first)
        assertFalse(core.relationship("a").attributionIncomplete)
        fun proposal()=store.readableDatabase.rawQuery("SELECT proposal FROM companion_sources WHERE role='a' AND source_id=?",arrayOf(first.userMessageId.toString())).use{assertTrue(it.moveToFirst());it.getString(0)}
        val originalProposal=proposal();val originalFeeling=repo.read{requireNotNull(RelationFeeling.read(it,"a"))}
        var calls=0
        val processor=processor{calls++;TextChatResult.Success(output(it))}
        assertFalse(processor.reviewNow("a"));assertEquals(1,calls)
        assertEquals(originalProposal,proposal())
        val saved=repo.read{requireNotNull(RelationFeeling.read(it,"a"))}
        assertTrue(saved.attributionIncomplete);assertEquals(originalFeeling.cursor,saved.cursor);assertEquals(originalFeeling.ledger,saved.ledger)
        assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").any{row->row.turn.id==first.id&&row.turn.attempt==2}})
        assertNotNull(repo.read{ReplyAccountingQueue.batch(it,"a")})
        assertFalse(processor.reviewNow("a"));assertEquals(1,calls)
        assertTrue(store.messages().any{it.text.contains("重试补充的正文")})
    }
    @Test fun oversizedBatchPreservesOrderAndFrozenTailAcrossFailureAndRestart()=runBlocking {
        val spoken="实际显示".repeat(5000)
        val turns=(1..5).map{closed(spoken=spoken)}
        val committed=mutableListOf<Long>();var calls=0
        fun ids(request:TextChatRequest):List<Long>{
            val data=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
            data.forEach{assertEquals(spoken,it.asJsonObject["已实际说过的正文"].asString)}
            return data.map{it.asJsonObject["source"].asLong}
        }
        fun records(chunk:List<Long>)="""{"records":[${chunk.joinToString{ """{"source":$it,"record":${recorded(it)}}""" }}]}"""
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
        assertEquals(5,repo.read{db->db.rawQuery("SELECT count(*) FROM companion_sources WHERE role='a' AND committed=1",null).use{it.moveToFirst();it.getInt(0)}})
        val inputs=core.relationship("a").inputs;assertEquals(turns.map{it.userMessageId},inputs.map{it.source.turnId})
        assertTrue(inputs.all{(it.p?:0.0)>0});assertTrue(resume.reviewNow("a"));assertEquals(inputs,core.relationship("a").inputs)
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
        val firstInputs=core.relationship("a").inputs;assertTrue(firstInputs.isNotEmpty());assertTrue(firstInputs.size<5)
        val withdrawn=turns.last().userMessageId;core.forget("a",withdrawn)
        val resumed=mutableListOf<Long>()
        assertTrue(processor{request->
            val ids=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray.map{it.asJsonObject["source"].asLong}
            assertFalse(withdrawn in ids);resumed.addAll(ids);TextChatResult.Success(positiveOutput(request))
        }.reviewNow("a"))
        assertEquals(turns.dropLast(1).map{it.userMessageId},core.relationship("a").inputs.map{it.source.turnId})
        assertTrue(firstInputs.none{it.source.turnId in resumed});assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
        assertEquals("合成用户原话",store.messages().single{it.id==withdrawn}.text)
    }
    @Test fun retryAppendedSpeechCannotEnterFrozenSplitTailOrDoubleCountItsRelation()=runBlocking {
        val spoken="实际显示".repeat(5000);repeat(4){closed(spoken=spoken)}
        val ledger=ChatLedger(store);val fifth=ledger.begin("a","合成用户原话","fake")
        assertTrue(ledger.recordSpoken(fifth.id,1,spoken,AppMutationGate.epoch()));ledger.fail(fifth.id,1,ChatFailure.NETWORK)
        var calls=0
        assertFalse(processor{request->calls++;if(calls==1)TextChatResult.Success(positiveOutput(request))else TextChatResult.Failure(ChatFailure.NETWORK)}.reviewNow("a"))
        val firstSources=core.relationship("a").inputs.map{it.source.turnId};assertTrue(firstSources.isNotEmpty());assertFalse(fifth.userMessageId in firstSources)
        val retry=requireNotNull(ledger.retry(fifth.id,"fake"));val extended=spoken+"\n\n重试后来才说的正文"
        assertTrue(ledger.finish(retry.id,retry.attempt,extended))
        var oldSeen=false
        assertTrue(processor{request->
            val rows=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
            rows.forEach{row->val id=row.asJsonObject["source"].asLong;assertFalse(id in firstSources)
                if(id==fifth.userMessageId){oldSeen=true;assertEquals(spoken,row.asJsonObject["已实际说过的正文"].asString)}}
            TextChatResult.Success(positiveOutput(request))
        }.reviewNow("a"))
        assertTrue(oldSeen);assertEquals(listOf(fifth.userMessageId),repo.read{ReplyAccountingQueue.pending(it,"a").map{row->row.source.turnId}})
        val before=core.relationship("a");assertEquals(5,before.inputs.size)
        repo.saveMemoryRules(MemoryRules(reviewRounds=1));var newSeen=false
        assertTrue(processor{request->
            val row=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray.single().asJsonObject
            assertEquals(fifth.userMessageId,row["source"].asLong);assertEquals(extended,row["已实际说过的正文"].asString);newSeen=true
            TextChatResult.Success(positiveOutput(request))
        }.reviewNow("a"))
        assertTrue(newSeen);val after=core.relationship("a");assertEquals(before.inputs,after.inputs)
        assertEquals(before.state.trust,after.state.trust,1e-5);assertTrue(repo.read{ReplyAccountingQueue.pending(it,"a").isEmpty()})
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
            assertFalse(request.messages.last{it.role=="user"}.content.contains("\"source\":${turns[0].userMessageId},"))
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
        assertTrue(runCatching{core.finishReviewBatch(batch,items,records,core.snapshot("a"),System.currentTimeMillis()){true}}.isFailure)
        assertEquals(batch,claim());assertEquals(5,repo.read{ReplyAccountingQueue.pending(it,"a").size})
        assertTrue(core.experiences("a").isEmpty());assertTrue(core.relationship("a").inputs.isEmpty())
    }
    @Test fun repeatedWakeupCannotPublishTheSameRelationshipInputTwice()=runBlocking {
        repeat(5){closed()};var requests=0
        val p=processor{request->
            requests++
            val rows=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
            TextChatResult.Success("""{"records":[${rows.joinToString{val id=it.asJsonObject["source"].asLong;"""{"source":$id,"record":${recorded(id)}}"""}}]}""")
        }
        assertTrue(p.reviewNow("a"));assertEquals(5,core.relationship("a").inputs.size)
        val before=core.relationship("a").inputs
        assertTrue(p.reviewNow("a"));assertEquals(before,core.relationship("a").inputs);assertEquals(1,requests)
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
    @Test fun retryAfterPublishedReviewUpdatesTheSameSourceInsteadOfAddingAnotherScore()=runBlocking {
        repeat(4){closed()};val fifth=failedPrefix();var calls=0
        val p=processor{request->
            calls++;val rows=JsonParser.parseString(request.messages.last{it.role=="user"}.content).asJsonArray
            TextChatResult.Success("""{"records":[${rows.joinToString{val id=it.asJsonObject["source"].asLong;"""{"source":$id,"record":${recorded(id)}}"""}}]}""")
        }
        assertTrue(p.reviewNow("a"));assertEquals(5,core.relationship("a").inputs.size)
        finishRetry(fifth);repeat(4){closed()};assertTrue(p.reviewNow("a"))
        val rows=core.relationship("a").inputs
        assertEquals(9,rows.size);assertEquals(1,rows.count{it.source.turnId==fifth.userMessageId});assertEquals(2,calls)
        assertTrue(p.reviewNow("a"));assertEquals(rows,core.relationship("a").inputs);assertEquals(2,calls)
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
}
