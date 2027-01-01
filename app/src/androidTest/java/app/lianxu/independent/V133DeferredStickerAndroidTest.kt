package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * v133: a zero-text pure-sticker call is prepared once, the next hop answers with prose (or a
 * normal empty completion), and the deferred sticker is appended at the very end of that reply.
 * Every case uses a synthetic transport and a disposable database.
 */
class V133DeferredStickerAndroidTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName="v133-deferred-${System.nanoTime()}.db"
    private lateinit var store:Store
    private lateinit var vault:ModelVault
    private lateinit var repo:ProcessingRepository
    private lateinit var ledger:ChatLedger
    private lateinit var core:CompanionRepository
    private lateinit var scope:CoroutineScope
    private val config=ModelConfig("fixture","合成模型","custom","https://example.invalid/v1","fixture",64000,1024)
    private val role=Friend("a","角色","合成角色")

    @Before fun setup()=runBlocking {
        store=Store(app,dbName)
        store.add(listOf(role),false)
        vault=ModelVault(app,"v133-vault-${System.nanoTime()}",store)
        vault.save(config,"synthetic-key-only")
        vault.setPurpose(ModelPurpose.CHAT,config.id)
        repo=ProcessingRepository(store)
        ledger=ChatLedger(store)
        core=CompanionRepository(store)
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    }

    @After fun cleanup()=runBlocking {
        scope.coroutineContext[Job]?.cancelAndJoin()
        runCatching{vault.list().forEach{vault.delete(it.id)}}
        Stickers.directory(store).deleteRecursively()
        store.close();app.deleteDatabase(dbName)
        Unit
    }

    private suspend fun ensureRole(id:String){
        if(ledger.all().none{it.friendId==id})store.add(listOf(Friend(id,"角色$id","合成角色")),false)
    }
    private fun enableFollowups(id:String)=runBlocking{
        core.setPolicy(id,true,"test")
        store.savePreference(QuietHours.KEY,QuietHours(enabled=false).encode())
    }
    private fun item(label:String="挥手"):StickerEntry {
        val before=Stickers.list(store.readableDatabase).map{it.id}.toSet()
        assertTrue(Stickers.add(store,StickerFixtures.png("🐱",label,0xfff6debd.toInt()+before.size*7919).inputStream()))
        var entry=Stickers.list(store.readableDatabase).first{it.id !in before}
        if(label.isNotBlank()) {
            assertTrue(Stickers.update(store.writableDatabase,entry,label))
            entry=Stickers.list(store.readableDatabase).single{it.id==entry.id}
        }
        return entry
    }
    private fun snap(entry:StickerEntry)=StickerSnapshot(entry.hash,entry.label,entry.origin)
    private fun stickerArguments(followMinutes:Int?=null,choice:String?=null):String = JSONObject()
        .put("segments",JSONArray().put(JSONObject().put("type","sticker").put("label",choice?:requireNotNull(StickerCandidates.load(store)).labels.first())))
        .apply{followMinutes?.let{put(FollowupTail.TOOL_PARAM_NAME,it)}}
        .toString()
    private fun writeCall(quote:String)=ChatToolCall("write","agent_memory_update",JSONObject()
        .put("op","add").put("category","PREFERENCE_BOUNDARY").put("about","USER")
        .put("content",quote).put("quote",quote).toString())
    private fun runner(client:TextChatClient,displayReplies:Boolean=false,reading:((String)->Boolean)?=null)=
        ConversationRunner(scope,store,vault,client,repo,
            MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{}, {},
            displayReplies=displayReplies,isReadingChat=reading)
    private suspend fun send(runner:ConversationRunner,roleId:String,input:String)=
        withContext(Dispatchers.Main){assertTrue(runner.send(roleId,input){})}
    private suspend fun until(timeout:Long=15_000,predicate:suspend()->Boolean)=
        withTimeout(timeout){while(!predicate())delay(20)}
    private suspend fun idle(runner:ConversationRunner)=until(20_000){withContext(Dispatchers.Main){runner.sending.isEmpty()}}
    private suspend fun latestTurn(roleId:String)=ledger.all().last{it.friendId==roleId}
    private suspend fun assertSavedSticker(turn:ChatTurn,entry:StickerEntry,text:String,parts:List<ReplyPart>){
        assertEquals(turn.failure.toString()+turn.failureDetail,TurnState.COMPLETED,turn.state)
        val message=requireNotNull(store.message(requireNotNull(turn.assistantMessageId)))
        assertEquals(text,message.text)
        assertEquals(snap(entry),message.sticker)
        assertEquals(parts,OrderedChatReply.decode(message.text,turn.replyLayout))
        assertNull(preferenceText(store.readableDatabase,Stickers.pinKey(turn)))
    }
    private fun assertDeferredReceipt(request:TextChatRequest,id:String){
        val receipt=request.messages.filter{it.role=="tool"&&it.toolCallId==id}.singleOrNull()
        val json=JSONObject(requireNotNull(receipt).content)
        assertEquals(true,json.getBoolean("success"))
        assertEquals("sticker_ready",json.getString("status"))
        assertTrue(json.getString("note").contains("表情已备好"))
        assertTrue("the deferred hop never re-offers send_sticker",request.tools.none{toolNameOf(it)==SendSticker.NAME})
        assertTrue("the sticker guide leaves the next hop",request.messages.none{it.content.contains("[可用表情目录]")})
    }

    private fun deferredClient(followMinutes:Int?=null,next:suspend(TextChatRequest)->TextChatResult):TextChatClient {
        var requests=0
        return object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++requests){
                    1->{
                        assertTrue(request.tools.any{toolNameOf(it)==SendSticker.NAME})
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments(followMinutes))))
                    }
                    2->{
                        assertDeferredReceipt(request,"defer")
                        next(request)
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
    }

    // 1. Single zero-text sticker + followup_minutes=45, later multi-bubble prose, explicit 0 override.
    @Test fun singleDeferredStickerFollowsMultiBubbleProseAndHonorsExplicitZero()=runBlocking {
        val entry=item("挥手")
        enableFollowups(role.id)
        val start=AppServices.companionClock()
        val client=deferredClient(followMinutes=45){ request->
            assertTrue(request.messages.any{it.role=="tool"&&it.toolCallId=="defer"})
            TextChatResult.Success("第一句\n\n第二句")
        }
        val runner=runner(client)
        send(runner,role.id,"发一张挥手表情")
        idle(runner)
        val first=latestTurn(role.id)
        assertSavedSticker(first,entry,"第一句\n\n第二句",
            listOf(ReplyPart("第一句",false),ReplyPart("第二句",false),ReplyPart("",false,true)))
        val queued=core.queuedForRole(role.id).single{it.kind=="followup"}
        assertEquals("queued",queued.state)
        assertTrue(queued.notBefore-45*60_000L in start..AppServices.companionClock())

        ensureRole("b");enableFollowups("b")
        val override=deferredClient(followMinutes=45){ request->
            assertTrue(request.messages.any{it.role=="tool"&&it.toolCallId=="defer"})
            TextChatResult.Success("现在先忙\n\n晚点再说\n\n[[lx-followup:0]]")
        }
        val secondRunner=runner(override)
        send(secondRunner,"b","再发一张")
        idle(secondRunner)
        val second=latestTurn("b")
        assertSavedSticker(second,entry,"现在先忙\n\n晚点再说",
            listOf(ReplyPart("现在先忙",false),ReplyPart("晚点再说",false),ReplyPart("",false,true)))
        assertTrue("explicit 0 on the answering hop wins over the deferred 45",core.queuedForRole("b").isEmpty())
    }

    // 2. Parallel memory update + zero-text sticker: one write, one receipt, final memory + prose + tail sticker.
    @Test fun parallelMemoryWriteAndDeferredStickerCommitTogetherOnce()=runBlocking {
        val entry=item("拥抱")
        val input="我喜欢吃意大利面"
        repo.saveMemoryTools(true,true)
        var requests=0
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++requests){
                    1->{
                        val names=request.tools.map(::toolNameOf)
                        assertTrue(names.contains("agent_memory_update"))
                        assertTrue(names.contains(SendSticker.NAME))
                        TextChatResult.Success("",listOf(writeCall(input),
                            ChatToolCall("defer",SendSticker.NAME,stickerArguments())))
                    }
                    2->{
                        assertDeferredReceipt(request,"defer")
                        val memory=request.messages.filter{it.role=="tool"&&it.toolCallId=="write"}.singleOrNull()
                        val memoryJson=JSONObject(requireNotNull(memory).content)
                        assertEquals(true,memoryJson.getBoolean("success"))
                        assertEquals(1,request.messages.count{it.role=="tool"&&it.toolCallId=="write"})
                        TextChatResult.Success("我记住啦\n\n下次一起吃")
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val runner=runner(client)
        send(runner,role.id,input)
        idle(runner)
        val turn=latestTurn(role.id)
        assertSavedSticker(turn,entry,"我记住啦\n\n下次一起吃",
            listOf(ReplyPart("我记住啦",false),ReplyPart("下次一起吃",false),ReplyPart("",false,true)))
        assertEquals(input,repo.memories(role.id).single().text)
        val write=turn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",write.state)
        assertEquals(repo.memories(role.id).single().id,write.memoryId)
        assertEquals(1,repo.memories(role.id).size)
    }

    @Test fun researchAndVoiceOpeningKeepOneDeferredTailSticker()=runBlocking {
        val entry=item("挥手")
        val offer=requireNotNull(StickerCandidates.load(store))
        val voice=VoiceTarget("local","voc_1",1)
        val source=ResearchTarget("search","搜索","test")
        val question="几点关门"
        val answer="九点关门。\n\n八点半停止入场。"
        val turn=ledger.begin(role.id,question,config.id)
        val tasks=ResearchTasks(store)
        val researchCall=ChatToolCall("find",ResearchRuntime.TOOL,"""{"question":"几点关门","source":"search"}""")
        val voiceCall=ChatToolCall("voice",OrderedChatReply.TOOL_NAME,"""{"segments":[{"type":"voice","text":"我来看看"}]}""")
        val tools=MemoryTools(repo,turn,question,repo.references(role.id,question,turn.userMessageId),
            stickerOffer=offer,researchTargets={listOf(source)},research={q,target,_->
                val id=requireNotNull(tasks.submitInline(turn,q,target.id,"stamp","test-owner"){true})
                ResearchInlineResult(id,target.id,"stamp",q,question,"ok",queries=listOf(q),fresh=true,
                    sources=listOf(ResearchInlineSource("公告","https://example.invalid/hours","九点关门。")),
                    evidence=listOf(ResearchEvidence("公告","https://example.invalid/hours","九点关门。")),
                    material="[刚查到的公开资料]\n"+answer)
            },voiceEligibility={VoiceEligibility(voice,null)}){true}
        var requests=0
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                return when(++requests){
                    1->{
                        val names=request.tools.map(::toolNameOf)
                        assertTrue(names.contains(SendSticker.NAME))
                        assertTrue(names.contains(ResearchRuntime.TOOL))
                        assertTrue(names.contains(OrderedChatReply.TOOL_NAME))
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments())))
                    }
                    2->{
                        val names=request.tools.map(::toolNameOf)
                        assertTrue(SendSticker.NAME !in names)
                        assertTrue(ResearchRuntime.TOOL in names)
                        assertTrue(OrderedChatReply.TOOL_NAME in names)
                        TextChatResult.Success("",listOf(researchCall,voiceCall))
                    }
                    3->{
                        val names=request.tools.map(::toolNameOf)
                        assertTrue(SendSticker.NAME !in names)
                        val receipts=request.messages.filter{it.role=="tool"&&it.toolCallId in setOf("find","voice")}
                        assertEquals(2,receipts.size)
                        assertTrue(receipts.all{JSONObject(it.content).getBoolean("success")})
                        TextChatResult.Success(answer)
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val result=tools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",question)),outputLimit=128),transport) as TextChatResult.Success
        assertEquals(3,requests)
        val expected=listOf(ReplyPart("我来看看",true),ReplyPart("九点关门。",false),
            ReplyPart("八点半停止入场。",false),ReplyPart("",false,true))
        assertEquals(expected,tools.orderedReply?.parts)
        assertEquals(1,expected.count{it.sticker})
        assertEquals("我来看看\n\n九点关门。\n\n八点半停止入场。",result.text)
        assertEquals(snap(entry),tools.selectedSticker)
        assertEquals(voice,tools.spokenReply?.target)
        val layout=OrderedChatReply.encode(expected)
        var message:Long?=null
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,
            onCompleted={db->
                message=db.rawQuery("SELECT assistant_message_id FROM chat_turns WHERE id=?",arrayOf(turn.id))
                    .use{if(it.moveToFirst())it.getLong(0)else null}
                OrderedChatReply.save(db,turn.id,layout);tools.commit(db)
            },displayReasoning="",sticker=tools.selectedSticker,layout=layout){true})
        val saved=requireNotNull(store.message(requireNotNull(message)))
        assertEquals(result.text,saved.text)
        assertEquals(snap(entry),saved.sticker)
        val savedParts=requireNotNull(OrderedChatReply.decode(saved.text,ledger.all().single{it.id==turn.id}.replyLayout))
        assertEquals(expected,savedParts)
        assertEquals(1,savedParts.count{it.sticker})
    }

    @Test fun withdrawnStickerCallIsToolUnavailableAndKeepsTheOriginalDeferredTail()=runBlocking {
        val first=item("挥手")
        val second=item("拥抱")
        val offer=requireNotNull(StickerCandidates.load(store))
        fun idOf(entry:StickerEntry)=offer.entries.entries.single{it.value.hash==entry.hash}.key
        val firstId=idOf(first)
        val secondId=idOf(second)
        assertNotEquals(firstId,secondId)
        val input="我喜欢吃意大利面"
        repo.saveMemoryTools(true,true)
        var requests=0
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                return when(++requests){
                    1->{
                        assertTrue(SendSticker.NAME in request.tools.map(::toolNameOf))
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments(choice=firstId))))
                    }
                    2->{
                        assertDeferredReceipt(request,"defer")
                        val names=request.tools.map(::toolNameOf)
                        assertTrue("agent_memory_update" in names)
                        TextChatResult.Success("",listOf(
                            ChatToolCall("bad",SendSticker.NAME,stickerArguments(choice=secondId)),
                            writeCall(input)))
                    }
                    3->{
                        assertTrue(SendSticker.NAME !in request.tools.map(::toolNameOf))
                        val bad=request.messages.filter{it.role=="tool"&&it.toolCallId=="bad"}.singleOrNull()
                        val badJson=JSONObject(requireNotNull(bad).content)
                        assertEquals(false,badJson.getBoolean("success"))
                        assertEquals("tool_unavailable",badJson.getString("error"))
                        val write=request.messages.filter{it.role=="tool"&&it.toolCallId=="write"}.singleOrNull()
                        assertEquals(true,JSONObject(requireNotNull(write).content).getBoolean("success"))
                        TextChatResult.Success("我记住啦\n\n下次一起吃")
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val runner=runner(client)
        send(runner,role.id,input)
        idle(runner)
        assertEquals(3,requests)
        val turn=latestTurn(role.id)
        assertSavedSticker(turn,first,"我记住啦\n\n下次一起吃",
            listOf(ReplyPart("我记住啦",false),ReplyPart("下次一起吃",false),ReplyPart("",false,true)))
        assertNotEquals(snap(second),requireNotNull(store.message(requireNotNull(turn.assistantMessageId))).sticker)
        assertEquals(input,repo.memories(role.id).single().text)
    }

    // 3. The answering hop may normally end without any visible text; a broken/filtered hop still fails.
    @Test fun nextHopNormalEmptyCompletionDeliversStickerAndOtherEmptyFailuresFail()=runBlocking {
        val entry=item("点头")
        val client=deferredClient{ request->
            assertTrue(request.messages.any{it.role=="tool"&&it.toolCallId=="defer"})
            TextChatResult.Failure(ChatFailure.FORMAT,emptyNormalCompletion=true)
        }
        val runner=runner(client)
        send(runner,role.id,"只发表情就好")
        idle(runner)
        val turn=latestTurn(role.id)
        assertSavedSticker(turn,entry,"",listOf(ReplyPart("",false,true)))

        for((id,failure) in listOf("t" to ChatFailure.TRUNCATED,"n" to ChatFailure.NETWORK,"f" to ChatFailure.CONTENT_FILTERED)){
            ensureRole(id)
            val bad=deferredClient{ TextChatResult.Failure(failure) }
            val badRunner=runner(bad)
            send(badRunner,id,"失败样例$id")
            idle(badRunner)
            val failed=latestTurn(id)
            assertEquals(TurnState.FAILED,failed.state)
            assertEquals(failure,failed.failure)
            assertNull(failed.assistantMessageId)
            assertNull(preferenceText(store.readableDatabase,Stickers.pinKey(failed)))
        }
    }

    // 4. The answering hop uses ordered_chat_reply with voice; the deferred sticker stays at the tail.
    @Test fun voiceOrderedReplyKeepsDeferredStickerAtTheTail()=runBlocking {
        val entry=item("挥手")
        val offer=requireNotNull(StickerCandidates.load(store))
        val voice=VoiceTarget("local","voc_1",1)
        val turn=ledger.begin(role.id,"用语音回我",config.id)
        val request=TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user","用语音回我")),outputLimit=128)
        var requests=0
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                return when(++requests){
                    1->{
                        assertTrue(request.tools.map(::toolNameOf).containsAll(listOf(SendSticker.NAME,OrderedChatReply.TOOL_NAME)))
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments())))
                    }
                    2->{
                        assertDeferredReceipt(request,"defer")
                        assertTrue(request.tools.any{toolNameOf(it)==OrderedChatReply.TOOL_NAME})
                        TextChatResult.Success("",listOf(ChatToolCall("voice",OrderedChatReply.TOOL_NAME,
                            """{"segments":[{"type":"voice","text":"晚安呀"},{"type":"text","text":"早点休息"}]}""")))
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val tools=MemoryTools(repo,turn,"用语音回我",repo.references(role.id,"用语音回我",turn.userMessageId),
            stickerOffer=offer,voiceEligibility={VoiceEligibility(voice,null)}){true}
        val result=tools.run(config,"fixture",request,client) as TextChatResult.Success
        assertEquals(2,requests)
        assertEquals("晚安呀\n\n早点休息",result.text)
        assertEquals(snap(entry),tools.selectedSticker)
        assertEquals(voice,tools.spokenReply?.target)
        val expected=listOf(ReplyPart("晚安呀",true),ReplyPart("早点休息",false),ReplyPart("",false,true))
        assertEquals(expected,tools.orderedReply?.parts)

        val layout=OrderedChatReply.encode(expected)
        var message:Long?=null
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,
            onCompleted={db->
                message=db.rawQuery("SELECT assistant_message_id FROM chat_turns WHERE id=?",arrayOf(turn.id))
                    .use{if(it.moveToFirst())it.getLong(0)else null}
                OrderedChatReply.save(db,turn.id,layout);tools.commit(db)
            },displayReasoning="",sticker=tools.selectedSticker,layout=layout){true})
        val saved=requireNotNull(store.message(requireNotNull(message)))
        assertEquals(result.text,saved.text)
        assertEquals(snap(entry),saved.sticker)
        assertEquals(expected,OrderedChatReply.decode(saved.text,ledger.all().single{it.id==turn.id}.replyLayout))
    }

    // 5. Streaming the answering hop never shows a matched [label], then saves text bubbles + one tail sticker.
    @Test fun streamedAnswerHidesMatchedBracketAndDoesNotRepeatTheShownPrefix()=runBlocking {
        val entry=item("挥手")
        vault.save(config.copy(streamReplies=true),"synthetic-key-only")
        lateinit var runner:ConversationRunner
        var requests=0
        val wireBody="第一句\n\n第二句\n\n[挥手]"
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=
                syntheticCompanionStage(request)?:error("expected streaming reply")
            override suspend fun streamEvents(config:ModelConfig,key:String,request:TextChatRequest,
                                              onEvent:suspend(TextStreamEvent)->Unit):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++requests){
                    1->{
                        assertTrue(request.tools.any{toolNameOf(it)==SendSticker.NAME})
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments())))
                    }
                    2->{
                        assertDeferredReceipt(request,"defer")
                        onEvent(TextStreamEvent.Content("第一句\n\n"))
                        withContext(Dispatchers.Main){
                            val preview=runner.previews.getValue(role.id)
                            assertEquals(listOf("第一句"),preview.bubbles)
                            runner.acknowledge(role.id,preview.turnId,preview.attempt,1)
                        }
                        until(5000){withContext(Dispatchers.Main){runner.previews[role.id]?.visible==1}}
                        onEvent(TextStreamEvent.Content("第二句\n\n[挥手]"))
                        withContext(Dispatchers.Main){
                            val preview=runner.previews.getValue(role.id)
                            assertEquals("a raw [label] line must never become a bubble",listOf("第一句","第二句"),preview.bubbles)
                            assertTrue(preview.bubbles.none{it.contains("[挥手]")})
                        }
                        TextChatResult.Success(wireBody)
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        runner=runner(client,displayReplies=true)
        send(runner,role.id,"慢慢回答")
        until(10_000){ledger.all().any{it.friendId==role.id}}
        val pending=latestTurn(role.id)
        until(15_000){ledger.hasReceived(pending.id,pending.attempt)&&withContext(Dispatchers.Main){runner.previews[role.id]?.bubbles?.size==3}}
        withContext(Dispatchers.Main){
            val preview=runner.previews.getValue(role.id)
            assertEquals("",preview.bubbles.last())
            assertEquals(snap(entry),preview.sticker)
            assertEquals(2,preview.stickerIndex)
            runner.acknowledge(role.id,preview.turnId,preview.attempt,2,ordered=true)
        }
        until(5000){withContext(Dispatchers.Main){runner.previews[role.id]?.visible==2}}
        withContext(Dispatchers.Main){
            val preview=runner.previews.getValue(role.id)
            runner.acknowledge(role.id,preview.turnId,preview.attempt,3,ordered=true)
        }
        idle(runner)
        val turn=latestTurn(role.id)
        assertSavedSticker(turn,entry,"第一句\n\n第二句",
            listOf(ReplyPart("第一句",false),ReplyPart("第二句",false),ReplyPart("",false,true)))
        assertEquals(1,store.messagesFor(role.id).count{!it.mine&&it.text=="第一句\n\n第二句"})
        assertTrue(store.messagesFor(role.id).none{!it.mine&&it.text.contains("[挥手]")})
    }

    // 6. A failed or cancelled answering hop releases the temporary pin, so removing the art can collect it.
    @Test fun failedOrCancelledAnswerReleasesTheTemporaryPin()=runBlocking {
        val entry=item("拥抱")
        val failedClient=deferredClient{ TextChatResult.Failure(ChatFailure.NETWORK) }
        val firstRunner=runner(failedClient)
        send(firstRunner,role.id,"失败也清理")
        idle(firstRunner)
        val failed=latestTurn(role.id)
        assertEquals(TurnState.FAILED,failed.state)
        assertNull(preferenceText(store.readableDatabase,Stickers.pinKey(failed)))

        ensureRole("c")
        val entered=CompletableDeferred<Unit>()
        var requests=0
        val hanging=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++requests){
                    1->{
                        assertTrue(request.tools.any{toolNameOf(it)==SendSticker.NAME})
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments())))
                    }
                    2->{
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val secondRunner=runner(hanging)
        send(secondRunner,"c","取消也清理")
        withTimeout(10000){entered.await()}
        val pending=latestTurn("c")
        assertNotNull("the deferred sticker must be pinned before the answering hop",preferenceText(store.readableDatabase,Stickers.pinKey(pending)))
        withContext(Dispatchers.Main){secondRunner.cancel("c")}
        until(10000){preferenceText(store.readableDatabase,Stickers.pinKey(pending))==null}
        until(10000){ledger.all().single{it.id==pending.id}.state!=TurnState.PENDING}
        Stickers.remove(store,setOf(entry.id))
        Stickers.collect(store)
        assertFalse("no orphan pin may keep the removed sticker alive",Stickers.file(store,entry.hash).exists())
    }

    // 7. A saved receipt with text + tail sticker restores completely after a cold claim.
    @Test fun coldRestoreDeliversTextAndTailSticker()=runBlocking {
        val entry=item("挥手")
        val streamed=config.copy(streamReplies=true)
        vault.save(streamed,"synthetic-key-only")
        val old=ChatLedger(store,"old-${System.nanoTime()}")
        val companion=CompanionRepository(store){AppServices.companionClock()}
        companion.checkContinuity(CompanionRuntime.owner);companion.beginInput(role.id)
        val turn=old.begin(role.id,"冷恢复验证",streamed.id)
        val parts=listOf(ReplyPart("冷一",false),ReplyPart("冷二",false),ReplyPart("",false,true))
        val reply=ReceivedChatReply(
            bubbles=listOf("冷一","冷二"),reasoning="",contextStamp=old.context(turn.id).stamp,
            referencesStamp=repo.referenceStamp(store.readableDatabase,role.id),
            configStamp=stableDigest(streamed.toString()),companion=companion.snapshot(role.id),
            images=ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
            memory=ReceivedMemoryEffects(emptyMap(),0,stableDigest(Gson().toJson(repo.memoryRules(store.readableDatabase)))),
            recordAccepted=false,replyLayout=OrderedChatReply.encode(parts),sticker=snap(entry))
        assertTrue(old.saveReceived(turn,reply,ChatAttemptLease()){true})
        assertNull(preferenceText(store.readableDatabase,Stickers.pinKey(turn)))

        val cold=runner(object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("no network on cold restore")
        },displayReplies=true)
        withContext(Dispatchers.Main){cold.restoreReceived()}
        until(15000){withContext(Dispatchers.Main){cold.previews[role.id]?.bubbles?.size==3}}
        withContext(Dispatchers.Main){
            val preview=cold.previews.getValue(role.id)
            assertEquals(listOf("冷一","冷二",""),preview.bubbles)
            assertEquals(snap(entry),preview.sticker)
            assertEquals(2,preview.stickerIndex)
            cold.acknowledge(role.id,preview.turnId,preview.attempt,2,ordered=true)
        }
        until(5000){withContext(Dispatchers.Main){cold.previews[role.id]?.visible==2}}
        withContext(Dispatchers.Main){
            val preview=cold.previews.getValue(role.id)
            assertEquals("冷一\n\n冷二",ledger.spoken(turn.id))
            cold.acknowledge(role.id,preview.turnId,preview.attempt,3,ordered=true)
        }
        idle(cold)
        val restored=ledger.all().single{it.id==turn.id}
        assertSavedSticker(restored,entry,"冷一\n\n冷二",parts)
    }

    // 8. A successful write-hop preamble is promoted before a deferred pure sticker instead of staying inside the receipt.
    @Test fun memoryWritePreambleIsPromotedBeforeDeferredStickerAndClearedFromReceipt()=runBlocking {
        val entry=item("点头")
        val input="我喜欢吃意大利面"
        val preamble="我先记下来。"
        repo.saveMemoryTools(true,true)
        var requests=0
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++requests){
                    1->{
                        assertTrue(request.tools.any{toolNameOf(it)=="agent_memory_update"})
                        TextChatResult.Success(preamble,listOf(writeCall(input)))
                    }
                    2->{
                        val write=request.messages.filter{it.role=="tool"&&it.toolCallId=="write"}.single()
                        assertEquals(true,JSONObject(write.content).getBoolean("success"))
                        TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments())))
                    }
                    3->{
                        assertDeferredReceipt(request,"defer")
                        TextChatResult.Failure(ChatFailure.FORMAT,emptyNormalCompletion=true)
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val runner=runner(client)
        send(runner,role.id,input)
        idle(runner)
        val turn=latestTurn(role.id)
        assertSavedSticker(turn,entry,preamble,listOf(ReplyPart(preamble,false),ReplyPart("",false,true)))
        val receipt=turn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",receipt.state)
        assertEquals("",receipt.before)
        assertEquals(input,repo.memories(role.id).single().text)
    }

    // 9. Pure silent write hops never keep their preamble in the receipt, whether final prose differs or matches.
    @Test fun silentWritePreambleIsClearedWhenFinalProseDiffersOrMatches()=runBlocking {
        val input="我喜欢吃意大利面"
        repo.saveMemoryTools(true,true)
        val preamble="我先记一下。"
        val finalText="好的，我会记住。"
        var requests=0
        val differing=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++requests){
                    1->TextChatResult.Success(preamble,listOf(writeCall(input)))
                    2->{
                        val write=request.messages.filter{it.role=="tool"&&it.toolCallId=="write"}.single()
                        assertEquals(true,JSONObject(write.content).getBoolean("success"))
                        TextChatResult.Success(finalText)
                    }
                    else->error("unexpected request $requests")
                }
            }
        }
        val firstRunner=runner(differing)
        send(firstRunner,role.id,input)
        idle(firstRunner)
        val firstTurn=latestTurn(role.id)
        assertEquals(TurnState.COMPLETED,firstTurn.state)
        val firstMessage=requireNotNull(store.message(requireNotNull(firstTurn.assistantMessageId)))
        assertEquals(finalText,firstMessage.text)
        assertNull(firstMessage.sticker)
        val firstReceipt=firstTurn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",firstReceipt.state)
        assertEquals("",firstReceipt.before)

        ensureRole("d")
        val repeatedInput="我喜欢喝绿茶"
        var repeatedRequests=0
        val repeated=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++repeatedRequests){
                    1->TextChatResult.Success(preamble,listOf(writeCall(repeatedInput)))
                    2->{
                        val write=request.messages.filter{it.role=="tool"&&it.toolCallId=="write"}.single()
                        assertEquals(true,JSONObject(write.content).getBoolean("success"))
                        TextChatResult.Success(preamble)
                    }
                    else->error("unexpected request $repeatedRequests")
                }
            }
        }
        val secondRunner=runner(repeated)
        send(secondRunner,"d",repeatedInput)
        idle(secondRunner)
        val secondTurn=latestTurn("d")
        assertEquals(TurnState.COMPLETED,secondTurn.state)
        val secondMessage=requireNotNull(store.message(requireNotNull(secondTurn.assistantMessageId)))
        assertEquals(preamble,secondMessage.text)
        assertNull(secondMessage.sticker)
        val secondReceipt=secondTurn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",secondReceipt.state)
        assertEquals("",secondReceipt.before)
        assertEquals(repeatedInput,repo.memories("d").single().text)
    }

    private suspend fun testTools(
        roleId:String,
        turn:ChatTurn,
        input:String,
        pluginDispatcher:PluginHopDispatcher?=null,
    )=MemoryTools(
        repo,turn,input,repo.references(roleId,input,turn.userMessageId),
        pluginDispatcher=pluginDispatcher,
    ){true}

    private var caseSeq=0
    private suspend fun newCaseRole():String {
        val id="b251-${++caseSeq}"
        store.add(listOf(Friend(id,"角色$id","合成角色")),false)
        return id
    }

    @Test fun silentWriteRecoveredOnTag90ZeroAndEmptyNormalButNeverMalformedOrRealFailure()=runBlocking {
        val input="我喜欢傍晚散步"
        val prose="记下啦。\n\n傍晚散步确实很舒服。"
        repo.saveMemoryTools(true,true)

        // 1) Tag 90, tag 0, and emptyNormalCompletion recover writeLead and clear finalReasoningSpan.
        for((tag,expectedMinutes) in listOf("[[lx-followup:90]]" to 90,"[[lx-followup:0]]" to 0,null to null)){
            val rid=newCaseRole()
            val turn=ledger.begin(rid,input,config.id)
            var step=0
            val transport=object:TextChatClient {
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult =
                    when(++step){
                        1->TextChatResult.Success(prose,listOf(writeCall(input)))
                        2->if(tag==null) TextChatResult.Failure(ChatFailure.FORMAT,emptyNormalCompletion=true)
                           else TextChatResult.Success(tag)
                        else->error("unexpected step $step")
                    }
            }
            val tools=testTools(rid,turn,input)
            val result=tools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),transport)
            assertTrue("expected success for tag=$tag got $result",result is TextChatResult.Success)
            assertEquals(prose,(result as TextChatResult.Success).text)
            assertEquals(prose to expectedMinutes,tools.recoveredWriteLead)
            assertNull(tools.finalReasoningSpan)
        }

        // 2) Real non-empty-normal failures must NEVER be swallowed.
        for(failure in listOf(
            TextChatResult.Failure(ChatFailure.FORMAT,emptyNormalCompletion=false),
            TextChatResult.Failure(ChatFailure.NETWORK),
        )){
            val rid=newCaseRole()
            val turn=ledger.begin(rid,input,config.id)
            var step=0
            val transport=object:TextChatClient {
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult =
                    when(++step){
                        1->TextChatResult.Success(prose,listOf(writeCall(input)))
                        2->failure
                        else->error("unexpected step $step")
                    }
            }
            val tools=testTools(rid,turn,input)
            val result=tools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),transport)
            assertEquals(failure,result)
            assertNull(tools.recoveredWriteLead)
        }

        // 3) Malformed / truncated / out-of-range / duplicate tags never recover.
        for(badTag in listOf(
            "[[lx-followup:4]]","[[lx-followup:181]]","[[lx-followup:x]]","[[lx-followup=25]]",
            "[[lx-","[[lx-followup:25","[[lx-followup:25]]\n[[lx-followup:25]]",
        )){
            val rid=newCaseRole()
            val turn=ledger.begin(rid,input,config.id)
            var step=0
            val transport=object:TextChatClient {
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult =
                    when(++step){
                        1->TextChatResult.Success(prose,listOf(writeCall(input)))
                        2->TextChatResult.Success(badTag)
                        else->error("unexpected step $step")
                    }
            }
            val tools=testTools(rid,turn,input)
            val result=tools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),transport)
            assertTrue(result is TextChatResult.Success)
            assertEquals(badTag,(result as TextChatResult.Success).text)
            assertNull("bad tag $badTag must not recover",tools.recoveredWriteLead)
        }

        // 4) Single-turn standalone tag without draft never recovers.
        val singleRole=newCaseRole()
        val singleTurn=ledger.begin(singleRole,input,config.id)
        val singleTools=testTools(singleRole,singleTurn,input)
        val singleRes=singleTools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),
            object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("[[lx-followup:30]]")
            }) as TextChatResult.Success
        assertNull(singleTools.recoveredWriteLead)
        assertEquals("" to null,FollowupTail.read(singleRes.text))
    }

    @Test fun silentWriteLeadClearedByFailurePendingRecallPluginRevokeAndOversize()=runBlocking {
        val input="我喜欢喝茉莉花茶"
        val prose="记下啦。\n\n茉莉花茶很香。"

        suspend fun runInvalidation(label:String,step2:()->ChatToolCall,revokeBeforeStep2:Boolean=false,pluginFor:(String)->PluginHopDispatcher?={null},step1Prose:String=prose,useEmptyFailure:Boolean=false){
            repo.saveMemoryTools(true,true)
            val rid=newCaseRole()
            val turn=ledger.begin(rid,input,config.id)
            var step=0
            val transport=object:TextChatClient {
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult =
                    when(++step){
                        1->TextChatResult.Success(step1Prose,listOf(writeCall(input)))
                        2->{
                            if(revokeBeforeStep2)repo.saveMemoryTools(true,false)
                            TextChatResult.Success("",listOf(step2()))
                        }
                        3->if(useEmptyFailure) TextChatResult.Failure(ChatFailure.FORMAT,emptyNormalCompletion=true)
                           else TextChatResult.Success("[[lx-followup:90]]")
                        else->error("unexpected step $step")
                    }
            }
            val tools=testTools(rid,turn,input,pluginDispatcher=pluginFor(rid))
            val result=tools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),transport)
            assertNull("$label must clear recoveredWriteLead",tools.recoveredWriteLead)
            if(useEmptyFailure){
                assertTrue("$label must return empty normal failure",result is TextChatResult.Failure && result.emptyNormalCompletion)
            }else{
                assertEquals("$label must keep raw tag instead of old draft","[[lx-followup:90]]",(result as TextChatResult.Success).text)
            }
        }

        // Silent write failure
        runInvalidation("failed write",{ChatToolCall("bad","agent_memory_update","""{"op":"add"}""")})
        // Pending confirmation (doubt)
        runInvalidation("pending confirmation",{ChatToolCall("pend","agent_memory_update",JSONObject()
            .put("op","add").put("category","PREFERENCE_BOUNDARY").put("about","USER")
            .put("content",input).put("quote",input).put("doubt","需要再确认").toString())})
        // Recall tool
        runInvalidation("recall",{ChatToolCall("rec","agent_recall_search","""{"query":"茉莉"}""")})
        // Plugin call
        val manifest=PluginManifest(
            id="demo-skill",name="Demo Skill",version="1.0.0",
            skills=listOf(PluginSkillSpec("s1","指南","说明","guide.md",SkillActivationMode.ON_DEMAND)),
        )
        val installed=InstalledPlugin("demo-skill",PluginSourceKind.MARKDOWN,1L,true,"sha",manifest,PluginPermissions())
        runInvalidation("plugin call",{ChatToolCall("plg",PluginHopDispatcher.READ_SKILL_TOOL,"""{"skill_ref":"demo-skill/s1"}""")},
            pluginFor={rid->
                val plan=PluginTurnPlan(
                    rid,app.cacheDir,PluginRegistry(repo),null,listOf(installed),
                    mapOf(installed.id to 1L),0L,
                    listOf(FrozenPluginSkill("${installed.id}/s1",installed,manifest.skills.first(),SkillActivationMode.ON_DEMAND,false)),
                    emptyList(),"",
                )
                PluginHopDispatcher(plan)
            })
        // Mid-turn write revocation (both pure tag and empty normal completion)
        runInvalidation("revoked mid-turn tag",{ChatToolCall("w2","agent_memory_update",writeCall(input).arguments)},revokeBeforeStep2=true)
        runInvalidation("revoked mid-turn empty",{ChatToolCall("w2","agent_memory_update",writeCall(input).arguments)},revokeBeforeStep2=true,useEmptyFailure=true)

        // Direct mid-turn revocation right before Step 1 pure tag / empty completion (no Step 2 tool).
        repo.saveMemoryTools(true,true)
        val directRole=newCaseRole()
        val directTurn=ledger.begin(directRole,input,config.id)
        var directStep=0
        val directTools=testTools(directRole,directTurn,input)
        val directRes=directTools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),
            object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=
                    when(++directStep){
                        1->TextChatResult.Success(prose,listOf(writeCall(input)))
                        2->{repo.saveMemoryTools(true,false);TextChatResult.Success("[[lx-followup:90]]")}
                        else->error("unexpected")
                    }
            })
        assertNull(directTools.recoveredWriteLead)
        assertEquals("[[lx-followup:90]]",(directRes as TextChatResult.Success).text)

        // Oversized > 16,000 char draft must be cleared instead of truncated.
        repo.saveMemoryTools(true,true)
        val overRole=newCaseRole()
        val overTurn=ledger.begin(overRole,input,config.id)
        var overStep=0
        val overTools=testTools(overRole,overTurn,input)
        val overRes=overTools.run(config,"fixture",TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",input)),outputLimit=256),
            object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=
                    when(++overStep){
                        1->TextChatResult.Success("长".repeat(16_001),listOf(writeCall(input)))
                        2->TextChatResult.Success("[[lx-followup:90]]")
                        else->error("unexpected")
                    }
            })
        assertNull(overTools.recoveredWriteLead)
        assertNull(overTools.writeLead)
        assertEquals("[[lx-followup:90]]",(overRes as TextChatResult.Success).text)
    }

    @Test fun silentWriteEndToEndEmptyNormalCompletionAndDeferredStickerTag45()=runBlocking {
        // 1) Step 0 silent write success + Step 1 emptyNormalCompletion -> recovers full prose and commits memory.
        val input1="我喜欢听雨声看书"
        val prose1="记下啦。\n\n下雨天看书最惬意了。"
        repo.saveMemoryTools(true,true)
        var s1=0
        val client1=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++s1){
                    1->TextChatResult.Success(prose1,listOf(writeCall(input1)))
                    2->TextChatResult.Failure(ChatFailure.FORMAT,emptyNormalCompletion=true)
                    else->error("unexpected step $s1")
                }
            }
        }
        val runner1=runner(client1)
        send(runner1,role.id,input1)
        idle(runner1)
        val t1=latestTurn(role.id)
        assertEquals(t1.failure.toString()+t1.failureDetail,TurnState.COMPLETED,t1.state)
        assertEquals(prose1,requireNotNull(store.message(requireNotNull(t1.assistantMessageId))).text)
        assertEquals(listOf(input1),repo.memories(role.id).map{it.text})
        assertEquals("",t1.toolActivities.single{it.tool=="agent_memory_update"}.before)

        // 2) Delayed sticker: Step 0 silent write + Step 1 pure sticker + Step 2 [[lx-followup:45]].
        ensureRole("e")
        enableFollowups("e")
        val entry=item("开心")
        val input2="下周五我想去看海"
        val prose2="记下来啦。\n\n一起期待周五。"
        val start=AppServices.companionClock()
        var s2=0
        val client2=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                syntheticCompanionStage(request)?.let{return it}
                return when(++s2){
                    1->TextChatResult.Success(prose2,listOf(writeCall(input2)))
                    2->TextChatResult.Success("",listOf(ChatToolCall("defer",SendSticker.NAME,stickerArguments(choice=entry.label))))
                    3->{
                        assertDeferredReceipt(request,"defer")
                        TextChatResult.Success("[[lx-followup:45]]")
                    }
                    else->error("unexpected step $s2")
                }
            }
        }
        val runner2=runner(client2)
        send(runner2,"e",input2)
        idle(runner2)
        val t2=latestTurn("e")
        assertSavedSticker(t2,entry,prose2,
            listOf(ReplyPart("记下来啦。",false),ReplyPart("一起期待周五。",false),ReplyPart("",false,true)))
        assertEquals(listOf(input2),repo.memories("e").map{it.text})
        assertEquals("",t2.toolActivities.single{it.tool=="agent_memory_update"}.before)
        val queued=core.queuedForRole("e").single{it.kind=="followup"}
        assertEquals("queued",queued.state)
        assertTrue(queued.notBefore-45*60_000L in start..AppServices.companionClock())
    }
}
