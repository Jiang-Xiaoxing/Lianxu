package app.lianxu.independent

import android.graphics.BitmapFactory
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.File

class StickerIntegrationTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val dbName="sticker-integration-"+System.nanoTime()+".db"
    private lateinit var store:Store
    private lateinit var vault:ModelVault
    private val config=ModelConfig("fixture","合成视觉","custom","https://example.invalid/v1","fixture",64000,1024)
    private val role=Friend("sticker-role","角色","合成角色")
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    @Before fun setup()=runBlocking {
        store=Store(app,dbName);store.add(listOf(role),false)
        vault=ModelVault(app,dbName,store)
        vault.save(config,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,config.id)
    }
    @After fun cleanup(){scope.cancel();vault.list().forEach{vault.delete(it.id)};Stickers.directory(store).deleteRecursively();store.close();app.deleteDatabase(dbName)}
    private fun item(label:String="",gif:Boolean=false):StickerEntry{
        val bytes=if(gif)StickerFixtures.gif else StickerFixtures.png("🐱",label,0xfff6debd.toInt())
        assertTrue(Stickers.add(store,bytes.inputStream()))
        var e=Stickers.list(store.readableDatabase).first()
        if(label.isNotBlank()){assertTrue(Stickers.update(store.writableDatabase,e,label));e=Stickers.list(store.readableDatabase).first()}
        return e
    }
    private fun snap(e:StickerEntry)=StickerSnapshot(e.hash,e.label,e.origin)
    private fun client(answer:(TextChatRequest)->String)=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success(answer(request))
    }
    @Test fun actualWireOnlySeesCurrentStickerAndTextRoutesNeverCallVision():Unit=runBlocking{
        val gif=item("移动圆点",true);val static=item("捂脸")
        val ledger=ChatLedger(store);val db=store.writableDatabase
        suspend fun send(e:StickerEntry,aux:Boolean=false,chat:ModelConfig=config,expectedImages:Int){
            ChatImages.setEnabled(db,aux)
            val t=ledger.begin(role.id,"",chat.id,sticker=snap(e))
            val c=ledger.context(t.id)
            val prompt=CompanionPrompt.build(role,RolePrompts(),c.recent,c.input,capacity=chat.contextTokens,outputLimit=chat.outputTokens,inputSticker=c.sticker,currentMessageId=t.userMessageId) as PromptBuild.Ready
            var calls=0
            val route=ChatImageRoute(store,vault,client{req->
                calls++
                val images=req.messages.flatMap{it.images}
                assertEquals(expectedImages,images.size)
                if(images.isNotEmpty()){
                    val image=images.single()
                    if(e.info.frames>1){val bytes=image.bytes;val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size)
                        assertEquals(96,bitmap.width);assertEquals(32,bitmap.height);bitmap.recycle()}
                    else assertArrayEquals(Stickers.file(store,e.hash).readBytes(),image.bytes)
                }
                if(c.recent.isNotEmpty())assertTrue(req.messages.any{"移动圆点" in it.content})
                if(aux && e.label.isEmpty())assertTrue(req.messages.any{"画面内容未知" in it.content})
                "收到"
            },t,chat,AppMutationGate.epoch()){true}
            assertTrue(route.complete(chat,"synthetic-key-only",prompt.request) is TextChatResult.Success)
            assertEquals(1,calls)
            assertTrue(ledger.finish(t.id,t.attempt,"收到"))
        }
        repeat(20){send(gif,expectedImages=1)}
        send(static,expectedImages=1);send(static,aux=true,expectedImages=0)
        send(static,chat=config.copy(stickerTextOnly=true),expectedImages=0)
        send(item(),aux=true,expectedImages=0)
        assertTrue(db.rawQuery("SELECT count(*) FROM image_observations",null).use{it.moveToFirst();it.getInt(0)==0})
        val source=ProcessingRepository(store).recentSources(role.id).first()
        assertEquals("",source.user.text);assertTrue(source.user.searchText.contains("移动圆点"))
        assertEquals(source.user.sticker,SourceDialogue.from(source.json()).user.sticker)
    }
    @Test fun oversizedContextFailsBeforeNetworkAndKeepsTheSource():Unit=runBlocking {
        val e=item("保留草稿");val ledger=ChatLedger(store)
        val turn=ledger.begin(role.id,"这句附文留下",config.id,sticker=snap(e))
        val small=config.copy(contextTokens=2048,outputTokens=128)
        val request=TextChatRequest(listOf(WireMessage("user","这句附文留下",sourceMessageId=turn.userMessageId.toString())),outputLimit=128)
        var sent=0
        val route=ChatImageRoute(store,vault,client{sent++;"意外调用"},turn,small,AppMutationGate.epoch()){true}
        val failure=runCatching{route.complete(small,"mock",request)}.exceptionOrNull() as CompanionModelFailure
        assertEquals(ChatFailure.CONTEXT_CAPACITY,failure.failure);assertEquals(0,sent)
        val message=requireNotNull(store.message(turn.userMessageId))
        assertEquals("这句附文留下",message.text);assertEquals(snap(e),message.sticker)
    }
    @Test fun labelStopResumeAndHumanEditWin():Unit=runBlocking {
        item("first");val gif=item(gif=true);val plain=item()
        var calls=0
        val completed=mutableListOf<Int>()
        val access=ModelAccess(vault)
        val targets=listOf(plain,gif)
        try{
            fillStickerLabels(store,access,client{calls++;"自动说明"},ModelPurpose.CHAT,targets){n,_->completed+=n;throw CancellationException("stop")}
            fail("应按要求停止")
        }catch(_:CancellationException){}
        assertEquals(listOf(1),completed);assertEquals(1,calls)
        val pending=Stickers.list(store.readableDatabase).filter{it.label.isBlank()}
        assertEquals(listOf(gif.id),pending.map{it.id})
        fillStickerLabels(store,access,client{req->
            calls++;assertEquals("image/png",req.messages.single().images.single().mime)
            assertTrue(Stickers.update(store.writableDatabase,gif,"人工先保存")); "迟到的自动说明"
        },ModelPurpose.CHAT,pending){_,_->}
        assertEquals(2,calls);assertEquals("人工先保存",Stickers.list(store.readableDatabase).single{it.id==gif.id}.label)
    }
    @Test fun unusableModelLabelDoesNotDiscardLaterSuccessfulItems():Unit=runBlocking {
        val first=item(gif=true);val second=item()
        var calls=0
        val progress=mutableListOf<Int>()
        val failures=fillStickerLabels(store,ModelAccess(vault),client{
            calls++;if(calls==1)"  " else "第二张识别成功"
        },ModelPurpose.CHAT,listOf(first,second)){done,_->progress+=done}
        assertEquals(1,failures);assertEquals(listOf(1,2),progress)
        val labels=Stickers.list(store.readableDatabase).associate{it.id to it.label}
        assertEquals("",labels[first.id]);assertEquals("第二张识别成功",labels[second.id])
    }

    @Test fun searchFindsSnapshotAfterLabelChangedAndItemRemoved():Unit=runBlocking {
        val e=item("猫猫害羞");val input="翻一下那条表情"
        val ledger=ChatLedger(store);val repo=ProcessingRepository(store)
        val previous=ledger.begin(role.id,"",config.id,sticker=snap(e))
        assertTrue(ledger.finish(previous.id,previous.attempt,"收到"))
        assertTrue(Stickers.update(store.writableDatabase,e,"更改后的说明"));Stickers.remove(store,setOf(e.id))
        val current=ledger.begin(role.id,input,config.id)
        val refs=repo.references(role.id,input,current.userMessageId)
        val req=(CompanionPrompt.build(role,RolePrompts(),emptyList(),input,currentMessageId=current.userMessageId) as PromptBuild.Ready).request
        var found=false
        val transport=object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                val result=request.messages.lastOrNull{it.role=="tool"}
                if(result==null)return TextChatResult.Success("",listOf(ChatToolCall("find","agent_history_search","""{"query":"害羞","limit":4}""")))
                found="猫猫害羞" in result.content && "更改后的说明" !in result.content
                return TextChatResult.Success("找到了")
            }
        }
        val run=MemoryTools(repo,current,input,refs){true}.run(config,"mock",req,transport)
        assertTrue(run is TextChatResult.Success);assertTrue(found)
    }

    @Test fun stickerOnlyBatchRetiresThirtySources():Unit=runBlocking {
        val entry=item("猫");val ledger=ChatLedger(store);val repo=ProcessingRepository(store)
        repeat(41){val t=ledger.begin(role.id,"",config.id,sticker=snap(entry));assertTrue(ledger.finish(t.id,t.attempt,"收到"))}
        vault.setPurpose(ModelPurpose.MEMORY,config.id)
        var count=0
        val mock=client{req->
            val d=JSONObject(req.messages.last().content);val targets=d.getJSONArray("target_dialogue")
            count=targets.length()
            for(i in 0 until count){val s=targets.getJSONObject(i);assertEquals("",s.getString("user"));assertEquals("猫",s.getJSONObject("sticker").getString("label"))}
            JSONObject().put("batch_id",d.getString("batch_id")).put("character_id",role.id).put("operations",org.json.JSONArray())
                .put("operation_count",0).put("complete",true).put("end_marker",d.getString("batch_id")).toString()
        }
        assertTrue(MemoryEngine(scope,repo,ModelAccess(vault),mock,{}).ensureRoom(role.id).success)
        assertEquals(30,count);assertEquals(11,repo.recentSources(role.id).size)
    }
    @Test fun interruptedRestoreCannotPublishPartialLibrary():Unit=runBlocking {
        val e=item("原件",true)
        val dest=Store(app,"cancel-"+dbName)
        try {
            val vault2=ModelVault(app,"cancel-"+dbName,dest)
            val target=BackupRepository(dest,vault2)
            BackupRepository(store,vault).export().use{export->
                val bytes=ByteArrayOutputStream().also{BackupArchive.write(export.root,export.files,it)}.toByteArray()
                BackupArchive.read(bytes.inputStream(),app.cacheDir).use{p->
                    val plan=target.preview(p,"REPLACE")
                    val result=runCatching{target.commit(plan,true,checkpoint={
                        if(Stickers.file(dest,e.hash).exists())throw CancellationException("在原件发布后中断")
                    })}
                    assertTrue(result.exceptionOrNull() is CancellationException)
                    assertTrue(Stickers.list(dest.readableDatabase).isEmpty())
                    assertTrue(dest.friends().isEmpty());Stickers.collect(dest)
                    assertFalse(Stickers.file(dest,e.hash).exists())
                    target.commit(target.preview(p,"REPLACE"),true)
                    assertEquals(e.hash,Stickers.list(dest.readableDatabase).single().hash)
                    val copy=p.root.deepCopy()
                    copy["stickers"].asJsonObject["library"].asJsonArray.first().asJsonObject.addProperty("hash","f".repeat(64))
                    assertTrue(runCatching{target.preview(p.copy(root=copy),"ADD")}.isFailure)
                }
            }
        } finally {Stickers.directory(dest).deleteRecursively();dest.close();app.deleteDatabase(dest.databaseName)}
    }
    @Test fun archivesRoundTripAndRoleImportKeepsWallEmpty():Unit=runBlocking {
        val repo=BackupRepository(store,vault);val ledger=ChatLedger(store)
        fun pack(id:String?)=runBlocking{repo.export(id).use{e->
            val bytes=ByteArrayOutputStream().also{BackupArchive.write(e.root,e.files,it)}.toByteArray()
            BackupArchive.read(bytes.inputStream(),app.cacheDir)
        }}
        ToolboxPreferences.saveOrder(store,listOf("video","memory","image","contact","stickers"))
        val old=pack(null);assertFalse(old.root.has("stickers"))
        val encodedOrder=old.root["preferences"].asJsonObject[ToolboxPreferences.ORDER_KEY].asString
        assertEquals(4,org.json.JSONArray(encodedOrder).length())
        assertFalse(old.root["models"].asJsonArray[0].asJsonObject["config"].asJsonObject.has("stickerTextOnly"))
        val gif=item("旧标签",true);item("只在库里")
        repeat(3){val t=ledger.begin(role.id,"",config.id,sticker=snap(gif));assertTrue(ledger.finish(t.id,t.attempt,"收到"))}
        Stickers.remove(store,setOf(gif.id))
        pack(role.id).use{pack->
            assertEquals(1,pack.files.size);assertTrue(pack.root["stickers"].asJsonObject["library"].asJsonArray.isEmpty)
            val restored=repo.commit(repo.preview(pack,"ADD")).single()
            val rows=store.messagesFor(restored).mapNotNull{it.sticker}
            assertEquals(List(3){snap(gif)},rows);assertEquals(1,Stickers.list(store.readableDatabase).size)
            assertEquals(listOf(restored),repo.commit(repo.preview(pack,"REPLACE",restored),true))
            assertEquals(List(3){snap(gif)},store.messagesFor(restored).mapNotNull{it.sticker})
            assertEquals("只在库里",Stickers.list(store.readableDatabase).single().label)
        }
        pack(null).use{p->
            assertEquals(2,p.files.size)
            val local=item("本机新表情")
            val imports=repo.commit(repo.preview(p,"ADD"))
            assertEquals(2,imports.size)
            assertEquals(listOf(local.label,"只在库里"),Stickers.list(store.readableDatabase).map{it.label})
            repo.commit(repo.preview(p,"REPLACE"),true)
            assertEquals(1,Stickers.list(store.readableDatabase).size)
            assertEquals(6,store.messages().count{it.sticker?.hash==gif.hash})
        }
        old.use{p->
            val preview=repo.preview(p,"REPLACE")
            assertTrue(preview.impact.contains("清空当前表情库"));repo.commit(preview,true)
        }
        assertTrue(Stickers.list(store.readableDatabase).isEmpty());assertFalse(Stickers.file(store,gif.hash).exists())
    }
}
