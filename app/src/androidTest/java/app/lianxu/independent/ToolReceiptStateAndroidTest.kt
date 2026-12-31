package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.util.concurrent.atomic.AtomicInteger

/**
 * 工具回执在完成后的真实状态与顺序：只在回复事务提交后变成功，失败/取消如实未保存；
 * 读、写、多次调用都不重复写入；重开数据库后状态和思考位置不变。
 */
class ToolReceiptStateAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store;private lateinit var repo:ProcessingRepository;private lateinit var vault:ModelVault
    private lateinit var name:String;private lateinit var scope:CoroutineScope
    private val replyCalls=AtomicInteger()

    @Before fun prepare()=runBlocking{
        name="tool-receipt-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store);vault=ModelVault(context,name)
        store.add(listOf(Friend("a","合成甲","只属于角色设定的简介")),false)
        vault.save(ModelConfig("fake","合成模型","custom","https://example.invalid/v1","fake-model",64000,4096),"synthetic-only")
        vault.setPurpose(ModelPurpose.CHAT,"fake");scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        replyCalls.set(0)
    }
    @After fun close(){runBlocking{scope.cancel();scope.coroutineContext[Job]?.join()};vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db")}

    private fun runner(onSettled: suspend () -> Unit = {}, reply:suspend(TextChatRequest)->TextChatResult):ConversationRunner{
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            replyCalls.incrementAndGet()
            return reply(request)
        }}
        return ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{}, settled = onSettled)
    }
    private fun toolRoundSeen(request:TextChatRequest)=request.messages.any{it.role=="tool"}
    private fun writeCall(id:String)=ChatToolCall(id,"agent_memory_update",
        """{"op":"add","target":"","category":"PREFERENCE_BOUNDARY","about":"USER","content":"喜欢吃意大利面","evidence":["S1"]}""")
    private suspend fun done():ChatTurn=withTimeout(15000){while(true){val t=ChatLedger(store).all().lastOrNull();if(t!=null&&t.state!=TurnState.PENDING)return@withTimeout t;delay(10)};error("unreachable")}
    private suspend fun idle(r:ConversationRunner){withTimeout(15000){while("a" in r.sending)delay(10)}}

    @Test fun thinkingPromptStaysInTailSystemOnly()=runBlocking{
        val input="那你记一下，我喜欢吃意大利面";var count=0
        val r=runner{request->
            count++
            val user=request.messages.last{it.role=="user"}
            assertEquals(input,user.content);assertEquals(0,user.sourcePrefix)
            assertTrue(request.messages[request.messages.indexOf(user)-1].let{it.role=="system"&&it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")})
            assertTrue(request.messages.none{it.turnContext||it.thinkingContext})
            assertTrue(request.messages.first().content.contains("[思考语言]"))
            assertEquals(1,request.messages.sumOf{m->Regex.fromLiteral("[思考语言]").findAll(m.content).count()})
            if(!toolRoundSeen(request))TextChatResult.Success("",listOf(writeCall("cn")),displayReasoning="先记下来。") else TextChatResult.Success("记好了。",displayReasoning="再回应。")
        }
        assertTrue(r.send("a",input){});idle(r);assertEquals(TurnState.COMPLETED,done().state);assertEquals(2,count)
        assertEquals(input,store.messages().single{it.mine}.text)
        store.messages().forEach{assertFalse(it.text.contains("[思考语言]"));assertFalse(it.displayReasoning.contains("[思考语言]"))}
        assertFalse(done().toolActivities.toString().contains("[思考语言]"))
    }
    @Test fun aCommittedWriteShowsSavedAndKeepsItsThinkingOffset()=runBlocking{
        // Read the committed turn before the runner releases the role lock.
        val firstCommit = CompletableDeferred<ChatTurn>()
        val r=runner(onSettled = {
            ChatLedger(store).all().lastOrNull()?.takeIf { it.state == TurnState.COMPLETED }
                ?.let { firstCommit.complete(it) }
        }) { request ->
            if(!toolRoundSeen(request))TextChatResult.Success("",listOf(writeCall("stage")),displayReasoning="先想一想。")
            else TextChatResult.Success("记下了，意面我也爱吃。",displayReasoning="然后再说。")
        }
        assertTrue(r.send("a","那你记一下，我喜欢吃意大利面"){})
        val first = withTimeout(15000) { firstCommit.await() }
        val firstWrite = first.toolActivities.single { it.tool == "agent_memory_update" }
        assertEquals("success", firstWrite.state)
        assertNotNull(firstWrite.memoryId)
        idle(r)
        val turn=done()
        assertEquals(first.id, turn.id)
        assertEquals(firstWrite, turn.toolActivities.single { it.tool == "agent_memory_update" })
        assertEquals(TurnState.COMPLETED,turn.state)
        val activity=turn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",activity.state);assertEquals("",activity.detail)
        assertEquals("我记住了",activity.label())
        assertEquals("回执要记住它出现时的思考位置","先想一想。".length,activity.reasoningAt)
        assertTrue("新回执必须带位置标记",activity.reasoningKnown)
        val message=store.messages().single{!it.mine}
        assertEquals("先想一想。然后再说。",message.displayReasoning)
        val stored=repo.memories("a").single()
        assertEquals("回执要指向真正写入的那条记录",stored.id,activity.memoryId)
        assertNotNull("暂存回执要留下提交时回查的凭据",activity.operation)
        assertTrue(activity.canOpenMemory)
        // 重开数据库：不重复、不回到暂存、关联还在。
        store.close();store=Store(context,"$name.db");repo=ProcessingRepository(store)
        val reopened=ChatLedger(store).all().single()
        val again=reopened.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("success",again.state);assertEquals(activity.reasoningAt,again.reasoningAt)
        assertEquals(stored.id,again.memoryId);assertTrue(again.canOpenMemory)
        assertEquals(1,repo.memories("a").size)
    }

    @Test fun aFailedReplyLeavesTheStagedWriteHonestlyUnsaved()=runBlocking{
        val r=runner{request->
            if(!toolRoundSeen(request))TextChatResult.Success("",listOf(writeCall("stage")),displayReasoning="先想一想。")
            else TextChatResult.Failure(ChatFailure.NETWORK)
        }
        assertTrue(r.send("a","那你记一下，我喜欢吃意大利面"){});idle(r);val turn=done()
        assertEquals(TurnState.FAILED,turn.state)
        val activity=turn.toolActivities.single{it.tool=="agent_memory_update"}
        assertEquals("failed",activity.state);assertEquals("没记住",activity.label())
        assertEquals("回话没完成，这条没存下",activity.detail)
        assertNull("没保存的胶囊不能链到任何记录",activity.memoryId)
        assertFalse("失败或取消的胶囊不能点开",activity.canOpenMemory)
        assertTrue(repo.memories("a").isEmpty())
    }

    @Test fun readsAndMultipleWritesKeepCallOrderAndOffsets()=runBlocking{
        val r=runner{request->
            val tools=toolRoundSeen(request)
            when{
                !tools->TextChatResult.Success("",listOf(
                    ChatToolCall("read","agent_recall_search","""{"query":"意面"}"""),
                    writeCall("stage1")),displayReasoning="先查一下。")
                else->TextChatResult.Success("查过了，也记下了。",displayReasoning="再写一条。")
            }
        }
        assertTrue(r.send("a","帮我回忆一下意面，再记一笔"){});idle(r);val turn=done()
        assertEquals(TurnState.COMPLETED,turn.state)
        val activities=turn.toolActivities
        assertEquals(2,activities.size)
        assertEquals("agent_recall_search",activities[0].tool);assertEquals("agent_memory_update",activities[1].tool)
        assertEquals("同一次请求发出的回执位置相同","先查一下。".length,activities[0].reasoningAt)
        assertEquals("先查一下。".length,activities[1].reasoningAt)
        assertEquals(1,repo.memories("a").size)
        // 多次读取不回写、不多记。
        repeat(3){ChatLedger(store).all()}
        assertEquals(1,repo.memories("a").size)
        assertEquals(2,ChatLedger(store).all().single().toolActivities.size)
    }

    @Test fun anEmptyMemoryReadIsReportedAsNotFoundInsteadOfASuccess(){
        runBlocking{
            ChatLedger(store).let{val t=it.begin("a","随便聊聊","fake");it.finish(t.id,1,"好啊")}
            val r=runner{request->
                if(!toolRoundSeen(request))TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","""{"query":"完全不存在的事"}""")),displayReasoning="翻一下。")
                else TextChatResult.Success("没找到。",displayReasoning="空的。")
            }
            assertTrue(r.send("a","你还记得完全不存在的事吗"){});idle(r);val done=done()
            val activity=done.toolActivities.single{it.tool=="agent_recall_search"}
            assertEquals("failed",activity.state);assertEquals("没想起来",activity.label())
            assertEquals("真没命中只留一颗，不挂解释小字","",activity.detail)
            assertEquals("翻一下。".length,activity.reasoningAt)
        }
    }

    @Test fun readingTheLedgerRepeatedlyDoesNotDuplicateReceiptsOrMemories(){
        runBlocking{
            val r=runner{request->
                if(!toolRoundSeen(request))TextChatResult.Success("",listOf(writeCall("stage")),displayReasoning="第一轮。")
                else TextChatResult.Success("记下了。",displayReasoning="第二轮。")
            }
            assertTrue(r.send("a","记一下我喜欢吃意大利面"){});idle(r)
            val first=done();assertEquals(1,first.toolActivities.size)
            repeat(3){val again=ChatLedger(store).all().single();assertEquals(1,again.toolActivities.size);assertEquals("success",again.toolActivities.single().state)}
            assertEquals(1,repo.memories("a").size)
        }
    }

    /**
     * 一次调用改已有记忆：回执仍链到同一条记录，展开读到的是改完后的内容。
     * 从真实 runner 发出 update 工具调用，沿用本轮已投递的 M 编号和来源证据，
     * 不手工拼接私有暂存格式；回复事务提交后再核对链接、版本和幂等结算。
     */
    @Test fun anUpdateLinksToTheSameRowAndKeepsItsNewText()=runBlocking{
        val add=runner{request->
            if(!toolRoundSeen(request))TextChatResult.Success("",listOf(ChatToolCall("add","agent_memory_update",
                """{"op":"add","target":"","category":"PREFERENCE_BOUNDARY","about":"USER","content":"用户叫小周。","evidence":["S1"]}""")),displayReasoning="先记。")
            else TextChatResult.Success("记住了。",displayReasoning="说完。")
        }
        assertTrue(add.send("a","记一下我叫小周"){});idle(add)
        assertEquals(TurnState.COMPLETED,done().state)
        val original=repo.memories("a").single()
        val ledger=ChatLedger(store)
        val update=runner{request->
            if(!toolRoundSeen(request))TextChatResult.Success("",listOf(ChatToolCall("upd","agent_memory_update",
                """{"op":"update","target":"M1","category":"PREFERENCE_BOUNDARY","about":"USER","content":"用户改名叫小周了。","evidence":["S1"]}""")),displayReasoning="再记。")
            else TextChatResult.Success("好",displayReasoning="改完。")
        }
        assertTrue(update.send("a","我改名叫小周了"){});idle(update)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        val updated=repo.memories("a").single()
        assertEquals("改的是同一条记录",original.id,updated.id)
        assertEquals("用户改名叫小周了。",updated.text)
        assertEquals(2,updated.version)
        val receipt=ChatLedger(store).activities(turn.id).single()
        assertEquals("update 也要链到同一条记录",original.id,receipt.memoryId)
        assertEquals("success",receipt.state);assertTrue(receipt.canOpenMemory)
        // 再结算一次仍保持成功与原有链接，不重复改写。
        ChatLedger(store).settleActivities(turn.id,turn.attempt,true,false,true)
        val settled=ChatLedger(store).activities(turn.id).single()
        assertEquals("success",settled.state)
        assertEquals(original.id,settled.memoryId)
        assertTrue(settled.canOpenMemory)
        assertEquals("重复结算不再次升版",2,repo.memories("a").single().version)
        assertEquals("展开读的是当前行","用户改名叫小周了。",repo.memory(store.readableDatabase,"a",original.id)?.text)
        // 提交没发生时同一条暂存只能算没存下，不能点开。
        val draft=ledger.begin("a","再改一次","fake")
        repo.tx{db->ChatToolJournal.put(db,draft.id,ChatToolActivity("draft",draft.attempt,"我记住了","staged",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="draft-op"))}
        repo.tx{db->ChatToolJournal.settle(db,draft.id,draft.attempt,false,false,false)}
        val unsaved=ChatLedger(store).activities(draft.id).single()
        assertEquals("failed",unsaved.state);assertEquals("没记住",unsaved.label())
        assertFalse(unsaved.canOpenMemory);assertNull(unsaved.memoryId)
    }

    @Test fun correctedCategoryRetryLandsAndHidesOnlyDisplayedFailure()=runBlocking{
        val input="我下周三要去体检"
        fun call(id:String,category:String)=ChatToolCall(id,"agent_memory_update",JSONObject()
            .put("op","add").put("target","").put("category",category).put("about","USER")
            .put("content","用户下周三要去体检").put("quote","下周三要去体检")
            .put("evidence",org.json.JSONArray().put("S1")).toString())
        var step=0
        val r=runner { request ->
            when(step++){
                0 -> {
                    assertTrue(request.tools.any{toolNameOf(it)=="agent_memory_update"})
                    TextChatResult.Success("",listOf(call("bad","HEALTH")),displayReasoning="先记下来。")
                }
                1 -> {
                    val bad=JSONObject(request.messages.last{it.role=="tool"&&it.toolCallId=="bad"}.content)
                    assertEquals(false,bad.getBoolean("success"))
                    val problems=bad.getJSONArray("problems")
                    assertEquals("category",problems.getJSONObject(0).getString("field"))
                    TextChatResult.Success("",listOf(call("good","COMMITMENT_OPEN")),displayReasoning="再试一次。")
                }
                else -> {
                    val good=JSONObject(request.messages.last{it.role=="tool"&&it.toolCallId=="good"}.content)
                    assertEquals(true,good.getBoolean("success"))
                    assertEquals("staged_until_reply_commit",good.getString("status"))
                    TextChatResult.Success("记好了。",displayReasoning="说完。")
                }
            }
        }
        assertTrue(r.send("a",input){});idle(r)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        val memory=repo.memories("a").single()
        assertEquals("用户下周三要去体检",memory.text)
        val writes=turn.toolActivities.filter{it.tool=="agent_memory_update"}
        assertEquals(2,writes.size)
        val failed=writes[0];val landed=writes[1]
        assertEquals("failed",failed.state);assertEquals("没记住",failed.label())
        assertTrue(failed.detail.isNotBlank());assertNull(failed.memoryId);assertFalse(failed.canOpenMemory)
        val digest=requireNotNull(landed.operation)
        assertEquals(ChatToolActivity.PARAM_ERROR_WRITE,failed.operation)
        assertTrue(failed.operation!!.length<=200)
        assertEquals("success",landed.state);assertEquals(memory.id,landed.memoryId);assertTrue(landed.canOpenMemory)
        val raw=requireNotNull(preferenceText(store.readableDatabase,ChatToolJournal.key(turn.id)))
        val backup=ChatToolJournal.forBackup(raw,setOf(memory.id))
        ChatToolJournal.validateBackup(backup,setOf(memory.id))
        val backupRows=ChatToolJournal.rows(backup)
        val backupFailed=backupRows.first{it.state=="failed"}
        assertEquals("failed",backupFailed.state)
        assertEquals(ChatToolActivity.PARAM_ERROR_WRITE,backupFailed.operation)
        assertEquals(failed.detail,backupFailed.detail)
        assertEquals(digest,backupRows.first{it.state=="success"}.operation)
        val receipt=ReplyReceipt(emptyList(),replyReceiptWrites(turn.toolActivities),emptyList(),emptyList())
        assertEquals(1,receipt.writes.size)
        assertEquals("success",receipt.writes.single().state)
        assertEquals(memory.id,receipt.writes.single().memoryId)
        assertEquals("记下了 1 件事",receipt.summary)
    }

    @Test fun parameterErrorRetryWithEditedWordingShowsOnlySuccessReceipt()=runBlocking{
        val input="我下周三要去体检"
        fun call(id:String,category:String,content:String)=ChatToolCall(id,"agent_memory_update",JSONObject()
            .put("op","add").put("target","").put("category",category).put("about","USER")
            .put("content",content).put("quote","下周三要去体检")
            .put("evidence",org.json.JSONArray().put("S1")).toString())
        var step=0
        val r=runner { request ->
            when(step++){
                0 -> TextChatResult.Success("",listOf(call("bad","HEALTH","原写法下周三要去体检")),displayReasoning="先记下来。")
                1 -> {
                    val bad=JSONObject(request.messages.last{it.role=="tool"&&it.toolCallId=="bad"}.content)
                    assertEquals("category",bad.getJSONArray("problems").getJSONObject(0).getString("field"))
                    TextChatResult.Success("",listOf(call("good","COMMITMENT_OPEN","改了几个字下周三要去体检")),displayReasoning="改一下再记。")
                }
                else -> TextChatResult.Success("记好了。",displayReasoning="说完。")
            }
        }
        assertTrue(r.send("a",input){});idle(r)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        val writes=turn.toolActivities.filter{it.tool=="agent_memory_update"}
        assertEquals(2,writes.size)
        assertEquals("failed",writes[0].state);assertEquals(ChatToolActivity.PARAM_ERROR_WRITE,writes[0].operation)
        assertEquals("success",writes[1].state);assertNotNull(writes[1].memoryId)
        val receipt=ReplyReceipt(emptyList(),replyReceiptWrites(turn.toolActivities),emptyList(),emptyList())
        assertEquals(listOf("success"),receipt.writes.map{it.state})
        assertEquals("记下了 1 件事",receipt.summary)
        assertEquals("改了几个字下周三要去体检",repo.memories("a").single().text)
    }

    @Test fun unrelatedSuccessfulWriteLeavesFailedWriteAsNotRemembered()=runBlocking{
        val input="我下周三要去体检，也喜欢吃意大利面"
        fun add(id:String,category:String,content:String,quote:String)=ChatToolCall(id,"agent_memory_update",JSONObject()
            .put("op","add").put("target","").put("category",category).put("about","USER")
            .put("content",content).put("quote",quote).put("evidence",org.json.JSONArray().put("S1")).toString())
        var step=0
        val r=runner { request ->
            when(step++){
                0 -> TextChatResult.Success("",listOf(add("bad","HEALTH","用户下周三要去体检","下周三要去体检")),displayReasoning="先记下来。")
                1 -> {
                    val bad=JSONObject(request.messages.last{it.role=="tool"&&it.toolCallId=="bad"}.content)
                    assertEquals("category",bad.getJSONArray("problems").getJSONObject(0).getString("field"))
                    TextChatResult.Success("",listOf(add("other","PREFERENCE_BOUNDARY","用户喜欢吃意大利面","喜欢吃意大利面")),displayReasoning="记另一件。")
                }
                else -> TextChatResult.Success("记好了。",displayReasoning="说完。")
            }
        }
        assertTrue(r.send("a",input){});idle(r)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        val writes=turn.toolActivities.filter{it.tool=="agent_memory_update"}
        assertEquals(2,writes.size)
        val failed=writes[0];val other=writes[1]
        assertEquals("failed",failed.state);assertEquals("没记住",failed.label())
        assertEquals(ChatToolActivity.PARAM_ERROR_WRITE,failed.operation)
        assertEquals("success",other.state);assertNotNull(other.memoryId)
        val receipt=ReplyReceipt(emptyList(),replyReceiptWrites(turn.toolActivities),emptyList(),emptyList())
        assertEquals(listOf("success"),receipt.writes.map{it.state})
        assertEquals("记下了 1 件事",receipt.summary)
        assertEquals(setOf(ChatToolActivity.PARAM_ERROR_WRITE),ChatToolJournal.read(store.readableDatabase,turn.id).filter{it.tool=="agent_memory_update"&&it.state=="failed"}.map{it.operation}.toSet())
    }

    @Test fun pendingConfirmationRetryDoesNotHideFailedWrite()=runBlocking{
        val input="我下周三要去体检"
        fun call(id:String,category:String)=ChatToolCall(id,"agent_memory_update",JSONObject()
            .put("op","add").put("target","").put("category",category).put("about","USER")
            .put("content","用户下周三要去体检").put("quote","下周三要去体检")
            .put("evidence",org.json.JSONArray().put("S1")).put("doubt","日期还没完全听清").toString())
        var step=0
        val r=runner { request ->
            when(step++){
                0 -> TextChatResult.Success("",listOf(call("bad","HEALTH")),displayReasoning="先记下来。")
                1 -> {
                    val bad=JSONObject(request.messages.last{it.role=="tool"&&it.toolCallId=="bad"}.content)
                    assertEquals("category",bad.getJSONArray("problems").getJSONObject(0).getString("field"))
                    TextChatResult.Success("",listOf(call("pending","COMMITMENT_OPEN")),displayReasoning="再试一次。")
                }
                else -> {
                    val pending=JSONObject(request.messages.last{it.role=="tool"&&it.toolCallId=="pending"}.content)
                    assertEquals(true,pending.getBoolean("success"))
                    assertEquals("staged_until_reply_commit",pending.getString("status"))
                    assertEquals(true,pending.getBoolean("pending_confirmation"))
                    TextChatResult.Success("先等你确认。",displayReasoning="说完。")
                }
            }
        }
        assertTrue(r.send("a",input){});idle(r)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue(repo.memories("a").isEmpty())
        val writes=turn.toolActivities.filter{it.tool=="agent_memory_update"}
        assertEquals(2,writes.size)
        val failed=writes[0];val pending=writes[1]
        assertEquals(ChatToolActivity.PARAM_ERROR_WRITE,failed.operation)
        assertEquals("failed",failed.state);assertEquals("没记住",failed.label())
        assertTrue(writes.none{it.operation?.startsWith(ChatToolActivity.RETRIED_WRITE_PREFIX)==true})
        assertEquals("failed",pending.state);assertEquals("没记住",pending.label())
        assertEquals("这条还在待确认，没有写成记忆",pending.detail)
        val receipt=ReplyReceipt(emptyList(),replyReceiptWrites(turn.toolActivities),emptyList(),emptyList())
        assertEquals(1,receipt.writes.size)
        assertEquals("failed",receipt.writes.single().state)
        assertEquals("没记住",receipt.writes.single().label())
        assertEquals("这条还在待确认，没有写成记忆",receipt.writes.single().detail)
        assertNotEquals("记下了 1 件事",receipt.summary)
    }

    @Test fun memoryWriteDefinitionHintFollowsOfferedRecallTools()=runBlocking{
        val descriptions=mutableListOf<String>()
        suspend fun capture(recall:Boolean){
            repo.saveMemoryTools(recall,true)
            var step=0
            val r=runner { request ->
                if(step==0){
                    val tool=request.tools.first{toolNameOf(it)=="agent_memory_update"}
                    @Suppress("UNCHECKED_CAST")
                    val fn=tool["function"] as Map<String,Any>
                    descriptions+=fn["description"].toString()
                }
                when(step++){
                    0 -> TextChatResult.Success("",listOf(writeCall("stage-$recall")),displayReasoning="先记下来。")
                    else -> TextChatResult.Success("记好了。",displayReasoning="再说。")
                }
            }
            assertTrue(r.send("a","我喜欢吃意大利面"){});idle(r)
        }
        capture(true)
        capture(false)
        assertEquals(2,descriptions.size)
        assertTrue("拿不准是否记过，先查记忆。" in descriptions[0])
        assertFalse("拿不准是否记过，先查记忆。" in descriptions[1])
        val base="依据可见的用户原话写记忆，随回复提交，保留人工保护。先对照已有记忆和 M 编号，相同就跳过，有变化用原编号 update，新增事实用 add。"
        assertTrue(base in descriptions[1])
    }
}
