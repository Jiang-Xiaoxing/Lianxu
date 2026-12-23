package app.lianxu.independent

import android.content.ContentValues
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Isolated synthetic database tests for whole-turn in-place regeneration. */
class ChatRegenerationAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var name:String
    private lateinit var store:Store
    private lateinit var vault:ModelVault
    private lateinit var repo:ProcessingRepository
    private lateinit var scope:CoroutineScope

    @Before fun setup()=runBlocking {
        name="regen-${System.nanoTime()}";store=Store(context,"$name.db");vault=ModelVault(context,name,store);repo=ProcessingRepository(store)
        store.add(listOf(Friend("r","合成角色","合成设定")),false)
        val config=ModelConfig("fixture","合成聊天","custom","https://example.invalid/v1","fixture-model",64000,2048)
        vault.save(config,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    }
    @After fun close(){scope.cancel();vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db")}

    private data class Data(
        val created:ChatTurn,val completed:ChatTurn,val assistantId:Long,val body:String,val layout:String,
        val deliveredFollowupId:Long,val pendingFollowupId:String,val pendingFollowupState:String,
        val researchMessageId:Long,val evidence:MemoryEvidence,
    )

    private fun createFollowup(db:android.database.sqlite.SQLiteDatabase,turn:ChatTurn,now:Long){
        // ContactSchedule.followup needs the role's proactive policy enabled while creating its own opportunity.
        db.execSQL("INSERT OR IGNORE INTO companion_state(role,owner) VALUES(?,'')",arrayOf("r"))
        db.execSQL("UPDATE companion_state SET policy='enabled' WHERE role=?",arrayOf("r"))
        ContactSchedule.followup(db,turn,25,now)
        db.execSQL("UPDATE companion_state SET policy='disabled' WHERE role=?",arrayOf("r"))
    }

    private suspend fun seedRegenerableTurn(input:String="今天发生了什么",pendingFollowupState:String="queued"):Data {
        val ledger=ChatLedger(store)
        val parts=listOf(ReplyPart("第一段回复",false),ReplyPart("第二段回复",false))
        val body=OrderedChatReply.body(parts)
        val layout=OrderedChatReply.encode(parts)
        val turn=ledger.begin("r",input,"fixture")
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,body,onCompleted={db->OrderedChatReply.save(db,turn.id,layout)},
            displayReasoning="旧思考"))
        val completed=ledger.all().single{it.id==turn.id}
        val assistantId=requireNotNull(completed.assistantMessageId)
        val assistant=store.messages().single{it.id==assistantId}
        val zone=repo.read{db->db.rawQuery("SELECT source_zone FROM chat_turns WHERE id=?",arrayOf(turn.id)).use{it.moveToFirst();it.getString(0)}}
        val evidence=MemoryEvidence(SourceRef("r",turn.userMessageId,1),"assistant",body,body,assistant.created,zone)
        val now=System.currentTimeMillis()
        val linked=repo.tx{db->
            createFollowup(db,completed,now)
            val deliveredOpp=db.rawQuery("SELECT id,source_id,revision FROM companion_opportunities WHERE role='r' AND kind='followup' ORDER BY rowid DESC LIMIT 1",null).use{
                assertTrue(it.moveToFirst())
                Triple(it.getString(0),it.getLong(1),it.getLong(2))
            }
            assertEquals(turn.userMessageId,deliveredOpp.second)
            assertEquals(1L,deliveredOpp.third)
            val followupMessage=db.insertOrThrow("messages",null,ContentValues().apply{
                put("friend_id","r");put("body","合成补充联系");put("mine",0);put("created",assistant.created+10)
            })
            db.insertOrThrow("companion_receipts",null,ContentValues().apply{
                put("message_id",followupMessage);put("role","r");put("opportunity_id",deliveredOpp.first);put("delivery","ready")
            })
            db.execSQL("UPDATE companion_opportunities SET state='done' WHERE id=?",arrayOf(deliveredOpp.first))
            createFollowup(db,completed,now+1000)
            val pendingOpp=db.rawQuery("SELECT id,source_id,revision,state FROM companion_opportunities WHERE role='r' AND kind='followup' AND state IN ('queued','running') ORDER BY rowid DESC LIMIT 1",null).use{
                assertTrue(it.moveToFirst())
                QuadText(it.getString(0),it.getLong(1),it.getLong(2),it.getString(3))
            }
            assertEquals(turn.userMessageId,pendingOpp.second)
            assertEquals(1L,pendingOpp.third)
            db.execSQL("UPDATE companion_opportunities SET state=?,owner=? WHERE id=?",arrayOf<Any>(pendingFollowupState,if(pendingFollowupState=="running")"worker" else "",pendingOpp.first))
            val researchMessage=db.insertOrThrow("messages",null,ContentValues().apply{
                put("friend_id","r");put("body","合成查资料交付");put("mine",0);put("created",assistant.created+20)
            })
            db.execSQL("""INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,stamp,state,steps,followed,evidence,answer,message_id,updated,owner,notified)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",arrayOf<Any>("task-linked","r",turn.id,turn.userMessageId,1,1,"search","q","stamp","done",1,0,"[]","合成查资料交付",researchMessage,System.currentTimeMillis(),"",1))
            repo.saveMemory(db,StoredMemory("mem-linked","r",MemoryCategory.STATE_FACT,"由旧回复得到的记忆",
                evidence=listOf(evidence),about=MemoryAbout.BOTH))
            repo.candidate(db,"r","mem-linked",StoredMemory("cand-mem","r",MemoryCategory.STATE_FACT,"候选记忆",
                evidence=listOf(evidence),about=MemoryAbout.BOTH),"合成候选","cand1")
            db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)",arrayOf(ChatToolJournal.key(turn.id),"[]"))
            db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)",arrayOf(ReplyAccountingQueue.readsKey(turn.id),"[]"))
            db.execSQL("INSERT INTO chat_memory_pills(batch_id,friend_id,after_message_id,saved_count,created) VALUES(?,?,?,?,?)",
                arrayOf<Any>("batch-old","r",assistantId,1,System.currentTimeMillis()))
            listOf(followupMessage,researchMessage,pendingOpp.first)
        }
        return Data(turn,completed,assistantId,body,layout,linked[0] as Long,linked[2] as String,pendingFollowupState,linked[1] as Long,evidence)
    }
    private data class QuadText(val first:String,val second:Long,val third:Long,val fourth:String)

    private fun runner(client:TextChatClient, useScope:CoroutineScope=scope):ConversationRunner =
        ConversationRunner(useScope,store,vault,client,repo,MemoryEngine(useScope,repo,ModelAccess(vault),client,{}),{},{})

    private suspend fun awaitIdle(runner:ConversationRunner,role:String="r"){
        withTimeout(20000){while(runner.isBusy(role))delay(20)}
    }

    @Test fun numericUserMessageRegeneratesAndSoftDeletedAssistantIsRejected()=runBlocking {
        val numeric=seedRegenerableTurn(input="123")
        val preview=SourceChanges(repo).previewRegeneration(Message(numeric.assistantId,"r",numeric.body,false,0))
        assertEquals(numeric.completed.id,preview.turn.id)
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("数字消息重生成成功")}
        val r=runner(client)
        assertTrue(r.regenerate(preview,false))
        awaitIdle(r)
        val after=ChatLedger(store).all().single{it.id==numeric.completed.id}
        assertEquals(TurnState.COMPLETED,after.state)
        assertTrue(store.messages().single{it.id==after.assistantMessageId}.text.contains("数字消息重生成成功"))

        repo.tx{db->db.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,2,1)",arrayOf(after.assistantMessageId.toString()))}
        val rejected=runCatching{SourceChanges(repo).previewRegeneration(Message(requireNotNull(after.assistantMessageId),"r",numeric.body,false,0))}.exceptionOrNull()
        assertTrue("[已软删助手行必须拒绝重生成] $rejected",rejected is ProcessingRejected&&rejected.code=="SOURCE_CHANGED")
    }

    @Test fun previewConfirmRegeneratesAtomicallyCleansStateAndSurvivesArchiveExport()=runBlocking {
        val data=seedRegenerableTurn()
        val assistantMessage=Message(data.assistantId,"r",data.body,false,0)
        val preview=SourceChanges(repo).previewRegeneration(assistantMessage)
        assertEquals(data.completed.id,preview.turn.id)
        assertEquals(data.assistantId,preview.assistantMessageId)
        assertEquals(data.created.userMessageId,preview.batchStart)
        assertTrue(preview.memories.any{it.id=="mem-linked"})
        assertTrue(preview.candidates.any{it.id=="cand1"})
        assertTrue(data.deliveredFollowupId in preview.followupMessageIds)
        assertTrue(data.researchMessageId in preview.researchMessageIds)
        assertEquals(data.created.userMessageId.toString(),store.preference(ReplyDelay.BATCH_PREFIX+data.completed.id,""))

        var committedState:ChatTurn?=null
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("重新生成后的回复")}
        val r=runner(client)
        assertTrue(r.regenerate(preview,true){ _ ->
            committedState=ChatLedger(store).all().single{it.id==data.completed.id}
            val pending=committedState!!
            assertEquals(TurnState.PENDING,pending.state)
            assertEquals(data.completed.attempt+1,pending.attempt)
            assertNull(pending.assistantMessageId)
            repo.read{db->
                fun deleted(id:Long)=db.rawQuery("SELECT deleted FROM message_state WHERE message_id=?",arrayOf(id.toString())).use{it.moveToFirst()&&it.getInt(0)==1}
                assertTrue(deleted(data.assistantId));assertTrue(deleted(data.deliveredFollowupId));assertTrue(deleted(data.researchMessageId))
                assertFalse(deleted(data.created.userMessageId))
                db.rawQuery("SELECT state,attempt,source_revision FROM chat_turns WHERE id=?",arrayOf(data.completed.id)).use{
                    it.moveToFirst();assertEquals("PENDING",it.getString(0));assertEquals(2,it.getInt(1));assertEquals(2L,it.getLong(2))
                }
                assertNull(db.rawQuery("SELECT 1 FROM preferences WHERE key=?",arrayOf(OrderedChatReply.PREFIX+data.completed.id)).use{if(it.moveToFirst())1 else null})
                assertNull(db.rawQuery("SELECT 1 FROM preferences WHERE key=?",arrayOf(ChatToolJournal.key(data.completed.id))).use{if(it.moveToFirst())1 else null})
                assertEquals(0,db.rawQuery("SELECT COUNT(*) FROM chat_memory_pills WHERE friend_id=?",arrayOf("r")).use{it.moveToFirst();it.getInt(0)})
                assertEquals(0,db.rawQuery("SELECT COUNT(*) FROM message_reasoning WHERE message_id=?",arrayOf(data.assistantId.toString())).use{it.moveToFirst();it.getInt(0)})
                assertEquals("cancelled" to "",db.rawQuery("SELECT state,owner FROM companion_opportunities WHERE id=?",arrayOf(data.pendingFollowupId)).use{it.moveToFirst();it.getString(0) to it.getString(1)})
                assertEquals(0,db.rawQuery("SELECT COUNT(*) FROM companion_receipts WHERE message_id=?",arrayOf(data.deliveredFollowupId.toString())).use{it.moveToFirst();it.getInt(0)})
            }
            assertTrue(ReplyAccountingQueue.reads(store.readableDatabase,data.completed.id).isEmpty())
            val memory=repo.memories("r").single{it.id=="mem-linked"}
            assertFalse(memory.valid);assertEquals(MemoryLife.RETRACTED,memory.life)
            assertFalse(repo.candidates("r").single{it.id=="cand1"}.valid)
            assertTrue(store.readableDatabase.rawQuery("SELECT epoch FROM companion_state WHERE role=?",arrayOf("r")).use{it.moveToFirst();it.getLong(0)}>0)
            assertEquals(data.created.userMessageId.toString(),store.preference(ReplyDelay.BATCH_PREFIX+data.completed.id,""))
        })
        awaitIdle(r)
        val after=ChatLedger(store).all().single{it.id==data.completed.id}
        assertEquals(TurnState.COMPLETED,after.state)
        assertEquals(2,after.attempt)
        assertNotNull(after.assistantMessageId)
        assertNotEquals(data.assistantId,after.assistantMessageId)
        assertTrue(store.messages().single{it.id==after.assistantMessageId}.text.contains("重新生成后的回复"))
        assertEquals(data.created.userMessageId.toString(),store.preference(ReplyDelay.BATCH_PREFIX+data.completed.id,""))
        // Soft-deleted old assistant evidence remains valid for role archive and full backup roundtrips.
        val exported=RoleArchiveRepository(store).export("r",true)
        assertNotNull(exported)
    }

    @Test fun realFollowupQueuedIsCancelledAndDeliveredReceiptSoftDeleted()=runBlocking {
        verifyFollowupCleanup("queued")
    }

    @Test fun realFollowupRunningIsCancelledAndDeliveredReceiptSoftDeleted()=runBlocking {
        verifyFollowupCleanup("running")
    }

    private suspend fun verifyFollowupCleanup(pendingState:String){
        val data=seedRegenerableTurn(pendingFollowupState=pendingState)
        val preview=SourceChanges(repo).previewRegeneration(Message(data.assistantId,"r",data.body,false,0))
        assertTrue(data.deliveredFollowupId in preview.followupMessageIds)
        assertFalse(preview.followupMessageIds.contains(data.created.userMessageId))
        val result=SourceChanges(repo).confirmRegeneration(preview,false,"fixture")
        assertEquals(TurnState.PENDING,result.turn.state)
        repo.read{db->
            assertTrue(db.rawQuery("SELECT deleted FROM message_state WHERE message_id=?",arrayOf(data.deliveredFollowupId.toString())).use{it.moveToFirst()&&it.getInt(0)==1})
            assertEquals("cancelled" to "",db.rawQuery("SELECT state,owner FROM companion_opportunities WHERE id=?",arrayOf(data.pendingFollowupId)).use{it.moveToFirst();it.getString(0) to it.getString(1)})
            assertEquals(0,db.rawQuery("SELECT COUNT(*) FROM companion_receipts WHERE opportunity_id IN (SELECT id FROM companion_opportunities WHERE role='r' AND kind='followup')",null).use{it.moveToFirst();it.getInt(0)})
        }
    }

    @Test fun failedRegenerationLeavesRetryableTurnAndKeepsBackupValidatorValid()=runBlocking {
        val data=seedRegenerableTurn()
        val preview=SourceChanges(repo).previewRegeneration(Message(data.assistantId,"r",data.body,false,0))
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Failure(ChatFailure.NETWORK)}
        val r=runner(client)
        assertTrue(r.regenerate(preview,false))
        awaitIdle(r)
        val after=ChatLedger(store).all().single{it.id==data.completed.id}
        assertEquals(TurnState.FAILED,after.state)
        assertNull(after.assistantMessageId)
        assertEquals(2,after.attempt)
        assertFalse(repo.memories("r").single{it.id=="mem-linked"}.valid)
        val exported=RoleArchiveRepository(store).export("r",true)
        assertNotNull(exported)
        val pkg=RoleArchive.read(java.io.ByteArrayOutputStream().also{RoleArchive.write(exported,it)}.toByteArray().inputStream())
        val target=RoleArchiveRepository(store)
        val plan=target.preview(pkg,"r")
        target.commit(plan,true)
        assertEquals(2,store.readableDatabase.rawQuery("SELECT attempt FROM chat_turns WHERE friend_id=?",arrayOf("r")).use{it.moveToFirst();it.getInt(0)})
    }

    @Test fun switchingChatModelBeforeRegenerationUsesNewConfig()=runBlocking {
        val data=seedRegenerableTurn()
        val next=ModelConfig("fixture-b","合成聊天B","custom","https://example.invalid/v1","fixture-model-b",64000,2048)
        vault.save(next,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,next.id)
        var seenConfig:ModelConfig?=null
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{seenConfig=config;return TextChatResult.Success("B模型重生成")}}
        val r=runner(client)
        val preview=SourceChanges(repo).previewRegeneration(Message(data.assistantId,"r",data.body,false,0))
        assertTrue(r.regenerate(preview,false))
        awaitIdle(r)
        assertEquals("fixture-b",seenConfig?.id)
        val after=ChatLedger(store).all().single{it.id==data.completed.id}
        assertEquals(TurnState.COMPLETED,after.state)
        assertEquals("fixture-b",after.configId)
        assertTrue(store.messages().single{it.id==after.assistantMessageId}.text.contains("B模型重生成"))
    }

    @Test fun regenerationCommitSurvivesPageCancelAndStillStartsGeneration()=runBlocking {
        val data=seedRegenerableTurn()
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("离页后仍完成")}
        val r=runner(client)
        val preview=SourceChanges(repo).previewRegeneration(Message(data.assistantId,"r",data.body,false,0))
        val pageScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val committed=CompletableDeferred<RegenerationResult>()
        val release=CompletableDeferred<Unit>()
        try{
            val pageJob=pageScope.async(Dispatchers.Main.immediate){
                r.regenerate(preview,false){ result ->
                    committed.complete(result)
                    release.await()
                }
            }
            withTimeout(10000){committed.await()}
            val pending=ChatLedger(store).all().single{it.id==data.completed.id}
            assertEquals(TurnState.PENDING,pending.state)
            assertEquals(2,pending.attempt)
            pageJob.cancelAndJoin()
            release.complete(Unit)
            awaitIdle(r)
            val after=ChatLedger(store).all().single{it.id==data.completed.id}
            assertEquals(TurnState.COMPLETED,after.state)
            assertTrue(store.messages().single{it.id==after.assistantMessageId}.text.contains("离页后仍完成"))
        }finally{
            release.complete(Unit)
            pageScope.cancel()
        }
    }

    @Test fun cancellingRunnerAfterCommitSettlesPendingTurnWithoutOrphan()=runBlocking {
        val data=seedRegenerableTurn()
        val runnerScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val callerScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        try{
            val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("不应遗留")}
            val r=runner(client,runnerScope)
            val preview=SourceChanges(repo).previewRegeneration(Message(data.assistantId,"r",data.body,false,0))
            val committed=CompletableDeferred<Unit>()
            val release=CompletableDeferred<Unit>()
            callerScope.async(Dispatchers.Main.immediate){
                r.regenerate(preview,false){
                    committed.complete(Unit)
                    release.await()
                }
            }
            withTimeout(10000){committed.await()}
            assertEquals(TurnState.PENDING,ChatLedger(store).all().single{it.id==data.completed.id}.state)
            runnerScope.cancel()
            withTimeout(10000){
                while(ChatLedger(store).all().single{it.id==data.completed.id}.state==TurnState.PENDING)delay(20)
            }
            val after=ChatLedger(store).all().single{it.id==data.completed.id}
            assertTrue("state=${after.state}",after.state in setOf(TurnState.CANCELLED,TurnState.FAILED))
            assertEquals(2,after.attempt)
        }finally{
            runnerScope.cancel();callerScope.cancel()
        }
    }

    @Test fun regenerationRejectsLegacyBoundaryAndRetiredOrCursorCoveredTurn()=runBlocking {
        val data=seedRegenerableTurn()
        val message=Message(data.assistantId,"r",data.body,false,0)
        store.writableDatabase.delete("preferences","key=?",arrayOf(ReplyDelay.BATCH_PREFIX+data.completed.id))
        val missing=runCatching{SourceChanges(repo).previewRegeneration(message)}.exceptionOrNull()
        assertTrue(missing is ProcessingRejected&&missing.code=="LEGACY_BATCH_UNKNOWN")
        store.savePreference(ReplyDelay.BATCH_PREFIX+data.completed.id,data.created.userMessageId.toString())
        repo.tx{db->db.execSQL("INSERT INTO memory_retired(friend_id,source_user_id,source_version,batch_id) VALUES(?,?,?,?)",
            arrayOf<Any>("r",data.created.userMessageId,1,"cursor-retired"))}
        val retired=runCatching{SourceChanges(repo).previewRegeneration(message)}.exceptionOrNull()
        assertTrue(retired is ProcessingRejected&&retired.code=="SOURCE_RETIRED")
    }
}
