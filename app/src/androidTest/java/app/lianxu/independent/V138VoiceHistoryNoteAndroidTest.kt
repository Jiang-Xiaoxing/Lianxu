package app.lianxu.independent

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import java.io.ByteArrayOutputStream
import java.net.URL
import org.json.JSONObject
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

/** v138: assistant voice history notes end-to-end through real runner/ledger/wire requests. */
class V138VoiceHistoryNoteAndroidTest {
    private val inst get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=inst.targetContext

    private class VoiceHarness(
        val role:String, val store:Store, val vault:ModelVault, val config:ModelConfig,
        val scope:CoroutineScope, val runner:ConversationRunner, val account:BreezeVoiceAccount,
        val speechRequests:MutableList<String>
    )

    private suspend fun withVoiceHarness(failSpeech:Boolean,client:TextChatClient,block:suspend (VoiceHarness)->Unit){
        val role="v138-voice-${System.nanoTime()}"
        val synthetic=SyntheticBreezeAccount(app,listOf("v138-account"),listOf(role))
        val store=Store(app,role)
        val vault=ModelVault(app,role,store)
        val account=BreezeVoiceAccount(app)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val oldConnections=AppServices.voiceConnections
        val audio=inst.context.assets.open("voice/modulated-tone.mp3").use{it.readBytes()}
        val speechRequests=mutableListOf<String>()
        val config=ModelConfig("local","本地","custom","https://example.invalid","local",128000,2048)
        try{
            AppServices.voiceConnections=HttpsConnectionFactory{url:URL->
                val data=ByteArrayOutputStream()
                val speech=url.path.contains("text-to-speech")
                object:HttpsURLConnection(url){
                    override fun connect(){}
                    override fun disconnect(){}
                    override fun usingProxy()=false
                    override fun getCipherSuite()="fixture"
                    override fun getLocalCertificates():Array<Certificate>?=null
                    override fun getServerCertificates():Array<Certificate> = emptyArray()
                    override fun getOutputStream()=data
                    override fun getResponseCode():Int{
                        if(!speech)return 200
                        speechRequests+=JSONObject(data.toString("UTF-8")).getString("text")
                        return if(failSpeech)503 else 200
                    }
                    override fun getContentType()=if(speech)"audio/mpeg" else "application/json"
                    override fun getInputStream()=when(url.path){
                        "/v1/models"->"""[{"model_id":"breeze-tts-2"}]""".byteInputStream()
                        "/v1/voices"->"""{"voices":[{"voice_id":"v","name":"样例"}],"has_more":false}""".byteInputStream()
                        else->audio.inputStream()
                    }
                }
            }
            store.add(listOf(Friend(role,"合成角色","仅供设备测试")),false)
            val companion=CompanionRepository(store)
            companion.setPolicy(role,true,"test")
            store.savePreference(QuietHours.KEY,QuietHours(enabled=false).encode())
            vault.save(config,"fixture");vault.setPurpose(ModelPurpose.CHAT,config.id)
            val voice=account.refresh("v138-account").single()
            account.enable(role,true);account.bind(role,voice,account.accountId())
            val repo=ProcessingRepository(store)
            val runner=ConversationRunner(scope,store,vault,client,repo,
                MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
            block(VoiceHarness(role,store,vault,config,scope,runner,account,speechRequests))
        }finally{
            scope.coroutineContext.job.cancelAndJoin()
            account.enable(role,false)
            AppServices.voiceConnections=oldConnections
            ChatVoiceDelivery.pending.value=emptySet()
            ChatVoiceDelivery.pendingByRole.value=emptyMap()
            ChatVoiceDelivery.revision.value++
            runCatching{
                val turns=ChatLedger(store).all().filter{it.friendId==role}
                for(turn in turns){
                    val msg=turn.assistantMessageId?.let{store.message(it)}?:continue
                    val parts=OrderedChatReply.decode(msg.text,turn.replyLayout)?:continue
                    parts.forEachIndexed{index,part->if(part.voice)ChatVoiceDelivery.file(app,OrderedChatReply.audioKey(turn,msg.text,index,part)).delete()}
                }
            }
            vault.delete(config.id);store.close();app.deleteDatabase(role);synthetic.close()
        }
    }

    private suspend fun sendAndWait(h:VoiceHarness,text:String){
        withContext(Dispatchers.Main){assertTrue(h.runner.send(h.role,text,{}))}
        withTimeout(20000){while(withContext(Dispatchers.Main){h.runner.sending.isNotEmpty()})delay(20)}
        withTimeout(15000){ChatVoiceDelivery.pending.first{it.isEmpty()}}
    }

    private fun assertHistoryNote(request:TextChatRequest,assistantBody:String,expected:String){
        val rows=request.messages
        val at=rows.indexOfFirst{it.role=="assistant"&&it.content==assistantBody}
        assertTrue("assistant body not found: $assistantBody; rows=${rows.map{it.role+":"+it.content}}",at>=0)
        val note=rows.getOrNull(at+1)
        assertNotNull("missing history note after assistant",note)
        assertEquals("system",note!!.role)
        assertEquals(expected,note.content)
        assertTrue(note.historyNote)
        assertTrue(note.sourceMessageId.isEmpty())
        assertFalse(OrderedChatReply.TOOL_NAME in note.content)
    }

    @Test fun realVoiceRepliesShowNeutralHistoryNotesAndSurviveVoiceOff()=runBlocking{
        val requests=mutableListOf<TextChatRequest>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests+=request
                return when(requests.size){
                    1->{
                        assertTrue(request.tools.any{toolNameOf(it)==OrderedChatReply.TOOL_NAME})
                        TextChatResult.Success("",listOf(ChatToolCall("voice-1",OrderedChatReply.TOOL_NAME,
                            """{"segments":[{"type":"voice","text":"第一段语音"}]}""")))
                    }
                    2->{
                        assertHistoryNote(request,"第一段语音","[历史记录] 上条回复为语音")
                        TextChatResult.Success("",listOf(ChatToolCall("voice-2",OrderedChatReply.TOOL_NAME,
                            """{"segments":[{"type":"text","text":"开头文字"},{"type":"voice","text":"语音甲"},{"type":"voice","text":"语音乙"}]}""")))
                    }
                    3->{
                        assertFalse(request.tools.any{toolNameOf(it)==OrderedChatReply.TOOL_NAME})
                        assertHistoryNote(request,"第一段语音","[历史记录] 上条回复为语音")
                        assertHistoryNote(request,"开头文字\n\n语音甲\n\n语音乙","[历史记录] 上条回复含 2 段语音")
                        assertTrue(request.messages.filter{it.historyNote}.none{OrderedChatReply.TOOL_NAME in it.content})
                        TextChatResult.Success("关了语音也能聊")
                    }
                    else->error("unexpected call ${requests.size}")
                }
            }
        }
        withVoiceHarness(false,client){h->
            sendAndWait(h,"第一问")
            val first=ChatLedger(h.store).all().single{it.friendId==h.role}
            assertEquals(TurnState.COMPLETED,first.state)
            val firstRow=requireNotNull(h.store.message(requireNotNull(first.assistantMessageId)))
            assertEquals(listOf(ReplyPart("第一段语音",true)),OrderedChatReply.decode(firstRow.text,first.replyLayout))

            sendAndWait(h,"第二问")
            h.account.enable(h.role,false)
            sendAndWait(h,"第三问")

            assertEquals(3,requests.size)
            val turns=ChatLedger(h.store).all().filter{it.friendId==h.role}
            assertEquals(3,turns.size)
            val rows=turns.map{requireNotNull(h.store.message(requireNotNull(it.assistantMessageId)))}
            val mixedParts=listOf(ReplyPart("开头文字",false),ReplyPart("语音甲",true),ReplyPart("语音乙",true))
            assertEquals(OrderedChatReply.body(mixedParts),rows[1].text)
            assertEquals(mixedParts,OrderedChatReply.decode(rows[1].text,turns[1].replyLayout))
            assertEquals("关了语音也能聊",rows[2].text)
            assertTrue(h.speechRequests.isNotEmpty())
        }
    }

    @Test fun synthesisFailureKeepsPersistedVoiceLayoutForNextHistoryNoteWithoutAudio()=runBlocking{
        val requests=mutableListOf<TextChatRequest>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests+=request
                return when(requests.size){
                    1->{
                        assertTrue(request.tools.any{toolNameOf(it)==OrderedChatReply.TOOL_NAME})
                        TextChatResult.Success("",listOf(ChatToolCall("voice-fail",OrderedChatReply.TOOL_NAME,
                            """{"segments":[{"type":"text","text":"文字前半"},{"type":"voice","text":"合成失败语音"}]}""")))
                    }
                    2->{
                        assertHistoryNote(request,"文字前半\n\n合成失败语音","[历史记录] 上条回复含 1 段语音")
                        TextChatResult.Success("下轮文字")
                    }
                    else->error("unexpected call ${requests.size}")
                }
            }
        }
        withVoiceHarness(true,client){h->
            sendAndWait(h,"第一问")
            val turn=ChatLedger(h.store).all().single{it.friendId==h.role}
            assertEquals(TurnState.COMPLETED,turn.state)
            val row=requireNotNull(h.store.message(requireNotNull(turn.assistantMessageId)))
            val parts=requireNotNull(OrderedChatReply.decode(row.text,turn.replyLayout))
            assertEquals(listOf(ReplyPart("文字前半",false),ReplyPart("合成失败语音",true)),parts)
            assertEquals("文字前半\n\n合成失败语音",row.text)
            val audioFile=ChatVoiceDelivery.file(app,OrderedChatReply.audioKey(turn,row.text,1,parts[1]))
            assertFalse("failed synthesis must not leave cached audio",audioFile.isFile)
            assertTrue(h.speechRequests.isNotEmpty())

            sendAndWait(h,"第二问")
            assertEquals(2,requests.size)
            val finalRows=h.store.messagesFor(h.role).filterNot{it.mine}
            assertEquals("下轮文字",finalRows.last().text)
            assertEquals("文字前半\n\n合成失败语音",finalRows.first().text)
        }
    }

    @Test fun independentResearchVoiceReplyFeedsNextChatHistoryNote()=runBlocking{
        val dbName="v138-research-${System.nanoTime()}.db"
        val store=Store(app,dbName)
        val vaultNamespace="v138-research-${System.nanoTime()}"
        val vault=ModelVault(app,vaultNamespace,store)
        try{
            val role="r"
            val friend=Friend(role,"合成角色","合成设定")
            store.add(listOf(friend),false)
            val config=ModelConfig("local","本地","custom","https://example.invalid","local",128000,2048)
            val ledger=ChatLedger(store)
            val db=store.writableDatabase
            suspend fun finishSource(input:String,reply:String):ChatTurn{
                val turn=ledger.begin(role,input,config.id)
                assertTrue(ledger.finish(turn.id,turn.attempt,reply))
                return turn
            }
            fun seedResearch(sourceTurn:ChatTurn,taskId:String,question:String,body:String,staged:String):Long{
                db.execSQL("INSERT INTO messages(friend_id,body,mine,created) VALUES(?,?,0,?)",
                    arrayOf<Any>(role,body,System.currentTimeMillis()))
                val messageId=db.rawQuery("SELECT last_insert_rowid()",null).use{it.moveToFirst();it.getLong(0)}
                db.execSQL("""INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,
                    stamp,state,steps,followed,evidence,answer,message_id,updated,owner,notified)
                    SELECT ?,friend_id,id,user_message_id,source_revision,attempt,'search',?,'stamp','done',1,0,?,?,?,?,'',1
                    FROM chat_turns WHERE id=?""",
                    arrayOf<Any>(taskId,question,"[]",body,messageId,System.currentTimeMillis(),sourceTurn.id))
                ResearchDelivery.write(db,taskId,staged)
                return messageId
            }
            val sourceTurn=finishSource("帮我查一下营业时间","好的，我查一下。")
            val voiceParts=listOf(ReplyPart("语音查资料结果",true))
            val body=OrderedChatReply.body(voiceParts)
            val staged=requireNotNull(ResearchOutput(body,voiceParts,target=VoiceTarget("local","voc_v138",1)).staged())
            assertTrue("真实查资料语音布局必须带外层 layout 包装",JSONObject(staged).getString("layout").contains("\"body\""))
            val taskId="v138-research-task"
            val researchMessageId=seedResearch(sourceTurn,taskId,"合成查资料问题",body,staged)

            // 真实备份导出/导入后，独立查资料语音回复的历史注记依旧可读。
            val backup=BackupRepository(store,vault)
            val export=backup.export(role)
            val packed=ByteArrayOutputStream().also{BackupArchive.write(export.root,export.files,it)}.toByteArray()
            val pack=BackupArchive.read(packed.inputStream())
            val imported=backup.commit(backup.preview(pack,"ADD"),true).single()
            assertNotEquals(role,imported)
            val (restoredRecent,restoredNotes)=ChatLedger(store).completedWithVoiceNotes(imported)
            val restoredVoice=restoredRecent.firstOrNull{!it.mine&&it.text==body}
            assertNotNull("备份恢复后的查资料语音回复缺失",restoredVoice)
            assertEquals("[历史记录] 上条回复为语音",restoredNotes[restoredVoice!!.id])

            val badSource=finishSource("再帮我查一下","好，我再查。")
            val badBody="坏布局查资料结果"
            val badMessageId=seedResearch(badSource,"$taskId-bad","损坏外层布局",badBody,"{not-json")
            val missingSource=finishSource("最后再查一次","好，最后再查。")
            val missingBody="缺布局查资料结果"
            val missingMessageId=seedResearch(missingSource,"$taskId-missing","缺少布局字段",missingBody,
                JSONObject().put("voice","synthetic-digest").toString())

            val current=ledger.begin(role,"下一问",config.id)
            val request=researchReplyRequest(store,friend,RolePrompts(),UserPersona(),"下一问",
                current.userMessageId,"[刚查到的公开资料]\n1. 周六营业到九点。",config)
            val rows=request.messages
            val at=rows.indexOfFirst{it.role=="assistant"&&it.content==body}
            assertTrue("research assistant body missing: ${rows.map{it.role+":"+it.content}}",at>=0)
            val note=rows.getOrNull(at+1)
            assertNotNull("missing research history note",note)
            assertEquals("system",note!!.role)
            assertEquals("[历史记录] 上条回复为语音",note.content)
            assertTrue(note.historyNote)
            assertTrue(note.sourceMessageId.isEmpty())

            val (recent,notes)=ledger.completedWithVoiceNotes(role)
            assertTrue(recent.any{it.id==researchMessageId})
            assertEquals("[历史记录] 上条回复为语音",notes[researchMessageId])
            assertFalse("损坏的外层 JSON 应静默跳过",notes.containsKey(badMessageId))
            assertFalse("缺失 layout 字段应静默跳过",notes.containsKey(missingMessageId))
            val context=ledger.context(current.id)
            assertEquals("[历史记录] 上条回复为语音",context.recentVoiceNotes[researchMessageId])
            assertFalse(context.recentVoiceNotes.containsKey(badMessageId))
            assertFalse(context.recentVoiceNotes.containsKey(missingMessageId))
            assertNotEquals(context.stamp,context.legacyStamp)
        }finally{
            runCatching{vault.list().forEach{vault.delete(it.id)}}
            store.close();app.deleteDatabase(dbName)
        }
    }

    @Test fun legacyStampColdRestoreReceiptCompletesAfterVoiceNoteUpgrade()=runBlocking{
        val dbName="v138-legacy-${System.nanoTime()}.db"
        val role="a"
        val store=Store(app,dbName)
        val vault=ModelVault(app,"v138-legacy-${System.nanoTime()}",store)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val config=ModelConfig("chat","合成模型","custom","https://example.invalid/v1","model",128000,2048)
        val repo=ProcessingRepository(store)
        try{
            store.add(listOf(Friend(role,"合成角色","合成角色")),false)
            vault.save(config,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
            val ledger=ChatLedger(store)
            val prior=ledger.begin(role,"较早问题",config.id)
            val priorParts=listOf(ReplyPart("旧语音回复",true))
            val priorLayout=OrderedChatReply.encode(priorParts)
            assertTrue(ledger.finishWithMemory(prior.id,prior.attempt,OrderedChatReply.body(priorParts),
                onCompleted={db->OrderedChatReply.save(db,prior.id,priorLayout)},displayReasoning="",layout=priorLayout))

            val old=ChatLedger(store,"old-${System.nanoTime()}")
            val companion=CompanionRepository(store){System.currentTimeMillis()}
            companion.checkContinuity(CompanionRuntime.owner);companion.beginInput(role)
            val turn=old.begin(role,"升级后冷恢复",config.id)
            val context=old.context(turn.id)
            assertTrue(context.recentVoiceNotes.isNotEmpty())
            assertNotEquals(context.stamp,context.legacyStamp)
            val receipt=ReceivedChatReply(
                bubbles=listOf("冷恢复完成"),reasoning="",contextStamp=context.legacyStamp,
                referencesStamp=repo.referenceStamp(store.readableDatabase,role),
                configStamp=stableDigest(config.toString()),companion=companion.snapshot(role),
                images=ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
                memory=ReceivedMemoryEffects(emptyMap(),0,stableDigest(Gson().toJson(repo.memoryRules(store.readableDatabase)))),
                recordAccepted=false)
            assertTrue(old.saveReceived(turn,receipt,ChatAttemptLease()){true})

            val client=object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("no network expected")
            }
            val runner=ConversationRunner(scope,store,vault,client,repo,
                MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
            withContext(Dispatchers.Main){runner.restoreReceived()}
            withTimeout(20000){
                while(true){
                    val state=ChatLedger(store).all().single{it.id==turn.id}.state
                    val sending=withContext(Dispatchers.Main){role in runner.sending}
                    if(state!=TurnState.PENDING&&!sending)break
                    delay(20)
                }
            }
            val done=ChatLedger(store).all().single{it.id==turn.id}
            assertEquals(done.failure.toString()+done.failureDetail,TurnState.COMPLETED,done.state)
            assertEquals("冷恢复完成",store.message(requireNotNull(done.assistantMessageId))?.text)
        }finally{
            scope.coroutineContext.job.cancelAndJoin()
            runCatching{vault.delete(config.id)}
            store.close();app.deleteDatabase(dbName)
        }
    }
}
