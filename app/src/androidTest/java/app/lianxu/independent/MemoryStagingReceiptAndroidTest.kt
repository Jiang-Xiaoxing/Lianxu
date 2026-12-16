package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

/**
 * 记忆暂存与回执的合成运行链：隔离数据库、生产 runner 与真实回复事务，全程离线合成数据。
 * 覆盖真正落库后读回、待确认与锁定保护、真撤回且原聊天保留、取消、重复回查与写入混发。
 */
class MemoryStagingReceiptAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var name:String;private lateinit var store:Store;private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault;private lateinit var scope:CoroutineScope;private lateinit var runner:ConversationRunner
    private var sequence=0
    private lateinit var respond:suspend(TextChatRequest)->TextChatResult
    private val fact="我长期喜欢桂花乌龙"
    private val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=respond(request)}

    @Before fun prepare():Unit=runBlocking {
        name="memory-stage-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store)
        store.add(listOf(Friend("a","合成角色","仅测试")),false)
        store.savePreference(MemoryRules.KEY,MemoryRules(recentRounds=40,summaryRounds=20,proactiveRecall=true,immediateWrite=true)
            .json().put("version",1).toString())
        vault=ModelVault(context,name,store)
        vault.save(ModelConfig("fake","Synthetic","custom","https://example.invalid/v1","fake",64000,4096),"synthetic-only")
        vault.setPurpose(ModelPurpose.CHAT,"fake")
        scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        runner=ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
    }
    @After fun close():Unit=runBlocking {
        scope.cancel();scope.coroutineContext[Job]?.join()
        vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db");Unit
    }

    private fun call(tool:String,args:JSONObject)=TextChatResult.Success("",listOf(ChatToolCall("call-${++sequence}",tool,args.toString())))
    private fun add(content:String,quote:String=content,doubt:String?=null)=call("agent_memory_update",JSONObject().put("op","add").put("content",content)
        .put("quote",quote).put("evidence",JSONArray().put("S1")).put("category","PREFERENCE_BOUNDARY").put("about","USER")
        .let{if(doubt==null)it else it.put("doubt",doubt)})
    private fun retract(target:String)=call("agent_memory_update",JSONObject().put("op","retract").put("target",target))
    private fun result(request:TextChatRequest,tool:String)=JSONObject(request.messages.last{it.role=="tool"&&it.name==tool}.content)
    /** 这一轮写给模型的编号表里，这条记忆的 M 编号。 */
    private fun alias(request:TextChatRequest,memoryId:String):String{
        val guide=request.messages.joinToString("\n"){it.content}
        return Regex("(M\\d+) -> ${Regex.escape(memoryId)}@").find(guide)?.groupValues?.get(1)
            ?: error("这一轮没有登记这条记忆的编号")
    }
    private suspend fun until(predicate:suspend()->Boolean)=withTimeout(20000){while(!predicate())delay(10)}
    private suspend fun send(text:String):ChatTurn{
        val count=ChatLedger(store).all().size
        withContext(Dispatchers.Main){assertTrue(runner.send("a",text){})}
        until{val turns=ChatLedger(store).all();turns.size==count+1&&turns.last().state!=TurnState.PENDING&&withContext(Dispatchers.Main){"a" !in runner.sending}}
        return ChatLedger(store).all().last()
    }
    private fun writeReceipt(turn:ChatTurn)=turn.toolActivities.single{it.tool=="agent_memory_update"}

    // ── 1. 真正落库：回执成功、能读回那条记忆 ──
    @Test fun aRealWriteComesBackAsTheStoredRow()=runBlocking{
        var note:String?=null;var sawStaged=false
        respond={request->
            if(request.messages.none{it.role=="tool"}){
                add(fact)
            }else{
                val out=result(request,"agent_memory_update")
                note=out.optString("note");sawStaged=out.getString("status")=="staged_until_reply_commit"
                assertTrue(out.getBoolean("success"))
                assertFalse("直接写入不该被标成待确认",out.has("pending_confirmation"))
                TextChatResult.Success("记住了。")
            }
        }
        val turn=send(fact)
        assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue(sawStaged)
        assertTrue("模型当时看到的是写入说明",note!!.contains("写入"))
        val memory=repo.memories("a").single{it.valid}
        assertEquals(fact,memory.text)
        val receipt=writeReceipt(turn)
        assertEquals("success",receipt.state);assertEquals("我记住了",receipt.label());assertTrue(receipt.canOpenMemory)
        assertEquals(memory.id,receipt.memoryId)
        // 读回：回执打开的就是真正落库的那一条。
        assertEquals(fact,requireNotNull(repo.read{db->repo.memory(db,"a",requireNotNull(receipt.memoryId))}).text)
    }

    // ── 2. 带疑点：只留待确认候选，回执不报“记住” ──
    @Test fun aDoubtfulWriteStaysPendingAndTheReceiptSaysSo()=runBlocking{
        var sawPending=false
        respond={request->
            if(request.messages.none{it.role=="tool"}){
                add(fact,doubt="具体哪款没听清")
            }else{
                val out=result(request,"agent_memory_update")
                sawPending=out.optBoolean("pending_confirmation",false)
                assertTrue("模型要当场知道还要确认",out.optString("note").contains("待确认"))
                assertFalse("待确认不能给出可引用的正式编号",out.has("memory_id"))
                TextChatResult.Success("我记下了大概，先跟你确认下。")
            }
        }
        val turn=send(fact)
        assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue(sawPending)
        assertTrue("待确认不能落成记忆",repo.memories("a").none{it.valid})
        val candidate=repo.candidates("a").single()
        assertEquals(fact,candidate.proposed.text);assertTrue(candidate.valid)
        val receipt=writeReceipt(turn)
        assertEquals("failed",receipt.state);assertEquals("没记住",receipt.label())
        assertEquals("这条还在待确认，没有写成记忆",receipt.detail)
        assertNull(receipt.memoryId);assertFalse(receipt.canOpenMemory)
    }

    // ── 3. 锁定记忆保持保护：人工锁定的内容不被模型改写 ──
    @Test fun aLockedMemoryKeepsItsProtectionAndItsContent()=runBlocking{
        val locked=repo.manualSave("a",null,fact,MemoryCategory.PREFERENCE_BOUNDARY,false,true,MemoryAbout.USER)
        var target:String?=null
        respond={request->
            if(request.messages.none{it.role=="tool"}){
                target=alias(request,locked.id)
                call("agent_memory_update",JSONObject().put("op","update").put("target",target)
                    .put("content","我长期喜欢茉莉白茶").put("quote",fact).put("evidence",JSONArray().put("S1"))
                    .put("category","PREFERENCE_BOUNDARY").put("about","USER"))
            }else{
                val out=result(request,"agent_memory_update")
                assertTrue("锁定内容只能先问人",out.optString("note").contains("待确认"))
                TextChatResult.Success("这件事我拿不准，先跟你确认。")
            }
        }
        val turn=send(fact)
        assertEquals(TurnState.COMPLETED,turn.state)
        val kept=repo.memories("a").single{it.id==locked.id}
        assertEquals("锁定内容保持原样",fact,kept.text);assertTrue(kept.locked)
        assertEquals("候选留给人确认",locked.id,repo.candidates("a").single().targetId)
        val receipt=writeReceipt(turn)
        assertNotEquals("success",receipt.state);assertFalse(receipt.canOpenMemory)
        assertEquals("没记住",receipt.label())
    }

    // ── 4. 真撤回：记忆删掉、原聊天保留、回执按已撤回结算 ──
    @Test fun aRealRetractWithdrawsTheMemoryAndKeepsTheChat()=runBlocking{
        var step=0
        respond={request->if(step++==0)add(fact)else TextChatResult.Success("记住了。")}
        val seed=send(fact)
        assertEquals(TurnState.COMPLETED,seed.state)
        val memory=repo.memories("a").single{it.valid}
        val said="别再记着「$fact」这件事了，那条不算"
        var target:String?=null
        respond={request->
            if(request.messages.none{it.role=="tool"}){
                target=alias(request,memory.id);retract(requireNotNull(target))
            }else{
                val out=result(request,"agent_memory_update")
                assertTrue(out.getBoolean("success"))
                assertTrue("撤回不能说成写入",out.optString("note").contains("撤掉"))
                TextChatResult.Success("好，这条我不记着了。")
            }
        }
        val turn=send(said)
        assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue("真的撤掉了这条记忆",repo.memories("a").none{it.id==memory.id})
        assertEquals("原聊天仍然保留",said,store.message(turn.userMessageId)?.text)
        assertFalse(store.message(turn.userMessageId)!!.deleted)
        val receipt=writeReceipt(turn)
        assertEquals(ChatToolActivity.RETRACTED,receipt.state)
        assertEquals("这条不记了",receipt.label())
        assertNull("撤回后没有可打开的旧记录",receipt.memoryId)
        assertFalse(receipt.canOpenMemory)
        // 不计作新写入。
        val strip=ReplyReceipt(emptyList(),listOf(receipt),emptyList(),emptyList())
        assertEquals("这条不记了",strip.summary);assertEquals(0,strip.saved)
        // 现有历史回执与备份仍然合法。
        val backup=ChatToolJournal.forBackup(Gson().toJson(turn.toolActivities),emptySet(),setOf(turn.userMessageId,turn.assistantMessageId?:0L))
        ChatToolJournal.validateBackup(backup,emptySet(),setOf(turn.userMessageId,turn.assistantMessageId?:0L))
        assertTrue(backup.contains(ChatToolActivity.RETRACTED))
        // 上一轮写入的回执仍能读回当时那条（现在已删，读回会说是已删除）。
        assertEquals("这条记忆已删除",when(val peek=memoryPeekOf(repo.read{db->repo.memory(db,"a",memory.id)})){ChatMemoryPeek.Deleted->"这条记忆已删除";else->"?"})
    }

    // ── 5. 取消：回话没完成，暂存一律不算 ──
    @Test fun aCancelledReplyNeverLandsTheStagedWrite()=runBlocking{
        var step=0
        respond={request->if(step++==0)add(fact)else TextChatResult.Failure(ChatFailure.NETWORK)}
        val turn=send(fact)
        assertEquals(TurnState.FAILED,turn.state)
        assertTrue(repo.memories("a").none{it.valid})
        val receipt=writeReceipt(turn)
        assertEquals("failed",receipt.state);assertEquals("没记住",receipt.label())
        assertEquals("回话没完成，这条没存下",receipt.detail);assertFalse(receipt.canOpenMemory)
    }

    // ── 6. 重复回查：第二次跳过，不冒充命中也不冒充失败 ──
    @Test fun aRepeatedRecallIsSkippedWithoutPollutingTheRealHit()=runBlocking{
        // 先有一段真聊过的记录，第一次检索才真的有命中可回。
        run {
            val ledger=ChatLedger(store)
            val old=ledger.begin("a","上次说的桂花乌龙","fake")
            ledger.finish(old.id,old.attempt,"记得，桂花乌龙那家店。")
        }
        var duplicate:JSONObject?=null
        respond={request->
            if(request.messages.none{it.role=="tool"}){
                val query=JSONObject().put("query","桂花乌龙")
                TextChatResult.Success("",listOf(
                    ChatToolCall("h1","agent_history_search",query.toString()),
                    ChatToolCall("h2","agent_history_search",query.toString())))
            }else{
                duplicate=JSONObject(request.messages.filter{it.role=="tool"}.last().content)
                TextChatResult.Success("我记得。")
            }
        }
        val turn=send("你还记得桂花乌龙吗")
        assertEquals(TurnState.COMPLETED,turn.state)
        val receipts=turn.toolActivities.filter{it.tool=="agent_history_search"}
        assertEquals(2,receipts.size)
        assertEquals("states="+receipts.map{it.state+" / "+it.title+" / "+it.detail},1,receipts.count{it.state=="success"})
        val hit=receipts.first{it.state=="success"}
        val skipped=receipts.first{it.state==ChatToolActivity.SKIPPED}
        assertEquals("想起来了",hit.label())
        assertEquals("没有重复查",skipped.label())
        assertEquals("跳过不挂解释小字","",skipped.detail)
        assertNull("跳过没有详情可点",skipped.recallRefs)
        assertFalse("跳过没有可打开的记录",skipped.canOpenMemory)
        val group=recallReceiptGroups(receipts).values.distinct().single()
        assertEquals("重复跳过不污染同组真实命中","想起来了",group.label())
        assertTrue(group.succeeded);assertFalse(group.hasFailure)
        assertEquals(true,duplicate!!.optBoolean("query_duplicate"))
        assertEquals("already_checked",duplicate!!.getString("status"))
    }

    // ── 7. 写入与表情同批：两件事都真的发生，模型看到写入的实际说明 ──
    @Test fun aWriteAndAStickerInOneBatchBothLand()=runBlocking{
        assertTrue(Stickers.add(store,StickerFixtures.stillGif.inputStream()))
        assertTrue(Stickers.update(store.writableDatabase,Stickers.list(store.readableDatabase).single(),"点头"))
        var note:String?=null
        respond={request->
            if(request.messages.none{it.role=="tool"}){
                TextChatResult.Success("",listOf(
                    ChatToolCall("add","agent_memory_update",JSONObject().put("op","add").put("content",fact)
                        .put("quote",fact).put("evidence",JSONArray().put("S1"))
                        .put("category","PREFERENCE_BOUNDARY").put("about","USER").toString()),
                    ChatToolCall("sticker",SendSticker.NAME,"""{"segments":[{"type":"sticker","id":"S1"}]}""")))
            }else{
                note=result(request,"agent_memory_update").optString("note")
                TextChatResult.Success("记着呢。")
            }
        }
        val turn=send(fact)
        assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue("同一批里的写入仍然落库",repo.memories("a").any{it.valid&&it.text==fact})
        assertTrue("同一批里的表情仍然发出",requireNotNull(store.message(requireNotNull(turn.assistantMessageId))).sticker!=null)
        // 写入与表情同一批时一次说完；回执照常读回那条写入的真实状态。
        val receipt=writeReceipt(turn)
        assertEquals("success",receipt.state);assertTrue(receipt.canOpenMemory)
    }
}
