package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

/** Isolated synthetic DB and mock transport; never uses the user's model configuration. */
class AdaptiveMemoryEngineTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store
    private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault
    private lateinit var name:String
    private lateinit var scope:CoroutineScope
    @Before fun setup()=runBlocking {
        name="adaptive-${System.nanoTime()}.db";store=Store(context,name);repo=ProcessingRepository(store)
        store.add(listOf(Friend("a","合成甲","合成设定"),Friend("b","合成乙","隔离角色")),false)
        vault=ModelVault(context,"adaptive-${System.nanoTime()}")
        val cfg=ModelConfig("synthetic","Synthetic","custom","https://example.invalid/v1","synthetic",64000,2048)
        vault.save(cfg,"synthetic-key-only");vault.setPurpose(ModelPurpose.MEMORY,cfg.id)
        repo.saveMemoryRules(MemoryRules(adaptiveContext=true));scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    }
    @After fun close(){scope.cancel();vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase(name)}
    private suspend fun turns(count:Int,size:Int=4,role:String="a"){
        val ledger=ChatLedger(store)
        repeat(count){val t=ledger.begin(role,"甲".repeat(size),"synthetic");assertTrue(ledger.finish(t.id,t.attempt,"乙".repeat(size)))}
    }
    private fun client(visit:(JSONObject)->Unit={})=object:TextChatClient {
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            assertEquals("synthetic-key-only",key)
            assertTrue(request.messages.sumOf{ConservativeTokens.tokens(it.content)}+request.outputLimit<=config.contextTokens)
            val d=JSONObject(request.messages.last().content);visit(d)
            return TextChatResult.Success(JSONObject().put("batch_id",d.getString("batch_id")).put("character_id","a").put("operations",JSONArray()).put("operation_count",0).put("complete",true).put("end_marker",d.getString("batch_id")).toString())
        }
    }
    @Test fun seventyShortRoundsConvergeToTargetRoundsOnBackgroundThreshold()=runBlocking {
        // 16 轮/6000 token 单批双限：70→48 需 16 + 6 两批追平。
        val chat=ModelConfig("bigchat","大窗口","custom","https://example.invalid/v1","big",307200,4096)
        vault.save(chat,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,chat.id)
        turns(70);var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).catchUp("a")
        assertTrue(run.success);assertEquals(2,calls);assertEquals(48,repo.recentSources("a").size)
    }
    @Test fun cursorRetiresOnlyEnoughToMeetAdaptiveBudgetWithoutUsingTheModel()=runBlocking {
        turns(12,180)
        val original=repo.recentSources("a")
        val cursor=original[8].source.turnId
        repo.tx{it.execSQL("INSERT INTO memory_progress VALUES('a',?)",arrayOf(cursor))}
        val costs=original.map{it.tokens}
        val budget=7000
        val count=AdaptiveContext.summaryCount(costs,budget)
        assertTrue(count in 1..9)
        vault.delete("synthetic")
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",historyBudget=budget)
        assertTrue(run.success);assertTrue(run.changed);assertEquals(0,calls)
        assertEquals(original.drop(count),repo.recentSources("a"))
        assertEquals(original,repo.sources("a"))
        val forced=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true)
        assertTrue(forced.success);assertEquals(original.drop(count+1),repo.recentSources("a"));assertEquals(0,calls)
    }
    @Test fun editedSourceUnderCursorStillGoesToTheModelWithoutCoveredNeighbors()=runBlocking {
        repo.saveMemoryRules(MemoryRules(adaptiveContext=false))
        turns(41)
        val original=repo.recentSources("a")
        repo.tx{it.execSQL("INSERT INTO memory_progress VALUES('a',?)",arrayOf(original[39].source.turnId))}
        val change=SourceChanges(repo)
        val first=original.first().source.turnId
        change.confirm(change.preview("a",first,"user","编辑后需要重新总结",false))
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{request->
            calls++
            val dialogue=request.getJSONArray("target_dialogue")
            assertEquals(1,dialogue.length())
            assertEquals(first,dialogue.getJSONObject(0).getLong("turn"))
            assertEquals(2L,dialogue.getJSONObject(0).getLong("version"))
        },{}).catchUp("a")
        assertTrue(run.success);assertEquals(1,calls)
        assertEquals(original.drop(1),repo.recentSources("a"))
    }
    @Test fun longDialogueUsesCompletePrefixBeforeFortyAndPreservesOriginals()=runBlocking {
        turns(10,300);turns(1,10,"b")
        val original=repo.sources("a")
        var actual=emptyList<Long>()
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{d->val a=d.getJSONArray("target_dialogue");actual=(0 until a.length()).map{a.getJSONObject(it).getLong("turn")}},{}).ensureRoom("a",forceOne=true,historyBudget=5000)
        assertTrue(run.success)
        // 自适应单批双限：7 轮计划被 6000 token 上限截为最旧 6 轮完整前缀。
        assertEquals(original.take(6).map{it.source.turnId},actual)
        assertEquals(original.drop(6),repo.recentSources("a"));assertEquals(original,repo.sources("a"));assertEquals(1,repo.recentSources("b").size)
    }
    @Test fun newAdaptiveBatchFitsSmallerSummaryModelBeforeItStarts()=runBlocking {
        turns(12,900);val config=vault.list().single();vault.save(config.copy(contextTokens=16000),"synthetic-key-only")
        val original=repo.sources("a");val planned=AdaptiveContext.summaryCount(original.map{it.tokens},4000)
        var actual=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{actual=it.getJSONArray("target_dialogue").length()},{}).ensureRoom("a",forceOne=true,historyBudget=4000)
        assertTrue(run.success);assertTrue(actual in 1 until planned);assertEquals(original.drop(actual),repo.recentSources("a"));assertEquals(original,repo.sources("a"))
    }
    @Test fun startedBatchCannotShrinkWhenRetryModelBecomesSmaller()=runBlocking {
        turns(10,900);val original=repo.sources("a")
        val batches=MemoryBatchRepository(repo);val work=batches.prepare("a",original.take(8),"synthetic")
        batches.beginAttempt(work,"synthetic");batches.fail(work,"CANCELLED")
        val config=vault.list().single();vault.save(config.copy(contextTokens=16000),"synthetic-key-only")
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true,manualRetry=true,historyBudget=2000)
        assertFalse(run.success);assertEquals("CAPACITY",run.code);assertEquals(0,calls)
        assertEquals(work.targets,batches.pending("a")!!.targets);assertEquals(original,repo.recentSources("a"))
    }
    @Test fun hugeWindowCatchUpConvergesToTargetRoundsAndTokens()=runBlocking {
        val chat=ModelConfig("bigchat","大窗口","custom","https://example.invalid/v1","big",307200,4096)
        vault.save(chat,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,chat.id)
        turns(70,1000)
        assertEquals(70,repo.recentSources("a").size)
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).catchUp("a")
        assertTrue(run.success)
        val after=repo.recentSources("a")
        val budget=AdaptiveContext.inputLimit(307200,4096)
        assertTrue("rounds=${after.size}",after.size<=AdaptiveContext.TARGET_ROUNDS)
        assertTrue(after.sumOf{it.tokens}<=(budget*AdaptiveContext.TARGET).toLong())
        assertTrue(calls>=1)
    }
    @Test fun ensureRoomCursorWaitsForActiveReplyThenGivesUpWithoutMoving()=runBlocking {
        turns(12,180)
        val original=repo.recentSources("a")
        val cursor=original[8].source.turnId
        repo.tx{it.execSQL("INSERT INTO memory_progress VALUES('a',?)",arrayOf(cursor))}
        val budget=7000
        ReplyGate.enter("a")
        try {
            val engine=MemoryEngine(scope,repo,ModelAccess(vault),client{},{},replyWaitMillis=120L)
            val run=engine.ensureRoom("a",historyBudget=budget)
            assertFalse(run.success);assertEquals("BUSY",run.code)
            assertEquals(original,repo.recentSources("a"))
        } finally {
            ReplyGate.leave("a")
        }
        var calls=0
        val retry=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",historyBudget=budget)
        assertTrue(retry.success);assertTrue(retry.changed);assertEquals(0,calls)
    }
    @Test fun crossBatchCatchUpWithPreimportedCursorConvergesWithoutModelCalls()=runBlocking {
        val chat=ModelConfig("bigchat","大窗口","custom","https://example.invalid/v1","big",307200,4096)
        vault.save(chat,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,chat.id)
        turns(70,1000)
        val original=repo.recentSources("a")
        repo.tx{it.execSQL("INSERT INTO memory_progress VALUES('a',?)",arrayOf(original[19].source.turnId))}
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).catchUp("a")
        assertTrue(run.success)
        val after=repo.recentSources("a")
        assertTrue("rounds=${after.size}",after.size<=AdaptiveContext.TARGET_ROUNDS)
        assertTrue(after.sumOf{it.tokens}<=12000)
    }
    @Test fun smallSummaryModelCatchesUpAcrossBatchesWithoutEarlyExit()=runBlocking {
        val chat=ModelConfig("bigchat","大窗口","custom","https://example.invalid/v1","big",307200,4096)
        vault.save(chat,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,chat.id)
        vault.save(vault.list().single{it.id=="synthetic"}.copy(contextTokens=16000),"synthetic-key-only")
        turns(70,1000)
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).catchUp("a")
        assertTrue(run.success)
        assertTrue("calls=$calls",calls>=2)
        val after=repo.recentSources("a")
        assertTrue("rounds=${after.size}",after.size<=AdaptiveContext.TARGET_ROUNDS)
        assertTrue(after.sumOf{it.tokens}<=12000)
    }
    @Test fun summaryCommitDefersOnReplyGateTimeoutWithoutFailure()=runBlocking {
        turns(3,40)
        val original=repo.recentSources("a")
        ReplyGate.enter("a")
        try {
            val engine=MemoryEngine(scope,repo,ModelAccess(vault),client{},{},replyWaitMillis=120L)
            val run=engine.ensureRoom("a",forceOne=true)
            assertFalse(run.success);assertEquals("BUSY",run.code)
            assertEquals(original,repo.recentSources("a"))
            assertTrue(repo.read{db->db.rawQuery("SELECT state,attempt,error FROM memory_batches WHERE friend_id=?",arrayOf("a")).use{it.moveToFirst()&&it.getString(0)=="PENDING"&&it.getInt(1)==0&&it.isNull(2)}})
            assertNull(MemoryBatchRepository(repo).failure("a"))
        } finally {
            ReplyGate.leave("a")
        }
        var calls=0
        val retry=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true)
        assertTrue(retry.success);assertTrue(calls>=1)
    }
    @Test fun retainedMemoryDoesNotRenewItselfAcrossRounds()=runBlocking {
        repo.saveMemoryRules(MemoryRules(adaptiveContext=true))
        repo.savePolicy("a",ProcessingPolicy(coreGoal=100))
        val ledger=ChatLedger(store)
        val t1=ledger.begin("a","我喜欢喝咖啡","synthetic");assertTrue(ledger.finish(t1.id,t1.attempt,"好"))
        val t1at=store.messages().single{it.id==t1.userMessageId}.created
        val src1=repo.sources("a").single{it.source.turnId==t1.userMessageId}.source
        fun fact(id:String,text:String,ref:SourceRef)=StoredMemory(id,"a",MemoryCategory.STATE_FACT,text,
            evidence=listOf(MemoryEvidence(ref,"user",text,text,t1at,"UTC")),about=MemoryAbout.USER)
        // 足够长：核心预算装不下，只能靠召回/近期引用出现，排除核心记忆的干扰；重复咖啡句保持召回相关度不被稀释。
        repo.tx{db->repo.saveMemory(db,fact("coffee","我喜欢喝咖啡。".repeat(20),src1))}
        suspend fun select(query:String,turn:Long):List<PromptReference> {
            val refs=repo.references("a",query,turn)
            val selected=AdaptiveContext.references(query,refs.valid,4000)
            repo.recordReferences("a",turn,selected.map{it.memoryId}.filter{it.isNotBlank()&&it in refs.freshMemoryIds})
            return selected
        }
        assertTrue(select("咖啡",t1.userMessageId).any{it.memoryId=="coffee"})
        val t2=ledger.begin("a","今天天气不错","synthetic");assertTrue(ledger.finish(t2.id,t2.attempt,"确实"))
        assertTrue("无关提问靠 retained 带入旧记忆",select("完全无关xyz",t2.userMessageId).any{it.memoryId=="coffee"})
        repo.tx{db->db.execSQL("INSERT INTO memory_retired(friend_id,source_user_id,source_version,batch_id) VALUES(?,?,?,?)",
            arrayOf<Any>("a",t1.userMessageId,src1.version,"test"))}
        val t3=ledger.begin("a","再聊点别的","synthetic");assertTrue(ledger.finish(t3.id,t3.attempt,"好"))
        assertFalse("retained 不得靠自身续命",select("完全无关xyz",t3.userMessageId).any{it.memoryId=="coffee"})
    }
    @Test fun unansweredTailIsProtectedWhileOldRoundsRetire()=runBlocking {
        val ledger=ChatLedger(store)
        suspend fun qa(text:String){val t=ledger.begin("a",text,"synthetic");assertTrue(ledger.finish(t.id,t.attempt,"好"))}
        qa("甲".repeat(1500));qa("甲".repeat(1500))
        suspend fun unanswered(text:String){val t=ledger.begin("a",text,"synthetic");repo.tx{db->db.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?",arrayOf(t.id))}}
        unanswered("甲".repeat(1500));unanswered("甲".repeat(1500))
        val before=repo.recentSources("a")
        assertEquals(4,before.size)
        assertTrue(before.take(2).all{it.assistant!=null})
        assertTrue(before.drop(2).all{it.assistant==null})
        repo.tx{it.execSQL("INSERT INTO memory_progress VALUES('a',?)",arrayOf(before[0].source.turnId))}
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",historyBudget=8000)
        assertTrue(run.success);assertTrue(run.changed);assertEquals(0,calls)
        val after=repo.recentSources("a")
        assertEquals(before.drop(1).map{it.source.turnId},after.map{it.source.turnId})
    }
    @Test fun fullyUnansweredTailReportsCapacityWithoutTouchingHistory()=runBlocking {
        val ledger=ChatLedger(store)
        repeat(3){val t=ledger.begin("a","甲".repeat(1500),"synthetic");repo.tx{db->db.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?",arrayOf(t.id))}}
        val before=repo.recentSources("a")
        assertEquals(3,before.size)
        assertTrue(before.all{it.assistant==null})
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true,historyBudget=8000)
        assertFalse(run.success);assertEquals("CAPACITY",run.code);assertEquals(0,calls)
        assertEquals(before,repo.recentSources("a"))
    }
    @Test fun foregroundSendReusesBackgroundCatchUpWithoutExtraForceBatch()=runBlocking {
        val big=ModelConfig("big","大窗口","custom","https://example.invalid/v1","big",16384,2048)
        vault.save(big,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,big.id);vault.setPurpose(ModelPurpose.MEMORY,big.id)
        turns(80,60)
        val probe=(CompanionPrompt.build(Friend("a","合成甲","合成设定"),RolePrompts(),store.messagesFor("a"),"今天好吗",
            emptyList(),capacity=16384,outputLimit=2048,adaptive=true,currentMessageId=System.currentTimeMillis()) as PromptBuild.Blocked)
        assertEquals(ChatFailure.CONTEXT_NEEDS_MEMORY,probe.reason)
        val access=ModelAccess(vault)
        var backgroundCalls=0
        val slowBase=client{}
        val slowBackground=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                backgroundCalls++;kotlinx.coroutines.delay(1500);return slowBase.complete(config,key,request)
            }
        }
        val background=async{MemoryEngine(scope,repo,ModelAccess(vault),slowBackground,changed={}).catchUp("a")}
        withTimeout(30000){while("a" !in store.memorySummary.roles.value)delay(50)}
        var foregroundCalls=0
        val foregroundBase=client{}
        val foregroundSummary=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                foregroundCalls++;return foregroundBase.complete(config,key,request)
            }
        }
        val chatClient=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return TextChatResult.Success("合成正式回复")
            }
        }
        val engine=MemoryEngine(scope,repo,ModelAccess(vault),foregroundSummary,changed={})
        val runner=ConversationRunner(scope,store,vault,chatClient,repo,engine,{},{})
        val before=ChatLedger(store).all().map{it.id}.toSet()
        val sent=async{runner.send("a","今天好吗"){}}
        assertTrue(withTimeout(90000){sent.await();while("a" in runner.sending)delay(50);true})
        background.await()
        val last=ChatLedger(store).all().last{it.id !in before}
        assertEquals(TurnState.COMPLETED,last.state)
        assertTrue(backgroundCalls>=1)
        assertEquals("后台已腾够空间时前台不得再触发额外总结",0,foregroundCalls)
        // 后台收敛到 ≤48 轮后，前台新发一轮会多出 1 个来源，允许 +1。
        assertTrue(repo.recentSources("a").size<=AdaptiveContext.TARGET_ROUNDS+1)
    }
    @Test fun modePersistsAcrossDatabaseReopenAndDoesNotAlterLegacyCounts()=runBlocking {
        val old=MemoryRules().json().also{it.remove("adaptiveContext")};assertFalse(MemoryRules.from(old).adaptiveContext)
        val rules=MemoryRules(53,17,21,adaptiveContext=true);repo.saveMemoryRules(rules)
        store.close();store=Store(context,name);repo=ProcessingRepository(store)
        assertEquals(rules,repo.memoryRules().first)
    }
    @Test fun oversizedFailedBatchResplitsAtomicallyOnManualRetry()=runBlocking {
        turns(49,1000)
        val original=repo.sources("a")
        val batches=MemoryBatchRepository(repo)
        val old=batches.prepare("a",original.take(49),"synthetic")
        batches.fail(old,"MODEL_TIMEOUT")
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true,manualRetry=true,historyBudget=16000)
        assertTrue(run.success)
        val state=repo.read{db->db.rawQuery("SELECT state FROM memory_batches WHERE id=?",arrayOf(old.id)).use{if(it.moveToFirst())it.getString(0) else ""}}
        assertEquals("ARCHIVED",state)
        assertTrue(calls>=1)
        assertTrue(repo.recentSources("a").size<49)
    }
    @Test fun partialSavedBatchKeepsOriginalTargetsOnManualRetry()=runBlocking {
        turns(49,10)
        val original=repo.sources("a")
        val batches=MemoryBatchRepository(repo)
        val old=batches.prepare("a",original.take(49),"synthetic")
        batches.beginAttempt(old,"test")
        val first=original.first()
        val quote=first.user.text.take(5)
        val stagedOp=JSONObject().put("id","op-1").put("op","ADD").put("target","new:N1")
            .put("category","STATE_FACT").put("about","USER").put("text","喜欢喝咖啡的习惯")
            .put("evidence",JSONArray().put(JSONObject().put("turn",first.source.turnId).put("version",first.source.version).put("side","user").put("quote",quote)))
        batches.apply(old,stagedOp)
        batches.fail(old,"MODEL_TIMEOUT")
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            val data=JSONObject(request.messages.last().content)
            val batch=data.getString("batch_id")
            // 原样回放已保存操作：旧批 targets 不重切，整批一次提交。
            val applied=batches.appliedOperations(old)
            val lines=applied.map{op->JSONObject().put("type","operation").put("batch_id",batch).put("character_id","a").put("operation",op).toString()}+
                JSONObject().put("type","complete").put("batch_id",batch).put("character_id","a")
                    .put("operation_count",applied.size).put("complete",true).put("end_marker",batch).toString()
            return TextChatResult.Success(lines.joinToString("\n"))
        }}
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),transport,{}).ensureRoom("a",forceOne=true,manualRetry=true,historyBudget=16000)
        assertTrue(run.success)
        val state=repo.read{db->db.rawQuery("SELECT state FROM memory_batches WHERE id=?",arrayOf(old.id)).use{if(it.moveToFirst())it.getString(0) else ""}}
        assertEquals("COMMITTED",state)
        assertEquals(original,repo.sources("a"))
        assertTrue(repo.recentSources("a").isEmpty())
    }
    @Test fun ndjsonGistFillLinesMergeIntoCommitWithoutTouchingLocks()=runBlocking {
        val ledger=ChatLedger(store)
        val t0=ledger.begin("a","我喜欢喝咖啡","synthetic");assertTrue(ledger.finish(t0.id,t0.attempt,"好"))
        val src0=repo.sources("a").single{it.source.turnId==t0.userMessageId}.source
        val at=store.messages().single{it.id==t0.userMessageId}.created
        repo.tx{db->repo.saveMemory(db,StoredMemory("gist-mem","a",MemoryCategory.STATE_FACT,"我喜欢喝咖啡",
            evidence=listOf(MemoryEvidence(src0,"user","我喜欢喝咖啡","我喜欢喝咖啡",at,"UTC")),about=MemoryAbout.USER,locked=true))}
        turns(2)
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            val data=JSONObject(request.messages.last().content)
            val batch=data.getString("batch_id")
            val existing=data.getJSONArray("existing_memories")
            val ref=(0 until existing.length()).map{existing.getJSONObject(it)}.first{it.optBoolean("gist_missing")}.getString("ref")
            fun head(type:String,extra:JSONObject?=null)=JSONObject().put("type",type).put("batch_id",batch).put("character_id","a").apply{if(extra!=null)for(k in extra.keys())put(k,extra.get(k))}
            val op=JSONObject().put("id","n1").put("op","ADD").put("target","new:N1").put("category","STATE_FACT")
                .put("about","USER").put("text","养成了喝咖啡的习惯").put("evidence",JSONArray().put("S1"))
            val good=JSONObject().put("target",ref).put("importance","NORMAL").put("gist","爱喝咖啡").put("trace","咖啡")
            val lines=listOf(
                head("operation",JSONObject().put("operation",op)).toString(),
                head("gist_fill",JSONObject().put("items",JSONArray().put(good).put(JSONObject().put("target","M99")))).toString(),
                head("gist_fill",JSONObject().put("gist_fill",JSONArray().put(JSONObject().put("target",ref).put("gist","第二条").put("trace","次要")).put(JSONObject().put("no-target",1)))).toString(),
                head("complete",JSONObject().put("operation_count",1).put("complete",true).put("end_marker",batch)).toString()
            )
            return TextChatResult.Success(lines.joinToString("\n"))
        }}
        val run=MemoryEngine(scope,repo,ModelAccess(vault),transport,{}).ensureRoom("a",forceOne=true)
        assertTrue(run.success)
        val mem=repo.memories("a").single{it.id=="gist-mem"}
        assertEquals("爱喝咖啡",mem.gist)
        assertEquals("咖啡",mem.trace)
        assertEquals("我喜欢喝咖啡",mem.text)
        assertTrue(mem.locked)
        assertEquals(2,mem.version)
        assertTrue(repo.memories("a").any{it.text=="养成了喝咖啡的习惯"})
    }
    @Test fun gistFillWithWrongBatchHeaderRejectsWholeBatch()=runBlocking {
        turns(2)
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            val data=JSONObject(request.messages.last().content)
            val batch=data.getString("batch_id")
            val op=JSONObject().put("id","n1").put("op","ADD").put("target","new:N1").put("category","STATE_FACT")
                .put("about","USER").put("text","养成了喝咖啡的习惯").put("evidence",JSONArray().put("S1"))
            fun head(type:String,extra:JSONObject?=null)=JSONObject().put("type",type).put("batch_id",batch).put("character_id","a").apply{if(extra!=null)for(k in extra.keys())put(k,extra.get(k))}
            // gist_fill 行头错批：整批按 FORMAT 拒收。
            val bad=head("gist_fill",JSONObject().put("items",JSONArray().put(JSONObject().put("target","M1"))))
            bad.put("batch_id","wrong-batch")
            val lines=listOf(
                head("operation",JSONObject().put("operation",op)).toString(),
                bad.toString(),
                head("complete",JSONObject().put("operation_count",1).put("complete",true).put("end_marker",batch)).toString()
            )
            return TextChatResult.Success(lines.joinToString("\n"))
        }}
        val run=MemoryEngine(scope,repo,ModelAccess(vault),transport,{}).ensureRoom("a",forceOne=true)
        assertFalse(run.success)
        assertEquals("FORMAT",run.code)
    }
    @Test fun summaryRequestUsesShared180sTimeout()=runBlocking {
        turns(2)
        var seen=0
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            seen=request.timeoutMillis
            val data=JSONObject(request.messages.last().content)
            val batch=data.getString("batch_id")
            return TextChatResult.Success(JSONObject().put("type","complete").put("batch_id",batch).put("character_id","a")
                .put("operation_count",0).put("complete",true).put("end_marker",batch).toString())
        }}
        val run=MemoryEngine(scope,repo,ModelAccess(vault),transport,{}).ensureRoom("a",forceOne=true)
        assertTrue(run.success)
        assertEquals(180_000,seen)
    }
    @Test fun attemptBudgetBelowSixtySecondsKeepsOriginalError()=runBlocking {
        turns(2)
        var calls=0
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            calls++;kotlinx.coroutines.delay(15_000)
            return TextChatResult.Failure(ChatFailure.NETWORK)
        }}
        val engine=MemoryEngine(scope,repo,ModelAccess(vault),transport,{},summaryTimeoutMillis=70_000)
        val run=engine.ensureRoom("a",forceOne=true)
        assertFalse(run.success)
        assertEquals("MODEL_NETWORK",run.code)
        assertEquals(1,calls)
        // 预算耗尽跳出后批次终态落库 FAILED + next_retry=0，不会留在 WAITING。
        val row=repo.read{db->db.rawQuery("SELECT state,next_retry,error FROM memory_batches WHERE friend_id=? ORDER BY rowid DESC",arrayOf("a")).use{if(it.moveToFirst())Triple(it.getString(0),it.getLong(1),it.getString(2)) else Triple("","",-1)}}
        assertEquals("FAILED",row.first)
        assertEquals(0L,row.second)
        assertEquals("MODEL_NETWORK",row.third)
        // 非手动恢复零模型调用（带聊天模型时真实评估 needsBatch，2 轮无需追平）。
        engine.recover()
        val chatBack=vault.list().single().copy(contextTokens=16000)
        vault.save(chatBack,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,chatBack.id)
        var recoverCalls=0
        val quiet=MemoryEngine(scope,repo,ModelAccess(vault),object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{recoverCalls++;return TextChatResult.Failure(ChatFailure.NETWORK)}},{})
        assertTrue(quiet.catchUp("a").success)
        assertEquals(0,recoverCalls)
        // 手动重试可恢复：新批正常提交。
        val retry=MemoryEngine(scope,repo,ModelAccess(vault),client{},{}).ensureRoom("a",forceOne=true,manualRetry=true,historyBudget=16000)
        assertTrue(retry.success)
    }
    @Test fun foregroundWaitDeadlineMapsSummaryTimeoutWithoutStacking()=runBlocking {
        turns(10,500)
        val config=vault.list().single();vault.save(config.copy(contextTokens=16000),"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            if(request.messages.any{"target_dialogue" in it.content}){kotlinx.coroutines.delay(60_000);return TextChatResult.Failure(ChatFailure.NETWORK)}
            syntheticCompanionStage(request)?.let{return it}
            return TextChatResult.Success("合成正式回复")
        }}
        val engine=MemoryEngine(scope,repo,ModelAccess(vault),transport,{},summaryTimeoutMillis=3_000)
        val testRunner=ConversationRunner(scope,store,vault,transport,repo,engine,{},{})
        val began=System.currentTimeMillis()
        withContext(Dispatchers.Main){assertTrue(testRunner.send("a","今天好吗"){})}
        withTimeout(20000){while("a" in testRunner.sending)delay(50)}
        val elapsed=System.currentTimeMillis()-began
        val last=ChatLedger(store).all().last()
        assertEquals(ChatFailure.MEMORY_FAILED,last.failure)
        // 引擎 3 秒超时即收敛：远不到两层 300 秒叠加的量级。
        assertTrue("elapsed=$elapsed",elapsed<60_000)
    }
    @Test fun manualPauseIntentRemainsUntilExplicitContinueThenCatchesUpToTarget()=runBlocking {
        val chat=ModelConfig("bigchat","big","custom","https://example.invalid/v1","big",128000,2048)
        vault.save(chat,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,chat.id);vault.setPurpose(ModelPurpose.MEMORY,chat.id)
        turns(200,size=4)
        val batches=MemoryBatchRepository(repo)
        var calls=0
        val engine=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{})
        engine.cancel("a")
        withTimeout(5000){while(!batches.summaryStatus("a").paused)delay(10)}
        assertTrue(batches.summaryStatus("a").paused)
        val budget=AdaptiveContext.inputLimit(chat.contextTokens,chat.outputTokens)
        val auto=engine.ensureRoom("a",historyBudget=budget)
        assertFalse(auto.success);assertEquals("MANUAL_RETRY",auto.code);assertEquals(0,calls)
        assertTrue(batches.summaryStatus("a").paused);assertNull(batches.pendingSnapshot("a"))
        assertTrue(AdaptiveContext.needsSummary(repo.recentSources("a").sumOf{it.tokens},budget,repo.recentSources("a").size))
        val resumed=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).catchUp("a",forceFirst=true,manualRetry=true)
        assertTrue(resumed.success);assertTrue(calls>=1)
        val after=repo.recentSources("a")
        assertTrue(after.size<=AdaptiveContext.TARGET_ROUNDS)
        assertTrue(after.sumOf{it.tokens}<=(AdaptiveContext.historyCap(budget)*AdaptiveContext.TARGET).toLong())
        assertFalse(batches.summaryStatus("a").paused);assertNull(batches.failure("a"))
    }

    @Test fun ruleChangeArchivesZeroOperationOldBatchResetsAttemptsAndReusesSameId()=runBlocking {
        repo.saveMemoryRules(MemoryRules(1,1,relatedCount=15,adaptiveContext=false))
        turns(2)
        val original=repo.recentSources("a")
        val batches=MemoryBatchRepository(repo)
        val old=batches.prepare("a",original.take(1),"old-stamp")
        batches.beginAttempt(old,"s1");batches.fail(old,"FORMAT")
        batches.beginAttempt(old,"s2");batches.fail(old,"FORMAT")
        assertEquals(2,repo.read{db->db.rawQuery("SELECT attempt FROM memory_batches WHERE id=?",arrayOf(old.id)).use{it.moveToFirst();it.getInt(0)}})
        repo.saveMemoryRules(MemoryRules(1,1,relatedCount=16,adaptiveContext=false))
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true)
        assertTrue("${run.code}",run.success)
        assertEquals(1,calls)
        val row=repo.read{db->db.rawQuery("SELECT state,attempt,error FROM memory_batches WHERE id=? ORDER BY rowid DESC LIMIT 1",arrayOf(old.id)).use{if(it.moveToFirst())Triple(it.getString(0),it.getInt(1),if(it.isNull(2))"" else it.getString(2))else Triple("","",-1)}}
        assertEquals("COMMITTED",row.first)
        assertEquals("same deterministic id should reset attempt to 1",1,row.second)
        assertEquals("",row.third)
    }

    @Test fun ruleChangeKeepsOldBatchWithAppliedOperationsVisibleForManualReview()=runBlocking {
        repo.saveMemoryRules(MemoryRules(1,1,relatedCount=15,adaptiveContext=false))
        turns(2)
        val original=repo.recentSources("a")
        val batches=MemoryBatchRepository(repo)
        val old=batches.prepare("a",original.take(1),"old-stamp")
        batches.beginAttempt(old,"s1")
        val first=old.targets.first()
        batches.apply(old,JSONObject().put("id","op-1").put("op","ADD").put("target","new:N1")
            .put("category","STATE_FACT").put("about","USER").put("text","saved fact from first attempt")
            .put("evidence",JSONArray().put(JSONObject().put("turn",first.source.turnId).put("version",first.source.version)
                .put("side","user").put("quote",first.user.text))))
        batches.fail(old,"FORMAT")
        repo.saveMemoryRules(MemoryRules(1,1,relatedCount=16,adaptiveContext=false))
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true)
        assertFalse(run.success);assertEquals("MANUAL_RETRY",run.code);assertEquals(0,calls)
        val status=batches.summaryStatus("a")
        assertEquals(old.id,status.pending?.work?.id)
        assertEquals(1,status.pending?.appliedOpCount)
        assertEquals("SOURCE_CHANGED",status.failure?.code)
        val state=repo.read{db->db.rawQuery("SELECT state,error FROM memory_batches WHERE id=?",arrayOf(old.id)).use{if(it.moveToFirst())it.getString(0) to it.getString(1) else "" to ""}}
        assertEquals("FAILED" to "SOURCE_CHANGED",state)
    }

    @Test fun adaptiveNoChatModelManualTriggerReturnsNoMemoryModelAndStaysVisible()=runBlocking {
        repo.saveMemoryRules(MemoryRules(adaptiveContext=true))
        turns(3)
        var calls=0
        val failed=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).catchUp("a",forceFirst=true,manualRetry=true)
        assertFalse(failed.success);assertEquals("NO_MEMORY_MODEL",failed.code);assertEquals(0,calls)
        val batches=MemoryBatchRepository(repo)
        assertEquals("NO_MEMORY_MODEL",batches.summaryStatus("a").failure?.code)
        assertEquals("NO_MEMORY_MODEL",batches.failure("a")?.code)
        val config=vault.list().single()
        vault.setPurpose(ModelPurpose.CHAT,config.id)
        val retry=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true,manualRetry=true,historyBudget=AdaptiveContext.inputLimit(config.contextTokens,config.outputTokens))
        assertTrue("${retry.code}",retry.success);assertTrue(calls>=1)
        assertNull(batches.failure("a"));assertNull(batches.summaryStatus("a").failure)
    }

    @Test fun preBatchSmallModelCapacityFailureIsVisibleWithoutModelCalls()=runBlocking {
        repo.saveMemoryRules(MemoryRules(adaptiveContext=true))
        val config=vault.list().single()
        vault.save(config.copy(contextTokens=4096,outputTokens=2048),"synthetic-key-only")
        vault.setPurpose(ModelPurpose.MEMORY,config.id)
        turns(3,900)
        var calls=0
        val run=MemoryEngine(scope,repo,ModelAccess(vault),client{calls++},{}).ensureRoom("a",forceOne=true,historyBudget=4096)
        assertFalse(run.success);assertEquals("CAPACITY",run.code);assertEquals(0,calls)
        val batches=MemoryBatchRepository(repo)
        assertEquals("CAPACITY",batches.summaryStatus("a").failure?.code)
        assertEquals("CAPACITY",batches.failure("a")?.code)
    }

    private fun runner(client:TextChatClient):ConversationRunner {
        val access=ModelAccess(vault)
        return ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,access,client,{}),{}, {})
    }
    private fun sentCost(request:TextChatRequest):Int {
        val messages=request.messages.map{m->buildMap<String,Any>{
            put("role",m.role);put("content",m.content)
            if(m.name.isNotEmpty())put("name",m.name)
            if(m.toolCallId.isNotEmpty())put("tool_call_id",m.toolCallId)
            if(m.toolCalls.isNotEmpty())put("tool_calls",m.toolCalls.map{mapOf("id" to it.id,"type" to "function","function" to mapOf("name" to it.name,"arguments" to it.arguments))})
        }}
        return estimateLocalMessagesTokens(messages)+ConservativeTokens.tokens(com.google.gson.Gson().toJson(request.tools))+request.outputLimit+request.messages.sumOf{it.continuation?.tokenCost?:0}
    }
    @Test fun productionRunnerKeepsSeventyShortRoundsAndRepliesWithoutForegroundAccounting()=runBlocking {
        turns(70,size=48);val config=vault.list().single();vault.save(config.copy(contextTokens=64000),"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        val history = ChatLedger(store).completedMessages("a").map { it.id.toString() }
        assertEquals(140,history.size)
        var stages=0;var finalMessages=emptyList<String>()
        val transport=object:TextChatClient {override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            assertEquals("synthetic-key-only",key);assertTrue(sentCost(request)<=config.contextTokens)
            syntheticCompanionStage(request)?.let{stages++;return it}
            assertFalse(request.messages.last().content.contains("target_dialogue"));finalMessages=request.messages.map{it.sourceMessageId}.filter{it.isNotBlank()}
            return TextChatResult.Success("合成正式回复")
        }}
        val runner=runner(transport);withContext(Dispatchers.Main){assertTrue(runner.send("a","今天好吗"){})}
        withTimeout(20000){while("a" in runner.sending)delay(20)}
        val last=ChatLedger(store).all().last();assertEquals(TurnState.COMPLETED,last.state)
        assertEquals(0,stages);assertEquals(history + last.userMessageId.toString(),finalMessages);assertEquals(71,repo.recentSources("a").size)
    }
    @Test fun productionRunnerSummarizesLongHistoryThenPublishesReply()=runBlocking {
        turns(10,500);val config=vault.list().single();vault.save(config.copy(contextTokens=16000),"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        var summaries=0;var replies=0
        val summary=client{summaries++}
        val transport=object:TextChatClient {override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            syntheticCompanionStage(request)?.let{return it}
            if(request.messages.any{"target_dialogue" in it.content})return summary.complete(config,key,request)
            replies++;return TextChatResult.Success("合成正式回复")
        }}
        val runner=runner(transport);withContext(Dispatchers.Main){assertTrue(runner.send("a","接着聊"){})}
        withTimeout(20000){while("a" in runner.sending)delay(20)}
        val last=ChatLedger(store).all().last();assertEquals("${last.failure}",TurnState.COMPLETED,last.state)
        assertTrue(summaries>0);assertEquals(1,replies);assertTrue(repo.recentSources("a").size<11);assertEquals(22,store.messages().size)
    }
    @Test fun sameSeventyRoundsAt16kSummarizeWithoutOverflowOrStalling()=runBlocking {
        turns(70,size=48);val config=vault.list().single();vault.save(config.copy(contextTokens=16000),"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        var summaries=0;var replies=0;var peak=0
        val summary=client{summaries++}
        val transport=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            val used=sentCost(request);peak=maxOf(peak,used)
            val data=runCatching{JSONObject(request.messages.last().content)}.getOrNull()
            check(used<=config.contextTokens){"Synthetic request exceeded configured capacity: $used"}
            if(request.messages.any{"target_dialogue" in it.content})return summary.complete(config,key,request)
            replies++;return TextChatResult.Success("合成正式回复")
        }}
        val runner=runner(transport);withContext(Dispatchers.Main){assertTrue(runner.send("a","今天好吗"){})}
        withTimeout(20000){while("a" in runner.sending)delay(20)}
        val last=ChatLedger(store).all().last();assertEquals("${last.failure}; summaries=$summaries replies=$replies peak=$peak recent=${repo.recentSources("a").size}",TurnState.COMPLETED,last.state)
        assertTrue(summaries>0);assertEquals(1,replies);assertTrue(peak<=16000)
        assertEquals(71,repo.sources("a").size);assertEquals(142,store.messages().size);assertTrue(repo.recentSources("a").size<71)
    }
}
