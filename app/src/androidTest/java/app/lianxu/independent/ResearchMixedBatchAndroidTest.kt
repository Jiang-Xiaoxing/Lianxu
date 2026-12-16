package app.lianxu.independent

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** v131：同批查资料 + 记忆/记录混调，按调用编号逐条回执与逐条失败。 */
class ResearchMixedBatchAndroidTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName="research-mixed-batch-"+System.nanoTime()+".db"
    private lateinit var store:Store
    private val config=ModelConfig("chat","混合工具","custom","https://example.invalid/v1","fixture",64_000,4096)
    private val role=Friend("mixed-role","角色","合成角色")
    private val target=ResearchTarget("search","搜索","test")

    @Before fun setup()=runBlocking{store=Store(app,dbName);store.add(listOf(role),false)}
    @After fun cleanup(){store.close();app.deleteDatabase(dbName)}

    private fun request(user:String)=TextChatRequest(listOf(WireMessage("system","设定"),WireMessage("user",user)),outputLimit=2048)
    private fun researchCall(id:String,question:String="博物馆几点开门",source:String="search")=
        ChatToolCall(id,ResearchRuntime.TOOL,JSONObject().put("question",question).put("source",source).toString())
    private fun writeCall(id:String,quote:String,content:String=quote)=ChatToolCall(id,"agent_memory_update",JSONObject()
        .put("op","add").put("category","PREFERENCE_BOUNDARY").put("about","USER")
        .put("content",content).put("quote",quote).toString())
    private fun result(question:String,input:String,material:String,task:String="")=ResearchInlineResult(
        task,target.id,"stamp",question,input,"ok",queries=listOf(question),fresh=true,
        sources=listOf(ResearchInlineSource("资料","https://example.invalid/doc",material)),
        evidence=listOf(ResearchEvidence("资料","https://example.invalid/doc",material)),
        material="[刚查到的公开资料]\n$material")
    private fun toolOutputs(request:TextChatRequest,calls:List<ChatToolCall>):List<JSONObject>{
        val at=request.messages.indexOfFirst{it.toolCalls==calls}
        assertTrue("请求里应保留原始 assistant 工具调用",at>=0)
        val results=request.messages.drop(at+1).takeWhile{it.role=="tool"}
        assertEquals("每个 call.id 恰好一条原序回执",calls.map{it.id to it.name},results.map{it.toolCallId to it.name})
        return results.map{JSONObject(it.content)}
    }
    @Test fun memoryWriteAndResearchMixedInBothOrdersSucceedAndCommit()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        val ledger=ChatLedger(store)
        val tasks=ResearchTasks(store)
        for(reverse in listOf(false,true)){
            val quote=if(reverse)"我喜欢喝乌龙茶" else "我喜欢吃意大利面"
            val content=if(reverse)"喜欢喝乌龙茶" else "喜欢吃意大利面"
            val input="$quote。顺便查一下博物馆几点开门"
            val write=writeCall("w-${if(reverse)2 else 1}",quote,content)
            val lookup=researchCall("r-${if(reverse)2 else 1}")
            val calls=if(reverse)listOf(lookup,write) else listOf(write,lookup)
            val turn=ledger.begin(role.id,input,config.id)
            var researched=0
            val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
                researched++
                val taskId=requireNotNull(tasks.submitInline(turn,q,t.id,"stamp","test-owner"){true})
                result(q,input,"周一闭馆，周二到周日九点开门。",taskId)
            }){true}
            var requests=0
            val transport=object:TextChatClient{
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                    requests++
                    if(requests==1)return TextChatResult.Success("",calls)
                    val outputs=toolOutputs(request,calls)
                    val byId=calls.indices.associate{calls[it].id to outputs[it]}
                    val w=byId.getValue(write.id);val r=byId.getValue(lookup.id)
                    assertTrue("记忆应暂存成功："+w,w.getBoolean("success"));assertEquals("staged_until_reply_commit",w.getString("status"))
                    assertTrue("查询应执行成功："+r,r.getBoolean("success"));assertEquals("ok",r.getString("status"))
                    assertTrue("查询来源应送入下一跳",r.getJSONArray("sources").length()>=1)
                    return TextChatResult.Success("记下了，也查到周一闭馆。")
                }
            }
            val result=tools.run(config,"mock",request(input),transport) as TextChatResult.Success
            assertEquals("正序/反序都不应额外多问一次",2,requests)
            assertEquals(1,researched);assertTrue(tools.researchUsed)
            assertEquals("记下了，也查到周一闭馆。",result.text)
            assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={db->tools.commit(db)},displayReasoning=""){true})
            assertTrue("记忆应随最终回复真正写入",repo.memories(role.id).any{it.text==content})
            val linked=tasks.list().single{it.turn==turn.id}
            assertEquals("done",linked.state)
            assertEquals(ledger.all().single{it.id==turn.id}.assistantMessageId,linked.message)
        }
    }

    @Test fun researchMaterialCannotServeAsSameBatchWriteEvidence()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        val ledger=ChatLedger(store)
        val input="今天天气不错"
        val material="网页说：周一闭馆。"
        val lookup=researchCall("r1","博物馆周一开门吗")
        val badWrite=writeCall("w1",material,"周一闭馆")
        val calls=listOf(lookup,badWrite)
        val turn=ledger.begin(role.id,input,config.id)
        var researched=0
        val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
            researched++;result(q,input,material)
        }){true}
        var requests=0
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests++
                if(requests==1)return TextChatResult.Success("",calls)
                val outputs=toolOutputs(request,calls)
                assertTrue(outputs[0].getBoolean("success"));assertEquals("ok",outputs[0].getString("status"))
                assertFalse("网页资料不能充当用户原话证据："+outputs[1],outputs[1].getBoolean("success"))
                assertTrue(outputs[1].optString("error").isNotBlank())
                return TextChatResult.Success("我查到了，不过这件事不是你说的，我先不记。")
            }
        }
        val result=tools.run(config,"mock",request(input),transport) as TextChatResult.Success
        assertEquals(2,requests);assertEquals(1,researched)
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={db->tools.commit(db)},displayReasoning=""){true})
        assertTrue("查到的资料不应写进记忆",repo.memories(role.id).isEmpty())
    }

    @Test fun invalidResearchArgumentsReturnPerCallErrorWhileSameBatchWriteSucceeds()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        val ledger=ChatLedger(store)
        val input="我喜欢吃意大利面"
        val write=writeCall("w1",input)
        val badLookup=researchCall("r1","")
        val calls=listOf(badLookup,write)
        val turn=ledger.begin(role.id,input,config.id)
        var researched=0
        val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
            researched++;result(q,input,"不该查")
        }){true}
        var requests=0
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests++
                if(requests==1)return TextChatResult.Success("",calls)
                val outputs=toolOutputs(request,calls)
                assertFalse(outputs[0].getBoolean("success"));assertEquals("invalid_arguments",outputs[0].getString("error"))
                assertTrue(outputs[1].getBoolean("success"));assertEquals("staged_until_reply_commit",outputs[1].getString("status"))
                return TextChatResult.Success("记下了。")
            }
        }
        val result=tools.run(config,"mock",request(input),transport) as TextChatResult.Success
        assertEquals(2,requests);assertEquals(0,researched)
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={db->tools.commit(db)},displayReasoning=""){true})
        assertEquals(input,repo.memories(role.id).single().text)
    }

    @Test fun unofferedWriteInSameBatchReturnsPerCallErrorWhileResearchSucceeds()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=false))
        val ledger=ChatLedger(store)
        val input="今天天气不错"
        val write=writeCall("w1",input)
        val lookup=researchCall("r1")
        val calls=listOf(write,lookup)
        val turn=ledger.begin(role.id,input,config.id)
        var researched=0
        val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
            researched++;result(q,input,"周一闭馆。")
        }){true}
        var requests=0
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests++
                if(requests==1){
                    assertTrue("写记忆未提供时不应出现在工具列表",request.tools.none{toolNameOf(it)=="agent_memory_update"})
                    return TextChatResult.Success("",calls)
                }
                val outputs=toolOutputs(request,calls)
                assertFalse(outputs[0].getBoolean("success"));assertEquals("tool_unavailable",outputs[0].getString("error"))
                assertTrue(outputs[1].getBoolean("success"));assertEquals("ok",outputs[1].getString("status"))
                return TextChatResult.Success("周一闭馆。")
            }
        }
        val result=tools.run(config,"mock",request(input),transport) as TextChatResult.Success
        assertEquals(2,requests);assertEquals(1,researched)
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={db->tools.commit(db)},displayReasoning=""){true})
        assertTrue(repo.memories(role.id).isEmpty())
    }

    @Test fun quotaOverflowInMixedBatchReturnsPerCallErrorAndOtherCallsStillSucceed()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        val ledger=ChatLedger(store)
        val input="我喜欢吃意大利面"
        val write=writeCall("w1",input)
        val queries=(1..4).map{researchCall("r$it","博物馆问题$it")}
        val calls=listOf(write)+queries
        val turn=ledger.begin(role.id,input,config.id)
        val asked=mutableListOf<String>()
        val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
            asked+=q;result(q,input,"资料：$q")
        }){true}
        var requests=0
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests++
                if(requests==1)return TextChatResult.Success("",calls)
                val outputs=toolOutputs(request,calls)
                assertTrue(outputs[0].getBoolean("success"))
                for(i in 1..3){assertTrue(outputs[i].getBoolean("success"));assertEquals("ok",outputs[i].getString("status"))}
                assertFalse("第 4 次查询超额应单独回错："+outputs[4],outputs[4].getBoolean("success"))
                assertEquals("quota_exceeded",outputs[4].getString("error"))
                return TextChatResult.Success("查了三次，够了。")
            }
        }
        val result=tools.run(config,"mock",request(input),transport) as TextChatResult.Success
        assertEquals(2,requests);assertEquals(RESEARCH_CALL_LIMIT,asked.size)
        assertTrue(ledger.finishWithMemory(turn.id,turn.attempt,result.text,onCompleted={db->tools.commit(db)},displayReasoning=""){true})
        assertEquals(input,repo.memories(role.id).single().text)
    }

    @Test fun duplicateResearchReturnsAlreadyCheckedWithoutReexecution()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=false))
        val ledger=ChatLedger(store)
        val input="博物馆几点开门"
        val first=researchCall("r1")
        val second=researchCall("r2")
        val third=researchCall("r3")
        val turn=ledger.begin(role.id,input,config.id)
        var researched=0
        val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
            researched++;result(q,input,"周一闭馆。")
        }){true}
        var requests=0
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
                requests++
                when(requests){
                    1->return TextChatResult.Success("",listOf(first,second))
                    2->{
                        val outputs=toolOutputs(request,listOf(first,second))
                        assertEquals("ok",outputs[0].getString("status"));assertTrue(outputs[0].getBoolean("success"))
                        assertEquals("already_checked",outputs[1].getString("status"));assertTrue(outputs[1].getBoolean("success"))
                        return TextChatResult.Success("",listOf(third))
                    }
                    3->{
                        val outputs=toolOutputs(request,listOf(third))
                        assertEquals("already_checked",outputs.single().getString("status"))
                        return TextChatResult.Success("周一闭馆。")
                    }
                    else->error("不应再请求模型")
                }
            }
        }
        val result=tools.run(config,"mock",request(input),transport) as TextChatResult.Success
        assertEquals(3,requests);assertEquals("同一问只真正查询一次",1,researched)
        assertEquals("周一闭馆。",result.text)
    }

    @Test fun cancellationMidResearchLeavesNoDuplicatePersistence()=runBlocking{
        val repo=ProcessingRepository(store)
        repo.saveMemoryRules(MemoryRules(immediateWrite=true))
        val ledger=ChatLedger(store)
        val tasks=ResearchTasks(store)
        val input="博物馆几点开门"
        val calls=listOf(researchCall("r1"),researchCall("r2"))
        val turn=ledger.begin(role.id,input,config.id)
        val started=CompletableDeferred<Unit>()
        val gate=CompletableDeferred<Unit>()
        val asked=mutableListOf<String>()
        val tools=MemoryTools(repo,turn,input,repo.references(role.id,input,turn.userMessageId),researchTargets={listOf(target)},research={q,t,_->
            asked+=q
            tasks.submitInline(turn,q,t.id,"stamp","test-owner"){true}
            started.complete(Unit)
            gate.await()
            result(q,input,"周一闭馆。")
        }){true}
        val transport=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("",calls)
        }
        val job=async(Dispatchers.Default){tools.run(config,"mock",request(input),transport)}
        withTimeout(10_000){started.await()}
        job.cancelAndJoin()
        assertTrue("取消后不得执行第二个重复查询",asked.size==1)
        assertTrue("取消的轮次不落任何回复或记忆",store.messages().none{!it.mine}&&repo.memories(role.id).isEmpty())
        assertTrue("取消不留未结算的记忆暂存",store.readableDatabase.rawQuery("SELECT key FROM preferences WHERE key LIKE 'memory-tools:%'",null).use{!it.moveToFirst()})
        gate.complete(Unit)
        // 取消前这一轮只登记过一次查询；取消路径按 Part 2B 合同收掉同轮临时行。
        assertEquals("取消前只登记过一次查询，无重复落库",1,tasks.list().count{it.turn==turn.id})
        assertTrue(ledger.cancel(turn.id,turn.attempt))
        assertEquals(TurnState.CANCELLED,ledger.all().single().state)
        assertEquals("取消路径收掉同轮临时行，不留孤儿",0,tasks.list().count{it.turn==turn.id})
    }
}
