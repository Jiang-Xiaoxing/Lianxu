package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*

/**
 * 记忆已经在本轮参考资料里时再回查：工具结果不能是空页，要带编号说明“已在上方参考资料中”，
 * 胶囊显示“想起来了”；真没命中才显示一颗“没想起来”，下面不挂解释小字。
 */
class RecallDedupReceiptAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store;private lateinit var repo:ProcessingRepository;private lateinit var vault:ModelVault
    private lateinit var name:String;private lateinit var scope:CoroutineScope

    @Before fun prepare()=runBlocking{
        name="recall-dedup-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store);vault=ModelVault(context,name)
        store.add(listOf(Friend("a","合成甲","只属于角色设定的简介")),false)
        vault.save(ModelConfig("fake","合成模型","custom","https://example.invalid/v1","fake-model",64000,4096),"synthetic-only")
        vault.setPurpose(ModelPurpose.CHAT,"fake");scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true,proactiveRecall=true))
    }
    @After fun close(){runBlocking{scope.cancel();scope.coroutineContext[Job]?.join()};vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db")}

    private fun runner(reply:suspend(TextChatRequest)->TextChatResult):ConversationRunner{
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            syntheticCompanionStage(request)?.let{return it}
            return reply(request)
        }}
        return ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{},{})
    }
    private suspend fun done():ChatTurn=withTimeout(20000){while(true){val t=ChatLedger(store).all().lastOrNull();if(t!=null&&t.state!=TurnState.PENDING)return@withTimeout t;delay(10)};error("unreachable")}
    private suspend fun idle(r:ConversationRunner){withTimeout(20000){while("a" in r.sending)delay(10)}}
    private fun addCall()=ChatToolCall("add","agent_memory_update",
        """{"op":"add","target":"","category":"PREFERENCE_BOUNDARY","about":"USER","content":"用户喜欢吃意大利面。","evidence":["S1"]}""")

    @Test fun aMemoryAlreadyInTheReferenceComesBackNamedAndThePillSaysRemembered()=runBlocking{
        val first=runner{request->
            if(request.messages.none{it.role=="tool"})TextChatResult.Success("",listOf(addCall()),displayReasoning="先记。")
            else TextChatResult.Success("记住了。",displayReasoning="说完。")
        }
        assertTrue(first.send("a","记一下，我喜欢吃意大利面"){});idle(first)
        assertEquals(TurnState.COMPLETED,done().state)
        val stored=repo.memories("a").single()

        var readResult:String?=null
        var idSeenInReference=false
        val second=runner{request->
            val tools=request.messages.filter{it.role=="tool"}
            if(tools.isEmpty()){
                idSeenInReference=stored.id in request.messages.flatMap{it.memoryIds}
                TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","""{"query":"意大利面"}""")),displayReasoning="先找。")
            }else{
                readResult=tools[0].content
                TextChatResult.Success("记得，你最喜欢吃意大利面。",displayReasoning="找到了。")
            }
        }
        assertTrue(second.send("a","你还记得我最喜欢吃什么吗"){});idle(second)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue("这条记忆应该已经在本轮参考资料里，才能验到去重",idSeenInReference)
        val raw=requireNotNull(readResult)
        assertTrue("回查不能返回空列表：$raw",raw.contains("已在上方参考资料中"))
        assertTrue("去重不是没找到：$raw",raw.contains("already_in_context"))
        val parsed=JSONObject(raw)
        assertTrue("命中的记忆要带编号",parsed.getJSONArray("results").getJSONObject(0).getString("content").startsWith("tool-"))
        val receipt=turn.toolActivities.single{it.tool=="agent_recall_search"}
        assertEquals("success",receipt.state)
        assertEquals("想起来了",receipt.label())
        assertTrue("想起来了不能挂“没找到”小字",receipt.detail.isBlank())
    }

    @Test fun aRealMissShowsOneCleanNotFoundPill()=runBlocking{
        val r=runner{request->
            if(request.messages.none{it.role=="tool"})TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","""{"query":"完全不存在的事"}""")),displayReasoning="翻一下。")
            else TextChatResult.Success("好像没有。",displayReasoning="空的。")
        }
        assertTrue(r.send("a","你还记得完全不存在的事吗"){});idle(r)
        val turn=done()
        val receipt=turn.toolActivities.single()
        assertEquals("failed",receipt.state);assertEquals("没想起来",receipt.label())
        assertEquals("只显示一颗没想起来，下面不挂小字","",receipt.detail)
    }
    @Test fun simultaneousCallsShareOnlyDisplayGroupAndTheNextTurnHasANewOne()=runBlocking{
        val r=runner{request->
            if(request.messages.none{it.role=="tool"})TextChatResult.Success("",listOf(
                ChatToolCall("read-a","agent_recall_search","""{"query":"合成甲查询"}"""),
                ChatToolCall("read-b","agent_recall_search","""{"query":"合成乙查询"}""")))
            else TextChatResult.Success("没有找到。")
        }
        assertTrue(r.send("a","第一次合成回想"){});idle(r)
        val first=done();assertEquals(TurnState.COMPLETED,first.state)
        assertEquals(2,first.toolActivities.size)
        val firstGroup=first.toolActivities.first().recallGroup;assertNotNull(firstGroup)
        assertTrue(first.toolActivities.all{it.recallGroup==firstGroup&&it.state=="failed"&&it.detail.isBlank()})
        assertTrue(r.send("a","第二次合成回想"){});idle(r)
        val second=done();assertEquals(TurnState.COMPLETED,second.state)
        assertEquals(2,second.toolActivities.size)
        val secondGroup=second.toolActivities.first().recallGroup;assertNotNull(secondGroup)
        assertNotEquals(firstGroup,secondGroup)
        assertTrue(second.toolActivities.all{it.recallGroup==secondGroup})
    }
    @Test fun twoModelResponsesWithoutThinkingStayInSeparateDisplayGroups()=runBlocking{
        val r=runner{request->when(request.messages.count{it.role=="tool"}){
            0->TextChatResult.Success("",listOf(ChatToolCall("read-a","agent_recall_search","""{"query":"第一查询"}""")))
            1->TextChatResult.Success("",listOf(ChatToolCall("read-b","agent_recall_search","""{"query":"第二查询"}""")))
            else->TextChatResult.Success("没有找到。")
        }}
        assertTrue(r.send("a","两次合成回想"){});idle(r)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        val rows=turn.toolActivities;assertEquals(2,rows.size)
        assertEquals(rows[0].reasoningAt,rows[1].reasoningAt)
        assertNotNull(rows[0].recallGroup);assertNotNull(rows[1].recallGroup)
        assertNotEquals(rows[0].recallGroup,rows[1].recallGroup)
    }
    @Test fun actualToolLoopRetainsEightDeduplicatedChatHitsAndTheirMemoryContent()=runBlocking{
        val ledger=ChatLedger(store)
        val originals=(1..8).map{"听雨合成线索，第${it}次聊天。"}
        originals.forEach{text->val turn=ledger.begin("a",text,"fake");assertTrue(ledger.finish(turn.id,turn.attempt,"合成回答"))}
        val memory=repo.manualSave("a",null,"听雨合成线索是共同回忆。".repeat(50),MemoryCategory.STATE_FACT,false,false,MemoryAbout.USER)
        var rawHistory:String?=null
        val r=runner{request->
            if(request.messages.none{it.role=="tool"})TextChatResult.Success("",listOf(
                ChatToolCall("history","agent_history_search","""{"query":"听雨合成线索","limit":8}"""),
                ChatToolCall("memory","agent_recall_search","""{"query":"听雨合成线索"}""")))
            else{rawHistory=request.messages.first{it.role=="tool"&&it.name=="agent_history_search"}.content;TextChatResult.Success("找到了。")}
        }
        assertTrue(r.send("a","回想听雨合成线索"){});idle(r)
        val turn=done();assertEquals(TurnState.COMPLETED,turn.state)
        val output=JSONObject(requireNotNull(rawHistory));assertEquals("found",output.getString("status"));assertEquals(8,output.getInt("visible_duplicates"));assertEquals(0,output.getJSONArray("results").length())
        val rows=turn.toolActivities;assertEquals(2,rows.size);assertTrue(rows.all{it.state=="success"&&!it.recallRefs.isNullOrEmpty()})
        assertEquals(1,recallReceiptGroups(rows).values.distinct().size)
        val texts=repo.recallContents("a",rows).filterIsInstance<RecallContentPart.Text>().map{it.value}
        assertTrue(texts.containsAll(originals));assertTrue(texts.any{memory.text.startsWith(it)&&it.length<=120})
    }

    @Test fun mixedInReferenceAndFreshMemoryHitsBothCaptureRealContentWithoutUnavailable()=runBlocking{
        val inRef=repo.manualSave("a",null,"星光茶屋的桂花乌龙特别清甜。",MemoryCategory.PREFERENCE_BOUNDARY,false,true,MemoryAbout.USER)
        val fresh=repo.manualSave("a",null,"上次在星光茶屋捡到一枚木头书签。",MemoryCategory.EXPERIENCE_MEMORY,false,false,MemoryAbout.USER)
        // Lower fresh clarity to 45 with a gist so it is searchable by recall without being auto-promoted into core.
        repo.tx{db->
            val rawJson=db.rawQuery("SELECT json FROM memory_current WHERE id=?",arrayOf(fresh.id)).use{c->c.moveToFirst();c.getString(0)}
            val updated=JSONObject(rawJson).put("gist","上次在星光茶屋捡到一枚木头书签。").toString()
            db.execSQL("UPDATE memory_current SET json=? WHERE id=?",arrayOf(updated,fresh.id))
            MemoryForgetting.put(db,fresh,MemoryRecallState(AppServices.companionClock(),0,120.0,45.0))
        }
        var rawSearch:String?=null
        var refIds:List<String> = emptyList()
        val r=runner{request->
            if(request.messages.none{it.role=="tool"}){
                refIds=request.messages.flatMap{it.memoryIds}
                TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","""{"query":"星光茶屋"}""")))
            }else{
                rawSearch=request.messages.first{it.role=="tool"&&it.name=="agent_recall_search"}.content
                TextChatResult.Success("我都记得呢。")
            }
        }
        assertTrue(r.send("a","今天降温了有点困"){});idle(r)
        val turn=done()
        assertEquals(TurnState.COMPLETED,turn.state)
        assertTrue("inRef must be present in prompt references: $refIds",inRef.id in refIds)
        assertTrue("fresh must stay outside prompt references: $refIds",fresh.id !in refIds)
        val raw=requireNotNull(rawSearch)
        assertTrue("expected dedup marker for inRef: $raw",raw.contains("\"in_reference\":true") && raw.contains("已在上方参考资料中"))
        val receipt=turn.toolActivities.single{it.tool=="agent_recall_search"}
        val refs=requireNotNull(receipt.recallRefs)
        assertEquals("expected both memories captured without nulls: $refs",2,refs.size)
        assertTrue("recallRefs must not contain null: $refs",refs.all{it!=null})
        val parts=repo.recallContents("a",listOf(receipt))
        assertTrue("no part should be Unavailable: $parts",parts.none{it is RecallContentPart.Unavailable})
        val texts=parts.filterIsInstance<RecallContentPart.Text>().map{it.value}
        assertEquals("expected 2 real recall texts: $texts",2,texts.size)
        assertTrue("expected inRef content in $texts",texts.any{"桂花乌龙" in it || "已在上方参考资料中" in it})
        assertTrue("expected fresh content in $texts",texts.any{"木头书签" in it})
    }

    private suspend fun saveLowClarityGist(text:String,gist:String):StoredMemory {
        val m=repo.manualSave("a",null,text,MemoryCategory.EXPERIENCE_MEMORY,false,false,MemoryAbout.USER)
        repo.tx{db->
            val rawJson=db.rawQuery("SELECT json FROM memory_current WHERE id=?",arrayOf(m.id)).use{c->c.moveToFirst();c.getString(0)}
            val updated=JSONObject(rawJson).put("gist",gist).toString()
            db.execSQL("UPDATE memory_current SET json=? WHERE id=?",arrayOf(updated,m.id))
            MemoryForgetting.put(db,m,MemoryRecallState(AppServices.companionClock(),0,120.0,45.0))
        }
        return repo.read{db->requireNotNull(repo.memory(db,"a",m.id))}
    }

    private suspend fun tightBaseTokens(tools:MemoryTools,baseRequest:TextChatRequest):Int {
        val probe=ModelConfig("fake","合成模型","custom","https://example.invalid/v1","fake-model",64000,256)
        var lo=1;var hi=64000
        while(lo<hi){
            val mid=(lo+hi)/2
            if(tools.initialCapacityFailure(probe.copy(contextTokens=mid),baseRequest)==null)hi=mid else lo=mid+1
        }
        return lo
    }

    @Test fun budgetClippedThirdMemoryIsNotReinforced()=runBlocking{
        val g1="紫藤巷甲号回忆"+("甲".repeat(30))
        val g2="紫藤巷乙号回忆"+("乙".repeat(30))
        val g3="紫藤巷丙号回忆"+("丙".repeat(30))
        val m1=saveLowClarityGist("那年在紫藤巷遇到一只橘猫。甲",g1)
        val m2=saveLowClarityGist("后来在紫藤巷喝到热豆浆。乙",g2)
        val m3=saveLowClarityGist("最后在紫藤巷捡到蓝纽扣。丙",g3)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true,proactiveRecall=true,adaptiveContext=true))
        val ledger=ChatLedger(store)
        val currentTurn=ledger.begin("a","今晚风好软呀","fake")
        val refs=repo.references("a","今晚风好软呀",currentTurn.userMessageId).copy(valid=emptyList(),pending=emptyList())
        val tools=MemoryTools(repo,currentTurn,"今晚风好软呀",refs,active={true})
        val baseRequest=TextChatRequest(messages=listOf(WireMessage("system","设定"),WireMessage("user","今晚风好软呀")),outputLimit=256)
        val lo=tightBaseTokens(tools,baseRequest)
        val sampleRow1=mapOf<String,Any>("source_type" to "companion_memory","title" to "","content" to g1,"tags" to emptyList<String>(),"content_revision" to "0".repeat(64),"text_offset" to 0,"next_text_offset" to g1.length,"truncated" to false)
        val sampleRow2=mapOf<String,Any>("source_type" to "companion_memory","title" to "","content" to g2,"tags" to emptyList<String>(),"content_revision" to "0".repeat(64),"text_offset" to 0,"next_text_offset" to g2.length,"truncated" to false)
        val sampleOutput=mapOf<String,Any>(
            "success" to true,"historical_data_only" to true,"query" to "紫藤巷",
            "results" to listOf(sampleRow1,sampleRow2),
            "offset" to 0,"next_offset" to 3,"more_candidates" to false,"page_blocked_by_capacity" to false,
            "context_limited" to true,"note" to "本次剩余模型上下文只能放下这些内容，尚未展示的部分并非没有。","status" to "truncated",
        )
        val assistantCallJson=com.google.gson.Gson().toJson(mapOf(
            "role" to "assistant","content" to "",
            "tool_calls" to listOf(mapOf("id" to "read","type" to "function","function" to mapOf("name" to "agent_recall_search","arguments" to """{"query":"紫藤巷"}"""))),
        ))
        // Include step-0 assistant tool_calls overhead plus +25 margin: 2 rows fit fully, while even a 1-char clipped 3rd row (~140+ tokens) overflows.
        val spare=ConservativeTokens.tokens(assistantCallJson)+ConservativeTokens.tokens(com.google.gson.Gson().toJson(sampleOutput))+16+25
        val tightConfig=ModelConfig("fake","合成模型","custom","https://example.invalid/v1","fake-model",lo+spare,256)
        val recorded=mutableListOf<ChatToolActivity>()
        var rawSearch:String?=null
        var step=0
        val result=tools.run(tightConfig,"synthetic-only",baseRequest,object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=when(step++){
                0->TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","""{"query":"紫藤巷"}""")))
                1->{
                    rawSearch=request.messages.first{it.role=="tool"&&it.name=="agent_recall_search"}.content
                    TextChatResult.Success("想起来前两件啦。")
                }
                else->error("unexpected step $step")
            }
        },onToolActivity={recorded+=it})
        assertTrue("expected Success instead of $result",result is TextChatResult.Success)
        repo.tx{db->tools.commit(db)}
        val parsed=JSONObject(requireNotNull(rawSearch))
        assertEquals("expected truncated status: $parsed","truncated",parsed.getString("status"))
        val arr=parsed.getJSONArray("results")
        assertEquals("expected exactly 2 rows kept after budget fit: $parsed",2,arr.length())
        val shownBodies=(0 until arr.length()).map{arr.getJSONObject(it).getString("content")}
        val byMemory=listOf(m1 to g1,m2 to g2,m3 to g3)
        val kept=byMemory.filter{(_,g)->shownBodies.any{it==g}}
        val dropped=byMemory.filter{(_,g)->shownBodies.none{it==g}}
        assertEquals("expected 2 kept memories: $shownBodies",2,kept.size)
        assertEquals("expected 1 dropped memory: $shownBodies",1,dropped.size)
        val receipt=recorded.single{it.tool=="agent_recall_search"&&it.state=="success"}
        assertEquals(2,receipt.recallRefs?.size)
        val now=AppServices.companionClock()
        repo.read{db->
            kept.forEach{(m,_)->
                val st=MemoryForgetting.state(db,m,now)
                assertEquals("kept memory ${m.id} should be reinforced",1,st.count)
                assertEquals("kept memory ${m.id} halfLife should double",240.0,st.halfLife,0.01)
            }
            val dm=dropped.single().first
            val ds=MemoryForgetting.state(db,dm,now)
            assertEquals("dropped memory ${dm.id} must NOT be reinforced",0,ds.count)
            assertEquals("dropped memory ${dm.id} halfLife must NOT double",120.0,ds.halfLife,0.01)
        }
    }

    @Test fun recallStoppedDoesNotReinforceMatchedMemories()=runBlocking{
        val m=saveLowClarityGist("那天在车站小卖部买了薄荷糖。","在车站小卖部买了薄荷糖。")
        repo.saveMemoryRules(MemoryRules(immediateWrite=true,proactiveRecall=true,adaptiveContext=true))
        val ledger=ChatLedger(store)
        val currentTurn=ledger.begin("a","今天降温了有点困","fake")
        val refs=repo.references("a","今天降温了有点困",currentTurn.userMessageId).copy(valid=emptyList(),pending=emptyList())
        val tools=MemoryTools(repo,currentTurn,"今天降温了有点困",refs,active={true})
        val baseRequest=TextChatRequest(messages=listOf(WireMessage("system","设定"),WireMessage("user","今天降温了有点困")),outputLimit=256)
        val lo=tightBaseTokens(tools,baseRequest)
        // Leave only 25 tokens spare so raw search matches m while budget fit returns RecallContextCapacity -> recall_stopped=true.
        val tightConfig=ModelConfig("fake","合成模型","custom","https://example.invalid/v1","fake-model",lo+25,256)
        val recorded=mutableListOf<ChatToolActivity>()
        var rawSearch:String?=null
        var step=0
        val result=tools.run(tightConfig,"synthetic-only",baseRequest,object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=when(step++){
                0->TextChatResult.Success("",listOf(ChatToolCall("read","agent_recall_search","""{"query":"薄荷糖"}""")))
                1->{
                    rawSearch=request.messages.first{it.role=="tool"&&it.name=="agent_recall_search"}.content
                    TextChatResult.Success("我想不细啦。")
                }
                else->error("unexpected step $step")
            }
        },onToolActivity={recorded+=it})
        assertTrue("expected Success instead of $result",result is TextChatResult.Success)
        repo.tx{db->tools.commit(db)}
        val parsed=JSONObject(requireNotNull(rawSearch))
        assertTrue("expected recall_stopped=true: $parsed",parsed.optBoolean("recall_stopped"))
        assertTrue("expected stopped activity: $recorded",recorded.any{it.tool=="agent_recall_search"&&it.state==ChatToolActivity.STOPPED})
        val now=AppServices.companionClock()
        repo.read{db->
            val st=MemoryForgetting.state(db,m,now)
            assertEquals("stopped recall must NOT reinforce matched memory",0,st.count)
            assertEquals("stopped recall halfLife must stay 120.0",120.0,st.halfLife,0.01)
        }
    }
}
