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
        val speechRequests:MutableList<String>, val speechPayloads:MutableList<JSONObject>
    )

    private suspend fun withVoiceHarness(failSpeech:Boolean,client:TextChatClient,
        speechStarted:java.util.concurrent.CountDownLatch?=null,speechGate:java.util.concurrent.CountDownLatch?=null,
        block:suspend (VoiceHarness)->Unit){
        val role="v138-voice-${System.nanoTime()}"
        val synthetic=SyntheticBreezeAccount(app,listOf("v138-account"),listOf(role))
        val store=Store(app,role)
        val vault=ModelVault(app,role,store)
        val account=BreezeVoiceAccount(app)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val oldConnections=AppServices.voiceConnections
        val audio=inst.context.assets.open("voice/modulated-tone.mp3").use{it.readBytes()}
        val speechRequests=mutableListOf<String>()
        val speechPayloads=mutableListOf<JSONObject>()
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
                        val body=JSONObject(data.toString("UTF-8"))
                        speechPayloads+=body
                        speechRequests+=body.getString("text")
                        speechStarted?.countDown()
                        speechGate?.await(20,java.util.concurrent.TimeUnit.SECONDS)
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
            block(VoiceHarness(role,store,vault,config,scope,runner,account,speechRequests,speechPayloads))
        }finally{
            scope.coroutineContext.job.cancelAndJoin()
            account.enable(role,false)
            account.clearRole(role)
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
                        assertHistoryNote(request,"第一段语音","[历史记录] 合成角色上条回复为语音")
                        TextChatResult.Success("",listOf(ChatToolCall("voice-2",OrderedChatReply.TOOL_NAME,
                            """{"segments":[{"type":"text","text":"开头文字"},{"type":"voice","text":"语音甲"},{"type":"voice","text":"语音乙"}]}""")))
                    }
                    3->{
                        assertFalse(request.tools.any{toolNameOf(it)==OrderedChatReply.TOOL_NAME})
                        assertHistoryNote(request,"第一段语音","[历史记录] 合成角色上条回复为语音")
                        assertHistoryNote(request,"开头文字\n\n语音甲\n\n语音乙","[历史记录] 合成角色上条回复含 2 段语音")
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

    @Test fun synthesisFailureClearsPersistedVoiceLayoutAndNextHistoryNote()=runBlocking{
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
                        assertTrue("失败转文字的上一轮不应再留下语音历史注记",request.messages.none{it.historyNote&&it.content.contains("语音")})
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
            assertEquals(listOf(ReplyPart("文字前半",false),ReplyPart("合成失败语音",false)),parts)
            assertEquals("文字前半\n\n合成失败语音",row.text)
            val audioFile=ChatVoiceDelivery.file(app,OrderedChatReply.audioKey(turn,row.text,1,ReplyPart("合成失败语音",true)))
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
            assertEquals("[历史记录] 合成角色上条回复为语音",note.content)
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

    /** 双失败后的下一轮既不能保留旧语音布局，也不能被伪造语音历史注记。 */
    @Test fun twoSynthesisFailuresLeaveNextTurnWithoutAnyVoiceNote()=runBlocking{
        val requests=mutableListOf<TextChatRequest>()
        val bodies=listOf("第一段失败语音","第二段失败语音")
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                val index=requests.size;requests+=request
                return if(index<2){
                    TextChatResult.Success("",listOf(ChatToolCall("voice-fail-$index",OrderedChatReply.TOOL_NAME,
                        """{"segments":[{"type":"voice","text":"${bodies[index]}"}]}""")))
                }else{
                    assertTrue("两次失败后第三轮不应带任何语音历史注记：${request.messages.filter{it.historyNote&&it.content.contains("语音")}.map{it.content}}",
                        request.messages.none{it.historyNote && it.content.contains("语音")})
                    TextChatResult.Success("第三轮纯文字")
                }
            }
        }
        withVoiceHarness(true,client){h->
            sendAndWait(h,"第一问");sendAndWait(h,"第二问");sendAndWait(h,"第三问")
            assertEquals(3,requests.size)
            val turns=ChatLedger(h.store).all().filter{it.friendId==h.role}.sortedBy{it.assistantMessageId}
            assertEquals(3,turns.size)
            for(i in 0..1){
                val row=requireNotNull(h.store.message(requireNotNull(turns[i].assistantMessageId)))
                assertEquals(listOf(ReplyPart(bodies[i],false)),OrderedChatReply.decode(row.text,turns[i].replyLayout))
            }
            val last=requireNotNull(h.store.message(requireNotNull(turns[2].assistantMessageId)))
            assertEquals("第三轮纯文字",last.text)
            assertEquals(TurnState.COMPLETED,turns[2].state)
        }
    }

    /** 独立研究语音失败只改研究 layout，消息正文不动，且下一轮不再出现该研究的语音注记。 */
    @Test fun independentResearchSynthesisFailureDowngradesLayoutOnly()=runBlocking{
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("no chat call")}
        withVoiceHarness(true,client){h->
            val store=h.store;val db=store.writableDatabase;val role=h.role;val ledger=ChatLedger(store)
            suspend fun newSource(question:String):ChatTurn{
                val turn=ledger.begin(role,question,"local")
                assertTrue(ledger.finish(turn.id,turn.attempt,"好的，我来查。"))
                return turn
            }
            val firstSource=newSource("合成查资料提问")
            fun seed(source:ChatTurn,taskId:String,parts:List<ReplyPart>):Pair<Long,String>{
                val body=OrderedChatReply.body(parts)
                db.execSQL("INSERT INTO messages(friend_id,body,mine,created) VALUES(?,?,0,?)",arrayOf<Any>(role,body,System.currentTimeMillis()))
                val messageId=db.rawQuery("SELECT last_insert_rowid()",null).use{it.moveToFirst();it.getLong(0)}
                db.execSQL("""INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,
                    stamp,state,steps,followed,evidence,answer,message_id,updated,owner,notified)
                    SELECT ?,friend_id,id,user_message_id,source_revision,attempt,'search',?,'stamp','done',1,0,'[]',?,?,?,'',1
                    FROM chat_turns WHERE id=?""",
                    arrayOf<Any>(taskId,"合成研究问题",body,messageId,System.currentTimeMillis(),source.id))
                val target=requireNotNull(BreezeVoiceAccount(app).target(role))
                val staged=requireNotNull(ResearchOutput(body,parts,target=target).staged())
                ResearchDelivery.write(db,taskId,staged)
                return messageId to body
            }
            val parts=listOf(ReplyPart("研究语音内容",true))
            val (messageId,body)=seed(firstSource,"research-fail-${System.nanoTime()}",parts)
            val taskId=db.rawQuery("SELECT id FROM research_tasks WHERE message_id=?",arrayOf(messageId.toString())).use{it.moveToFirst();it.getString(0)}
            val task=requireNotNull(ResearchTasks(store).one(taskId))
            ResearchDelivery.publishVoice(store,task)
            val downgraded=withTimeoutOrNull(15000){
                while(true){
                    val layout=ResearchDelivery.metadata(db,taskId)?.optString("layout").orEmpty()
                    if(layout.isNotEmpty()&&OrderedChatReply.decode(body,layout)?.none{it.voice}==true)return@withTimeoutOrNull true
                    delay(25)
                }
                @Suppress("UNREACHABLE_CODE") false
            } ?: throw AssertionError("research layout not downgraded; pending=${ChatVoiceDelivery.pending.value} speech=${h.speechRequests} media=${ResearchDelivery.metadata(db,taskId)} task=${ResearchTasks(store).one(taskId)}")
            assertEquals(true,downgraded)
            val updated=requireNotNull(OrderedChatReply.decode(body,ResearchDelivery.metadata(db,taskId)?.getString("layout")))
            assertEquals(listOf(ReplyPart("研究语音内容",false)),updated)
            assertEquals(body,store.message(messageId)?.text)
            val (_,notes)=ledger.completedWithVoiceNotes(role)
            assertNull("回退后不应保留语音历史注记",notes[messageId])
            withTimeout(10000){ChatVoiceDelivery.pending.first{it.isEmpty()}}

            // Target already changed before publish: early path downgrades all voice parts without synthesis.
            val secondSource=newSource("合成第二次查资料")
            val earlyParts=listOf(ReplyPart("早退语音",true))
            val (earlyMessage,earlyBody)=seed(secondSource,"research-early-${System.nanoTime()}",earlyParts)
            val earlyId=db.rawQuery("SELECT id FROM research_tasks WHERE message_id=?",arrayOf(earlyMessage.toString())).use{it.moveToFirst();it.getString(0)}
            h.account.enable(role,false)
            val beforeRequests=h.speechRequests.size
            ResearchDelivery.publishVoice(store,requireNotNull(ResearchTasks(store).one(earlyId)))
            assertEquals(beforeRequests,h.speechRequests.size)
            val earlyLayout=requireNotNull(ResearchDelivery.metadata(db,earlyId)?.optString("layout"))
            assertEquals(listOf(ReplyPart("早退语音",false)),OrderedChatReply.decode(earlyBody,earlyLayout))
            assertEquals(earlyBody,store.message(earlyMessage)?.text)
        }
    }

    /** 上一轮语音异步回退不能把仍在生成的新一轮误杀成 SOURCE_CHANGED。 */
    @Test fun crossTurnVoiceFallbackDoesNotInvalidateInFlightNextTurn()=runBlocking{
        val calls=java.util.concurrent.atomic.AtomicInteger(0)
        val secondStarted=CompletableDeferred<Unit>();val releaseSecond=CompletableDeferred<Unit>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                return if(calls.incrementAndGet()==1)
                    TextChatResult.Success("",listOf(ChatToolCall("voice-slow",OrderedChatReply.TOOL_NAME,
                        """{"segments":[{"type":"voice","text":"跨轮语音"}]}""")))
                else{
                    secondStarted.complete(Unit);releaseSecond.await()
                    TextChatResult.Success("第二轮正常回复")
                }
            }
        }
        val speechStarted=java.util.concurrent.CountDownLatch(1)
        val speechGate=java.util.concurrent.CountDownLatch(1)
        suspend fun <T> timed(label:String,block:suspend()->T):T=try{withTimeout(15000){block()}}catch(e:TimeoutCancellationException){throw AssertionError("timeout waiting: $label",e)}
        withVoiceHarness(true,client,speechStarted,speechGate){h->
            withContext(Dispatchers.Main){assertTrue(h.runner.send(h.role,"第一问",{}))}
            assertTrue("语音合成应停在门闩上",speechStarted.await(15,java.util.concurrent.TimeUnit.SECONDS))
            timed("first turn completed and sending cleared"){
                while(ChatLedger(h.store).all().none{it.friendId==h.role&&it.state==TurnState.COMPLETED}||withContext(Dispatchers.Main){h.runner.sending.isNotEmpty()})delay(25)
            }
            withContext(Dispatchers.Main){assertTrue(h.runner.send(h.role,"第二问",{}))}
            timed("second turn request started"){secondStarted.await()}
            speechGate.countDown()
            val firstTurn=ChatLedger(h.store).all().single{it.friendId==h.role&&it.state==TurnState.COMPLETED}
            timed("first turn layout downgraded"){
                while(true){
                    val fresh=ChatLedger(h.store).all().first{it.id==firstTurn.id}
                    val row=requireNotNull(h.store.message(requireNotNull(fresh.assistantMessageId)))
                    val parts=OrderedChatReply.decode(row.text,fresh.replyLayout)
                    if(parts!=null&&parts.none{it.voice})break
                    delay(25)
                }
            }
            releaseSecond.complete(Unit)
            timed("second turn completed"){
                while(true){
                    val done=ChatLedger(h.store).all().any{it.friendId==h.role&&it.state==TurnState.COMPLETED&&
                        it.assistantMessageId?.let{h.store.message(it)?.text}=="第二轮正常回复"}
                    if(done&&!withContext(Dispatchers.Main){h.runner.sending.isNotEmpty()})break
                    delay(25)
                }
            }
            timed("voice pending cleared"){ChatVoiceDelivery.pending.first{it.isEmpty()}}
            val turns=ChatLedger(h.store).all().filter{it.friendId==h.role}
            assertEquals(2,turns.size)
            assertTrue("两轮都应正常完成：${turns.map{it.state to it.failure}}",turns.all{it.state==TurnState.COMPLETED})
            val second=requireNotNull(turns.find{it.assistantMessageId?.let{h.store.message(it)?.text}=="第二轮正常回复"})
            assertNull("上一轮回退不应误杀新轮",second.failure)
            val updatedFirstTurn=ChatLedger(h.store).all().first{it.id==firstTurn.id}
            val updatedFirst=requireNotNull(h.store.message(requireNotNull(firstTurn.assistantMessageId)))
            assertTrue(OrderedChatReply.decode(updatedFirst.text,updatedFirstTurn.replyLayout)!!.none{it.voice})
        }
    }

    /** 成功语音注记不依赖音频缓存；缓存清掉、备份恢复到新角色后仍能识别上一条为语音。 */
    @Test fun successfulVoiceNoteSurvivesCacheClearAndBackupRestore()=runBlocking{
        val requests=mutableListOf<TextChatRequest>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests+=request
                return if(requests.size==1)
                    TextChatResult.Success("",listOf(ChatToolCall("voice-ok",OrderedChatReply.TOOL_NAME,
                        """{"segments":[{"type":"voice","text":"成功语音"}]}""")))
                else{
                    assertHistoryNote(request,"成功语音","[历史记录] 合成角色上条回复为语音")
                    TextChatResult.Success("收到，继续聊")
                }
            }
        }
        withVoiceHarness(false,client){h->
            sendAndWait(h,"第一问")
            val first=ChatLedger(h.store).all().single{it.friendId==h.role}
            val firstRow=requireNotNull(h.store.message(requireNotNull(first.assistantMessageId)))
            val audio=ChatVoiceDelivery.file(app,OrderedChatReply.audioKey(first,firstRow.text,0,ReplyPart("成功语音",true)))
            assertTrue("成功合成应写入缓存",audio.isFile)
            assertTrue(audio.delete());assertFalse(audio.isFile)
            val (_,originalNotes)=ChatLedger(h.store).completedWithVoiceNotes(h.role)
            assertEquals("[历史记录] 上条回复为语音",originalNotes[first.assistantMessageId])
            sendAndWait(h,"第二问")
            val backup=BackupRepository(h.store,h.vault)
            val export=backup.export(h.role)
            val pack=BackupArchive.read(ByteArrayOutputStream().also{BackupArchive.write(export.root,export.files,it)}.toByteArray().inputStream())
            val imported=backup.commit(backup.preview(pack,"ADD"),true).single()
            val (recent,notes)=ChatLedger(h.store).completedWithVoiceNotes(imported)
            val restored=recent.firstOrNull{!it.mine&&it.text=="成功语音"}
            assertNotNull("备份应恢复语音消息",restored)
            assertEquals("[历史记录] 上条回复为语音",notes[restored!!.id])
        }
    }

    @Test fun directorSettingsAreNormalizedClampedAndClearedWithRole(){
        val role="director-config-${System.nanoTime()}"
        val account=BreezeVoiceAccount(app)
        try{
            assertFalse(account.directorEnabled(role))
            assertEquals("auto",account.directorToneMode(role))
            assertEquals("",account.directorToneCustom(role))
            assertEquals("auto",account.directorGuidanceMode(role))
            assertEquals(2.0f,account.directorGuidanceManual(role),0.0001f)
            assertEquals(VoiceDirectorConfig(false,"",null),account.voiceDirector(role))

            account.setDirectorEnabled(role,true)
            account.setDirectorToneMode(role,"custom")
            account.setDirectorToneCustom(role,"  轻轻说\n再慢一点  ")
            account.setDirectorGuidanceMode(role,"manual")
            account.setDirectorGuidanceManual(role,5.6f)
            assertEquals("轻轻说 再慢一点",account.directorToneCustom(role))
            assertEquals(3.0f,account.directorGuidanceManual(role),0.0001f)
            assertEquals(VoiceDirectorConfig(true,"轻轻说 再慢一点",3.0f),account.voiceDirector(role))

            val long="🌙".repeat(301)
            account.setDirectorToneCustom(role,long)
            val stored=account.directorToneCustom(role)
            assertEquals(300,stored.codePointCount(0,stored.length))
            assertEquals("🌙",stored.substring(0,2))
            account.setDirectorGuidanceManual(role,0.2f);assertEquals(1.0f,account.directorGuidanceManual(role),0.0001f)
            account.setDirectorGuidanceManual(role,2.36f);assertEquals(2.4f,account.directorGuidanceManual(role),0.0001f)

            account.setDirectorToneMode(role,"auto");account.setDirectorGuidanceMode(role,"auto")
            assertEquals("",account.voiceDirector(role).customTone);assertNull(account.voiceDirector(role).manualGuidance)
            account.setDirectorToneMode(role,"custom");account.setDirectorGuidanceMode(role,"manual")
            account.clearRole(role)
            assertFalse(account.directorEnabled(role));assertEquals("auto",account.directorToneMode(role))
            assertEquals("",account.directorToneCustom(role));assertEquals("auto",account.directorGuidanceMode(role))
            assertEquals(2.0f,account.directorGuidanceManual(role),0.0001f)
        }finally{account.clearRole(role)}
    }

    @Test fun directorAutoCustomAndOffOverridesControlSynthesisPayload()=runBlocking{
        val requests=mutableListOf<TextChatRequest>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests+=request
                val payload=when(requests.size){
                    1->"""{"segments":[{"type":"voice","text":"第一段导演语音","tone":"轻轻地说\n慢一点","guidance":2.36}]}"""
                    2->"""{"segments":[{"type":"voice","text":"关闭导演后的语音","tone":"不会用到","guidance":3.0}]}"""
                    else->"""{"segments":[{"type":"voice","text":"自定义导演语音","tone":"AI写的不采用","guidance":1.1}]}"""
                }
                return TextChatResult.Success("",listOf(ChatToolCall("director-$requests","send_short_voice",payload)))
            }
        }
        withVoiceHarness(false,client){h->
            h.account.setDirectorEnabled(h.role,true)
            sendAndWait(h,"一")
            val first=requireNotNull(h.speechPayloads.find{it.optString("text")=="第一段导演语音。"})
            assertEquals("第一段导演语音。",first.getString("text"))
            assertEquals("轻轻地说 慢一点",first.getString("instructions"))
            assertEquals(2.4,first.getJSONObject("voice_settings").getDouble("guidance_scale"),0.0001)
            assertEquals(setOf("model_id","text","instructions","voice_settings"),first.keys().asSequence().toSet())
            assertFalse(first.toString().contains("speed"));assertFalse(first.toString().contains("use_speaker_boost"))

            h.account.setDirectorEnabled(h.role,false)
            sendAndWait(h,"二")
            val second=requireNotNull(h.speechPayloads.find{it.optString("text")=="关闭导演后的语音。"})
            assertEquals("关闭导演后的语音。",second.getString("text"))
            assertEquals(setOf("model_id","text"),second.keys().asSequence().toSet())

            h.account.setDirectorEnabled(h.role,true)
            h.account.setDirectorToneMode(h.role,"custom");h.account.setDirectorToneCustom(h.role,"温柔责备")
            h.account.setDirectorGuidanceMode(h.role,"manual");h.account.setDirectorGuidanceManual(h.role,1.46f)
            sendAndWait(h,"三")
            val third=requireNotNull(h.speechPayloads.find{it.optString("text")=="自定义导演语音。"})
            assertEquals("自定义导演语音。",third.getString("text"))
            assertEquals("温柔责备",third.getString("instructions"))
            assertEquals(1.5,third.getJSONObject("voice_settings").getDouble("guidance_scale"),0.0001)
        }
    }

    @Test fun directorEnabledFailureStillClearsVoiceLayoutAndNextTurnNote()=runBlocking{
        val requests=mutableListOf<TextChatRequest>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests+=request
                return if(requests.size==1)TextChatResult.Success("",listOf(ChatToolCall("director-fail",OrderedChatReply.TOOL_NAME,
                    """{"segments":[{"type":"voice","text":"导演失败语音","tone":"轻柔一些","guidance":2.0}]}""")))
                else{
                    assertTrue(request.messages.none{it.historyNote && it.content.contains("语音")})
                    TextChatResult.Success("导演失败后的文字")
                }
            }
        }
        withVoiceHarness(true,client){h->
            h.account.setDirectorEnabled(h.role,true)
            sendAndWait(h,"第一问")
            val turn=ChatLedger(h.store).all().single{it.friendId==h.role}
            val row=requireNotNull(h.store.message(requireNotNull(turn.assistantMessageId)))
            assertEquals(listOf(ReplyPart("导演失败语音",false)),OrderedChatReply.decode(row.text,turn.replyLayout))
            val attempt=requireNotNull(h.speechPayloads.single())
            assertEquals("导演失败语音。",attempt.getString("text"))
            assertEquals("轻柔一些",attempt.getString("instructions"))
            sendAndWait(h,"第二问")
            assertEquals(2,requests.size)
        }
    }

    @Test fun coldRestoredReceiptReappliesCurrentDirectorToTransientModifiers()=runBlocking{
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("no network expected")}
        withVoiceHarness(false,client){h->
            h.account.setDirectorEnabled(h.role,true)
            val ledger=ChatLedger(h.store,"old-${System.nanoTime()}")
            val turn=ledger.begin(h.role,"冷恢复导演提问",h.config.id)
            val context=ledger.context(turn.id)
            val repo=ProcessingRepository(h.store)
            val body="冷恢复导演语音"
            val layout=OrderedChatReply.encode(listOf(ReplyPart(body,true)))
            val receipt=ReceivedChatReply(
                bubbles=listOf(body),reasoning="",contextStamp=context.legacyStamp,
                referencesStamp=repo.referenceStamp(h.store.readableDatabase,h.role),
                configStamp=stableDigest(h.config.toString()),
                companion=CompanionRepository(h.store).snapshot(h.role),
                images=ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
                memory=ReceivedMemoryEffects(emptyMap(),0,stableDigest(Gson().toJson(repo.memoryRules(h.store.readableDatabase)))),
                recordAccepted=false,replyLayout=layout,voiceTarget=requireNotNull(h.account.target(h.role)),
                voiceTones=listOf("恢复时的AI导演词"),voiceGuidances=listOf(1.66)
            )
            assertTrue(ledger.saveReceived(turn,receipt,ChatAttemptLease()){true})
            withContext(Dispatchers.Main){h.runner.restoreReceived()}
            withTimeoutOrNull(15000){
                while(ChatLedger(h.store).all().none{it.id==turn.id&&it.state==TurnState.COMPLETED})delay(25)
            } ?: throw AssertionError("cold restore did not complete: turns=${ChatLedger(h.store).all().map{it.id to listOf(it.state,it.failure,it.failureDetail)}} received=${h.store.readableDatabase.rawQuery("SELECT turn_id,attempt FROM received_chat_replies",null).use{c->buildList{while(c.moveToNext())add(c.getString(0)+":"+c.getInt(1))}}} sending=${h.runner.sending}")
            withTimeout(10000){ChatVoiceDelivery.pending.first{it.isEmpty()}}
            val payload=requireNotNull(h.speechPayloads.find{it.optString("text")=="$body。"})
            assertEquals("$body。",payload.getString("text"))
            assertEquals("恢复时的AI导演词",payload.getString("instructions"))
            assertEquals(1.7,payload.getJSONObject("voice_settings").getDouble("guidance_scale"),0.0001)
            val restoredTurn=requireNotNull(ChatLedger(h.store).all().firstOrNull{it.id==turn.id})
            assertEquals(body,h.store.message(requireNotNull(restoredTurn.assistantMessageId))?.text)
        }
    }

    @Test fun researchStagedDirectorModifiersDriveSynthesisWithCurrentConfig()=runBlocking{
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("no chat call")}
        withVoiceHarness(false,client){h->
            h.account.setDirectorEnabled(h.role,true)
            val store=h.store;val db=store.writableDatabase;val role=h.role;val ledger=ChatLedger(store)
            val source=ledger.begin(role,"合成研究导演提问","local")
            assertTrue(ledger.finish(source.id,source.attempt,"好的，我来查。"))
            val parts=listOf(ReplyPart("研究导演语音",true,voiceTone="AI研究导演词",voiceGuidance=1.66))
            val body=OrderedChatReply.body(parts)
            db.execSQL("INSERT INTO messages(friend_id,body,mine,created) VALUES(?,?,0,?)",arrayOf<Any>(role,body,System.currentTimeMillis()))
            val messageId=db.rawQuery("SELECT last_insert_rowid()",null).use{it.moveToFirst();it.getLong(0)}
            val taskId="director-research-${System.nanoTime()}"
            db.execSQL("""INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,
                stamp,state,steps,followed,evidence,answer,message_id,updated,owner,notified)
                SELECT ?,friend_id,id,user_message_id,source_revision,attempt,'search',?,'stamp','done',1,0,'[]',?,?,?,'',1
                FROM chat_turns WHERE id=?""",
                arrayOf<Any>(taskId,"合成研究导演问题",body,messageId,System.currentTimeMillis(),source.id))
            val staged=requireNotNull(ResearchOutput(body,parts,target=requireNotNull(h.account.target(role))).staged())
            val meta=JSONObject(staged)
            assertEquals("AI研究导演词",meta.getJSONArray("voice_tones").getString(0))
            assertEquals(1.66,meta.getJSONArray("voice_guidances").getDouble(0),0.0001)
            ResearchDelivery.write(db,taskId,staged)
            ResearchDelivery.publishVoice(store,requireNotNull(ResearchTasks(store).one(taskId)))
            withTimeout(15000){
                while(h.speechPayloads.none{it.optString("text")=="研究导演语音。"})delay(25)
            }
            withTimeout(10000){ChatVoiceDelivery.pending.first{it.isEmpty()}}
            val payload=h.speechPayloads.single{it.optString("text")=="研究导演语音。"}
            assertEquals("研究导演语音。",payload.getString("text"))
            assertEquals("AI研究导演词",payload.getString("instructions"))
            assertEquals(1.7,payload.getJSONObject("voice_settings").getDouble("guidance_scale"),0.0001)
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
