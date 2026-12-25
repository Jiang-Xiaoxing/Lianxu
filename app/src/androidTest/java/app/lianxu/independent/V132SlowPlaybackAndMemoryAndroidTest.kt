package app.lianxu.independent

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** v132: slow-playback main-thread safety/probes and freshly written ordinary memory retention. */
class V132SlowPlaybackAndMemoryAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var database:String
    private lateinit var store:Store
    private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault
    private lateinit var scope:CoroutineScope
    private lateinit var config:ModelConfig
    private val roleId="a"
    private val roleName="合成读者"

    @Before fun setup()=runBlocking {
        database="v132-playback-${System.nanoTime()}.db"
        store=Store(context,database)
        store.add(listOf(Friend(roleId,roleName,"合成角色")),false)
        repo=ProcessingRepository(store)
        vault=ModelVault(context,"v132-playback-${System.nanoTime()}",store)
        config=ModelConfig("chat","合成模型","custom","https://example.invalid/v1","model",128000,2048)
        vault.save(config,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        ChatPlaybackProbe.onCheck=null
    }

    @After fun close():Unit=runBlocking {
        ChatPlaybackProbe.onCheck=null
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching{vault.list().forEach{vault.delete(it.id)}}
        store.close();context.deleteDatabase(database)
        Unit
    }

    private fun runner(client:TextChatClient,displays:Boolean=false,reading:((String)->Boolean)?=null)=ConversationRunner(scope,store,vault,client,repo,
        MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{}, {},displayReplies=displays,isReadingChat=reading)
    private suspend fun until(timeout:Long=20_000,predicate:suspend()->Boolean)=withTimeout(timeout){while(!predicate())delay(20)}
    private suspend fun send(r:ConversationRunner,text:String)=withContext(Dispatchers.Main){assertTrue(r.send(roleId,text){})}
    private val noNetwork=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("unexpected network")}

    private suspend fun savePendingReceipt(input:String,bubbles:List<String>,referenceStamp:String=repo.referenceStamp(store.readableDatabase,roleId)):ChatTurn {
        val old=ChatLedger(store,"old-${System.nanoTime()}")
        val companion=CompanionRepository(store){System.currentTimeMillis()}
        companion.checkContinuity(CompanionRuntime.owner);companion.beginInput(roleId)
        val turn=old.begin(roleId,input,config.id)
        val reply=ReceivedChatReply(bubbles,"",old.context(turn.id).stamp,referenceStamp,stableDigest(config.toString()),companion.snapshot(roleId),
            ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
            ReceivedMemoryEffects(emptyMap(),0,stableDigest(Gson().toJson(repo.memoryRules(store.readableDatabase)))),false)
        assertTrue(old.saveReceived(turn,reply,ChatAttemptLease()){true})
        return turn
    }

    private fun bulkTurns(count:Int){
        val db=store.writableDatabase
        db.beginTransaction()
        try{
            for(i in 1..count){
                val uid=db.insertOrThrow("messages",null,ContentValues().apply{put("friend_id",roleId);put("body","合成旧用户话 $i");put("mine",1);put("created",i*2L)})
                val aid=db.insertOrThrow("messages",null,ContentValues().apply{put("friend_id",roleId);put("body","合成旧角色回复 $i");put("mine",0);put("created",i*2L+1)})
                db.execSQL("INSERT INTO chat_turns(id,friend_id,user_message_id,assistant_message_id,state,attempt,config_id,owner_session,source_revision,source_zone) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any>("bulk-$i",roleId,uid,aid,"COMPLETED",1,config.id,"",1,"UTC"))
            }
            db.setTransactionSuccessful()
        }finally{db.endTransaction()}
    }

    @Test fun largeHistorySlowPlaybackKeepsMainThreadResponsiveAndValidationOffMain()=runBlocking {
        bulkTurns(4500)
        val bubbles=List(6){"第${it+1}段慢放内容"}
        val body=bubbles.joinToString("\n\n")
        val turn=savePendingReceipt("大库慢放",bubbles)
        val main=Looper.getMainLooper().thread
        val mainThreadChecks=AtomicInteger();val totalChecks=AtomicInteger()
        ChatPlaybackProbe.onCheck={thread->totalChecks.incrementAndGet();if(thread===main)mainThreadChecks.incrementAndGet()}
        val latencies=Collections.synchronizedList(mutableListOf<Long>());val ticking=AtomicBoolean(true)
        val handler=Handler(Looper.getMainLooper())
        fun heartbeat(){
            if(!ticking.get())return
            val posted=SystemClock.uptimeMillis()
            handler.post{
                latencies+=SystemClock.uptimeMillis()-posted
                if(ticking.get())handler.postDelayed({heartbeat()},20)
            }
        }
        withContext(Dispatchers.Main){heartbeat()}
        val r=runner(noNetwork,displays=true)
        try{
            withContext(Dispatchers.Main){r.restoreReceived()}
            until(20_000){withContext(Dispatchers.Main){r.previews[roleId]?.bubbles?.size==bubbles.size}}
            for(i in 1..bubbles.size){
                withContext(Dispatchers.Main){r.acknowledge(roleId,turn.id,turn.attempt,i)}
                until(20_000){withContext(Dispatchers.Main){r.previews[roleId]?.visible==i}}
            }
            until(30_000){ChatLedger(store).all().single{it.id==turn.id}.state==TurnState.COMPLETED}
            val done=ChatLedger(store).all().single{it.id==turn.id}
            assertEquals("completed",TurnState.COMPLETED,done.state)
            assertEquals(body,store.message(requireNotNull(done.assistantMessageId))?.text)
            assertTrue("validation must have run",totalChecks.get()>0)
            assertEquals("receivedCurrent must never run on the UI thread",0,mainThreadChecks.get())
            val maxLag=latencies.maxOrNull()?:0L
            assertTrue("main thread stalled ${maxLag}ms during slow playback; samples=${latencies.size}",maxLag<700L)
        }finally{
            ticking.set(false);ChatPlaybackProbe.onCheck=null
        }
    }

    @Test fun warmRevokeMidPlaybackStopsWithoutAdvancingUnconfirmedBubbles()=runBlocking {
        val old=ChatLedger(store)
        val prior=old.begin(roleId,"较早已答原话",config.id);assertTrue(old.finish(prior.id,prior.attempt,"旧回复"))
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                return TextChatResult.Success("第一段\n\n第二段\n\n第三段")
            }
        }
        val r=runner(client,displays=true)
        send(r,"慢放中途改源")
        val ledger=ChatLedger(store)
        until(5_000){ledger.all().any{it.friendId==roleId&&it.state==TurnState.PENDING}}
        val turn=ledger.all().single{it.friendId==roleId&&it.state==TurnState.PENDING}
        until(15_000){ledger.hasReceived(turn.id,turn.attempt)&&withContext(Dispatchers.Main){r.previews[roleId]?.bubbles?.size==3}}
        withContext(Dispatchers.Main){r.acknowledge(roleId,turn.id,turn.attempt,1)}
        until(10_000){withContext(Dispatchers.Main){r.previews[roleId]?.visible==1}}
        assertEquals("第一段",ledger.spoken(turn.id))
        store.writableDatabase.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(prior.id))
        until(15_000){ledger.all().single{it.id==turn.id}.state==TurnState.FAILED}
        val failed=ledger.all().single{it.id==turn.id}
        assertEquals(ChatFailure.SOURCE_CHANGED,failed.failure)
        assertEquals("第一段",ledger.spoken(turn.id))
        assertFalse("unconfirmed bubbles must not be acknowledged",withContext(Dispatchers.Main){r.previews[roleId]?.visible?.let{it>1}==true})
    }

    @Test fun coldReferenceExpiryStopsPlaybackAndUserStopKeepsConfirmedPrefix()=runBlocking {
        val now=System.currentTimeMillis()
        val base=repo.referenceStamp(store.readableDatabase,roleId)
        val parts=base.split(':',limit=4)
        val expiring=if(parts.size==4&&parts[0] in setOf("v2","v3"))"v3:${parts[1]}:${now+1200}:${parts[3]}" else base
        val turn=savePendingReceipt("冷恢复到期",listOf("冷一","冷二","冷三"),expiring)
        val r=runner(noNetwork,displays=true)
        withContext(Dispatchers.Main){r.restoreReceived()}
        until(10_000){withContext(Dispatchers.Main){r.previews[roleId]?.bubbles?.size==3}}
        withContext(Dispatchers.Main){r.acknowledge(roleId,turn.id,turn.attempt,1)}
        until(10_000){withContext(Dispatchers.Main){r.previews[roleId]?.visible==1}}
        val ledger=ChatLedger(store)
        assertEquals("冷一",ledger.spoken(turn.id))
        until(10_000){ledger.all().single{it.id==turn.id}.state==TurnState.FAILED}
        assertEquals(ChatFailure.SOURCE_CHANGED,ledger.all().single{it.id==turn.id}.failure)
        assertEquals("冷一",ledger.spoken(turn.id))

        val second=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                return TextChatResult.Success("甲段\n\n乙段\n\n丙段")
            }
        }
        val r2=runner(second,displays=true)
        send(r2,"用户主动停止慢放")
        until(5_000){ledger.all().any{it.friendId==roleId&&it.state==TurnState.PENDING}}
        val current=ledger.all().single{it.friendId==roleId&&it.state==TurnState.PENDING}
        until(15_000){ledger.hasReceived(current.id,current.attempt)&&withContext(Dispatchers.Main){r2.previews[roleId]?.bubbles?.size==3}}
        withContext(Dispatchers.Main){r2.acknowledge(roleId,current.id,current.attempt,1)}
        until(10_000){withContext(Dispatchers.Main){r2.previews[roleId]?.visible==1}}
        withContext(Dispatchers.Main){r2.stop(roleId)}
        until(15_000){ledger.all().single{it.id==current.id}.state==TurnState.SUPERSEDED}
        val stopped=ledger.all().single{it.id==current.id}
        assertEquals("甲段",ledger.spoken(current.id))
        assertNotNull(stopped.assistantMessageId)
        assertEquals("甲段",store.message(requireNotNull(stopped.assistantMessageId))?.text)
    }

    @Test fun awaySourceChangeAfterInitialCheckStopsWithoutLoopAndReleasesRoleLock()=runBlocking {
        val ledger=ChatLedger(store)
        val prior=ledger.begin(roleId,"较早完成的问题",config.id);assertTrue(ledger.finish(prior.id,prior.attempt,"较早回复"))
        val turn=savePendingReceipt("离屏首验后改源",listOf("离屏一","离屏二","离屏三"))
        val checks=AtomicInteger();val mutated=AtomicBoolean(false)
        ChatPlaybackProbe.onCheck={ _ ->
            if(checks.incrementAndGet()>=4&&mutated.compareAndSet(false,true)){
                vault.save(config.copy(modelId="model-edited-away"),"synthetic-key-only")
            }
        }
        val r=runner(noNetwork,displays=true){false}
        try{
            withContext(Dispatchers.Main){r.restoreReceived()}
            withTimeout(8_000){while(ledger.all().single{it.id==turn.id}.state==TurnState.PENDING)delay(20)}
            val failed=ledger.all().single{it.id==turn.id}
            assertEquals(TurnState.FAILED,failed.state)
            assertEquals(ChatFailure.SOURCE_CHANGED,failed.failure)
            assertEquals("",ledger.spoken(turn.id))
            withTimeout(5_000){while(roleId in r.sending)delay(20)}
            assertTrue("source invalidation check should stop immediately, checks=${checks.get()}",checks.get()<=6)
        }finally{ChatPlaybackProbe.onCheck=null}
    }

    @Test fun sameFrameStopAfterAckDoesNotPersistUnvalidatedPendingBubble()=runBlocking {
        val ledger=ChatLedger(store)
        val turn=savePendingReceipt("同帧停止",listOf("已确认一","未校验二","未校验三"))
        val r=runner(noNetwork,displays=true)
        withContext(Dispatchers.Main){r.restoreReceived()}
        until(10_000){withContext(Dispatchers.Main){r.previews[roleId]?.bubbles?.size==3}}
        withContext(Dispatchers.Main){r.acknowledge(roleId,turn.id,turn.attempt,1)}
        until(10_000){withContext(Dispatchers.Main){r.previews[roleId]?.visible==1}}
        assertEquals("已确认一",ledger.spoken(turn.id))
        // Configuration changes after the last poll, then a new bubble is acknowledged and the
        // user stops in the same Main callback before any validation refresh can run.
        withContext(Dispatchers.Main){
            vault.save(config.copy(modelId="model-edited-same-frame"),"synthetic-key-only")
            r.acknowledge(roleId,turn.id,turn.attempt,2)
            r.stop(roleId)
        }
        until(15_000){ledger.all().single{it.id==turn.id}.state==TurnState.SUPERSEDED}
        val stopped=ledger.all().single{it.id==turn.id}
        assertEquals("已确认一",ledger.spoken(turn.id))
        val savedId=stopped.assistantMessageId
        assertNotNull(savedId)
        val savedText=store.message(requireNotNull(savedId))?.text
        assertEquals("已确认一",savedText)
        assertFalse(savedText.orEmpty().contains("未校验二"))
    }

    @Test fun awayNotificationStoppedImmediatelyKeepsItsVisibleBubble()=runBlocking {
        val manager=context.getSystemService(NotificationManager::class.java)
        MessageNotifications.ensureChannel(manager)
        assertTrue("notifications must be enabled for the away notification regression",manager.areNotificationsEnabled())
        assertTrue("notification channel must be enabled for this test",manager.getNotificationChannel(CompanionNotifications.CHANNEL)?.importance!=NotificationManager.IMPORTANCE_NONE)
        val ledger=ChatLedger(store)
        val turn=savePendingReceipt("离屏通知立即停止",listOf("离屏通知一","离屏通知二","离屏通知三"))
        val r=runner(noNetwork,displays=true){false}
        try{
            withContext(Dispatchers.Main){r.restoreReceived()}
            val prefix=ChatReplyNotifications.PACED_TAG
            val notice=withTimeout(10_000){
                while(true){
                    manager.activeNotifications.firstOrNull{it.tag?.startsWith(prefix)==true&&MessageNotifications.messageId(it)==turn.userMessageId}?.let{return@withTimeout it}
                    delay(5)
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
            val notified=notice.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertTrue("paced notification must carry its bubble text",notified.isNotBlank())
            withContext(Dispatchers.Main){r.stop(roleId)}
            until(10_000){ledger.all().single{it.id==turn.id}.state==TurnState.SUPERSEDED}
            val stopped=ledger.all().single{it.id==turn.id}
            val saved=requireNotNull(stopped.assistantMessageId)
            val body=store.message(saved)?.text.orEmpty()
            assertTrue("notified bubble '$notified' must survive stop; stored='$body'",body.startsWith(notified))
        }finally{
            withContext(Dispatchers.Main){runCatching{r.stop(roleId)}}
            ChatReplyNotifications.cancelForRole(context,roleId)
        }
    }

    @Test fun awayPacingStillCommitsWhenNotificationChannelDisabled()=runBlocking {
        val manager=context.getSystemService(NotificationManager::class.java)
        ChatReplyNotifications.pacedNotificationGateForTest={false}
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                return TextChatResult.Success("禁通知一\n\n禁通知二")
            }
        }
        try{
            val r=runner(client,displays=true){false}
            send(r,"离屏禁通知慢放")
            val ledger=ChatLedger(store)
            until(15_000){ledger.all().singleOrNull{it.friendId==roleId}?.state==TurnState.COMPLETED}
            val turn=ledger.all().single{it.friendId==roleId}
            assertEquals("禁通知一\n\n禁通知二",store.message(requireNotNull(turn.assistantMessageId))?.text)
            assertTrue(manager.activeNotifications.none{it.tag?.startsWith(ChatReplyNotifications.PACED_TAG)==true})
        }finally{
            ChatReplyNotifications.pacedNotificationGateForTest=null
        }
    }

    @Test fun deletedWrittenMemoryDoesNotDisplaceOnlyDirectHit()=runBlocking {
        repo.saveMemoryRules(MemoryRules(relatedCount=1,adaptiveContext=false,proactiveRecall=true,immediateWrite=true))
        val ledger=ChatLedger(store)
        val sourceTurn=ledger.begin(roleId,"合成来源问题","unused");assertTrue(ledger.finish(sourceTurn.id,sourceTurn.attempt,"合成来源回复"))
        repo.tx{db->repo.saveMemory(db,StoredMemory("direct-1",roleId,MemoryCategory.STATE_FACT,"garden",manual=true,about=MemoryAbout.BOTH))}
        seedRecallOnlyMemories(repo,roleId)
        MemoryReferenceHistory.appendWritten(store.writableDatabase,roleId,sourceTurn.userMessageId,listOf("deleted-written"))
        val refs=repo.references(roleId,"garden",998L)
        val related=refs.valid.filter{it.related}
        assertEquals("deleted written id must not evict the only valid direct hit: ${related.map{it.memoryId}}",listOf("direct-1"),related.map{it.memoryId})
        assertFalse(refs.valid.any{it.memoryId=="deleted-written"})
    }

    @Test fun fullDirectAssociatedRecallStillInjectsNewestWrittenWithinLimits()=runBlocking {
        repo.saveMemoryRules(MemoryRules(relatedCount=15,adaptiveContext=true,proactiveRecall=true,immediateWrite=true))
        val ledger=ChatLedger(store)
        val sourceTurn=ledger.begin(roleId,"合成花园来源","unused");assertTrue(ledger.finish(sourceTurn.id,sourceTurn.attempt,"合成来源回复"))
        val source=repo.sources(roleId).single()
        val evidence=MemoryEvidence(source.source,"user",source.user.text,source.user.text,source.user.created,source.zone)
        repo.tx{db->
            for(i in 1..15)repo.saveMemory(db,StoredMemory("g$i",roleId,MemoryCategory.EXPERIENCE_MEMORY,"garden",manual=true,about=MemoryAbout.BOTH,evidence=listOf(evidence)))
            repo.saveMemory(db,StoredMemory("n1",roleId,MemoryCategory.EXPERIENCE_MEMORY,"Saturday afternoon",manual=true,about=MemoryAbout.BOTH,evidence=listOf(evidence)))
            repo.saveMemory(db,StoredMemory("w1",roleId,MemoryCategory.EXPERIENCE_MEMORY,"written-only",manual=true,about=MemoryAbout.BOTH,evidence=listOf(evidence)))
        }
        seedRecallOnlyMemories(repo,roleId)
        val edge=JSONObject().put("character",roleId).put("source","g1").put("source_version",1)
            .put("target","n1").put("target_version",1).put("kind","explicit_reference")
            .put("reason","garden outing").put("quote",source.user.text).put("target_quote","Saturday afternoon").put("batch","synthetic")
        store.setPreference(MemoryAssociations.key(roleId),JSONArray().put(edge).toString())
        MemoryReferenceHistory.appendWritten(store.writableDatabase,roleId,sourceTurn.userMessageId,listOf("w1"))
        val refs=repo.references(roleId,"garden",997L)
        val written=refs.valid.singleOrNull{it.memoryId=="w1"}
        assertNotNull("fresh written memory must be present: ${refs.valid.map{it.memoryId to it.recentWritten}}",written)
        assertTrue(written!!.recentWritten)
        assertEquals(0.25,written.priority,0.0)
        assertFalse("written retention must not renew itself", "w1" in refs.freshMemoryIds)
        val related=refs.valid.filter{it.related}
        assertTrue("related references must stay within 15: ${related.size}",related.size<=AdaptiveContext.MAX_AUTO_REFERENCES)
        val selected=AdaptiveContext.references("garden",refs.valid,16000)
        assertTrue(selected.any{it.memoryId=="w1"})
        assertTrue(selected.count{!it.mandatory}<=AdaptiveContext.MAX_AUTO_REFERENCES)
        assertTrue(selected.sumOf{AdaptiveContext.cost(it)}<=AdaptiveContext.MAX_AUTO_REFERENCE_TOKENS)
    }

    @Test fun fixedModeDeduplicatesWrittenAndRetainedSameMemory()=runBlocking {
        repo.saveMemoryRules(MemoryRules(relatedCount=15,adaptiveContext=false,proactiveRecall=true,immediateWrite=true))
        val ledger=ChatLedger(store)
        val sourceTurn=ledger.begin(roleId,"合成固定模式来源","unused");assertTrue(ledger.finish(sourceTurn.id,sourceTurn.attempt,"合成回复"))
        repo.tx{db->repo.saveMemory(db,StoredMemory("dup",roleId,MemoryCategory.STATE_FACT,"remember duplicate",manual=true,about=MemoryAbout.BOTH))}
        seedRecallOnlyMemories(repo,roleId)
        store.setPreference("memory-reference-v1:$roleId:${sourceTurn.userMessageId}","""{"format":1,"memoryIds":["dup"],"writtenIds":["dup"]}""")
        val refs=repo.references(roleId,"ocean",996L)
        val matches=refs.valid.filter{it.memoryId=="dup"}
        assertEquals("same id must be injected once in fixed mode",1,matches.size)
        assertTrue(matches.single().recentWritten)
        assertEquals(0.25,matches.single().priority,0.0)
    }

    private suspend fun backupRoundTrip(all:Boolean){
        val backup=BackupRepository(store,vault)
        val targetName="v132-backup-${System.nanoTime()}.db"
        val target=Store(context,targetName)
        val targetVault=ModelVault(context,"v132-backup-${System.nanoTime()}",target)
        try{
            if(!all)target.add(listOf(Friend("existing","原有角色","合成")),false)
            backup.export(if(all)null else roleId).use{export->
                val bytes=ByteArrayOutputStream().also{BackupArchive.write(export.root,export.files,it)}.toByteArray()
                BackupArchive.read(bytes.inputStream(),context.cacheDir).use{pack->
                    val repo=BackupRepository(target,targetVault)
                    val plan=repo.preview(pack,if(all)"REPLACE" else "ADD")
                    val roles=repo.commit(plan,all)
                    val restoredRole=if(all)target.friends().single{it.name==roleName}.id else roles.single()
                    val restoredUser=target.messagesFor(restoredRole).first{it.mine&&it.text.contains("请记住")}
                    val restoredMemory=ProcessingRepository(target).memories(restoredRole).single{it.text.startsWith("喜欢喝乌龙茶")}
                    val pref=target.writableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf("memory-reference-v1:$restoredRole:${restoredUser.id}")).use{
                        check(it.moveToFirst());JSONObject(it.getString(0))
                    }
                    val written=pref.getJSONArray("writtenIds")
                    assertEquals(listOf(restoredMemory.id),(0 until written.length()).map{written.getString(it)})
                    val targetRepo=ProcessingRepository(target)
                    val next=ChatLedger(target).begin(restoredRole,"🙂",config.id)
                    val refs=targetRepo.references(restoredRole,"🙂",next.userMessageId)
                    val targetMessages=target.messagesFor(restoredRole).map{it.id to it.text}
                    assertTrue("restored written memory must be visible next turn; role=$restoredRole user=${restoredUser.id} mem=${restoredMemory.id} refs=${refs.valid.map{it.memoryId to it.priority}} targetMemories=${targetRepo.memories(restoredRole).map{it.id to it.text}} messages=$targetMessages written=${(0 until written.length()).map{written.getString(it)}}",refs.valid.any{it.memoryId==restoredMemory.id&&it.priority==0.25})
                }
            }
        }finally{
            runCatching{targetVault.list().forEach{targetVault.delete(it.id)}}
            target.close();context.deleteDatabase(targetName)
        }
    }

    @Test fun writtenOrdinaryMemoryIsVisibleNextTurnRetiresWithoutRenewalAndSurvivesBackups()=runBlocking {
        repo.saveMemoryRules(MemoryRules(proactiveRecall=true,immediateWrite=true))
        val turn1Input="请记住我喜欢喝乌龙茶"
        val turn2Input="🙂"
        val turn3Input="🙂🙂"
        val memoryContent="喜欢喝乌龙茶"+"记录".repeat(1200)
        val turn2Prompt=mutableListOf<String>()
        val turn3Prompt=mutableListOf<String>()
        var phase=1
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                val all=request.messages.joinToString("\n"){it.content}
                if(request.messages.any{it.role=="tool"&&it.name=="agent_memory_update"})return TextChatResult.Success("记住啦")
                when(phase){
                    1->if(request.tools.any{toolNameOf(it)=="agent_memory_update"}){
                        return TextChatResult.Success("",listOf(ChatToolCall("w1","agent_memory_update",JSONObject().put("op","add")
                            .put("category","PREFERENCE_BOUNDARY").put("about","USER").put("content",memoryContent).put("quote",turn1Input).toString())))
                    }
                    2->{turn2Prompt+=all;return TextChatResult.Success("好的")}
                    3->{turn3Prompt+=all;return TextChatResult.Success("嗯")}
                }
                return TextChatResult.Success("嗯")
            }
        }
        val r=runner(transport)
        send(r,turn1Input)
        until(20_000){roleId !in r.sending&&ChatLedger(store).all().any{it.friendId==roleId&&it.state==TurnState.COMPLETED}}
        val ledger=ChatLedger(store)
        val turn1=ledger.all().single{it.friendId==roleId}
        val writtenRaw=store.readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf("memory-reference-v1:$roleId:${turn1.userMessageId}")).use{
            check(it.moveToFirst());it.getString(0)
        }
        val writtenIds=parseReferenceHistory(writtenRaw).first
        assertEquals(1,writtenIds.size)
        val memory=repo.memories(roleId).single{it.text.startsWith("喜欢喝乌龙茶")}
        assertEquals(memory.id,writtenIds.single())
        // Turn 2 has no keyword, yet the freshly written ordinary memory is injected and aliased.
        phase=2
        send(r,turn2Input)
        until(20_000){roleId !in r.sending&&ledger.all().size==2}
        val prompt2=turn2Prompt.lastOrNull()?:store.messages().joinToString{it.text}
        assertTrue("Turn 2 request must carry the freshly written memory: ${prompt2.take(500)}",prompt2.contains("喜欢喝乌龙茶"))
        assertFalse("Turn 2 request must not expose the M alias guide",prompt2.contains("[已有记忆编号]"))
        assertFalse("Turn 2 request must not leak raw memory UUID",prompt2.contains(memory.id))
        assertFalse("Turn 2 request must not leak version stamp",prompt2.contains("@1"))
        assertFalse("Turn 2 request must not leak source line",prompt2.contains("来源："))

        backupRoundTrip(false)
        backupRoundTrip(true)

        // Retiring Turn 1's source must end automatic retention immediately; writtenIds cannot renew it.
        repo.tx{db->db.execSQL("INSERT INTO memory_retired(friend_id,source_user_id,source_version,batch_id) VALUES(?,?,?,?)",
            arrayOf<Any>(roleId,turn1.userMessageId,1,"synthetic-retire"))}
        phase=3
        send(r,turn3Input)
        until(20_000){roleId !in r.sending&&ledger.all().size==3}
        val prompt3=turn3Prompt.joinToString("\n")
        assertFalse("Retired written memory must not renew itself",prompt3.contains("喜欢喝乌龙茶"))
    }
}
