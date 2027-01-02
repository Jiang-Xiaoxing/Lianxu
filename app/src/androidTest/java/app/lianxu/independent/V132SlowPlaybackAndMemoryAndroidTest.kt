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
            assertFalse("role mutex must be released",CompanionRuntime.mutex(roleId).isLocked)
            assertFalse("replyGate must be released",ReplyGate.replying(roleId))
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

    @Test fun liveSendPrepUnderWriteLockKeepsMainThreadResponsiveAndCompletes()=runBlocking {
        store.savePreference(ReplyDelay.KEY,"0")
        val main=Looper.getMainLooper().thread
        val mainThreadChecks=AtomicInteger();val totalChecks=AtomicInteger()
        ChatPlaybackProbe.onCheck={thread->totalChecks.incrementAndGet();if(thread===main)mainThreadChecks.incrementAndGet()}
        val locked=java.util.concurrent.CountDownLatch(1)
        val released=AtomicBoolean(false)
        val t0=SystemClock.uptimeMillis()
        val lockedAt=java.util.concurrent.atomic.AtomicLong(-1L)
        val releasedAt=java.util.concurrent.atomic.AtomicLong(-1L)
        val sendAt=java.util.concurrent.atomic.AtomicLong(-1L)
        val sendDoneAt=java.util.concurrent.atomic.AtomicLong(-1L)
        val completedAt=java.util.concurrent.atomic.AtomicLong(-1L)
        val ticksDuringLock=AtomicInteger(0)
        val latencies=Collections.synchronizedList(mutableListOf<Long>())
        val tickTimes=Collections.synchronizedList(mutableListOf<Long>())
        val ticking=AtomicBoolean(true)
        val handler=Handler(Looper.getMainLooper())
        fun scheduleHeartbeat(){
            if(!ticking.get())return
            val scheduled=SystemClock.uptimeMillis()
            handler.postDelayed({
                val now=SystemClock.uptimeMillis()
                latencies+=(now-scheduled-20L).coerceAtLeast(0L)
                tickTimes+=(now-t0)
                if(locked.count==0L && !released.get())ticksDuringLock.incrementAndGet()
                if(ticking.get())scheduleHeartbeat()
            },20)
        }
        val mainStack=java.util.concurrent.atomic.AtomicReference("")
        val lockJob=launch(Dispatchers.IO){
            val db=store.writableDatabase
            db.beginTransaction()
            try{
                lockedAt.set(SystemClock.uptimeMillis()-t0)
                locked.countDown()
                Thread.sleep(300)
                mainStack.set(main.stackTrace.take(14).joinToString(" <- "){"${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"})
                Thread.sleep(600)
                db.setTransactionSuccessful()
            }finally{
                db.endTransaction()
                releasedAt.set(SystemClock.uptimeMillis()-t0)
                released.set(true)
            }
        }
        withContext(Dispatchers.Main){scheduleHeartbeat()}
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                return TextChatResult.Success("锁释放后回复")
            }
        }
        try{
            assertTrue(locked.await(5,java.util.concurrent.TimeUnit.SECONDS))
            val r=runner(client,displays=true,reading={false})
            sendAt.set(SystemClock.uptimeMillis()-t0)
            send(r,"写锁期间发送")
            sendDoneAt.set(SystemClock.uptimeMillis()-t0)
            val ledger=ChatLedger(store)
            until(20_000){released.get() && ledger.all().any{it.friendId==roleId && it.state==TurnState.COMPLETED}}
            completedAt.set(SystemClock.uptimeMillis()-t0)
            lockJob.join()
            until(5_000){withContext(Dispatchers.Main){roleId !in r.sending}}
            val done=ledger.all().single{it.friendId==roleId}
            assertEquals("锁释放后回复",store.message(requireNotNull(done.assistantMessageId))?.text)
            val maxLag=latencies.maxOrNull()?:0L
            val diag="ticks=${ticksDuringLock.get()} samples=${latencies.size} maxLag=$maxLag lockedAt=${lockedAt.get()} releasedAt=${releasedAt.get()} sendAt=${sendAt.get()} sendDoneAt=${sendDoneAt.get()} completedAt=${completedAt.get()} mutex=${CompanionRuntime.mutex(roleId).isLocked} replyGate=${ReplyGate.replying(roleId)} mainStack=[${mainStack.get()}]"
            assertTrue("main heartbeat must keep ticking while write lock is held ($diag)",ticksDuringLock.get()>=5)
            assertTrue("main thread stalled ${maxLag}ms during write lock ($diag)",maxLag<650L)
            assertTrue("source validation must run during live send ($diag)",totalChecks.get()>0)
            assertEquals("modelCurrent must never run on the UI thread ($diag)",0,mainThreadChecks.get())
            assertFalse("role mutex must be released ($diag)",CompanionRuntime.mutex(roleId).isLocked)
            assertFalse("replyGate must be released ($diag)",ReplyGate.replying(roleId))
        }finally{
            ticking.set(false)
            ChatPlaybackProbe.onCheck=null
            lockJob.cancel()
            ChatReplyNotifications.cancelForRole(context,roleId)
        }
    }

    @Test fun unreadWatermarkReadFirstBackfillsOnlyMissingRolesWithoutBlockingOnPresentKeys()=runBlocking {
        store.setPreference(ChatUnread.KEY_PREFIX+roleId,"42")
        val existingFriend=Friend(roleId,roleName,"合成角色")
        val locked=java.util.concurrent.CountDownLatch(1)
        val released=java.util.concurrent.CountDownLatch(1)
        val lockJob=launch(Dispatchers.IO){
            val db=store.writableDatabase
            db.beginTransaction()
            try{
                locked.countDown()
                Thread.sleep(700)
                db.setTransactionSuccessful()
            }finally{
                db.endTransaction()
                released.countDown()
            }
        }
        try{
            assertTrue(locked.await(5,java.util.concurrent.TimeUnit.SECONDS))
            val startMs=SystemClock.uptimeMillis()
            val present=loadUnreadWatermarks(repo,listOf(existingFriend),emptyMap(),emptySet())
            val elapsedMs=SystemClock.uptimeMillis()-startMs
            assertEquals(mapOf(roleId to 42L),present)
            if(store.writableDatabase.isWriteAheadLoggingEnabled){
                assertTrue("present watermarks must use read-only query without waiting for write lock (${elapsedMs}ms)",elapsedMs<450L)
            }
            lockJob.join()
            assertTrue(released.await(5,java.util.concurrent.TimeUnit.SECONDS))

            val newFriend=Friend("wm-new","新角色","合成角色")
            store.add(listOf(newFriend),false)
            val newMsgId=store.writableDatabase.insertOrThrow("messages",null,ContentValues().apply{
                put("friend_id","wm-new");put("body","新角色首条消息");put("mine",0);put("created",100L)
            })
            val settled=mapOf("wm-new" to listOf(Message(newMsgId,"wm-new","新角色首条消息",false,100L)))
            val after=loadUnreadWatermarks(repo,listOf(existingFriend,newFriend),settled,emptySet())
            assertEquals(42L,after[roleId])
            assertEquals(newMsgId,after["wm-new"])
            assertEquals("42",store.preference(ChatUnread.KEY_PREFIX+roleId,""))
            assertEquals(newMsgId.toString(),store.preference(ChatUnread.KEY_PREFIX+"wm-new",""))
        }finally{
            lockJob.cancel()
        }
    }

    @Test fun composerDraftPauseKeepsDelayedSendPausedUntilCleared()=runBlocking {
        store.setPreference(ReplyDelay.KEY,"1")
        val modelCalls=AtomicInteger(0)
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                syntheticCompanionStage(request)?.let{return it}
                modelCalls.incrementAndGet()
                return TextChatResult.Success("草稿清空后才发出")
            }
        }
        val r=runner(client,displays=true,reading={false})
        try{
            withContext(Dispatchers.Main){r.composerChanged(roleId,true)}
            send(r,"草稿暂停延迟发送")
            val ledger=ChatLedger(store)
            until(5_000){ledger.all().any{it.friendId==roleId && it.state==TurnState.PENDING}}
            delay(1800)
            assertEquals("delayed turn must stay paused while draft/tray is active",0,modelCalls.get())
            assertEquals(TurnState.PENDING,ledger.all().single{it.friendId==roleId}.state)
            withContext(Dispatchers.Main){r.composerChanged(roleId,false)}
            until(15_000){ledger.all().single{it.friendId==roleId}.state==TurnState.COMPLETED}
            assertEquals(1,modelCalls.get())
            val done=ledger.all().single{it.friendId==roleId}
            assertEquals("草稿清空后才发出",store.message(requireNotNull(done.assistantMessageId))?.text)
        }finally{
            ChatReplyNotifications.cancelForRole(context,roleId)
        }
    }

    @Test fun blankInputLimitsFreshWrittenToTwoAndDropsOldRecalledWhileTextKeepsAll()=runBlocking {
        repo.saveMemoryRules(MemoryRules(relatedCount=15,adaptiveContext=false,proactiveRecall=true,immediateWrite=true))
        val ledger=ChatLedger(store)
        val turn=ledger.begin(roleId,"合成来源","unused");assertTrue(ledger.finish(turn.id,turn.attempt,"合成回复"))
        repo.tx{db->
            for(i in 1..4)repo.saveMemory(db,StoredMemory("w-$i",roleId,MemoryCategory.STATE_FACT,"新记事实 $i",manual=true,about=MemoryAbout.BOTH))
            for(i in 1..4)repo.saveMemory(db,StoredMemory("r-$i",roleId,MemoryCategory.STATE_FACT,"旧召回事实 $i",manual=true,about=MemoryAbout.BOTH))
        }
        seedRecallOnlyMemories(repo,roleId)
        MemoryReferenceHistory.snapshot(store.writableDatabase,roleId,turn.userMessageId,listOf("r-1","r-2","r-3","r-4"))
        MemoryReferenceHistory.appendWritten(store.writableDatabase,roleId,turn.userMessageId,listOf("w-1","w-2","w-3","w-4"))

        val blankRefs=repo.references(roleId,"",999L)
        val blankRelated=blankRefs.valid.filter{it.related}
        assertEquals(listOf("w-1","w-2"),blankRelated.map{it.memoryId})
        assertTrue(blankRelated.all{it.recentWritten})
        assertTrue("blank input must drop old recalledIds",blankRelated.none{it.memoryId.startsWith("r-")})

        val textRefs=repo.references(roleId,"闲聊一下",999L)
        val textRelated=textRefs.valid.filter{it.related}.map{it.memoryId}.toSet()
        assertTrue("non-blank input must keep all writtenIds",listOf("w-1","w-2","w-3","w-4").all{it in textRelated})
        assertTrue("non-blank input must keep recalledIds",listOf("r-1","r-2","r-3","r-4").all{it in textRelated})
    }
}
