package app.lianxu.independent

import com.google.gson.JsonParser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyAccountingTest {
    private val source=SourceRef("a",9,1)
    private val context=RoleContext("a",source,mapOf(9L to source),emptyList(),emptyList(),emptyList(),emptyList())
    private val config=ModelConfig("fake","fake","custom","https://example.invalid","fake",64000,4096)
    private fun items(count:Int=5)=(0 until count).map{i->
        val id=9L+i*2
        ReplyAccountingQueue.Item(ChatTurn("t$i","a",id,id+1,TurnState.COMPLETED,1,"fake",null),SourceRef("a",id,1),"用户原话$i","确实显示的正文$i",1000L+i,"COMPLETED")
    }
    private fun emptyBatch(rows:List<ReplyAccountingQueue.Item>)="""{"records":[${rows.joinToString{ """{"source":${it.source.turnId},"record":null}""" }}]}"""
    @Test fun defaultIsFiveAndExistingSettingsUpgradeWithoutChangingSummary(){
        val original=MemoryRules(summaryRounds=20).json().also{it.remove("reviewRounds")}
        val value=MemoryRules.from(original)
        assertEquals(5,value.reviewRounds);assertEquals(20,value.summaryRounds)
        assertEquals(2,MemoryRules.from(value.copy(reviewRounds=2).json()).reviewRounds)
        assertFalse(value.copy(reviewRounds=0).valid())
    }
    @Test fun idleSettingsUpgradeAndRoundTrip(){
        val rules=MemoryRules.from(MemoryRules(reviewRounds=9).json().apply{remove("reviewIdleMinutes")})
        assertEquals(15,rules.reviewIdleMinutes);assertEquals(9,rules.reviewRounds)
        for(minutes in listOf(0,5,15,120)){
            val updated=rules.copy(reviewIdleMinutes=minutes)
            assertTrue(updated.editedCountsValid(rules));assertEquals(updated,MemoryRules.from(updated.json()))
        }
        for(minutes in listOf(-1,4,121))assertFalse(rules.copy(reviewIdleMinutes=minutes).valid())
    }
    @Test fun idleWaitUsesCompletedRoundsAndTrimmedUnicodeInput(){
        fun decide(n:Int,text:String,elapsed:Long,active:Boolean=false,minutes:Int=15)=
            ReplyAccountingQueue.timing(items(n).map{it.copy(input=text)},active,0,minutes,elapsed)
        val quarter=900000L
        val fallback=4*3600000L
        assertEquals(ReplyAccountingQueue.Idle.Waiting(fallback-quarter,true),decide(1,"早上好",quarter))
        assertEquals(ReplyAccountingQueue.Idle.Waiting(1,true),decide(1," "+"🙂".repeat(39)+" ",fallback-1))
        assertEquals(ReplyAccountingQueue.Idle.Ready,decide(1,"早上好",fallback))
        assertEquals(ReplyAccountingQueue.Idle.Waiting(1,false),decide(3,"好",quarter-1))
        assertEquals(ReplyAccountingQueue.Idle.Ready,decide(3,"好",quarter))
        assertEquals(ReplyAccountingQueue.Idle.Ready,decide(2,"🙂".repeat(20),quarter))
        assertEquals(ReplyAccountingQueue.Idle.Ready,decide(1,"字".repeat(50),quarter))
        assertEquals(ReplyAccountingQueue.Idle.ManualOnly,decide(3,"好",fallback,minutes=0))
        assertEquals(ReplyAccountingQueue.Idle.Active,decide(3,"好",fallback,active=true))
        assertEquals(ReplyAccountingQueue.Idle.Empty,decide(0,"好",fallback))
    }
    @Test fun triggerCountsSpokenTurnsAndLeavesLaterRowsForNextBatch(){
        assertNull(ReviewBatchTrigger.prefix(listOf(true,true,false,true,true),5))
        assertEquals(6,ReviewBatchTrigger.prefix(listOf(true,true,false,true,true,true,true),5))
        assertEquals(2,ReviewBatchTrigger.prefix(listOf(false,true,true),1))
    }
    @Test fun capacitySplitsKeepEveryFrozenMemberAndExistingTailInOrder(){
        val members=items().map{ReplyAccountingQueue.Member(it.turn.id,it.source.version,it.turn.attempt,it.state,stableDigest(it.input),it.spoken.length,stableDigest(it.spoken),it.readSources)}
        val full=ReplyAccountingQueue.Batch("batch",members)
        val first=full.smaller()!!;val second=first.smaller()!!
        assertEquals(members,first.members+first.remaining);assertEquals(members,second.members+second.remaining)
        assertEquals(2,first.members.size);assertEquals(1,second.members.size);assertNull(second.smaller())
        assertEquals(full.id,first.id);assertEquals(members,full.members)
    }
    @Test fun singleOversizedRoundFailsBeforeCallingModelWithoutTruncating():Unit=runBlocking {
        val row=items(1).single().copy(spoken="原样保留".repeat(20000));var calls=0
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;error("must not call")}}
        val error=runCatching{ReviewBatchModel(client).review(config,"fake",listOf(row),context,"甲",200000){true}}.exceptionOrNull()
        assertEquals(ChatFailure.CONTEXT_CAPACITY,(error as CompanionModelFailure).failure)
        assertEquals(0,calls);assertEquals("原样保留".repeat(20000),row.spoken)
    }
    @Test fun failedAndRecoveredShownTurnsAreEligibleImmediately(){
        val row=items(1).single()
        listOf("FAILED","CANCELLED","INTERRUPTED").forEach{assertTrue(ReplyAccountingQueue.ready(row.copy(state=it)))}
        assertFalse(ReplyAccountingQueue.ready(row.copy(state="PENDING")))
    }
    @Test fun retryTailNeverEntersAnAlreadyFrozenBatch(){
        val row=items(1).single().copy(spoken="已经说了🙂",state="FAILED")
        val member=ReplyAccountingQueue.Member(row.turn.id,1,1,"FAILED",stableDigest(row.input),row.spoken.length,stableDigest(row.spoken),emptyList())
        val later=row.copy(turn=row.turn.copy(attempt=2),spoken=row.spoken+"\n\n重试后来才说的",state="COMPLETED")
        val frozen=ReplyAccountingQueue.freeze(later,member)
        assertEquals(row.spoken,frozen.spoken);assertEquals(1,frozen.turn.attempt);assertEquals("FAILED",frozen.state)
        assertEquals("stale",ReplyAccountingQueue.freeze(later.copy(input="被更正的原话"),member).state)
        assertEquals("stale",ReplyAccountingQueue.freeze(later.copy(source=row.source.copy(version=2)),member).state)
        assertEquals("stale",ReplyAccountingQueue.freeze(later.copy(spoken="已经改掉"),member).state)
    }
    @Test fun finishingOldReviewCannotConsumeThePendingRetry(){
        val retry=ReplyAccountingQueue.Marker(1,2,"pending")
        val afterOld=retry.finished(1,"old-prefix")
        assertEquals("pending",afterOld.state);assertEquals(2,afterOld.attempt);assertEquals("old-prefix",afterOld.reviewedHash)
        val afterNew=afterOld.finished(2,"new-prefix")
        assertEquals("done",afterNew.state);assertEquals("new-prefix",afterNew.reviewedHash)
    }
    @Test fun batchKeepsOneReadStatePerActionAndItsOriginalReferences():Unit=runBlocking{
        val rows=items(1).map{it.copy(input="第一条原文 第二条原文")}
        val a=RoleActualAction(SourceRef("a",1,2),"listen","chat",2,"第一条原文",emptyList(),emptyList(),"current_request",100000L,null)
        val b=a.copy(source=SourceRef("a",3,4),replyId=4,reply="第二条原文",readAt=null)
        val view=context.copy(knownSources=context.knownSources+mapOf(1L to a.source,3L to b.source),actions=listOf(a,b))
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            val text=request.messages.joinToString("\n"){it.content}
            listOf(a,b).forEach{action->
                val line=ExperiencePresentation.receipt(action.replyId,action.readAt,200000)
                assertEquals(1,Regex.fromLiteral(line).findAll(text).count())
                assertTrue(text.contains(action.reply))
                assertTrue(text.lines().any{it.startsWith("- [回复 ${action.replyId}；来源${ExperiencePresentation.reference(action.source)}]")&&action.reply in it})
            }
            assertEquals(1,Regex.fromLiteral(ExperiencePresentation.MESSAGE_STATE_LABEL).findAll(text).count())
            assertFalse(text.contains("；已读"));assertFalse(text.contains("；未读"))
            return TextChatResult.Success(emptyBatch(rows))
        }}
        assertEquals(1,ReviewBatchModel(client).review(config,"fake",rows,view,"合成角色",200000){true}.size)
    }
    @Test fun fiveTurnsUseOnePrivateModelRequest():Unit=runBlocking{
        val rows=items();val requests=mutableListOf<TextChatRequest>()
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            requests+=request;return TextChatResult.Success(emptyBatch(rows),displayReasoning="不应出现在聊天里的回顾思考")
        }}
        val result=ReviewBatchModel(client).review(config,"fake",rows,context,"你就是甲",200000){true}
        assertEquals(1,requests.size);assertEquals(rows.map{it.source.turnId}.toSet(),result.keys);assertTrue(result.values.all{it==null})
        val request=requests.single();assertTrue(request.jsonObject);assertTrue(request.tools.isEmpty())
        val text=request.messages.joinToString("\n"){it.content}
        rows.forEach{assertTrue(text.contains(it.input));assertTrue(text.contains(it.spoken))}
        for(field in listOf("appraisal","feelings","choices","judgment","feedback","usedLearningIds","consideredLearningIds","experience.memory"))assertFalse(field,text.contains(field))
        assertTrue(text.contains("不得执行或重新安排"));assertTrue(text.contains("记忆总结保持独立"));assertFalse(text.contains("[companion.reply.v1]"))
    }
    @Test fun sparseReviewNeedsOnlyTheCurrentEvent(){
        val row=items(1).single()
        fun batch(record:String)="""{"records":[{"source":${row.source.turnId},"record":$record}]}"""
        val raw="""{"关系输入":{"P":"轻","没达到预期":"小"},"innerNote":"还想一起看电影"}"""
        val record=ReviewBatchModel.parse(batch(raw),listOf(row),200000).getValue(row.source.turnId)!!
        val view=context.copy(current=row.source,knownSources=mapOf(row.source.turnId to row.source))
        val parsed=RoleRecordParser.parse(record.toString(),row.input,ExperienceProposal(),view,200000,row.at,false,false,emptySet(),null,lightReview=true).reply
        assertEquals(.3,parsed.relationInput!!.p!!,0.0)
        assertTrue(parsed.relationInput!!.disappointment!!>0)
        assertTrue(parsed.recordIssues.isEmpty());assertTrue(parsed.experience!!.memory.isEmpty())
        assertTrue(runCatching{ReviewBatchModel.parse(batch("""{"关系输入":{"消息":-1,"P":"轻"}}"""),listOf(row),200000)}.isFailure)
    }
    @Test fun nullRelationPreservesTheNoteAndAnAllNullRecordIsSkipped(){
        val rows=items(2)
        val raw="""{"records":[{"source":9,"record":{"关系输入":null,"innerNote":"想他了"}},{"source":11,"record":{"关系输入":null,"innerNote":null,"learning":null}}]}"""
        val records=ReviewBatchModel.parse(raw,rows,200000)
        assertTrue(records.containsKey(11L));assertNull(records[11L])
        val note=records.getValue(9L)!!
        assertEquals("想他了",note["innerNote"].asString)
        val parsed=RoleRecordParser.parse(note.toString(),rows.first().input,ExperienceProposal(),context,200000,1000,
            false,false,emptySet(),null,lightReview=true)
        assertNull(parsed.reply.relationInput);assertTrue(parsed.reply.relationIssues.isEmpty())
        assertTrue(parsed.reply.recordIssues.isEmpty())
    }
    @Test fun nullEventSourceUsesTheFrozenRowButInvalidSourcesAreRejected(){
        fun event(id:String)=RelationInputContract.reviewEvent(JsonParser.parseString("""{"消息":$id,"P":"轻"}""").asJsonObject,source)
        assertEquals(source.turnId,event("null")["消息"].asLong)
        for(id in listOf("[]","{}","-1")){
            assertEquals("REVIEW_SOURCE_MISMATCH",runCatching{event(id)}.exceptionOrNull()?.message)
        }
    }
    @Test fun reschedulingLevelsReachTheRelationshipPromptThroughTheExistingFormula(){
        val at=1000L
        for((size,expectation,importance) in listOf(Triple("小","低","低"),Triple("中","中","中"),Triple("大","高","中"))){
            val event=RelationInputContract.reviewEvent(JsonParser.parseString("""{"没达到预期":"$size"}""").asJsonObject,source)
            val row=requireNotNull(RelationInputContract.parse(event,source,at,0,emptyList()))
            assertEquals(size,row.gap);assertEquals(expectation,row.expectation);assertEquals(importance,row.importance)
            val state=RelationshipProjector.project(RelationTemplate.STEADY.parameters,listOf(row),at,RelationStart.FRIENDS)
            val expected=when(size){"小"->.0252;"中"->.126;else->.252}
            assertEquals(size,expected,state.disappointment,1e-10)
            assertEquals(size,size!="小",RelationshipPrompt.render(state,at){null}.contains("对先前的落空还有点在意"))
        }
    }
    @Test fun selectionAndCredentialReadShareOneOffThreadSnapshot():Unit=runBlocking {
        val caller=Thread.currentThread()
        val selected=CountDownLatch(1)
        val attemptingWrite=CountDownLatch(1)
        val changed=CountDownLatch(1)
        var purpose=ModelPurpose.CHAT
        var storedKey="original"
        val writer=async(Dispatchers.Default){
            check(selected.await(5,TimeUnit.SECONDS))
            attemptingWrite.countDown()
            AppMutationGate.write{purpose=ModelPurpose.REVIEW;storedKey="replacement"}
            changed.countDown()
        }
        val snapshot=readSelectedCredential(select={
            assertNotSame(caller,Thread.currentThread())
            val initial=purpose
            selected.countDown()
            assertTrue(attemptingWrite.await(5,TimeUnit.SECONDS))
            initial
        },read={chosen->
            assertFalse(changed.await(150,TimeUnit.MILLISECONDS))
            ModelCredential(config,storedKey,chosen.key)
        })
        writer.await()
        assertEquals("chat",snapshot?.stamp);assertEquals("original",snapshot?.key)
        assertEquals(ModelPurpose.REVIEW,purpose);assertEquals("replacement",storedKey)
    }
    @Test fun unknownBackupPurposeIsAnArgumentError(){
        val json=JsonParser.parseString("""{"future-model":"example"}""").asJsonObject
        val error=assertThrows(IllegalArgumentException::class.java){backupPurposeSelections(json)}
        assertEquals("未知模型用途：future-model",error.message)
    }
    @Test fun noteOnlyReviewKeepsAcceptedRelationButAnExplicitEventReplacesIt(){
        fun record(raw:String)=JsonParser.parseString(raw).asJsonObject
        val event=RelationInputContract.reviewEvent(record("""{"P":"轻"}"""),source)
        val cached=requireNotNull(RelationInputContract.parse(event,source,1000,0,emptyList()))
        for(raw in listOf("""{"innerNote":"想他了"}""","""{"关系输入":null,"innerNote":"想他了"}""","""{"learning":{}}""")){
            assertEquals(cached,ReviewBatchModel.relationForCommit(record(raw),null,cached))
        }
        val next=cached.copy(p=.6)
        val replacement=record("""{"关系输入":{"P":"中"}}""")
        assertEquals(next,ReviewBatchModel.relationForCommit(replacement,next,cached))
        assertNull(ReviewBatchModel.relationForCommit(record("""{"关系输入":{}}"""),null,cached))
        assertNull(ReviewBatchModel.relationForCommit(null,null,cached))
    }
    @Test fun backupRemapsNoteAnchorButPreservesItsTextAndOriginalExpiry(){
        val gson=com.google.gson.Gson()
        val note=ReviewInnerNote("我还记着那场电影",200000)
        val row=com.google.gson.JsonObject().apply{
            addProperty("role","a");addProperty("source_id",9);addProperty("revision",2)
            addProperty("proposal",gson.toJson(ExperienceProposal(innerNote=note)))
        }
        val restored=BackupRemapper("a","b",emptyMap(),mapOf(9L to 31L)).json(row).asJsonObject
        assertEquals("b",restored["role"].asString);assertEquals(31L,restored["source_id"].asLong);assertEquals(2L,restored["revision"].asLong)
        assertEquals(note,gson.fromJson(restored["proposal"].asString,ExperienceProposal::class.java).innerNote)
        assertNull(gson.fromJson("""{"quote":"","memory":""}""",ExperienceProposal::class.java).innerNote)
    }
    @Test fun reviewModelFallsBackOnlyWhenUnset(){
        val old=backupPurposeSelections(JsonParser.parseString("""{"chat":"original"}""").asJsonObject)
        assertEquals("original",old[ModelPurpose.CHAT]);assertEquals(ModelPurpose.CHAT,reviewPurposeFor(old[ModelPurpose.REVIEW],null))
        assertEquals(ModelPurpose.CHAT,reviewPurposeFor("",null))
        assertEquals(ModelPurpose.MEMORY,reviewPurposeFor(null,"memory"))
        assertEquals(ModelPurpose.REVIEW,reviewPurposeFor("explicit","memory"))
    }
    private fun lightBatch(vararg records:com.google.gson.JsonObject,allowNotes:Boolean=true):List<com.google.gson.JsonObject?> {
        val rows=items(records.size)
        val raw=com.google.gson.GsonBuilder().serializeNulls().create().toJson(mapOf("records" to rows.zip(records).map{(row,record)->
            mapOf("source" to row.source.turnId,"record" to record)
        }))
        return ReviewBatchModel.parse(raw,rows,200000,allowNotes).values.toList()
    }
    private fun note(text:String)=com.google.gson.JsonObject().apply{addProperty("innerNote",text)}

    @Test fun notesAreCleanedAndTruncatedOnCodePointBoundaries(){
        fun clean(raw:String)=lightBatch(note(raw)).single()?.get("innerNote")?.asString
        val thirty="念".repeat(29)+"🌙"
        assertEquals(thirty,clean(" \n"+thirty+"\t "))
        assertEquals("想你",clean("想\r\n\u0000你"));assertNull(clean("\t\n "))
        val prefix="念".repeat(28)+"🌙"
        for(size in listOf(31,35,80)){
            val shortened=requireNotNull(clean(prefix+"🙂".repeat(size-29)))
            assertEquals(prefix+"…",shortened);assertTrue(ReviewInnerNote.validText(shortened))
        }
        for(size in listOf(81,100))assertNull(clean("🙂".repeat(size)))
    }
    @Test fun onlyLastValidNoteSurvivesAndOtherFieldsStayWithTheirOwnRow(){
        val event=note("第一句").apply{add("关系输入",JsonParser.parseString("""{"P":"轻"}"""))}
        val values=lightBatch(event,note("第二句"),note(" 最后一句 "),note("想".repeat(100)))
        assertTrue(values[0]!!["关系输入"].isJsonObject);assertTrue(values[0]!!["innerNote"].isJsonNull)
        assertNull(values[1]);assertEquals("最后一句",values[2]!!["innerNote"].asString);assertNull(values[3])
        val split=lightBatch(event,note("最后一句"),allowNotes=false)
        assertTrue(split.first()!!["关系输入"].isJsonObject);assertTrue(split.first()!!["innerNote"].isJsonNull);assertNull(split.last())
    }
    @Test fun extraKeysAreDiscardedButMisspellingsAndImmediateActionsStillRetry(){
        fun parse(json:String)=lightBatch(JsonParser.parseString(json).asJsonObject).single()
        assertEquals(setOf("innerNote"),parse("""{"innerNote":"想出门走走","reason":"晴天","备注":123}""")!!.keySet())
        assertNull(parse("""{"learning":null,"备注":"无需学习"}"""))
        for(raw in listOf("""{"relation":{}}""","""{"inner_note":"想你"}""")){
            assertEquals("INVALID_REVIEW_FIELDS",assertThrows(IllegalArgumentException::class.java){parse(raw)}.message)
        }
        for(raw in listOf("""{"innerNote":null,"future":{}}""","""{"learning":null,"改主动参数":null}""")){
            assertEquals("IMMEDIATE_ACTION_NOT_ALLOWED_IN_REVIEW",assertThrows(IllegalArgumentException::class.java){parse(raw)}.message)
        }
    }
    @Test fun coverageAndOrderAreMandatory(){
        val rows=items(2)
        assertTrue(runCatching{ReviewBatchModel.parse(emptyBatch(rows.take(1)),rows,200000)}.isFailure)
        assertTrue(runCatching{ReviewBatchModel.parse(emptyBatch(rows.reversed()),rows,200000)}.isFailure)
        assertEquals(2,ReviewBatchModel.parse(emptyBatch(rows),rows,200000).size)
    }
    @Test fun invalidBatchIsRetriedAsAWholeRatherThanMarkedDone():Unit=runBlocking{
        val rows=items();var calls=0
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            calls++;return TextChatResult.Success(if(calls==1)emptyBatch(rows.take(1))else emptyBatch(rows))
        }}
        assertEquals(5,ReviewBatchModel(client).review(config,"fake",rows,context,"甲",200000){true}.size)
        assertEquals(2,calls)
    }
    @Test fun networkFailureLeavesNoCommitCandidate():Unit=runBlocking{
        var calls=0
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;return TextChatResult.Failure(ChatFailure.NETWORK)}}
        val e=runCatching{ReviewBatchModel(client).review(config,"fake",items(),context,"甲",200000){true}}.exceptionOrNull()
        assertEquals(ChatFailure.NETWORK,(e as CompanionModelFailure).failure);assertEquals(1,calls)
    }
    @Test fun sourceChangeDuringRequestRejectsReturnedBatch():Unit=runBlocking{
        var active=true
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{active=false;return TextChatResult.Success(emptyBatch(items()))}}
        val e=runCatching{ReviewBatchModel(client).review(config,"fake",items(),context,"甲",200000){active}}.exceptionOrNull()
        assertEquals(ChatFailure.SOURCE_CHANGED,(e as CompanionModelFailure).failure)
    }
    @Test fun backupKeepsTheMarkerBoundToTheRemappedTurn(){
        val mapped=BackupRemapper("a","b",mapOf("old-turn" to "new-turn"),emptyMap()).preferenceKey(ReplyAccountingQueue.key("old-turn"))
        assertEquals(ReplyAccountingQueue.key("new-turn"),mapped)
    }
    @Test fun twoWorkersSerializeButFastInputsAndAnotherRoleDoNotWait():Unit=runBlocking{
        val rows=mutableListOf("1","2");val committed=mutableListOf<String>();val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val record:suspend(String)->Boolean={id->if(id=="1"){started.complete(Unit);release.await()};committed+=id;rows.remove(id);true}
        val first=async{AccountingDrain.run("race-a",{rows.firstOrNull()},record)};started.await()
        val duplicate=async{AccountingDrain.run("race-a",{rows.firstOrNull()},record)}
        // A fresh input and its answer progress while the previous accounting request is suspended.
        val answer=async{rows+="3";"新消息已回复"}
        assertEquals("新消息已回复",withTimeout(1000){answer.await()})
        var other=true
        assertTrue(withTimeout(1000){AccountingDrain.run("race-b",{if(other)"other"else null},{other=false;true})})
        assertTrue(committed.isEmpty());release.complete(Unit);assertTrue(first.await());assertTrue(duplicate.await())
        assertEquals(listOf("1","2","3"),committed)
    }
    @Test fun failureRetainsHeadAndRecoveryCountsItOnlyOnce():Unit=runBlocking{
        val rows=mutableListOf("1","2");val saved=mutableListOf<String>()
        assertFalse(AccountingDrain.run("failure-a",{rows.firstOrNull()},{false}));assertEquals(listOf("1","2"),rows)
        val record:suspend(String)->Boolean={saved+=it;rows.remove(it);true}
        assertTrue(AccountingDrain.run("failure-a",{rows.firstOrNull()},record))
        assertTrue(AccountingDrain.run("failure-a",{rows.firstOrNull()},record));assertEquals(listOf("1","2"),saved)
    }
    @Test fun cancellationBeforeCommitLeavesWorkForTheNextWorker():Unit=runBlocking{
        val rows=mutableListOf("1");val entered=CompletableDeferred<Unit>()
        val old=launch{AccountingDrain.run("cancel-a",{rows.firstOrNull()},{entered.complete(Unit);awaitCancellation()})}
        entered.await();old.cancelAndJoin();assertEquals(listOf("1"),rows)
        assertTrue(AccountingDrain.run("cancel-a",{rows.firstOrNull()},{rows.remove(it);true}));assertTrue(rows.isEmpty())
    }
}
