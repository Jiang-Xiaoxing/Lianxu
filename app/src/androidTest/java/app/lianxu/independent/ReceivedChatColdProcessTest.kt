package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Run the two phases in separate instrumentation processes using the same isolated store. */
class ReceivedChatColdProcessTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val name get()="receipt-cold-"+InstrumentationRegistry.getArguments().getString("receiptRun")
    @org.junit.Before fun pairedRun(){org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().containsKey("receiptRun"))}
    private val withSticker get()=InstrumentationRegistry.getArguments().getString("receiptSticker")=="yes"
    private val innerMode get()=InstrumentationRegistry.getArguments().getString("receiptInner")
    private val config=ModelConfig("local-proof","本地验证","custom","https://example.invalid/v1","local-only")
    @Test fun prepare()=runBlocking {
        Store(app,name+".db").use{store->
            store.add(listOf(Friend("a","甲","本地验证")),false)
            val vault=ModelVault(app,name,store)
            vault.save(config,"synthetic-local-placeholder")
            vault.setPurpose(ModelPurpose.CHAT,config.id)
            val companion=CompanionRepository(store)
            companion.checkContinuity(CompanionRuntime.owner);companion.beginInput("a")
            val l=ChatLedger(store)
            if(innerMode!=null){
                val prior=l.begin("a","担心考试",config.id)
                val ref=companion.sourceFor(prior)
                assertTrue(l.finish(prior.id,1,"听你说"))
                val at=System.currentTimeMillis()
                ProcessingRepository(store).tx{db->InnerEvents.insert(db,"a",InnerEvent("proof","s",1,"thought","care","create",
                    null,null,"model",null,"惦记考试",at,at,listOf(InnerEvidence(ref,RelationshipBackup.hash("担心考试")))))}
            }
            val t=l.begin("a","本地验证问题",config.id)
            val repo=ProcessingRepository(store)
            val r=ReceivedChatReply(listOf("第一段","第二段"),"",l.context(t.id).stamp,repo.referenceStamp(store.readableDatabase,"a"),
                stableDigest(config.toString()),companion.snapshot("a").copy(innerVersions=if(innerMode!=null)listOf("proof") else null),ReceivedImageEffects(false,"",emptyMap(),emptyList(),emptyList(),null),
                ReceivedMemoryEffects(emptyMap(),0,stableDigest(com.google.gson.Gson().toJson(repo.memoryRules(store.readableDatabase)))),false)
            val receipt=if(withSticker) {
                Stickers.add(store,StickerFixtures.gif.inputStream())
                val entry=Stickers.list(store.readableDatabase).single()
                Stickers.update(store.writableDatabase,entry,"挥手")
                val parts=listOf(ReplyPart("第一段",false),ReplyPart("",false,true),ReplyPart("第二段",false))
                assertTrue(l.recordSpoken(t.id,t.attempt,"第一段",AppMutationGate.dataEpoch()))
                r.copy(replyLayout=OrderedChatReply.encode(parts),sticker=StickerSnapshot(entry.hash,"挥手","manual"))
            }else r
            repo.tx { db ->
                ChatToolJournal.put(db, t.id, ChatToolActivity("pending", t.attempt, "我记住了", "staged",
                    kind = ChatToolActivity.WRITE, tool = "agent_memory_update", operation = "unlinked"))
            }
            assertTrue(l.saveReceived(t,receipt,ChatAttemptLease()){true})
            if(withSticker)assertTrue(l.recordSpoken(t.id,t.attempt,"第一段",AppMutationGate.dataEpoch(),stickerShown=true))
            if(innerMode=="corrected")assertTrue(companion.editInner("a","proof","correct"))
            if(withSticker) Stickers.remove(store,Stickers.list(store.readableDatabase).map { it.id }.toSet())
            store.savePreference("proof-pid",android.os.Process.myPid().toString())
            Unit
        }
    }
    @Test fun resumeLocally()=runBlocking {
        Store(app,name+".db").use{store->
            assertNotEquals(store.preference("proof-pid",""),android.os.Process.myPid().toString())
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
            val vault=ModelVault(app,name,store);val repo=ProcessingRepository(store)
            var attempts=0
            val client=object:TextChatClient {
                override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult { attempts++;error("unexpected network") }
            }
            try{
                val ledger = ChatLedger(store)
                val restored = CompletableDeferred<ChatTurn>()
                val runner=ConversationRunner(scope,store,vault,client,repo,MemoryEngine(scope,repo,ModelAccess(vault),client,{}),{
                    ledger.all().lastOrNull()?.takeIf { it.state == TurnState.COMPLETED && it.toolActivities.any { a -> a.id == "pending" } }
                        ?.let { restored.complete(it) }
                },{},displayReplies=true)
                ledger.recoverInterrupted()
                CompanionRepository(store).checkContinuity(CompanionRuntime.owner)
                withContext(Dispatchers.Main.immediate){
                    runner.restoreReceived()
                    if(innerMode!="corrected") {
                        val total=if(withSticker)3 else 2
                        withTimeout(12000){while(runner.previews["a"]?.bubbles?.size!=total){
                            val turn=ledger.all().last();assertEquals("local recovery: "+turn.failure,TurnState.PENDING,turn.state);delay(20)
                        }}
                        val view=requireNotNull(runner.previews["a"])
                        assertEquals(if(withSticker)2 else 0,view.visible)
                        runner.acknowledge("a",view.turnId,view.attempt,total,ordered=withSticker)
                    }
                    withTimeout(12000){while("a" in runner.sending)delay(20)}
                }
                if(innerMode=="corrected"){
                    val failed = ledger.all().last()
                    assertEquals(TurnState.FAILED, failed.state)
                    assertEquals(ChatFailure.SOURCE_CHANGED, failed.failure)
                    val delivered = store.messages().filterNot { it.mine }
                    if (withSticker) {
                        assertEquals(listOf("听你说", "第一段"), delivered.map { it.text })
                        val visible = delivered.last()
                        assertEquals("挥手", visible.sticker?.label)
                        assertEquals(1, visible.stickerPosition)
                        assertTrue(Stickers.file(store, requireNotNull(visible.sticker).hash).isFile)
                        assertEquals(listOf(ReplyPart("第一段", false), ReplyPart("", false, true)),
                            OrderedChatReply.decode(visible.text, failed.replyLayout))
                    } else {
                        assertEquals(listOf("听你说"), delivered.map { it.text })
                        assertNull(failed.assistantMessageId)
                    }
                    assertTrue(repo.memories("a").isEmpty())
                    assertTrue(ledger.claimReceived().isEmpty())
                    assertEquals(0,attempts)
                    return@use
                }
                assertEquals(TurnState.COMPLETED,ledger.all().last().state)
                val unlinked = withTimeout(12000) { restored.await() }.toolActivities.single { it.id == "pending" }
                assertEquals("failed", unlinked.state)
                assertNull(unlinked.memoryId)
                assertFalse(unlinked.canOpenMemory)
                assertEquals(listOfNotNull("听你说".takeIf{innerMode!=null},"第一段\n\n第二段"),store.messages().filter{!it.mine}.map{it.text})
                if(withSticker) {
                    val message=store.messages().single{!it.mine}
                    assertEquals("挥手",message.sticker?.label)
                    assertTrue(Stickers.file(store,requireNotNull(message.sticker).hash).isFile)
                    val layout=ledger.all().last().replyLayout
                    assertEquals(1,OrderedChatReply.decode(message.text,layout)?.indexOfFirst { it.sticker })
                    assertTrue(ledger.claimReceived().isEmpty())
                }
                assertEquals(0,attempts)
            }finally{scope.cancel()}
        }
    }
}
