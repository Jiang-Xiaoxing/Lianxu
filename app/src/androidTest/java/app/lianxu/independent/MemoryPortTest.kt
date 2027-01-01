package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.time.LocalDate

/** Synthetic stores and credentials only. No production database, phone or provider is used. */
class MemoryPortTest {
    private val c get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store;private lateinit var repo:ProcessingRepository;private lateinit var vault:ModelVault
    private lateinit var dbName:String;private lateinit var scope:CoroutineScope
    private val config=ModelConfig("chat","Synthetic","custom","https://example.invalid/v1","mock",64000,2048)
    @Before fun setup()=runBlocking{
        dbName="port-${System.nanoTime()}.db";store=Store(c,dbName);repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(proactiveRecall=true,immediateWrite=true))
        store.add(listOf(Friend("a","A","Synthetic"),Friend("b","B","Synthetic")),false)
        vault=ModelVault(c,"port-${System.nanoTime()}");vault.save(config,"synthetic-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    }
    @After fun close():Unit=runBlocking{scope.coroutineContext.job.cancelAndJoin();vault.list().forEach{vault.delete(it.id)};store.close();c.deleteDatabase(dbName)}
    private fun client(block:suspend(TextChatRequest)->TextChatResult)=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=block(request)}
    private suspend fun completed(input:String="garden",friend:String="a",reply:String="Synthetic reply"):SourceDialogue{
        val l=ChatLedger(store);val t=l.begin(friend,input,config.id);assertTrue(l.finish(t.id,1,reply));return repo.sources(friend).last()
    }
    private fun summaryOp(evidence:String="S1",id:String="one",text:String="我记得对方安排了下周三散步。")=JSONObject().put("id",id).put("op","ADD").put("target","N1").put("category","EXPERIENCE_MEMORY").put("about","USER").put("text",text).put("core",false).put("date_expression","下周三").put("evidence",JSONArray().put(evidence))
    private fun receipt(d:JSONObject,ops:JSONArray)=TextChatResult.Success(JSONObject().put("batch_id",d.getString("batch_id")).put("character_id","a").put("operations",ops).put("operation_count",ops.length()).put("complete",true).put("end_marker",d.getString("batch_id")).toString())
    private fun args(op:String="add",target:String?=null,text:String="我记得对方喜欢花园。")=JSONObject().put("op",op).put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content",text).put("evidence",JSONArray().put("S1")).apply{target?.let{put("target",it)}}
    private fun request(input:String)=TextChatRequest(listOf(WireMessage("system","Synthetic rules"),WireMessage("user",input),WireMessage("system","Synthetic time")))
    @Test fun compactAccountingKeepsFullAndPartialStagingFactsWithoutChangingCapsules():Unit=runBlocking{
        val outputs=listOf(
            mapOf<String,Any>("success" to true,"recorded" to true,"status" to "staged_until_reply_commit","note" to CompanionRecord.stagedNote),
            mapOf<String,Any>("success" to true,"recorded" to true,"status" to "staged_until_reply_commit","note" to CompanionRecord.partialStagedNote),
            mapOf<String,Any>("success" to true,"recorded" to true,"status" to "staged_until_reply_commit","note" to CompanionRecord.stagedNote,"relation" to RelationReceipt.GIVEN_UP))
        for(output in outputs){
            val ledger=ChatLedger(store);val t=ledger.begin("a","合成原话保持不变",config.id)
            val refs=repo.references("a","合成原话保持不变",t.userMessageId)
            val tools=MemoryTools(repo,t,"合成原话保持不变",refs,recordTool={output}){true}
            var calls=0;val activities=mutableListOf<ChatToolActivity>();val before=com.google.gson.Gson().toJson(output)
            val response=tools.run(config,"synthetic-only",request("合成原话保持不变"),client{r->
                if(calls++==0)TextChatResult.Success("",listOf(ChatToolCall("record",CompanionRecord.NAME,"{}")))else{
                    val note=r.messages.single{it.content.startsWith("[companion_record]")}.content
                    assertEquals(CompanionRecord.receiptNote(output),note);assertTrue(note.contains("尚未正式保存"))
                    assertFalse(r.messages.any{it.role=="tool"&&it.name==CompanionRecord.NAME})
                    assertTrue(r.messages.single{it.role=="user"}.content.startsWith("合成原话保持不变"))
                    TextChatResult.Success("合成角色自己的回复")
                }
            },onToolActivity={activities+=it})
            assertTrue(response is TextChatResult.Success);assertEquals(2,calls)
            assertEquals("staged",activities.last().state);assertEquals("回话成功后保存",activities.last().detail)
            assertEquals(before,com.google.gson.Gson().toJson(output));assertTrue(repo.memories("a").isEmpty())
            ledger.cancel(t.id,t.attempt)
        }
    }
    @Test fun measureSyntheticPrompt()=runBlocking {
        repeat(32){completed("历史第${it+1}句")}
        val ledger=ChatLedger(store)
        val turn=ledger.begin("a","哎",config.id)
        val ctx=ledger.context(turn.id)
        val refs=repo.references("a","哎",turn.userMessageId)
        val ready=CompanionPrompt.build(Friend("a","A","Synthetic"),RolePrompts(),ctx.recent,"哎",
            listOf(PromptReference("参考","示例",mandatory=true)),currentMessageId=turn.userMessageId,now=java.time.Instant.ofEpochMilli(ctx.recent.last().created),zone=java.time.ZoneId.of("Asia/Shanghai")) as PromptBuild.Ready
        val tools=MemoryTools(repo,turn,"哎",refs,relationEnabled=true,contactChanged={}){true}
        val result=tools.run(config,"synthetic-only",ready.request,client{r->
            val user=r.messages.indexOfLast{it.role=="user"}
            val before=r.messages.take(user).takeLastWhile{it.role=="system"}
            assertEquals(6,r.tools.size)
            assertFalse(r.tools.any{toolNameOf(it)=="agent_memory_read"})
            assertEquals(0,before.size)
            assertTrue("示例" in r.messages[1].content)
            assertFalse(r.messages.any{"S1 ->" in it.content})
            android.util.Log.i("SlimMetrics","tools=${r.tools.size} json=${com.google.gson.Gson().toJson(r.tools).length} history=${ctx.recent.size} before=${before.size}/${before.sumOf{it.content.length}} tail=${r.messages.last().content.length}")
            TextChatResult.Success("好")
        })
        assertTrue(result is TextChatResult.Success)
    }
    private suspend fun runtime(turn:ChatTurn)=MemoryTools(repo,turn,ChatLedger(store).context(turn.id).input,repo.references(turn.friendId,ChatLedger(store).context(turn.id).input,turn.userMessageId)){true}
    private suspend fun write(tools:MemoryTools,turn:ChatTurn,arguments:JSONObject,fail:Boolean=false,memoryIds:List<String> = emptyList(),candidateIds:List<String> = emptyList()):TextChatResult{
        var n=0
        val baseReq=request(ChatLedger(store).context(turn.id).input).let{r->
            if(memoryIds.isEmpty()&&candidateIds.isEmpty())r else r.copy(messages=listOf(r.messages.first(),WireMessage("system","参考资料",memoryIds=memoryIds,candidateIds=candidateIds))+r.messages.drop(1))
        }
        return tools.run(config,"synthetic-only",baseReq,client{r->
            if(n++==0)TextChatResult.Success("",listOf(ChatToolCall("call-1","agent_memory_update",arguments.toString())))
            else {assertTrue(r.messages.any{it.role=="tool"});if(fail)TextChatResult.Failure(ChatFailure.NETWORK) else TextChatResult.Success("Synthetic final reply")}
        })
    }
    private suspend fun commit(turn:ChatTurn,tools:MemoryTools)=ChatLedger(store).finishWithMemory(turn.id,turn.attempt,"Synthetic final reply",onCompleted={tools.commit(it)})
    private suspend fun automatic():StoredMemory{
        val source=completed("garden preference")
        val m=StoredMemory("auto","a",MemoryCategory.PREFERENCE_BOUNDARY,"garden preference",about=MemoryAbout.USER,evidence=listOf(MemoryEvidence(source.source,"user",source.user.text,source.user.text,source.user.created,source.zone)))
        repo.tx{repo.saveMemory(it,m)};return m
    }
    @Test fun finalReplyTransactionChecksReferenceBeforeAddingReply()=runBlocking {
        val t=ChatLedger(store).begin("a","garden",config.id)
        val refs=repo.references("a","garden",t.userMessageId)
        val tools=MemoryTools(repo,t,"garden",refs){repo.referenceCurrent("a",refs.stamp)}
        assertTrue(write(tools,t,args()) is TextChatResult.Success)
        assertTrue(ChatLedger(store).finishWithMemory(t.id,t.attempt,"final",onCompleted={tools.commit(it)},configUnchanged={repo.referenceCurrent("a",refs.stamp)}))
        assertEquals(1,repo.memories("a").size)
    }
    @Test fun unsupportedClassificationIsNarrowAndToolTextSurvives() {
        val http=HttpsTextChatClient()
        fun error(param:String,code:String,message:String="")=JSONObject().put("error",JSONObject().put("param",param).put("code",code).put("message",message)).toString()
        assertTrue(http.explicitToolsUnsupported(error("tools","unsupported_parameter")))
        assertFalse(http.explicitToolsUnsupported(error("tools","unsupported_value")))
        assertFalse(http.explicitToolsUnsupported(error("tool_choice","unsupported_parameter")))
        assertFalse(http.explicitToolsUnsupported(error("tools","invalid_schema","Model tool schema unsupported")))
        assertTrue(http.explicitToolsUnsupported(error("","","This model does not support tools")))
        val raw=JSONObject().put("choices",JSONArray().put(JSONObject().put("finish_reason","tool_calls").put("message",JSONObject().put("content","visible response").put("tool_calls",JSONArray().put(JSONObject().put("id","one").put("type","function").put("function",JSONObject().put("name","agent_memory_update").put("arguments","{}"))))))).toString()
        assertEquals("visible response",(http.parse(raw,"synthetic-only",setOf("agent_memory_update")) as TextChatResult.Success).text)
    }
    @Test fun birthdayBatchUsesMonthDayWithoutSourceYear()=runBlocking {
        completed("生日是2月29日")
        val engine=MemoryEngine(scope,repo,ModelAccess(vault),client{r->
            val d=JSONObject(r.messages.last().content)
            receipt(d,JSONArray().put(summaryOp(text="生日是2月29日").put("date_type","birthday").put("date_expression","2月29日")))
        },{})
        assertTrue(engine.ensureRoom("a",forceOne=true).success)
        val m=repo.memories("a").single();assertEquals("02-29",m.annualMonthDay);assertNull(m.eventDate)
        val edited=repo.manualSave("a",MemoryEditTarget(m),"人工补充正文",m.category,m.core,m.locked,m.about,m.tags)
        assertEquals(m.annualMonthDay,edited.annualMonthDay)
    }
    @Test fun independentToolsAndStrictFallback()=runBlocking {
        for(recall in listOf(false,true)) for(write in listOf(false,true)) {
            repo.saveMemoryRules(MemoryRules(proactiveRecall=recall,immediateWrite=write))
            val t=ChatLedger(store).begin("a","flags",config.id)
            runtime(t).run(config,"synthetic-only",request("flags"),client{r->
                val names=r.tools.map(::toolNameOf)
                assertEquals(write,"agent_memory_update" in names)
                assertEquals(recall,"agent_recall_search" in names)
                TextChatResult.Success("final")
            })
            ChatLedger(store).finish(t.id,t.attempt,"final")
        }
        repo.saveMemoryRules(MemoryRules(proactiveRecall=true))
        for(reason in listOf(ChatFailure.UNSUPPORTED_TOOLS,ChatFailure.UNAUTHORIZED,ChatFailure.RATE_LIMIT,ChatFailure.NETWORK,ChatFailure.TOOLS_UNAVAILABLE)) {
            val t=ChatLedger(store).begin("a","fallback",config.id);var calls=0
            runtime(t).run(config,"synthetic-only",request("fallback"),client{r->
                calls++;if(calls==1)TextChatResult.Failure(reason) else {assertTrue(r.tools.isEmpty());TextChatResult.Success("final")}
            })
            assertEquals(if(reason==ChatFailure.UNSUPPORTED_TOOLS)2 else 1,calls)
            ChatLedger(store).finish(t.id,t.attempt,"final")
        }
    }
    @Test fun disabledToolCallsAreRejectedByBackend()=runBlocking {
        for(recall in listOf(false,true)) {
            repo.saveMemoryRules(MemoryRules(proactiveRecall=recall))
            val t=ChatLedger(store).begin("a","garden",config.id)
            val result=runtime(t).run(config,"synthetic-only",request("garden"),client{TextChatResult.Success("",listOf(ChatToolCall("bad","agent_memory_update",args().toString())))})
            assertEquals(ChatFailure.TOOLS_UNAVAILABLE,(result as TextChatResult.Failure).reason)
            assertTrue(repo.memories("a").isEmpty());ChatLedger(store).finish(t.id,t.attempt,"final")
        }
    }
    @Test fun readThenUnsupportedNeverRetriesAndFallbackCannotRequestDisabledTools()=runBlocking {
        val t=ChatLedger(store).begin("a","garden",config.id);var calls=0
        val result=runtime(t).run(config,"synthetic-only",request("garden"),client{
            if(calls++==0)TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","{\"query\":\"garden\"}"))) else TextChatResult.Failure(ChatFailure.UNSUPPORTED_TOOLS)
        })
        assertEquals(2,calls);assertEquals(ChatFailure.UNSUPPORTED_TOOLS,(result as TextChatResult.Failure).reason)
        ChatLedger(store).finish(t.id,t.attempt,"final")
        val other=ChatLedger(store).begin("a","fallback",config.id);calls=0
        val rejected=runtime(other).run(config,"synthetic-only",request("fallback"),client{
            if(calls++==0)TextChatResult.Failure(ChatFailure.UNSUPPORTED_TOOLS) else TextChatResult.Success("",listOf(ChatToolCall("bad","agent_memory_update",args().toString())))
        })
        assertEquals(2,calls);assertEquals(ChatFailure.TOOLS_UNAVAILABLE,(rejected as TextChatResult.Failure).reason)
    }
    @Test fun toolSideEffectPreventsFallbackAndRulesChangeRejectsCommit()=runBlocking {
        val t=ChatLedger(store).begin("a","garden",config.id);val tools=runtime(t);var calls=0
        val result=tools.run(config,"synthetic-only",request("garden"),client{
            if(calls++==0)TextChatResult.Success("visible",listOf(ChatToolCall("one","agent_memory_update",args().toString()))) else TextChatResult.Failure(ChatFailure.UNSUPPORTED_TOOLS)
        })
        assertEquals(2,calls);assertEquals(ChatFailure.UNSUPPORTED_TOOLS,(result as TextChatResult.Failure).reason)
        // v131: a core rule change (recent rounds) still rejects the commit; only the two tool switches are exempt.
        repo.saveMemoryRules(MemoryRules(recentRounds=39,summaryRounds=30,immediateWrite=true))
        assertTrue(runCatching{commit(t,tools)}.isFailure)
        assertTrue(repo.memories("a").isEmpty())
    }
    @Test fun birthdayToolAndSerializationAreExplicit()=runBlocking {
        val t=ChatLedger(store).begin("a","生日是2月29日",config.id);val tools=runtime(t)
        write(tools,t,args(text="生日是2月29日").put("time_text","2月29日").put("date_type","birthday"));assertTrue(commit(t,tools))
        val m=repo.memories("a").single();assertNull(m.eventDate);assertEquals("02-29",m.annualMonthDay);assertEquals(m,StoredMemory.from(m.json()))
        val legacy=m.json().apply{remove("dateType");remove("annualMonthDay")};assertNull(StoredMemory.from(legacy).annualMonthDay)
    }
    @Test fun wholeSourceChoiceNeverRestoresEvidence()=runBlocking {
        for(choice in SourceMemoryChoice.entries) {
            val source=completed("source $choice")
            val m=StoredMemory("source-$choice","a",MemoryCategory.STATE_FACT,"source $choice",about=MemoryAbout.USER,evidence=listOf(MemoryEvidence(source.source,"user",source.user.text,source.user.text,source.user.created,source.zone)))
            val protected=m.copy(id="protected-$choice",locked=true,manual=true)
            repo.tx{repo.saveMemory(it,m);repo.saveMemory(it,protected)}
            val impact=SourceChanges(repo).preview("a",source.source.turnId,"assistant","edited",false)
            assertTrue(impact.memories.any{it.id==m.id})
            SourceChanges(repo).confirm(impact.copy(choice=choice))
            if(choice==SourceMemoryChoice.INVALIDATE){
                assertTrue(repo.memories("a").none{it.id==m.id})
            }else{
                val saved=repo.memories("a").first{it.id==m.id};assertFalse(saved.valid);assertEquals(m.text,saved.text)
                assertEquals(MemoryLife.ACTIVE,saved.life)
            }
            assertFalse(repo.read{db->repo.usableMemories(db,"a").any{it.id==m.id}})
            val kept=repo.memories("a").first{it.id==protected.id};assertEquals(MemoryLife.ACTIVE,kept.life);assertTrue(kept.locked);assertFalse(kept.valid)
            assertTrue(repo.candidates("a").any{it.targetId==protected.id&&!it.valid})
        }
    }
    @Test fun summaryFallbackShortEvidenceAuxiliaryAndFortyTwentyAreConnected()=runBlocking{
        val old=repo.manualSave("a",null,"garden plan",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        repeat(41){completed("下周三去花园散步 $it")};val first=repo.sources("a").first();var calls=0
        val e=MemoryEngine(scope,repo,ModelAccess(vault),client{r->
            calls++;val d=JSONObject(r.messages.last().content)
            assertNotSame(android.os.Looper.getMainLooper().thread,Thread.currentThread())
            assertEquals(30,d.getJSONArray("target_dialogue").length());assertEquals(60,d.getJSONArray("target_sources").length())
            assertTrue(d.getJSONArray("auxiliary_dialogue").length() in 1..6)
            val existing=d.getJSONArray("existing_memories");assertTrue((0 until existing.length()).any{existing.getJSONObject(it).getString("id")==old.id&&existing.getJSONObject(it).getString("ref").startsWith("M")})
            assertTrue(r.messages.first().content.contains("第一人称"))
            receipt(d,JSONArray().put(summaryOp().put("model_date","1900-01-01")))
        },{})
        assertTrue(withContext(Dispatchers.Main){e.ensureRoom("a")}.success);assertEquals(1,calls);assertEquals(11,repo.recentSources("a").size)
        val m=repo.memories("a").first{!it.manual};assertEquals(MemoryDates.resolve("下周三",first.user.created,first.zone),m.eventDate)
        assertEquals(first.user.text,m.evidence.single().snapshot);assertEquals(first.source,m.evidence.single().source)
    }
    /**
     * 2026-11-02 requirement change approved by 小星 (whole-batch atomic commit): one invalid item rejects the whole
     * batch, so the good item is no longer saved on its own. Previously expected memories=1; now 0, with the raw round
     * still in the recent window and the batch not retired. The recorded error is now the concrete validation code sent
     * back to the model (EVIDENCE: R1 is auxiliary, not evidence) instead of the old generic FORMAT for "items dropped".
     */
    @Test fun badItemDoesNotStopFollowingGoodItemOrRetireDirtyBatch()=runBlocking{
        completed("下周三去花园散步");var calls=0
        val e=MemoryEngine(scope,repo,ModelAccess(vault),client{r->calls++;val d=JSONObject(r.messages.last().content)
            receipt(d,JSONArray().put(summaryOp("R1","bad")).put(summaryOp("S1","good")))}, {})
        assertFalse(e.ensureRoom("a",forceOne=true).success);assertEquals(3,calls)
        assertEquals(0,repo.memories("a").size);assertEquals(1,repo.recentSources("a").size);assertEquals(0L,repo.cursor("a"))
        assertEquals("EVIDENCE",repo.memoryStatus("a").error)
    }
    @Test fun summaryDoubtBecomesCandidateAndUnknownDatesRemainEmpty()=runBlocking{
        completed("那年我去过花园")
        val e=MemoryEngine(scope,repo,ModelAccess(vault),client{r->receipt(JSONObject(r.messages.last().content),JSONArray().put(summaryOp(text="我记得对方曾去过花园。").put("date_expression","那年").put("model_date","2020-01-01").put("doubt","参与者需要确认")))}, {})
        assertTrue(e.ensureRoom("a",forceOne=true).success);assertTrue(repo.memories("a").isEmpty())
        val candidate=repo.candidates("a").single();assertNull(candidate.proposed.eventDate);assertTrue(candidate.valid)
        assertTrue(repo.references("a","garden",999).valid.isEmpty());assertEquals(1,repo.references("a","garden",999).pending.size)
    }
    @Test fun nativeToolWritesOnlyWithSuccessfulFinalReplyAndOriginalEvidence()=runBlocking{
        val l=ChatLedger(store);val t=l.begin("a","我喜欢花园",config.id);val tools=runtime(t)
        assertTrue(write(tools,t,args()) is TextChatResult.Success);assertTrue(repo.memories("a").isEmpty())
        assertTrue(commit(t,tools));val m=repo.memories("a").single();assertFalse(m.manual);assertEquals(t.userMessageId,m.evidence.single().source.turnId)
        assertEquals("我喜欢花园",m.evidence.single().snapshot);assertTrue(repo.references("a","花园",999).valid.any{it.memoryId==m.id})
    }
    @Test fun weekdayPlansSaveWithoutAnInventedDate()=runBlocking{
        for(time in listOf("周日","周日上午十点")){
            val input="${time}去木棉书店"
            val turn=ChatLedger(store).begin("a",input,config.id)
            val tools=runtime(turn)
            write(tools,turn,args(text=input).put("time_text",time).put("date_type","day"))
            assertTrue(commit(turn,tools))
            val saved=repo.memories("a").single{it.text==input}
            assertNull(saved.eventDate);assertNull(saved.annualMonthDay)
        }
    }
    @Test fun retractPhysicallyDeletesAndProtectedRetractNeedsApproval()=runBlocking{
        val original=automatic()
        suspend fun retract(doubt:String=""){
            val turn=ChatLedger(store).begin("a","忘掉 garden preference",config.id)
            val tools=runtime(turn)
            write(tools,turn,JSONObject().put("op","retract").put("target_text","garden preference").put("doubt",doubt),memoryIds=listOf(original.id))
            assertTrue(commit(turn,tools))
        }
        retract()
        assertNull(repo.read{repo.memory(it,"a",original.id)})
        for(protected in listOf(original.copy(locked=true),original.copy(core=true),original)){
            repo.tx{repo.saveMemory(it,protected)}
            retract(if(protected==original)"需要本人确认" else "")
            assertEquals(protected,repo.read{repo.memory(it,"a",protected.id)})
            val proposal=repo.candidates("a").single()
            assertEquals(MemoryLife.RETRACTED,proposal.proposed.life)
            repo.resolveCandidate("a",proposal.id,true)
            assertNull(repo.read{repo.memory(it,"a",protected.id)})
        }
    }

    @Test fun failedOrCancelledToolReplyCannotChangeExistingMemory()=runBlocking{
        val old=automatic();val l=ChatLedger(store);val t=l.begin("a","garden changed",config.id);val tools=runtime(t)
        assertTrue(write(tools,t,JSONObject().put("op","update").put("target_text","garden preference").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content","我记得对方喜欢花园。"),fail=true,memoryIds=listOf(old.id)) is TextChatResult.Failure);l.fail(t.id,1,ChatFailure.NETWORK)
        assertFalse(commit(t,tools));assertEquals(old,repo.memories("a").single())
        val next=l.retry(t.id,config.id)!!;val second=runtime(next);write(second,next,JSONObject().put("op","update").put("target_text","garden preference").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content","我记得对方喜欢花园。"),memoryIds=listOf(old.id));val lease=ChatAttemptLease();lease.cancel()
        assertFalse(l.finishWithMemory(next.id,next.attempt,"late",lease,onCompleted={second.commit(it)}));assertEquals(old,repo.memories("a").single())
    }
    @Test fun toolVersionMismatchRollsBackReplyAndMemoryTogether()=runBlocking{
        val l=ChatLedger(store);val t=l.begin("a","garden",config.id);val tools=runtime(t);write(tools,t,args())
        repo.tx{it.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(t.id))}
        try{commit(t,tools);fail()}catch(e:ProcessingRejected){assertEquals("SOURCE_CHANGED",e.code)}
        assertTrue(repo.memories("a").isEmpty());assertEquals(TurnState.PENDING,l.all().single().state)
    }
    @Test fun unresolvedCandidateCanBeClarifiedWithoutTouchingManualOrLockedMemory()=runBlocking{
        val old=automatic();repo.tx{db->repo.candidate(db,"a",old.id,old.copy(text="maybe ocean",version=2),"uncertain","candidate-one")}
        val l=ChatLedger(store);val t=l.begin("a","我确认喜欢花园",config.id);val tools=runtime(t)
        write(tools,t,JSONObject().put("op","update").put("target_text","maybe ocean").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content","我记得对方喜欢花园。"),candidateIds=listOf("candidate-one"));assertTrue(commit(t,tools))
        assertTrue(repo.candidates("a").isEmpty());assertEquals(2,repo.memories("a").single().version)
        val manual=repo.manualSave("a",null,"manual ocean",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        val t2=l.begin("a","manual ocean changed",config.id);val refs=repo.references("a","manual ocean changed",t2.userMessageId)
        val protected=MemoryTools(repo,t2,"manual ocean changed",refs){true}
        write(protected,t2,JSONObject().put("op","update").put("target_text","manual ocean").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content","我记得对方喜欢花园。"),memoryIds=refs.valid.map{it.memoryId}.filter{it.isNotBlank()});assertTrue(commit(t2,protected))
        assertEquals(manual,repo.memories("a").first{it.id==manual.id});assertTrue(repo.candidates("a").any{it.targetId==manual.id})
    }
    @Test fun sequentialClarificationThenCompletionKeepsLatestTextAndResolvesOnce()=runBlocking{
        val old=automatic();repo.tx{db->repo.candidate(db,"a",old.id,old.copy(text="maybe ocean",version=2),"uncertain","candidate-one")}
        val input="我确认喜欢花园并已完成约定"
        val t=ChatLedger(store).begin("a",input,config.id);val tools=runtime(t);var count=0
        val last=JSONObject().put("op","complete").put("target_text","maybe ocean")
        val reqWithCand=request(input).let{r->r.copy(messages=listOf(r.messages.first(),WireMessage("system","待确认",candidateIds=listOf("candidate-one")))+r.messages.drop(1))}
        val result=tools.run(config,"synthetic-only",reqWithCand,client{if(count++==0)TextChatResult.Success("",listOf(
            ChatToolCall("first","agent_memory_update",JSONObject().put("op","update").put("target_text","maybe ocean").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content","我确认对方喜欢花园。").toString()),ChatToolCall("second","agent_memory_update",last.toString()))) else TextChatResult.Success("final")})
        assertTrue(result is TextChatResult.Success);assertTrue(commit(t,tools));assertTrue(repo.candidates("a").isEmpty())
        val m=repo.memories("a").single();assertEquals("我确认对方喜欢花园。",m.text);assertEquals(MemoryLife.COMPLETED,m.life);assertEquals(3,m.version)
    }
    @Test fun cancelUsesOnlyTheVisibleTargetAndDefaultsToCurrentSource()=runBlocking{
        val old=automatic()
        val input="取消 garden preference"
        val turn=ChatLedger(store).begin("a",input,config.id)
        val refs=repo.references("a",input,turn.userMessageId)
        val request=(CompanionPrompt.build(Friend("a","A","Synthetic"),RolePrompts(),emptyList(),input,
            references=refs.valid,currentMessageId=turn.userMessageId) as PromptBuild.Ready).request
        val tools=MemoryTools(repo,turn,input,refs){true}
        val result=tools.run(config,"synthetic-only",request,client{outgoing->
            if(outgoing.messages.none{it.role=="tool"}){
                val wire=outgoing.messages.joinToString("\n"){it.content}
                assertFalse(wire.contains("[已有记忆编号]"))
                assertFalse(wire.contains(old.id))
                assertFalse(wire.contains("来源："))
                TextChatResult.Success("",listOf(ChatToolCall("cancel","agent_memory_update","""{"op":"cancel","target_text":"garden preference"}""")))
            } else TextChatResult.Success("好")
        })
        assertTrue(result is TextChatResult.Success);assertTrue(commit(turn,tools))
        val memory=repo.memories("a").single()
        assertEquals(MemoryLife.CANCELLED,memory.life)
        assertTrue(memory.evidence.any{it.source.turnId==turn.userMessageId && it.snapshot==input})
    }
    @Test fun unknownAndCrossCharacterTargetsAreRejectedInsteadOfCreatingMemory()=runBlocking{
        val other=repo.manualSave("b",null,"garden",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        val t=ChatLedger(store).begin("a","garden",config.id);val tools=runtime(t)
        var calls=0;tools.run(config,"synthetic-only",request("garden"),client{r->if(calls++==0)TextChatResult.Success("",listOf(ChatToolCall("one","agent_memory_update",args("update",other.id).toString())))else{assertTrue(r.messages.last().content.contains("UNKNOWN_TARGET"));TextChatResult.Success("final")}})
        assertTrue(commit(t,tools));assertTrue(repo.memories("a").isEmpty());assertEquals(other,repo.memories("b").single())
    }
    @Test fun recallUsesContextProtectionAndKeepsRolesIsolated()=runBlocking{
        val source=completed("history",reply="history detail ".repeat(1000));completed("other role",friend="b")
        val t=ChatLedger(store).begin("a","please recall",config.id);val tools=runtime(t);var calls=0;val payloads=mutableListOf<String>()
        val result=tools.run(config,"synthetic-only",request("please recall"),client{r->
            r.messages.lastOrNull{it.role=="tool"}?.let{payloads+=it.content}
            if(calls>=10)TextChatResult.Success("final")else TextChatResult.Success("",listOf(ChatToolCall("read-${calls++}","agent_history_read",JSONObject().put("message_id",requireNotNull(source.assistant).id.toString()).put("before",0).put("after",0).put("text_offset",calls*1000).toString())))
        })
        assertTrue(result is TextChatResult.Success);assertEquals(10,calls)
        val usage=JSONObject(store.preference("memory-recall-usage:${t.id}","{}"));assertEquals(calls,usage.getInt("rounds"));assertTrue(usage.getInt("tokens")>0)
        assertTrue(payloads.all{!it.contains("other role")})
    }
    @Test fun retainedReferencesExpireWithTheirOriginalVisibleTurnAndShareFifteenCap()=runBlocking{
        val memory=repo.manualSave("a",null,"garden",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        seedRecallOnlyMemories(repo,"a")
        val l=ChatLedger(store);val t=l.begin("a","garden",config.id);assertTrue(repo.references("a","garden",t.userMessageId).valid.any{it.memoryId==memory.id});l.finish(t.id,1,"reply")
        assertTrue(repo.references("a","unrelated",998).valid.any{it.memoryId==memory.id})
        repeat(20){repo.manualSave("a",null,"ocean $it",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)}
        seedRecallOnlyMemories(repo,"a")
        val full=repo.references("a","ocean",997).valid;assertEquals(15,full.count{it.related});assertFalse(full.any{it.memoryId==memory.id})
        val b=MemoryBatchRepository(repo);val w=b.prepare("a",repo.recentSources("a"),"test");b.beginAttempt(w,"test");assertTrue(b.complete(w,emptySet(),0,w.id))
        assertFalse(repo.references("a","unrelated",996).valid.any{it.memoryId==memory.id})
    }
    @Test fun uncertaintyInitialThreeTurnsAreIdempotentAndThenNeedRelevance()=runBlocking{
        val old=automatic();repo.tx{db->repo.candidate(db,"a",old.id,old.copy(text="garden question",version=2),"uncertain","candidate-one")}
        for(id in 100L..102L){assertEquals(1,repo.references("a","unrelated",id).pending.size);assertEquals(1,repo.references("a","unrelated",id).pending.size)}
        assertTrue(repo.references("a","unrelated",103).pending.isEmpty());assertEquals(1,repo.references("a","garden",104).pending.size)
    }
    @Test fun expiredReferenceChangesGuardAndIsNeverInjected()=runBlocking{
        val m=repo.manualSave("a",null,"garden",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        val expiry=System.currentTimeMillis()+5000
        repo.tx{repo.saveMemory(it,m.copy(version=2,expiresAt=expiry))}
        val refs=repo.references("a","garden",99);assertTrue(refs.valid.isNotEmpty())
        delay((expiry-System.currentTimeMillis()+50).coerceAtLeast(0))
        assertFalse(repo.referenceCurrent("a",refs.stamp));assertTrue(repo.references("a","garden",100).valid.isEmpty())
    }
    @Test fun expirationDuringRankingCannotProduceCurrentGuard()=runBlocking{
        val m=repo.manualSave("a",null,"garden",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        val turn=ChatLedger(store).begin("a","garden",config.id)
        val expiry=System.currentTimeMillis()+5000
        repo.tx{repo.saveMemory(it,m.copy(version=2,expiresAt=expiry))}
        var ranked=false
        val slowScores=object:AbstractMap<String,Double>(){
            override val entries:Set<Map.Entry<String,Double>> = emptySet()
            override fun get(key:String):Double?{
                ranked=true
                Thread.sleep((expiry-System.currentTimeMillis()+50).coerceAtLeast(0))
                return null
            }
        }
        val refs=repo.references("a","garden",turn.userMessageId,slowScores)
        assertTrue(ranked);assertTrue(refs.valid.any{it.memoryId==m.id})
        assertFalse(repo.referenceCurrent("a",refs.stamp))
        var calls=0
        val tools=MemoryTools(repo,turn,"garden",refs){repo.referenceCurrent("a",refs.stamp)}
        val result=tools.run(config,"synthetic-only",request("garden"),client{calls++;TextChatResult.Success("must not run")})
        assertEquals(ChatFailure.SOURCE_CHANGED,(result as TextChatResult.Failure).reason);assertEquals(0,calls)
        assertTrue(repo.references("a","garden",100).valid.isEmpty())
    }
    @Test fun nativeToolHttpEncodingAndResponseValidationUseOnlyExplicitlyOfferedTools()=runBlocking{
        val response="""{"choices":[{"finish_reason":"tool_calls","message":{"tool_calls":[{"id":"call-1","type":"function","function":{"name":"agent_history_search","arguments":"{\"query\":\"garden\"}"}}]}}]}"""
        TextTlsMock(response=response).use{s->
            val result=s.client().complete(config.copy(baseUrl=s.base),"synthetic-only",request("garden").copy(tools=buildAgentRecallToolDefinitions(true))) as TextChatResult.Success
            assertEquals("agent_history_search",result.toolCalls.single().name);assertTrue(JSONObject(s.body).getJSONArray("tools").length()>0)
            assertFalse(s.body.contains("_companion"))
        }
        TextTlsMock(response=response).use{s->assertEquals(ChatFailure.TOOLS_UNAVAILABLE,(s.client().complete(config.copy(baseUrl=s.base),"synthetic-only",request("garden")) as TextChatResult.Failure).reason)}
        val call=ChatToolCall("call-1","agent_history_search","{\"query\":\"garden\"}")
        TextTlsMock().use{s->
            val wire=request("garden").messages+WireMessage("assistant","",listOf(call))+WireMessage("tool","{\"success\":true}",toolCallId=call.id,name=call.name)
            assertTrue(s.client().complete(config.copy(baseUrl=s.base),"synthetic-only",request("garden").copy(messages=wire)) is TextChatResult.Success)
            val rows=JSONObject(s.body).getJSONArray("messages");assertEquals("call-1",rows.getJSONObject(rows.length()-1).getString("tool_call_id"))
        }
    }
    @Test fun conversationRunnerCommitsToolMemoryAndReplyUsingTheRealCallback()=runBlocking{
        var calls=0;var structuredCalls=0;var firstReply:TextChatRequest?=null
        val mocked=client{r->
            syntheticCompanionStage(r)?.also{structuredCalls++}?:if(calls++==0){
                firstReply=r;TextChatResult.Success("",listOf(ChatToolCall("one","agent_memory_update",args().toString())))
            }else TextChatResult.Success("Synthetic final")
        }
        val access=ModelAccess(vault);val memory=MemoryEngine(scope,repo,access,mocked,{})
        val runner=ConversationRunner(scope,store,vault,mocked,repo,memory,{},{});
        withContext(Dispatchers.Main){assertTrue(runner.send("a","我喜欢花园",{}))}
        withTimeout(10000){while(runner.sending.isNotEmpty())delay(20)}
        assertEquals(2,calls);assertEquals(1,repo.memories("a").size);assertEquals(TurnState.COMPLETED,ChatLedger(store).all().single().state)
        // Assertions stay on the instrumentation thread; a mismatch must fail this test, not kill its process.
        assertEquals(0,structuredCalls)
        val first=firstReply!!
        val firstUser=first.messages.last{it.role=="user"}
        assertTrue(first.messages.first().content.contains("[思考语言]"))
        assertTrue(first.messages.none{it.turnContext||it.thinkingContext})
        assertEquals("我喜欢花园",firstUser.content.substring(firstUser.sourcePrefix))
        assertEquals("Synthetic final",store.messages().single{!it.mine}.text)
    }
    @Test fun relativeDateRenderingKeepsUnknownsAndCrossYearDatesExplicit(){
        val today=LocalDate.of(2026,10,26)
        assertEquals("今天：我记得散步",MemoryDates.display("我记得散步","2026-10-26",today))
        assertEquals("昨天：散步",MemoryDates.display("散步","2026-10-25",today))
        assertEquals("2025年12月25日：散步",MemoryDates.display("散步","2025-12-25",today))
        assertEquals("散步",MemoryDates.display("散步",null,today))
    }
    private fun assembled()=(CompanionPrompt.build(Friend("a","A","Synthetic"),
        RolePrompts(),emptyList(),"garden") as PromptBuild.Ready).request
    @Test fun actualClientCapabilitiesFollowAllFourToolSwitches()=runBlocking {
        for(recall in listOf(false,true))for(write in listOf(false,true)) {
            repo.saveMemoryRules(MemoryRules(proactiveRecall=recall,immediateWrite=write))
            val t=ChatLedger(store).begin("a","garden",config.id)
            val expected=when {recall&&write->"本次提供记忆回查与写入工具";recall->"本次仅提供记忆回查工具";write->"本次仅提供记忆写入工具";else->CompanionPrompt.NO_MEMORY_TOOLS}
            val result=runtime(t).run(config,"synthetic-only",assembled(),client{r->
                assertTrue(r.messages.first().content.contains(expected))
                assertEquals(recall,r.tools.any{toolNameOf(it)=="agent_history_search"})
                assertEquals(write,r.tools.any{toolNameOf(it)=="agent_memory_update"})
                val system=r.messages.filter{it.role=="system"}.joinToString("\n"){it.content}
                assertEquals(recall,CompanionRecallBudget.QUERY_RULES in r.messages.first().content)
                assertFalse("[记忆工具编号]" in system)
                assertFalse("S1 ->" in system)
                val user=r.messages.last{it.role=="user"}
                assertEquals(0,user.sourcePrefix)
                assertTrue(r.messages[r.messages.indexOf(user)-1].let{it.role=="system"&&it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")});assertFalse(user.content.contains("内部判断提示"))
                TextChatResult.Success("final")
            })
            assertTrue(result is TextChatResult.Success);assertTrue(ChatLedger(store).finish(t.id,t.attempt,"final"))
        }
    }
    @Test fun actualToolRoundsKeepTailAndReturnDuplicateFeedback()=runBlocking {
        run {
            repo.saveMemoryRules(MemoryRules(proactiveRecall=true,recallRounds=2))
            val t=ChatLedger(store).begin("a","garden",config.id);val original=assembled();var calls=0
            val result=runtime(t).run(config,"synthetic-only",original,client{r->
                assertTrue(r.messages.none{it.turnContext||it.thinkingContext})
                val user=r.messages.last{it.role=="user"};assertEquals("garden",user.content.substring(user.sourcePrefix))
                assertFalse(user.content.contains("内部判断提示"))
                val pairs=r.messages.filter{it.role=="assistant"||it.role=="tool"}
                assertEquals(calls*2,pairs.size)
                pairs.chunked(2).forEach{pair->assertEquals(pair[0].toolCalls.single().id,pair[1].toolCallId)}
                calls++
                if(calls<=2) TextChatResult.Success("",listOf(ChatToolCall("round-$calls","agent_history_search","{\"query\":\"garden\"}")))
                else {assertTrue(r.tools.any{toolNameOf(it) in CompanionRecallBudget.readNames});assertTrue(JSONObject(r.messages.last{it.role=="tool"}.content).getBoolean("query_duplicate"));TextChatResult.Success("final")}
            })
            assertTrue(result is TextChatResult.Success);assertEquals(3,calls);assertTrue(ChatLedger(store).finish(t.id,t.attempt,"final"))
        }
    }
    @Test fun exhaustedWriteBatchesRemoveOnlyTheWriteGuidance()=runBlocking {
        val turn=ChatLedger(store).begin("a","garden",config.id)
        val tools=runtime(turn)
        var batches=0
        val result=tools.run(config,"synthetic-only",assembled(),client{r->
            val system=r.messages.filter{it.role=="system"}.joinToString("\n"){it.content}
            assertTrue(CompanionRecallBudget.QUERY_RULES in system)
            val canWrite=batches<7
            assertEquals(canWrite,r.tools.any{toolNameOf(it)=="agent_memory_update"})
            assertFalse("[记忆工具编号]" in system)
            assertFalse("S1 ->" in system)
            if(canWrite){
                batches++
                TextChatResult.Success("",listOf(ChatToolCall("attempt-$batches","agent_memory_update","{}")))
            }else TextChatResult.Success("final")
        })
        assertEquals(7,batches)
        assertTrue(result is TextChatResult.Success)
    }
    @Test fun actualUnsupportedFallbackRemovesCapabilityClaimAndKeepsTail()=runBlocking {
        val t=ChatLedger(store).begin("a","garden",config.id);val original=assembled();var calls=0
        val result=runtime(t).run(config,"synthetic-only",original,client{r->
            calls++;assertEquals(original.messages.last(),r.messages.last())
            if(calls==1){assertTrue(r.messages.first().content.contains("本次提供记忆回查与写入工具"));TextChatResult.Failure(ChatFailure.UNSUPPORTED_TOOLS)}
            else {
                assertTrue(r.tools.isEmpty())
                assertEquals(CompanionPrompt.forSend(original,emptyList()).messages,r.messages)
                assertFalse(r.messages.any{CompanionRecallBudget.QUERY_RULES in it.content || "[记忆工具编号]" in it.content})
                assertFalse(r.messages.first().content.contains("本次提供记忆回查与写入工具"))
                assertTrue(r.messages.first().content.contains(CompanionPrompt.NO_MEMORY_TOOLS))
                TextChatResult.Success("final")
            }
        })
        assertTrue(result is TextChatResult.Success);assertEquals(2,calls)
    }
    @Test fun adaptiveEmptyRecallAllowsAnotherDirectionAndWrite()=runBlocking {
        val turn=ChatLedger(store).begin("a","我喜欢花园",config.id);val tools=runtime(turn);var calls=0
        val result=tools.run(config,"synthetic-only",request("我喜欢花园"),client{r->
            when(calls++){
                0->TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","{\"query\":\"missing-synthetic\"}")))
                1->{assertTrue(r.tools.any{toolNameOf(it) in CompanionRecallBudget.readNames});assertTrue(r.tools.any{toolNameOf(it)=="agent_memory_update"});TextChatResult.Success("",listOf(ChatToolCall("write","agent_memory_update",args().toString())))}
                else->TextChatResult.Success("Synthetic final reply")
            }
        })
        assertTrue(result is TextChatResult.Success);assertEquals(3,calls);assertTrue(repo.memories("a").isEmpty());assertTrue(commit(turn,tools));assertEquals(1,repo.memories("a").size)
    }
}
