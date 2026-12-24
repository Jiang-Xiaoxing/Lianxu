package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

/** Real MemoryTools + local synthetic DB + scripted model; no provider calls or real credentials. */
class RecallRecoveryAndroidTest {
 private val c get()=InstrumentationRegistry.getInstrumentation().targetContext
 private lateinit var store:Store;private lateinit var repo:ProcessingRepository;private lateinit var db:String
 private val config=ModelConfig("recovery","Synthetic","custom","https://example.invalid/v1","mock",128000,2048)
 @Before fun setup()=runBlocking{db="recall-recovery-${System.nanoTime()}.db";store=Store(c,db);repo=ProcessingRepository(store);store.add(listOf(Friend("a","Synthetic","Synthetic")),false);repo.saveMemoryRules(MemoryRules(proactiveRecall=true))}
 @After fun close(){store.close();c.deleteDatabase(db)}
 private suspend fun source(text:String):SourceDialogue{val l=ChatLedger(store);val t=l.begin("a",text,config.id);assertTrue(l.finish(t.id,t.attempt,"Synthetic source reply"));return repo.sources("a").last()}
 private suspend fun begin():ChatTurn=ChatLedger(store).begin("a","synthetic current question",config.id)
 private suspend fun runtime(t:ChatTurn,active:()->Boolean={true})=MemoryTools(repo,t,"synthetic current question",repo.references("a","synthetic current question",t.userMessageId).copy(valid=emptyList(),pending=emptyList()),active=active)
 private fun request(body:String="synthetic current question")=TextChatRequest(listOf(WireMessage("system","Synthetic rules"),WireMessage("user",body),WireMessage("system","Synthetic time")))
 private fun call(id:String,name:String,args:String)=ChatToolCall(id,name,args)
 private fun ask(vararg calls:ChatToolCall)=TextChatResult.Success("",calls.toList())
 private fun client(block:suspend(TextChatRequest)->TextChatResult)=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{check(key=="synthetic-only");return block(request)}}
 private fun outputs(r:TextChatRequest)=r.messages.filter{it.role=="tool"}.map{JSONObject(it.content)}
 private fun usage(t:ChatTurn)=store.readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf("memory-recall-usage:${t.id}")).use{if(it.moveToFirst())it.getString(0) else ""}
 private fun reads(r:TextChatRequest)=r.tools.any{toolNameOf(it) in CompanionRecallBudget.readNames}

 @Test fun historyReadReceiptCapturesStickerAugmentedAndStickerOnlyVisibleText()=runBlocking{
  val hash="a".repeat(64)
  repo.tx{db->
   db.execSQL("INSERT OR IGNORE INTO sticker_assets(hash,mime,bytes,width,height,frames) VALUES(?,?,?,?,?,?)",arrayOf<Any>(hash,"image/png",1,1,1,1))
   db.execSQL("INSERT OR IGNORE INTO sticker_library(id,hash,rank,label,origin,version,created) VALUES(?,?,?,?,?,?,?)",arrayOf<Any>("synthetic-sticker",hash,0,"捂脸","manual",1,System.currentTimeMillis()))
  }
  val sticker=StickerSnapshot(hash,"捂脸","manual")
  val rich=source("带表情的原话")
  repo.tx{db->Stickers.attachAssistant(db,"a",requireNotNull(rich.assistant).id,0,sticker)}
  val ledger=ChatLedger(store)
  val pureTurn=ledger.begin("a","",config.id,sticker=sticker)
  assertTrue(ledger.finish(pureTurn.id,pureTurn.attempt,"收到纯表情"))
  val pure=repo.sources("a").last()
  assertEquals("[表情：捂脸]",pure.user.searchText)
  val t=begin();val captured=mutableListOf<ChatToolActivity>()
  val richId=requireNotNull(rich.assistant).id.toString();val pureId=pure.user.id.toString()
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->
   val outputs=outputs(r)
   when(outputs.size){
    0->ask(call("read-rich","agent_history_read",JSONObject().put("message_id",richId).put("before",0).put("after",0).toString()))
    1->ask(call("read-pure","agent_history_read",JSONObject().put("message_id",pureId).put("before",0).put("after",0).toString()))
    else->TextChatResult.Success("final")
   }
  },onToolActivity={captured+=it})
  assertTrue(result is TextChatResult.Success)
  val reads=captured.filter{it.tool=="agent_history_read"&&it.state=="success"}.distinctBy{it.id}
  assertEquals(2,reads.size)
  for(row in reads){
   val refs=requireNotNull(row.recallRefs);assertTrue(refs.isNotEmpty());assertNotNull(refs[0]);assertTrue(requireNotNull(refs[0]).valid())
  }
  val richParts=repo.recallContents("a",listOf(reads[0]))
  assertFalse(richParts.any{it is RecallContentPart.Unavailable})
  val richText=richParts.filterIsInstance<RecallContentPart.Text>().joinToString("\n"){it.value}
  assertTrue(richText.contains("Synthetic source reply"));assertTrue(richText.contains("[表情：捂脸]"))
  val pureParts=repo.recallContents("a",listOf(reads[1]))
  assertFalse(pureParts.any{it is RecallContentPart.Unavailable})
  assertEquals("[表情：捂脸]",pureParts.filterIsInstance<RecallContentPart.Text>().joinToString("\n"){it.value})
 }
 @Test fun historyReadReceiptCapturesVerifiableContentRefsForRecallSheet()=runBlocking{
  val original="garden 原话窗口需要被回想弹层打开";val s=source(original);val t=begin();var capture:ChatToolActivity?=null
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->
   if(outputs(r).none{it.optString("success")=="true"})ask(call("read-original","agent_history_read",JSONObject().put("message_id",s.user.id.toString()).put("before",0).put("after",0).toString()))
   else TextChatResult.Success("final")
  },onToolActivity={capture=it})
  assertTrue(result is TextChatResult.Success)
  val shown=requireNotNull(capture)
  assertEquals("agent_history_read",shown.tool);assertEquals("success",shown.state)
  val refs=requireNotNull(shown.recallRefs);assertTrue(refs.isNotEmpty());assertNotNull(refs[0])
  val parts=repo.recallContents("a",listOf(shown))
  assertTrue(parts.any{it is RecallContentPart.Text&&it.value.contains("garden")})
 }
 @Test fun retiredOriginalStaysSearchableWhenTheSummaryDidNotKeepTheFact():Unit=runBlocking {
  val original = "隔壁那只猫叫澄子，猫牌数字是5817。"
  val archived = source(original)
  repo.tx { sql ->
   sql.execSQL("INSERT INTO memory_retired(friend_id,source_user_id,source_version,batch_id) VALUES(?,?,?,?)",
    arrayOf<Any>("a",archived.source.turnId,archived.source.version,"fixture"))
  }
  assertTrue(ChatLedger(store).completedMessages("a").none { it.id == archived.user.id })
  val turn = begin()
  var step = 0
  val result=runtime(turn).run(config,"synthetic-only",request(),client { r ->
   when(step++){
    0 -> ask(call("summary","agent_recall_search","""{"query":"猫牌"}"""))
    1 -> {
     assertEquals(0, outputs(r).last().getJSONArray("results").length())
     ask(call("lookup","agent_history_search","""{"query":"猫牌"}"""))
    }
    2 -> {
     val hit = outputs(r).last().getJSONArray("results")
     assertEquals(1, hit.length())
     assertTrue(hit.toString().contains("5817"))
     ask(call("original","agent_history_read",JSONObject().put("message_id",archived.user.id.toString())
      .put("before",0).put("after",0).toString()))
    }
    else -> {
     val messages = outputs(r).last().getJSONArray("messages")
     assertEquals(original,messages.getJSONObject(0).getString("content"))
     TextChatResult.Success("final")
    }
   }
  })
  assertTrue(result is TextChatResult.Success)
  assertEquals(4,step)
 }

 @Test fun emptySearchCanBeFollowedByChangedKeywordHit()=runBlocking{
  source("garden source");val t=begin();var n=0
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->when(n++){
   0->ask(call("empty","agent_history_search","{\"query\":\"zznomatchxx\"}"))
   1->{assertEquals(0,outputs(r).last().getJSONArray("results").length());assertTrue(reads(r));ask(call("hit","agent_history_search","{\"query\":\"garden\"}"))}
   else->{assertTrue(outputs(r).last().getJSONArray("results").length()>0);TextChatResult.Success("final")}
  }})
  assertTrue(result is TextChatResult.Success);assertEquals(3,n)
 }
 @Test fun ordinaryReadFailureCanBeFollowedByAnotherTool()=runBlocking{
  repo.manualSave("a",null,"garden preference",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
  val t=begin();var n=0
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->when(n++){
   0->ask(call("bad","agent_history_read","{\"message_id\":\"zznomatchxx\"}"))
   1->{assertFalse(outputs(r).last().getBoolean("success"));assertTrue(reads(r));ask(call("other","agent_recall_search","{\"query\":\"garden\"}"))}
   else->{assertTrue(outputs(r).last().getJSONArray("results").length()>0);TextChatResult.Success("final")}
  }})
  assertTrue(result is TextChatResult.Success);assertEquals(3,n)
 }
 @Test fun exactDuplicateDoesNotExecuteOrChargeAgainAndOtherMethodWorks()=runBlocking{
  val s=source("garden source");val t=begin();var n=0;var firstUsage=""
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->when(n++){
   0->ask(call("one","agent_history_search","{\"query\":\"garden\",\"limit\":5}"))
   1->{firstUsage=usage(t);ask(call("duplicate","agent_history_search","{\"limit\":5,\"query\":\"garden\"}"))}
   2->{assertTrue(outputs(r).last().getBoolean("query_duplicate"));assertEquals(firstUsage,usage(t));assertTrue(reads(r));ask(call("read","agent_history_read","{\"message_id\":\"${s.user.id}\",\"before\":0,\"after\":0}"))}
   else->{assertEquals("garden source",outputs(r).last().getJSONArray("messages").getJSONObject(0).getString("content"));TextChatResult.Success("final")}
  }})
  assertTrue(result is TextChatResult.Success);assertEquals(4,n)
 }
 @Test fun firstEmptyCallDoesNotBlockSecondCallInSameBatch()=runBlocking{
  source("garden source");val t=begin();var n=0
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->if(n++==0)ask(call("empty","agent_history_search","{\"query\":\"zznomatchxx\"}"),call("hit","agent_history_search","{\"query\":\"garden\"}"))else{
   val rows=outputs(r);assertEquals(2,rows.size);assertEquals(0,rows[0].getJSONArray("results").length());assertTrue(rows[1].getJSONArray("results").length()>0);TextChatResult.Success("final")
  }})
  assertTrue(result is TextChatResult.Success);assertEquals(2,n)
 }
 @Test fun duplicateSearchSnippetDoesNotPreventSubsequentFullOriginalRead()=runBlocking{
  val full="p".repeat(350)+"garden"+"z".repeat(350);val s=source(full);val t=begin();var n=0
  val result=runtime(t).run(config,"synthetic-only",request(),client{r->when(n++){
   0->ask(call("lower","agent_history_search","{\"query\":\"garden\"}"))
   1->{assertTrue(outputs(r).last().getJSONArray("results").getJSONObject(0).has("source_revision"));ask(call("upper","agent_history_search","{\"query\":\"GARDEN\"}"))}
   2->{assertEquals(0,outputs(r).last().getJSONArray("results").length());assertTrue(outputs(r).last().getInt("visible_duplicates")>0);assertTrue(reads(r));ask(call("full","agent_history_read","{\"message_id\":\"${s.user.id}\",\"before\":0,\"after\":0}"))}
   else->{assertEquals(full,outputs(r).last().getJSONArray("messages").getJSONObject(0).getString("content"));TextChatResult.Success("final")}
  }})
  assertTrue(result is TextChatResult.Success);assertEquals(4,n)
 }
 @Test fun directAnswerEndsWithoutAnyToolRound()=runBlocking{
  val t=begin();var calls=0;val result=runtime(t).run(config,"synthetic-only",request(),client{calls++;TextChatResult.Success("direct")})
  assertEquals(TextChatResult.Success("direct"),result);assertEquals(1,calls);assertEquals(0,JSONObject(usage(t)).getInt("rounds"))
 }
 @Test fun twelveDifferentEmptyQueriesCanContinuePastOldBoundAndThenAnswer()=runBlocking{
  val t=begin();var calls=0;val result=runtime(t).run(config,"synthetic-only",request(),client{r->
   calls++;assertTrue(reads(r));if(calls<=12){if(calls>1)assertEquals(0,outputs(r).last().getJSONArray("results").length());ask(call("different-$calls","agent_history_search","{\"query\":\"missing-$calls\"}"))}
   else{assertEquals(12,outputs(r).size);TextChatResult.Success("I cannot verify that from these records")}
  })
  assertTrue(result is TextChatResult.Success);assertEquals(13,calls);assertEquals(12,JSONObject(usage(t)).getInt("rounds"))
 }
 @Test fun exactRepeatedCallKeepsOtherToolsAvailableBeyondEightModelSteps()=runBlocking{
  val t=begin();var calls=0;val result=runtime(t).run(config,"synthetic-only",request(),client{r->
   calls++;assertTrue(reads(r));if(calls<=12)ask(call("repeat-$calls","agent_history_search","{\"query\":\"zznomatchxx\"}"))else TextChatResult.Success("uncertain final")
  })
  assertTrue(result is TextChatResult.Success);assertEquals(13,calls);assertEquals(1,JSONObject(usage(t)).getInt("rounds"))
 }
 @Test fun historicalTokenCountersDoNotStopActiveReads()=runBlocking{
  source("garden source");val t=begin();store.writableDatabase.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)",arrayOf("memory-recall-usage:${t.id}",Gson().toJson(CompanionRecallUsage(tokens=100000))))
  var calls=0;val result=runtime(t).run(config,"synthetic-only",request(),client{r->if(calls++==0){assertTrue(reads(r));ask(call("read","agent_history_search","{\"query\":\"garden\"}"))}else{assertTrue(outputs(r).last().getJSONArray("results").length()>0);TextChatResult.Success("final")}})
  assertEquals(2,calls);assertTrue(result is TextChatResult.Success)
 }
 @Test fun writeBatchBoundaryRemainsIndependentWhileReadsCanContinue()=runBlocking{
  repo.saveMemoryRules(MemoryRules(proactiveRecall=true,immediateWrite=true));val t=begin();val tools=runtime(t);var calls=0
  val args="{\"op\":\"add\",\"category\":\"STATE_FACT\",\"about\":\"USER\",\"content\":\"synthetic current question\",\"evidence\":[\"S1\"]}"
  val result=tools.run(config,"synthetic-only",request(),client{r->calls++;assertTrue(reads(r));when{
   calls<=7->{assertTrue(r.tools.any{toolNameOf(it)=="agent_memory_update"});ask(call("write-$calls","agent_memory_update",args))}
   calls==8->{assertFalse(r.tools.any{toolNameOf(it)=="agent_memory_update"});ask(call("read","agent_history_search","{\"query\":\"zznomatchxx\"}"))}
   else->{assertFalse(r.tools.any{toolNameOf(it)=="agent_memory_update"});TextChatResult.Success("final")}
  }})
  assertEquals(9,calls);assertTrue(result is TextChatResult.Success);assertTrue(repo.memories("a").isEmpty())
  assertTrue(ChatLedger(store).finishWithMemory(t.id,t.attempt,"final",onCompleted={tools.commit(it)}));assertEquals(1,repo.memories("a").size)
 }
 @Test fun modelNetworkFailureEndsThisAttemptWithoutHiddenRetry()=runBlocking{
  val t=begin();var calls=0;val result=runtime(t).run(config,"synthetic-only",request(),client{calls++;TextChatResult.Failure(ChatFailure.NETWORK)})
  assertEquals(1,calls);assertEquals(ChatFailure.NETWORK,(result as TextChatResult.Failure).reason)
 }
 @Test fun fullContextStopsBeforeCallingModel()=runBlocking{
  val t=begin();var calls=0;val result=runtime(t).run(config.copy(contextTokens=4096,outputTokens=1024),"synthetic-only",request("x".repeat(100000)),client{calls++;TextChatResult.Success("unexpected")})
  assertEquals(0,calls);assertEquals(ChatFailure.CONTEXT_CAPACITY,(result as TextChatResult.Failure).reason)
 }
 @Test fun revokedPermissionOrLeaseStopsQueuedReadBeforeItRuns()=runBlocking{
  for(revokeRules in listOf(false,true)){
   var active=true;val t=begin();var calls=0;val requests=mutableListOf<TextChatRequest>();val tools=runtime(t){active}
   val result=tools.run(config,"synthetic-only",request(),client{r->
    requests+=r;calls++
    if(calls==1){
     if(revokeRules)repo.saveMemoryRules(MemoryRules(proactiveRecall=false))else active=false
     ask(call("queued","agent_history_search","{\"query\":\"garden\"}"))
    }else TextChatResult.Success("synthetic reply after switch")
   })
   if(revokeRules){
    // v131: closing the memory-recall switch no longer kills the whole turn; it stops only that tool call.
    assertTrue("recall switch should not reject reply: $result",result is TextChatResult.Success)
    assertEquals("synthetic reply after switch",(result as TextChatResult.Success).text)
    assertEquals(2,calls)
    assertEquals(0,JSONObject(usage(t)).getInt("rounds"))
    assertTrue("next request must not expand/reoffer recall tools",requests.last().tools.none{toolNameOf(it) in CompanionRecallBudget.readNames})
    val outputs=requests.last().messages.filter{it.role=="tool"}.map{JSONObject(it.content)}
    assertTrue(outputs.any{it.optString("error")=="TOOLS_DISABLED"||it.optString("error")=="tool_unavailable"})
   }else{
    assertEquals(1,calls);assertEquals(ChatFailure.SOURCE_CHANGED,(result as TextChatResult.Failure).reason);assertEquals(0,JSONObject(usage(t)).getInt("rounds"))
   }
   ChatLedger(store).finish(t.id,t.attempt,"synthetic cleanup");repo.saveMemoryRules(MemoryRules(proactiveRecall=true))
  }
 }
 @Test fun cancellationDoesNotContinueOrPersistAToolWrite()=runBlocking{
  val t=begin();val tools=runtime(t);val entered=CompletableDeferred<Unit>();var calls=0
  val job=async{tools.run(config,"synthetic-only",request(),client{calls++;entered.complete(Unit);awaitCancellation()})}
  withTimeout(5000){entered.await()};job.cancelAndJoin();assertTrue(job.isCancelled);assertEquals(1,calls);assertTrue(repo.memories("a").isEmpty())
 }
 @Test fun userCancellationStillStopsASequenceBeyondOldEightSteps()=runBlocking{
  val t=begin();val tools=runtime(t);val entered=CompletableDeferred<Unit>();var calls=0
  val job=async{tools.run(config,"synthetic-only",request(),client{calls++;if(calls==12){entered.complete(Unit);awaitCancellation()}else ask(call("different-$calls","agent_history_search","{\"query\":\"missing-$calls\"}"))})}
  withTimeout(15000){entered.await()};job.cancelAndJoin();assertTrue(job.isCancelled);assertEquals(12,calls);assertTrue(repo.memories("a").isEmpty())
 }
}
