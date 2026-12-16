package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Collections

/** Only owned synthetic pixels, isolated databases/keys and certificate-verified loopback TLS. */
class ChatImagesAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var name:String;private lateinit var store:Store;private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault;private lateinit var ledger:ChatLedger;private lateinit var scope:CoroutineScope
    @Before fun setup()=runBlocking{
        name="chat-images-${System.nanoTime()}.db";store=Store(context,name);repo=ProcessingRepository(store);ledger=ChatLedger(store)
        store.add(listOf(Friend("a","合成图片角色","合成测试角色"),Friend("b","另一角色","隔离合成角色")),false)
        vault=ModelVault(context,"chat-images-${System.nanoTime()}",store);scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
    }
    @After fun cleanup(){runBlocking{withTimeout(15000){scope.coroutineContext.job.cancelAndJoin()}};vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase(name)}
    private fun pixels(format:Bitmap.CompressFormat=Bitmap.CompressFormat.PNG,width:Int=320,height:Int=280):ByteArray{
        val b=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);val c=Canvas(b);c.drawColor(Color.rgb(221,232,205));val p=Paint(Paint.ANTI_ALIAS_FLAG)
        p.color=Color.YELLOW;c.drawCircle(width*.45f,height*.5f,width*.19f,p);p.color=Color.rgb(80,60,20);c.drawCircle(width*.45f,height*.5f,width*.08f,p)
        p.color=Color.BLUE;c.drawPath(Path().apply{moveTo(width*.82f,12f);lineTo(width-12f,12f);lineTo(width-12f,height*.18f);close()},p)
        p.color=Color.BLACK;p.textSize=height*.12f;c.drawText("7",width*.8f,height*.3f,p)
        return ByteArrayOutputStream().also{b.compress(format,90,it);b.recycle()}.toByteArray()
    }
    private fun image()=ChatImages.prepare(pixels().inputStream())
    /** 默认高清轻压缩后的线上字节哈希，用于验证发送副本与本地原件分离。 */
    private fun hdHash(source:ImageSource,mime:String="image/png",messageId:Long=1)=WholeImageDelivery.prepare(context,listOf(ChatImageRef("a",messageId,"synthetic",mime,source.hash(),1,1)),{source},{ }).use{it.images.values.single().source.hash()}
    private fun config(id:String,base:String)=ModelConfig(id,"合成$id","custom",base,id,128000,2048)
    private fun configure(base:String,aux:Boolean=false){
        vault.save(config("chat",base),"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,"chat")
        if(aux){vault.save(config("vision",base),"synthetic-key-only");vault.setPurpose(ModelPurpose.AUX_VISION,"vision")}
        ChatImages.setEnabled(store.writableDatabase,aux)
    }
    private suspend fun request(t:ChatTurn):TextChatRequest{
        val c=ledger.context(t.id)
        return (CompanionPrompt.build(c.friend,RolePromptStore.decode(c.rawPrompts),c.recent,c.input,inputImage=c.image,currentMessageId=t.userMessageId,capacity=128000) as PromptBuild.Ready).request
    }
    private fun success(text:String)=JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("finish_reason","stop").put("message",JSONObject().put("content",text)))).toString()
    private fun decodedHashes(body:String):List<String>{
        val messages=JSONObject(body).getJSONArray("messages")
        return buildList{for(i in 0 until messages.length()){
            val content=messages.getJSONObject(i).optJSONArray("content")?:continue
            for(j in 0 until content.length()){val block=content.getJSONObject(j);if(block.optString("type")=="image_url")add(RoleArchive.hash(Base64.getDecoder().decode(block.getJSONObject("image_url").getString("url").substringAfter(','))))}
        }}
    }
    @Test fun commonFormatsLargeCorruptAndInputBudgetAreBounded(){
        for(format in listOf(Bitmap.CompressFormat.PNG,Bitmap.CompressFormat.JPEG,Bitmap.CompressFormat.WEBP_LOSSLESS)){
            val original=pixels(format);val output=ChatImages.prepare(original.inputStream());assertEquals(320,output.width);assertArrayEquals(original,output.bytes)
        }
        val original=pixels(width=4000,height=3000);val big=ChatImages.prepare(original.inputStream());assertEquals(4000,big.width);assertEquals(3000,big.height);assertArrayEquals(original,big.bytes)
        assertTrue(runCatching{ChatImages.prepare(byteArrayOf(1,2,3).inputStream())}.isFailure)

    }
    @Test fun pictureAndEmptyCaptionPersistTogetherSurviveReopenAndRollbackTogether()=runBlocking{
        val chosen=image();val turn=ledger.begin("a","","chat",image=chosen)
        assertEquals("",store.messages().first{it.id==turn.userMessageId}.text)
        val ref=ChatImages.ref(store.readableDatabase,turn.userMessageId)!!;assertEquals(chosen.hash,RoleArchive.hash(ChatImages.read(store.readableDatabase,ref)))
        assertTrue(ledger.finish(turn.id,1,"合成回复"));store.close();store=Store(context,name);repo=ProcessingRepository(store);ledger=ChatLedger(store)
        assertEquals(chosen.hash,store.messages().first{it.id==turn.userMessageId}.image!!.hash)
        store.writableDatabase.execSQL("CREATE TRIGGER reject_picture BEFORE INSERT ON chat_images BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        val before=store.messages().size
        assertTrue(runCatching{ledger.begin("a","应当整体回滚","chat",image=chosen)}.isFailure)
        assertEquals(before,store.messages().size);assertEquals(1,RoleAssets(repo).list("a").size)
    }
    @Test fun concurrentVisiblePrefixSaveAndFinalCommitAlwaysSettle():Unit=runBlocking{
        val chosen=image()
        repeat(30){index->
            val t=ledger.begin("a","并发图片$index","chat",image=chosen);val lease=ChatAttemptLease();val start=CompletableDeferred<Unit>()
            val epoch=AppMutationGate.dataEpoch()
            val prefix=async(Dispatchers.IO){start.await();ledger.recordSpoken(t.id,1,"合成回复",epoch,{lease.isActive()},lease)}
            val finish=async(Dispatchers.IO){start.await();ledger.finish(t.id,1,"合成回复",lease=lease)}
            start.complete(Unit)
            withTimeout(8000){prefix.await();assertTrue(finish.await())}
            assertEquals(TurnState.COMPLETED,ledger.all().last().state)
        }
        assertEquals(60,store.messages().size)
    }
    @Test fun changingRouteWhileWaitingForVisibleReplyFailsInsteadOfStalling():Unit=runBlocking{
        configure("https://example.invalid/v1")
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("这段合成回复尚未确认显示")}
        val memory=MemoryEngine(scope,repo,ModelAccess(vault),client,{})
        val runner=ConversationRunner(scope,store,vault,client,repo,memory,{},{},displayReplies=true)
        withContext(Dispatchers.Main){assertTrue(runner.sendImage("a","合成图片",image()){})}
        withTimeout(10000){while(runner.previews["a"]?.bubbles.isNullOrEmpty())delay(10)}
        ChatImages.setEnabled(store.writableDatabase,true)
        withTimeout(5000){while(ledger.all().last().state==TurnState.PENDING||"a" in runner.sending)delay(10)}
        assertEquals(ChatFailure.SOURCE_CHANGED,ledger.all().last().failure)
        assertTrue(store.messages().none{!it.mine})
    }
    @Test fun directRouteResendsExactPictureForUnmentionedSecondTurnDetail():Unit=runBlocking{
        val bodies=Collections.synchronizedList(mutableListOf<String>())
        val chosen=image()
        val expected=hdHash(chosen.source,chosen.mime)
        TextTlsMock(maxRequests=2,responder={raw->bodies+=raw;success(if(bodies.size==1)"一朵黄色的花"else if(decodedHashes(raw)==listOf(expected))"右上角有蓝色三角形和数字7"else"缺图，无法回答")}).use{server->
            configure(server.base)
            val first=ledger.begin("a","先说主体","chat",image=chosen)
            val route=ChatImageRoute(store,vault,server.client(),first,config("chat",server.base),AppMutationGate.dataEpoch()){true}
            assertEquals("一朵黄色的花",(route.complete(config("chat",server.base),"synthetic-key-only",request(first)) as TextChatResult.Success).text)
            assertTrue(ledger.finishWithMemory(first.id,1,"一朵黄色的花",onCompleted={route.commit(it)}))
            val second=ledger.begin("a","右上角的符号和数字是什么？","chat")
            val next=ChatImageRoute(store,vault,server.client(),second,config("chat",server.base),AppMutationGate.dataEpoch()){true}
            val answer=next.complete(config("chat",server.base),"synthetic-key-only",request(second)) as TextChatResult.Success
            assertTrue(answer.text.contains("蓝色三角形和数字7"));assertEquals(2,server.calls.get())
            // 第 2 轮紧邻追问补带的是同一张高清压缩副本，不是原字节；本地原件哈希仍保持 chosen.hash。
            assertTrue(bodies.all{decodedHashes(it)==listOf(expected)});assertTrue(bodies.all{JSONObject(it).getString("model")=="chat"})
            assertEquals(chosen.hash,repo.read{db->ChatImages.ref(db,first.userMessageId)!!.hash})
            println("IMAGE_ROUTE_DIRECT hashes=${bodies.map{decodedHashes(it)}} second=${answer.text}")
        }
    }
    @Test fun auxiliaryRouteReusesHistoricalObservationAndChatNeverGetsPixels():Unit=runBlocking{
        val bodies=Collections.synchronizedList(mutableListOf<String>());val chosen=image()
        TextTlsMock(maxRequests=3,responder={raw->
            bodies+=raw;val model=JSONObject(raw).getString("model");val detailed=raw.contains("符号和数字")
            success(if(model=="vision")if(detailed&&decodedHashes(raw)==listOf(chosen.hash))"右上角有蓝色三角形和数字7"else"一朵黄色的花"else if(raw.contains("蓝色三角形和数字7"))"右上角有蓝色三角形和数字7"else"一朵黄色的花")
        }).use{server->
            configure(server.base,true)
            val first=ledger.begin("a","先说主体","chat",image=chosen)
            val route=ChatImageRoute(store,vault,server.client(),first,config("chat",server.base),AppMutationGate.dataEpoch()){true}
            val firstResult=route.complete(config("chat",server.base),"synthetic-key-only",request(first)) as TextChatResult.Success
            assertFalse(firstResult.text.contains("三角形"));assertTrue(ledger.finishWithMemory(first.id,1,firstResult.text,onCompleted={route.commit(it)}))
            val second=ledger.begin("a","哎","chat")
            val next=ChatImageRoute(store,vault,server.client(),second,config("chat",server.base),AppMutationGate.dataEpoch()){true}
            val result=next.complete(config("chat",server.base),"synthetic-key-only",request(second)) as TextChatResult.Success
            assertEquals("一朵黄色的花",result.text);assertTrue(ledger.finishWithMemory(second.id,1,result.text,onCompleted={next.commit(it)}))
            val vision=bodies.filter{JSONObject(it).getString("model")=="vision"};val chat=bodies.filter{JSONObject(it).getString("model")=="chat"}
            assertEquals(1,vision.size);assertEquals(2,chat.size);assertTrue(vision.all{decodedHashes(it)==listOf(chosen.hash)});assertTrue(chat.all{decodedHashes(it).isEmpty()&&!it.contains("data:image")})
            val rows=JSONObject(chat.last()).getJSONArray("messages")
            val content=(0 until rows.length()).map{rows.getJSONObject(it).getString("content")}
            assertTrue(content[content.indexOf("先说主体")+1].contains("辅助模型图片观察"))
            assertFalse(content.drop(content.indexOf("哎")+1).any{"辅助模型图片观察" in it})
            assertTrue(content.last().startsWith("[当前时间]"))
            val sources=repo.sources("a");assertEquals(listOf(1,0),sources.map{it.imageObservations.size});assertEquals("先说主体",sources[0].user.text)
            assertEquals("image",MemoryNumberedReferences(sources,emptyList()).sourceRows().getJSONObject(2).getString("side"))
            println("IMAGE_ROUTE_AUX visionHashes=${vision.map{decodedHashes(it)}} chatImages=${chat.map{decodedHashes(it).size}} second=${result.text}")
        }
    }
    @Test fun historicalImageFromDirectChatIsObservedOnlyOnceAfterSwitch():Unit=runBlocking{
        val chosen=ChatImages.prepare(pixels(width=307,height=251).inputStream())
        val first=ledger.begin("a","以前发的图","chat",image=chosen)
        assertTrue(ledger.finish(first.id,1,"看见了"))
        val calls=mutableListOf<String>()
        val client=object:TextChatClient{
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                calls+=config.id
                if(config.id=="chat"){
                    val source=request.messages.indexOfFirst{it.sourceMessageId==first.userMessageId.toString()}
                    assertTrue(request.messages[source+1].content.endsWith("旧图的观察"))
                    assertTrue(request.messages.last().turnContext)
                }
                return TextChatResult.Success(if(config.id=="vision")"旧图的观察" else "好")
            }
        }
        configure("https://example.invalid",true)
        for(input in listOf("第一次续聊","再次续聊")){
            if(input=="再次续聊"){
                // In this isolated fixture neither copy can supply bytes on the cache-hit turn.
                val db=store.writableDatabase
                val ref=requireNotNull(ChatImages.ref(db,first.userMessageId))
                val extracted=requireNotNull(ChatImages.source(db,ref).file)
                assertTrue(extracted.delete())
                val emptyAsset=android.content.ContentValues().apply{put("data",byteArrayOf())}
                assertEquals(1,db.update("role_assets",emptyAsset,"friend_id=? AND path=?",arrayOf("a",ref.path)))
            }
            val turn=ledger.begin("a",input,"chat")
            val chat=config("chat","https://example.invalid")
            val route=ChatImageRoute(store,vault,client,turn,chat,AppMutationGate.dataEpoch()){true}
            val reply=route.complete(chat,"synthetic",request(turn)) as TextChatResult.Success
            assertTrue(ledger.finishWithMemory(turn.id,1,reply.text,onCompleted={route.commit(it)}))
        }
        assertEquals(listOf("vision","chat","chat"),calls)
        assertEquals(listOf(0,1,0),repo.sources("a").map{it.imageObservations.size})
    }
    @Test fun actualHttpErrorsKeepStatusRedactPixelsAndNeverRetryOrFallback():Unit=runBlocking{
        for(status in listOf(400,401,402,403,413,415,422,429,500,503,302))TextTlsMock(status,response="{\"error\":\"synthetic image rejected data:image/jpeg;base64,PRIVATEPIXELS\"}").use{server->
            val c=config("chat",server.base);val result=server.client().complete(c,"synthetic-key-only",TextChatRequest(listOf(WireMessage("user","",images=listOf(WireImage("image/jpeg",image().bytes)))))) as TextChatResult.Failure
            assertEquals(status,result.httpStatus);assertEquals(1,server.calls.get());assertFalse(result.detail.contains("PRIVATEPIXELS"));assertTrue(result.detail.contains(status.toString()))
            if(status==400)assertEquals(ChatFailure.REJECTED,result.reason)
            if(status==413)assertEquals(ChatFailure.IMAGE_PROVIDER_LIMIT,result.reason)
        }
    }
    @Test fun missingAuxiliaryAndAuxiliaryFailureNeverCallChat():Unit=runBlocking{
        configure("https://example.invalid/v1");ChatImages.setEnabled(store.writableDatabase,true)
        val first=ledger.begin("a","合成问题","chat",image=image());var calls=0
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;return TextChatResult.Success("不应到达")}}
        val route=ChatImageRoute(store,vault,client,first,config("chat","https://example.invalid/v1"),AppMutationGate.dataEpoch()){true}
        val failure=runCatching{route.complete(config("chat","https://example.invalid/v1"),"synthetic-key-only",request(first))}.exceptionOrNull()
        assertEquals(ChatFailure.MISSING_VISION_MODEL,(failure as CompanionModelFailure).failure);assertEquals(0,calls)
        TextTlsMock(415,response="unsupported image").use{server->
            vault.save(config("vision",server.base),"synthetic-key-only");vault.setPurpose(ModelPurpose.AUX_VISION,"vision")
            val actual=ChatImageRoute(store,vault,server.client(),first,config("chat","https://example.invalid/v1"),AppMutationGate.dataEpoch()){true}
            val rejected=runCatching{actual.complete(config("chat","https://example.invalid/v1"),"synthetic-key-only",request(first))}.exceptionOrNull() as CompanionModelFailure
            assertEquals(ChatFailure.REJECTED,rejected.failure);assertTrue(rejected.detail.contains("415"));assertEquals(1,server.calls.get())
        }
    }
    @Test fun switchRoundTripOrCancelledLeaseRejectsLateResponseAndObservation():Unit=runBlocking{
        configure("https://example.invalid/v1",true);val t=ledger.begin("a","合成问题","chat",image=image())
        val started=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var active=true;var calls=0
        val late=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;started.complete(Unit);release.await();return TextChatResult.Success("晚到观察")}}
        val route=ChatImageRoute(store,vault,late,t,config("chat","https://example.invalid/v1"),AppMutationGate.dataEpoch()){active}
        val run=async(Dispatchers.IO){runCatching{route.complete(config("chat","https://example.invalid/v1"),"synthetic-key-only",request(t))}}
        started.await();ChatImages.setEnabled(store.writableDatabase,false);ChatImages.setEnabled(store.writableDatabase,true);active=false;release.complete(Unit)
        assertEquals(ChatFailure.SOURCE_CHANGED,(run.await().exceptionOrNull() as CompanionModelFailure).failure);assertEquals(1,calls)
        assertEquals(0,repo.read{db->db.rawQuery("SELECT count(*) FROM image_observations",null).use{it.moveToFirst();it.getInt(0)}})
    }
    @Test fun switchAndConfigurationRoundTripsIndependentlyRevokeImageAttempts():Unit=runBlocking{
        configure("https://example.invalid/v1",true);val t=ledger.begin("a","合成图片","chat",image=image())
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("合成观察")}
        val first=ChatImageRoute(store,vault,client,t,config("chat","https://example.invalid/v1"),AppMutationGate.dataEpoch()){true}
        first.complete(config("chat","https://example.invalid/v1"),"synthetic-key-only",request(t))
        ChatImages.setEnabled(store.writableDatabase,false);ChatImages.setEnabled(store.writableDatabase,true);assertFalse(first.current())
        val second=ChatImageRoute(store,vault,client,t,config("chat","https://example.invalid/v1"),AppMutationGate.dataEpoch()){true}
        second.complete(config("chat","https://example.invalid/v1"),"synthetic-key-only",request(t))
        val original=vault.list().first{it.id=="vision"};vault.save(original.copy(modelId="other"),"synthetic-key-only");vault.save(original,"synthetic-key-only");assertFalse(second.current())
        assertFalse(ledger.recordSpoken(t.id,1,"不应晚到写入",AppMutationGate.dataEpoch(),second::current));assertEquals(1,store.messages().size)
    }
    @Test fun pictureIdsCannotAliasDifferentPixelsAndRetractedPicturesDisappear():Unit=runBlocking{
        val chosen=image();val t=ledger.begin("a","","chat",id="same-picture-id",image=chosen)
        assertEquals(t,ledger.begin("a","","chat",id="same-picture-id",image=chosen))
        val other=ChatImages.prepare(pixels(Bitmap.CompressFormat.JPEG).inputStream())
        assertTrue(runCatching{ledger.begin("a","","chat",id="same-picture-id",image=other)}.isFailure)
        assertTrue(ledger.finish(t.id,1,"合成回复"));val source=repo.sources("a").single()
        assertEquals(chosen.hash,source.user.image!!.hash);assertEquals(chosen.hash,SourceDialogue.from(source.json()).user.image!!.hash)
        SourceChanges(repo).confirm(SourceChanges(repo).preview("a",t.userMessageId,"user","",true))
        assertNull(store.messages().first{it.id==t.userMessageId}.image)
        store.close();store=Store(context,name);repo=ProcessingRepository(store);ledger=ChatLedger(store)
        assertNull(store.messages().first{it.id==t.userMessageId}.image)
    }
    @Test fun legacyRecordReplaceRemovesChatPicturesAndPreservesUnrelatedAvatar():Unit=runBlocking{
        val t=ledger.begin("a","合成图片原话","chat",image=image());assertTrue(ledger.finish(t.id,1,"合成回复"))
        RoleAssets(repo).put("a",RoleAssets.Asset("avatar.bin","avatar","application/octet-stream",byteArrayOf(1,2,3)))
        val legacy=RoleArchiveRepository(store)
        assertTrue(runCatching{legacy.export("a",true)}.isFailure)
        val old=RoleArchive.validate(legacy.export("b",true).toString().toByteArray())
        legacy.commit(legacy.preview(old,"a"),true)
        assertTrue(store.messages().none{it.friendId=="a"})
        assertEquals(listOf("avatar.bin"),RoleAssets(repo).list("a").map{it.path})
        val exported=BackupRepository(store,vault).export("a");assertEquals(1,exported.files.size)
    }
    @Test fun imageObservationMemorySurvivesBackupAndImageSourceChangesInvalidateLockedEvidence():Unit=runBlocking{
        configure("https://example.invalid/v1",true)
        val first=ledger.begin("a","这是一张合成花图","chat",image=image());assertTrue(ledger.finish(first.id,1,"合成主体回复"))
        val second=ledger.begin("a","右上角有什么？","chat")
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("图中右上角有蓝色三角形和数字7")}
        val route=ChatImageRoute(store,vault,client,second,config("chat","https://example.invalid/v1"),AppMutationGate.dataEpoch()){true}
        route.complete(config("chat","https://example.invalid/v1"),"synthetic-key-only",request(second));assertTrue(ledger.finishWithMemory(second.id,1,"合成回答",onCompleted={route.commit(it)}))
        val source=repo.sources("a").last();val observation=source.imageObservations.single();val batches=MemoryBatchRepository(repo)
        val work=batches.prepare("a",listOf(source),"synthetic-config");batches.beginAttempt(work,"synthetic")
        val op=JSONObject().put("id","img_memory").put("target","new:image").put("op","ADD").put("category","EXPERIENCE_MEMORY").put("about","CHARACTER").put("text","我在对方分享的图里看到了蓝色三角形和数字7").put("core",false).put("evidence",org.json.JSONArray().put(JSONObject().put("turn",source.source.turnId).put("version",source.source.version).put("side","image").put("quote",observation.text).put("observation_id",observation.evidence.observationId)))
        assertTrue(MemoryOperationFormat.issues(op,1).isEmpty())
        val id=batches.apply(work,op);assertTrue(batches.complete(work,setOf("img_memory"),1,work.id));repo.setLock("a",id,true)
        val saved=repo.memories("a").single();assertEquals("image",saved.evidence.single().side);assertEquals(first.userMessageId,saved.evidence.single().image!!.imageSource.turnId)
        val backup=BackupRepository(store,vault)
        val future=backup.export("a");future.root["roles"].asJsonArray[0].asJsonObject["tables"].asJsonObject["image_observations"].asJsonArray[0].asJsonObject.addProperty("question_revision",99)
        assertTrue(runCatching{backup.preview(pack(future),"ADD")}.isFailure)
        val restoredId=backup.commit(backup.preview(pack(backup.export("a")),"ADD")).single()
        val restored=repo.memories(restoredId).single();assertTrue(repo.read{repo.evidenceValid(it,restored.evidence.single())});assertEquals(restoredId,restored.evidence.single().image!!.imageSource.characterId)
        assertNotEquals(first.userMessageId,restored.evidence.single().image!!.imageSource.turnId)
        repo.manualSave(restoredId,MemoryEditTarget(restored),"人工历史文字",MemoryCategory.EXPERIENCE_MEMORY,false,false,MemoryAbout.CHARACTER)
        val manualVersion=repo.memories(restoredId).single().version
        CompanionRepository(store).forget(restoredId,restored.evidence.single().image!!.imageSource.turnId)
        assertEquals(manualVersion,repo.memories(restoredId).single().version)
        val impact=SourceChanges(repo).preview("a",first.userMessageId,"user","修改合成附文",false);assertEquals(listOf(id),impact.memories.map{it.id})
        SourceChanges(repo).confirm(impact);val invalid=repo.memories("a").single();assertFalse(invalid.valid);assertTrue(invalid.locked);assertTrue(repo.candidates("a").isNotEmpty())
    }
    private fun pack(e:BackupRepository.Export)=BackupArchive.read(ByteArrayOutputStream().also{BackupArchive.write(e.root,e.files,it)}.toByteArray().inputStream())
    @Test fun imageBackupRemapsMessagesIncludesSwitchAndRejectsTamperingOrCancelledRestore():Unit=runBlocking{
        val chosen=image();val t=ledger.begin("a","合成图附文","chat",image=chosen);assertTrue(ledger.finish(t.id,1,"合成图片回复"))
        ChatImages.setEnabled(store.writableDatabase,true);val backup=BackupRepository(store,vault);val export=backup.export("a");assertFalse(export.root["preferences"].asJsonObject.has(ChatImages.SWITCH))
        val imported=backup.commit(backup.preview(pack(export),"ADD")).single();assertNotEquals("a",imported)
        val restored=store.messages().single{it.friendId==imported&&it.mine};assertNotEquals(t.userMessageId,restored.id);assertEquals(chosen.hash,restored.image!!.hash);assertEquals(chosen.hash,RoleArchive.hash(ChatImages.read(store.readableDatabase,restored.image!!)))
        assertTrue(ChatImages.enabled(store.readableDatabase))
        val old=backup.export("b");old.root["roles"].asJsonArray[0].asJsonObject["tables"].asJsonObject.apply{remove("chat_images");remove("image_observations")}
        assertEquals(1,backup.commit(backup.preview(pack(old),"ADD")).size)
        val damaged=backup.export("a");damaged.root["roles"].asJsonArray[0].asJsonObject["tables"].asJsonObject["chat_images"].asJsonArray[0].asJsonObject.addProperty("hash","0".repeat(64))
        assertTrue(runCatching{backup.preview(pack(damaged),"ADD")}.isFailure)
        val before=store.friends();val lease=ChatAttemptLease();lease.cancel()
        assertTrue(runCatching{backup.commit(backup.preview(pack(export),"ADD"),lease=lease)}.isFailure);assertEquals(before,store.friends())
        val all=backup.export();assertEquals("1",all.root["preferences"].asJsonObject[ChatImages.SWITCH].asString)
        all.root["preferences"].asJsonObject.remove(ChatImages.SWITCH);all.root["preferences"].asJsonObject.remove(ChatImages.SWITCH_REVISION)
        backup.commit(backup.preview(pack(all),"REPLACE"),true);assertFalse(ChatImages.enabled(store.readableDatabase))
    }
    @Test fun runnerSendsPureImageAndRetryKeepsTheOriginalPicture():Unit=runBlocking{
        configure("https://example.invalid/v1");var reject=true;val hashes=Collections.synchronizedList(mutableListOf<String>())
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            request.messages.flatMap{it.images}.forEach{hashes+=RoleArchive.hash(it.bytes)}
            return if(reject)TextChatResult.Failure(ChatFailure.REJECTED,415,"HTTP 415 合成不支持图片")else TextChatResult.Success("合成图片回复")
        }}
        val memory=MemoryEngine(scope,repo,ModelAccess(vault),client,{})
        val runner=ConversationRunner(scope,store,vault,client,repo,memory,{},{})
        val chosen=ChatImages.prepare(OriginalImageFixtures.paddedJpeg(300_000,320,280).inputStream());withContext(Dispatchers.Main){assertTrue(runner.sendImage("a","",chosen) {});chosen.close();chosen.close()}
        withTimeout(20000){while(ledger.all().lastOrNull()?.state!=TurnState.FAILED)delay(20)}
        val failed=ledger.all().last();assertFalse(chosen.source.file!!.exists());assertEquals(ChatFailure.REJECTED,failed.failure);assertEquals("",store.messages().first{it.id==failed.userMessageId}.text)
        reject=false;withContext(Dispatchers.Main){withTimeout(5000){while("a" in runner.sending)delay(10)};runner.retry(failed)}
        withTimeout(20000){while(ledger.all().last().state!=TurnState.COMPLETED)delay(20)}
        assertEquals(2,ledger.all().last().attempt);assertTrue(hashes.size>=2&&hashes.all{it==hashes.first()}&&hashes.first()!=chosen.hash);assertEquals(1,store.messages().count{it.mine&&it.friendId=="a"})
    }
    @Test fun realRunnerStreamingTransportKeepsBothFollowupRoutes():Unit=runBlocking{
        for(aux in listOf(false,true)){
            val role=if(aux)"b"else"a";val chosen=image();val expectedHash=hdHash(chosen.source,chosen.mime);val bodies=Collections.synchronizedList(mutableListOf<String>())
            val sentHash=arrayOf("")
            TextTlsMock(maxRequests=if(aux)3 else 2,responder={raw->
                bodies+=raw;val model=JSONObject(raw).getString("model");val detail=raw.contains("符号和数字")
                val hashes=decodedHashes(raw)
                if(hashes.isNotEmpty()&&sentHash[0].isEmpty())sentHash[0]=hashes.single()
                val hasPicture=hashes.size==1&&hashes.single()==sentHash[0]
                success(if(model=="vision")if(detail&&hasPicture)"蓝色三角形和数字7"else"黄色的花"else if((!aux&&detail&&hasPicture)||(aux&&raw.contains("蓝色三角形和数字7")))"蓝色三角形和数字7"else"黄色的花")
            }).use{server->
                configure(server.base,aux);val client=server.client();val memory=MemoryEngine(scope,repo,ModelAccess(vault),client,{})
                val runner=ConversationRunner(scope,store,vault,client,repo,memory,{},{})
                suspend fun send(text:String,picture:PendingChatImage?):ChatTurn{
                    val before=ledger.all().size;withContext(Dispatchers.Main){assertTrue(runner.sendImage(role,text,picture){})}
                    withTimeout(20000){while(ledger.all().size<=before||ledger.all().last().state==TurnState.PENDING||role in runner.sending)delay(20)}
                    return ledger.all().last().also{assertEquals(it.toString(),TurnState.COMPLETED,it.state)}
                }
                send("先说主体",chosen);send("右上角的符号和数字是什么？",null)
                assertTrue(store.messages().last{it.friendId==role&&!it.mine}.text.contains(if(aux)"黄色的花" else "蓝色三角形和数字7"))
                assertTrue("线上发送的是默认高清轻压缩副本",sentHash[0].isNotEmpty()&&sentHash[0]==expectedHash)
                val chat=bodies.filter{JSONObject(it).getString("model")=="chat"};val vision=bodies.filter{JSONObject(it).getString("model")=="vision"}
                assertEquals(2,chat.size);assertTrue(chat.all{JSONObject(it).getBoolean("stream")})
                if(aux){assertEquals(1,vision.size);assertTrue(chat.all{decodedHashes(it).isEmpty()});assertTrue(vision.all{decodedHashes(it)==listOf(sentHash[0])})}
                else{assertTrue(vision.isEmpty());assertTrue(chat.all{decodedHashes(it)==listOf(sentHash[0])})}
                println("IMAGE_RUNNER_TWO_TURN auxiliary=$aux chat=${chat.size} aux=${vision.size} chatHashes=${chat.map{decodedHashes(it)}}")
            }
        }
    }
    @Test fun auxiliaryRouteInheritsOutputStreamingAndThinkingConfig():Unit=runBlocking{
        val chosen=image()
        fun sseReply(text:String):String{
            val delta=JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("index",0).put("delta",JSONObject().put("content",text))))
            val done=JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("index",0).put("delta",JSONObject()).put("finish_reason","stop")))
            return "data: $delta\n\ndata: $done\n\ndata: [DONE]\n\n"
        }
        // Opposite streaming flags between chat and aux vision, plus >8000-char observation surviving backup round-trip.
        for(visionStream in listOf(true,false)){
            val chatStream=!visionStream
            val role=if(visionStream)"a" else "b"
            val expectedOutput=if(visionStream)3072 else 4096
            val expectedEffort=if(visionStream)"low" else "high"
            val longObservation="可见细节。".repeat(1700) // 8500 chars (> 8000), still within chat context
            val visionBodies=Collections.synchronizedList(mutableListOf<JSONObject>())
            val chatBodies=Collections.synchronizedList(mutableListOf<JSONObject>())
            TextTlsMock(
                maxRequests=1,
                contentType=if(visionStream)"text/event-stream" else "application/json",
                responder={raw->visionBodies+=JSONObject(raw);if(visionStream)sseReply(longObservation) else success(longObservation)}
            ).use{visionServer->
                TextTlsMock(
                    shareTlsWith=visionServer,
                    maxRequests=1,
                    contentType=if(chatStream)"text/event-stream" else "application/json",
                    responder={raw->chatBodies+=JSONObject(raw);if(chatStream)sseReply("主模型收到观察") else success("主模型收到观察")}
                ).use{chatServer->
                    val chatCfg=config("chat",chatServer.base).copy(streamReplies=chatStream)
                    val visionCfg=ModelConfig("vision","合成辅助看图","custom",visionServer.base,"vision",contextTokens=128000,outputTokens=expectedOutput,thinkingCustom="""{"reasoning_effort":"$expectedEffort"}""",streamReplies=visionStream)
                    vault.save(chatCfg,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,"chat")
                    vault.save(visionCfg,"synthetic-key-only");vault.setPurpose(ModelPurpose.AUX_VISION,"vision")
                    ChatImages.setEnabled(store.writableDatabase,true)
                    val turn=ledger.begin(role,"帮我看看图里细节（visionStream=$visionStream）","chat",image=chosen)
                    val route=ChatImageRoute(store,vault,visionServer.client(15000),turn,chatCfg,AppMutationGate.dataEpoch()){true}
                    val result=if(chatStream)route.streamEvents(chatCfg,"synthetic-key-only",request(turn)){} else route.complete(chatCfg,"synthetic-key-only",request(turn))
                    assertTrue("visionStream=$visionStream result=$result",result is TextChatResult.Success)
                    assertEquals("主模型收到观察",(result as TextChatResult.Success).text)
                    assertTrue(ledger.finishWithMemory(turn.id,1,result.text,onCompleted={route.commit(it)}))
                    val visionBody=visionBodies.single()
                    val chatBody=chatBodies.single()
                    assertEquals(expectedOutput,visionBody.getInt("max_tokens"))
                    assertEquals(visionStream,visionBody.getBoolean("stream"))
                    assertEquals(expectedEffort,visionBody.getString("reasoning_effort"))
                    assertEquals(chatStream,chatBody.getBoolean("stream"))
                    // Full export -> preview -> restore must accept and preserve the 8500-char observation verbatim.
                    val backup=BackupRepository(store,vault)
                    val exported=backup.export(role)
                    val restoredId=backup.commit(backup.preview(pack(exported),"ADD")).single()
                    val restoredBody=repo.read{db->db.rawQuery("SELECT body FROM image_observations WHERE friend_id=?",arrayOf(restoredId)).use{check(it.moveToFirst());it.getString(0)}}
                    assertEquals(longObservation,restoredBody)
                }
            }
        }
        // Small-context main model + large-context auxiliary vision model: original image tokens must be checked against vision, not chat.
        run {
            store.add(listOf(Friend("c","小上下文角色","小上下文测试")),false)
            val visionBodies=Collections.synchronizedList(mutableListOf<JSONObject>())
            val chatBodies=Collections.synchronizedList(mutableListOf<JSONObject>())
            TextTlsMock(maxRequests=1,contentType="text/event-stream",responder={raw->visionBodies+=JSONObject(raw);sseReply("画面里有一朵黄花")}).use{visionServer->
                TextTlsMock(shareTlsWith=visionServer,maxRequests=1,contentType="application/json",responder={raw->chatBodies+=JSONObject(raw);success("收到短观察")}).use{chatServer->
                    val smallChat=ModelConfig("chat","小上下文主模型","custom",chatServer.base,"chat",contextTokens=4096,outputTokens=2048,streamReplies=false)
                    val bigVision=ModelConfig("vision","大上下文辅助","custom",visionServer.base,"vision",contextTokens=128000,outputTokens=3072,streamReplies=true)
                    vault.save(smallChat,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,"chat")
                    vault.save(bigVision,"synthetic-key-only");vault.setPurpose(ModelPurpose.AUX_VISION,"vision")
                    ChatImages.setEnabled(store.writableDatabase,true)
                    val turn=ledger.begin("c","看看这张图","chat",image=chosen)
                    val ctx=ledger.context(turn.id)
                    val smallReq=(CompanionPrompt.build(ctx.friend,RolePromptStore.decode(ctx.rawPrompts),ctx.recent,ctx.input,inputImage=ctx.image,currentMessageId=turn.userMessageId,capacity=4096,outputLimit=2048) as PromptBuild.Ready).request
                    val route=ChatImageRoute(store,vault,visionServer.client(15000),turn,smallChat,AppMutationGate.dataEpoch()){true}
                    val result=route.complete(smallChat,"synthetic-key-only",smallReq)
                    assertTrue("small-chat/big-vision result=$result",result is TextChatResult.Success)
                    assertEquals(1,visionBodies.size);assertEquals(1,chatBodies.size)
                    assertTrue(visionBodies.single().getBoolean("stream"))
                    assertFalse(chatBodies.single().getBoolean("stream"))
                }
            }
        }
        // Truncated auxiliary vision call should report structured aux metadata and configured output limit.
        TextTlsMock(maxRequests=1,responder={
            JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("finish_reason","length").put("message",JSONObject().put("content","只看了一半")))).toString()
        }).use{server->
            val chatCfg=config("chat",server.base).copy(streamReplies=false)
            val visionCfg=ModelConfig("vision","合成辅助看图","custom",server.base,"vision",contextTokens=128000,outputTokens=3072,streamReplies=false)
            vault.save(chatCfg,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,"chat")
            vault.save(visionCfg,"synthetic-key-only");vault.setPurpose(ModelPurpose.AUX_VISION,"vision")
            ChatImages.setEnabled(store.writableDatabase,true)
            val turn=ledger.begin("a","测截断提示","chat",image=chosen)
            val route=ChatImageRoute(store,vault,server.client(15000),turn,chatCfg,AppMutationGate.dataEpoch()){true}
            val err=runCatching{route.complete(chatCfg,"synthetic-key-only",request(turn))}.exceptionOrNull() as CompanionModelFailure
            assertEquals(ChatFailure.TRUNCATED,err.failure)
            assertEquals("aux_vision",err.meta?.route)
            assertEquals("vision",err.meta?.modelConfigId)
            assertEquals(3072,err.meta?.outputTokens)
            assertTrue(err.detail,err.detail.contains("3072"))
        }
        // Auxiliary HTTP error keeps provider body verbatim (including trailing spaces) and redacts secrets in modelId.
        val leakedSecret="sk-accidentally-pasted-into-model-id"
        TextTlsMock(status=415,maxRequests=1,response="unsupported image   ").use{server->
            val chatCfg=config("chat",server.base).copy(streamReplies=false)
            val visionCfg=ModelConfig("vision","合成辅助看图","custom",server.base,"bad-$leakedSecret",contextTokens=128000,outputTokens=3072,streamReplies=false)
            vault.save(chatCfg,"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,"chat")
            vault.save(visionCfg,leakedSecret);vault.setPurpose(ModelPurpose.AUX_VISION,"vision")
            ChatImages.setEnabled(store.writableDatabase,true)
            val turn=ledger.begin("b","测原文边界与脱敏","chat",image=chosen)
            val route=ChatImageRoute(store,vault,server.client(15000),turn,chatCfg,AppMutationGate.dataEpoch()){true}
            val err=runCatching{route.complete(chatCfg,"synthetic-key-only",request(turn))}.exceptionOrNull() as CompanionModelFailure
            assertEquals(ChatFailure.REJECTED,err.failure)
            assertTrue("trailing whitespace preserved: '${err.detail}'",err.detail.endsWith("unsupported image   "))
            assertFalse(err.detail.contains("阶段："))
            assertEquals("aux_vision",err.meta?.route)
            assertFalse("secret redacted from modelId",err.meta?.modelId.orEmpty().contains(leakedSecret))
            val shown=ChatFailureText.full(err.failure,err.detail,err.meta)
            assertFalse(shown.contains(leakedSecret))
            assertTrue(shown.contains("失败阶段：\n辅助看图（"))
            assertTrue(shown.endsWith("服务返回的原文：\n${err.detail}"))
        }
    }

    private fun recordingClient(captured:MutableList<TextChatRequest>,hashes:MutableList<List<String>>?=null)=object:TextChatClient{
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            captured+=request;hashes?.add(request.messages.flatMap{it.images}.map{RoleArchive.hash(it.bytes)});return TextChatResult.Success("合成回复")
        }
    }
    private fun hashesOf(request:TextChatRequest)=request.messages.flatMap{it.images}.map{RoleArchive.hash(it.bytes)}

    @Test fun defaultSendUsesHdCopyWhileOriginalFlagSendsRawBytesForThatTurnOnly():Unit=runBlocking{
        configure("https://example.invalid/v1")
        val cfg=config("chat","https://example.invalid/v1")
        val captured=Collections.synchronizedList(mutableListOf<TextChatRequest>());val hashes=Collections.synchronizedList(mutableListOf<List<String>>());val client=recordingClient(captured,hashes)
        // 1) 默认发送：线上是高清轻压缩副本，本地保存的原件哈希不变，偏好表无原图标记。
        val p=ChatImages.prepare(OriginalImageFixtures.paddedJpeg(300_000,320,280).inputStream());val expectedHd=hdHash(p.source,p.mime)
        assertNotEquals("默认发送副本不等同于带元数据补齐的原字节",p.hash,expectedHd)
        val t1=ledger.begin("a","默认发送","chat",image=p);p.close();val ref1=ChatImages.ref(store.readableDatabase,t1.userMessageId)!!
        val r1=ChatImageRoute(store,vault,client,t1,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r1.complete(cfg,"synthetic-key-only",request(t1)) is TextChatResult.Success)
        assertEquals(listOf(expectedHd),hashes.last())
        assertEquals("本地原件哈希保持不变",p.hash,RoleArchive.hash(ChatImages.read(store.readableDatabase,ref1)))
        assertFalse(ChatImageOriginals.isSet(store.readableDatabase,t1.id));finish(t1)
        // 2) 勾选「发原图」：发送原字节；仅此轮偏好表有标记。
        val p2=ChatImages.prepare(OriginalImageFixtures.paddedJpeg(300_000,320,280).inputStream());val raw2=p2.hash;val hd2=hdHash(p2.source,p2.mime)
        val t2=ledger.begin("a","发原图","chat",image=p2,sendOriginal=true);p2.close()
        assertTrue(ChatImageOriginals.isSet(store.readableDatabase,t2.id))
        val r2=ChatImageRoute(store,vault,client,t2,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r2.complete(cfg,"synthetic-key-only",request(t2)) is TextChatResult.Success)
        assertEquals(listOf(raw2),hashes.last());assertNotEquals(hd2,hashes.last().single());finish(t2)
        // 3) 原图超 20 MB：即使勾选也不写标记、不可直发，自动退回高清轻压缩。
        val bigBytes=OriginalImageFixtures.padJpeg(pixels(Bitmap.CompressFormat.JPEG),20_000_001)
        val p3=ChatImages.prepare(bigBytes.inputStream());val raw3=p3.hash
        val t3=ledger.begin("a","超限原图","chat",image=p3,sendOriginal=true);p3.close()
        assertFalse("超 20 MB 不写原图授权",ChatImageOriginals.isSet(store.readableDatabase,t3.id))
        val ref3=ChatImages.ref(store.readableDatabase,t3.userMessageId)!!
        val expectedHd3=hdHash(ChatImages.source(store.readableDatabase,ref3),ref3.mime,ref3.messageId)
        val r3=ChatImageRoute(store,vault,client,t3,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r3.complete(cfg,"synthetic-key-only",request(t3)) is TextChatResult.Success)
        assertEquals(listOf(expectedHd3),hashes.last());assertNotEquals(raw3,hashes.last().single());finish(t3)
        // 4) 下一轮不再携带授权（按次勾选，不做常开）。
        val t4=ledger.begin("a","普通下一轮","chat")
        assertFalse(ChatImageOriginals.isSet(store.readableDatabase,t4.id));finish(t4)
    }
    private suspend fun finish(t:ChatTurn){assertTrue(ledger.finishWithMemory(t.id,1,"合成回复",onCompleted={}))}

    @Test fun secondTurnRidesOneHdImageThirdTurnStripsOldImagesWithProgramPrefix():Unit=runBlocking{
        configure("https://example.invalid/v1")
        val cfg=config("chat","https://example.invalid/v1")
        val captured=Collections.synchronizedList(mutableListOf<TextChatRequest>());val hashes=Collections.synchronizedList(mutableListOf<List<String>>());val client=recordingClient(captured,hashes)
        val chosen=image();val expected=hdHash(chosen.source,chosen.mime)
        suspend fun send(text:String,picture:PendingChatImage?,role:String="a"):Pair<ChatTurn,TextChatRequest>{
            val t=ledger.begin(role,text,"chat",image=picture);picture?.close()
            val route=ChatImageRoute(store,vault,client,t,cfg,AppMutationGate.dataEpoch()){true}
            assertTrue(route.complete(cfg,"synthetic-key-only",request(t)) is TextChatResult.Success)
            val sent=captured.last();finish(t);return t to sent
        }
        // 第 1 轮：本轮新图必带（高清）。
        val (t1,req1)=send("先说主体",chosen)
        assertEquals(listOf(expected),hashes.last())
        // 第 2 轮：紧邻追问，无新记图/引用 → 至多补带上一轮 1 张高清。
        val (_,req2)=send("右上角是什么",null)
        assertEquals(listOf(expected),hashes.last())
        assertTrue("历史轮原话未被前缀污染",req2.messages.any{it.sourceMessageId==t1.userMessageId.toString()&&it.content=="先说主体"&&(it.images.size==1||it.imageRefs.size==1)})
        // 第 3 轮：上一轮无图、无必带 → 更早旧图不再重传，移除 imageRefs 并加程序前缀，sourcePrefix 保持原话偏移正确。
        val (_,req3)=send("换个话题聊聊",null)
        assertTrue("第 3 轮不再携带任何图片字节",hashes.last().isEmpty())
        val note="[此前发过一张图片，本次未重复附图]"
        val hist=req3.messages.single{it.sourceMessageId==t1.userMessageId.toString()}
        assertTrue(hist.imageRefs.isEmpty())
        assertEquals(note+"\n先说主体",hist.content)
        assertEquals(note.length+1,hist.sourcePrefix)
        assertEquals("先说主体",hist.content.substring(hist.sourcePrefix))
        assertTrue(req3.messages.last{it.role=="user"}.content=="换个话题聊聊")
        // 无附文的纯图轮：前缀独占正文，sourcePrefix 覆盖整个程序前缀。
        send("",image(),role="b")
        send("继续",null,role="b")
        val (_,reqB3)=send("再换个话题",null,role="b")
        assertTrue(hashes.last().isEmpty())
        val histB=reqB3.messages.single{it.role=="user"&&it.content.startsWith(note)}
        assertEquals(note,histB.content);assertEquals(note.length,histB.sourcePrefix)
    }

    @Test fun explicitQuoteFetchesRetiredOlderImageAsHdCopy():Unit=runBlocking{
        configure("https://example.invalid/v1")
        val cfg=config("chat","https://example.invalid/v1")
        val captured=Collections.synchronizedList(mutableListOf<TextChatRequest>());val hashes=Collections.synchronizedList(mutableListOf<List<String>>());val client=recordingClient(captured,hashes)
        val chosen=image();val expected=hdHash(chosen.source,chosen.mime)
        val t1=ledger.begin("a","这是哪张图","chat",image=chosen);chosen.close()
        val r1=ChatImageRoute(store,vault,client,t1,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r1.complete(cfg,"synthetic-key-only",request(t1)) is TextChatResult.Success);finish(t1)
        val t2=ledger.begin("a","换个话题","chat");finish(t2)
        // 让第 1 轮滑出近期窗口（被总结退休），原图仍存于本地 chat_images。
        val version=repo.read{db->db.rawQuery("SELECT source_revision FROM chat_turns WHERE id=?",arrayOf(t1.id)).use{it.moveToFirst();it.getLong(0)}}
        repo.tx{db->db.execSQL("INSERT OR IGNORE INTO memory_retired(friend_id,source_user_id,source_version,batch_id) VALUES(?,?,?,?)",arrayOf<Any>("a",t1.userMessageId,version,"synthetic-retire"))}
        assertTrue("第 1 轮已不在近期窗口",repo.recentSources("a").none{it.source.turnId==t1.userMessageId})
        val t3=ledger.begin("a","这张之前那图还能看到吗","chat",quote=ChatReplyQuote(t1.userMessageId,true,"这是哪张图"))
        val ctx3=ledger.context(t3.id);assertNotNull("引用在窗外仍保留",ctx3.quote)
        val r3=ChatImageRoute(store,vault,client,t3,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r3.complete(cfg,"synthetic-key-only",request(t3)) is TextChatResult.Success)
        // 显式引用的老图定点取回：高清轻压缩副本附在当前用户消息，且只用 1 张。
        assertEquals(listOf(expected),hashes.last())
        assertTrue(captured.last().messages.any{it.sourceMessageId==t3.userMessageId.toString()&&it.images.size==1})
        assertTrue(captured.last().messages.none{it.sourceMessageId==t1.userMessageId.toString()&&it.imageRefs.isNotEmpty()})
        finish(t3)
    }

    @Test fun originalFlagTravelsThroughRoleAndFullBackupRoundTrip():Unit=runBlocking{
        val p=image();val t=ledger.begin("a","原图备份","chat",image=p,sendOriginal=true);p.close();finish(t)
        val backup=BackupRepository(store,vault)
        val export=backup.export("a")
        val rolePrefs=export.root["roles"].asJsonArray[0].asJsonObject["preferences"].asJsonObject
        assertEquals("1",rolePrefs[ChatImageOriginals.PREFIX+t.id]?.asString)
        val all=backup.export()
        assertFalse("轮次偏好不进全局设置",all.root["preferences"].asJsonObject.keySet().any{it.startsWith(ChatImageOriginals.PREFIX)})
        assertTrue(all.root["roles"].asJsonArray.any{role->role.asJsonObject["preferences"].asJsonObject.keySet().any{it.startsWith(ChatImageOriginals.PREFIX)}})
        assertTrue(backup.commit(backup.preview(pack(all),"ADD")).isNotEmpty())
        val imported=backup.commit(backup.preview(pack(export),"ADD")).single()
        val restored=ledger.all().single{it.friendId==imported&&it.id!=t.id}
        assertTrue("备份往返保留发原图标记并按新轮次重映射",ChatImageOriginals.isSet(store.readableDatabase,restored.id))
        assertTrue(ChatImageOriginals.isSetForMessage(store.readableDatabase,imported,restored.userMessageId))
        val reExport=backup.export(imported).root["roles"].asJsonArray[0].asJsonObject["preferences"].asJsonObject
        assertEquals("1",reExport[ChatImageOriginals.PREFIX+restored.id]?.asString)
    }

    @Test fun quotedInWindowImageIsSentExactlyOncePerHop():Unit=runBlocking{
        configure("https://example.invalid/v1")
        val cfg=config("chat","https://example.invalid/v1")
        val captured=Collections.synchronizedList(mutableListOf<TextChatRequest>())
        val hashes=Collections.synchronizedList(mutableListOf<List<String>>())
        val perRequest=Collections.synchronizedList(mutableListOf<Int>())
        val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{
            captured+=request;hashes+=request.messages.flatMap{it.images}.map{RoleArchive.hash(it.bytes)}
            perRequest+=request.messages.sumOf{it.images.size}
            return if(perRequest.size==1)TextChatResult.Success("",listOf(ChatToolCall("call-1","agent_history_search","{}")))
                else TextChatResult.Success("合成回复")
        }}
        val chosen=image();val expected=hdHash(chosen.source,chosen.mime)
        // 第 1 轮发图（独立客户端，不计入后续被测请求）；第 2 轮文字；第 3 轮显式引用仍在近期窗口内的第 1 轮图片。
        val setup=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Success("合成回复")}
        val t1=ledger.begin("a","先说主体","chat",image=chosen);chosen.close()
        val r1=ChatImageRoute(store,vault,setup,t1,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r1.complete(cfg,"synthetic-key-only",request(t1)) is TextChatResult.Success);finish(t1)
        val t2=ledger.begin("a","随便聊聊","chat");finish(t2)
        val t3=ledger.begin("a","回头看那张图","chat",quote=ChatReplyQuote(t1.userMessageId,true,"先说主体"))
        val base=request(t3)
        val route=ChatImageRoute(store,vault,client,t3,cfg,AppMutationGate.dataEpoch()){true}
        val first=route.complete(cfg,"synthetic-key-only",base) as TextChatResult.Success
        assertEquals(1,first.toolCalls.size)
        // 模拟多跳工具续轮：追加 assistant(tool_calls)+tool 结果后再发一次，每跳仍仅 1 张。
        val hop2=base.copy(messages=base.messages+WireMessage("assistant","",first.toolCalls)+WireMessage("tool","合成工具结果",toolCallId=first.toolCalls.single().id,name=first.toolCalls.single().name))
        val second=route.complete(cfg,"synthetic-key-only",hop2) as TextChatResult.Success
        assertEquals("合成回复",second.text)
        assertEquals(2,perRequest.size)
        assertEquals("整份请求每跳严格只发 1 张图，绝不重复两份",listOf(1,1),perRequest.toList())
        assertTrue(hashes.flatten().all{it==expected})
        assertTrue(captured.all{it.messages.count{m->m.role=="user"&&m.images.isNotEmpty()}==1})
        finish(t3)
    }

    @Test fun supersededFirstQuoteOfRetiredWindowImageSurvivesInDirectBatch():Unit=runBlocking{
        configure("https://example.invalid/v1")
        val cfg=config("chat","https://example.invalid/v1")
        val captured=Collections.synchronizedList(mutableListOf<TextChatRequest>())
        val hashes=Collections.synchronizedList(mutableListOf<List<String>>())
        val client=recordingClient(captured,hashes)
        val chosen=ChatImages.prepare(OriginalImageFixtures.paddedJpeg(300_000,320,280).inputStream());val rawHash=chosen.hash;val expected=hdHash(chosen.source,chosen.mime)
        assertNotEquals(rawHash,expected)
        // 老图轮开启了「发原图」并被总结滑出近期窗口。
        val t1=ledger.begin("a","这是哪张图","chat",image=chosen,sendOriginal=true);chosen.close()
        val r1=ChatImageRoute(store,vault,client,t1,cfg,AppMutationGate.dataEpoch()){true}
        assertTrue(r1.complete(cfg,"synthetic-key-only",request(t1)) is TextChatResult.Success);finish(t1)
        val t2=ledger.begin("a","换个话题","chat");finish(t2)
        val version=repo.read{db->db.rawQuery("SELECT source_revision FROM chat_turns WHERE id=?",arrayOf(t1.id)).use{it.moveToFirst();it.getLong(0)}}
        repo.tx{db->db.execSQL("INSERT OR IGNORE INTO memory_retired(friend_id,source_user_id,source_version,batch_id) VALUES(?,?,?,?)",arrayOf<Any>("a",t1.userMessageId,version,"synthetic-retire"))}
        assertTrue("老图已滑出近期窗口",repo.recentSources("a").none{it.source.turnId==t1.userMessageId})
        // 延迟回复/连发：第 1 句引用窗外老图（随后被第 2 句 SUPERSEDED），第 2 句纯文字无引用。
        val t3=ledger.begin("a","这张老图是什么","chat",id="turn-quote-old",quote=ChatReplyQuote(t1.userMessageId,true,"这是哪张图"),waiting=true)
        val t4=ledger.begin("a","再补一句纯文字","chat",id="turn-plain-next",waiting=true,previousWaitId=t3.id)
        assertEquals("同批首句",t3.userMessageId,ledger.claimWait(t4))
        val ctx=ledger.context(t4.id)
        assertNull("当前末条无引用",ctx.quote)
        assertNotNull("同批首句的引用仍在近期引用记录里",ctx.recentQuotes[t3.userMessageId])
        assertTrue("请求里无任何当前窗口图片",ctx.recent.none{it.image!=null})
        val built=(CompanionPrompt.build(ctx.friend,RolePromptStore.decode(ctx.rawPrompts),ctx.recent,ctx.input,quote=ctx.quote,recentQuotes=ctx.recentQuotes,currentMessageId=t4.userMessageId,capacity=128000) as PromptBuild.Ready).request
        assertTrue(built.messages.all{it.imageRefs.isEmpty()})
        // 直连路由：批首为 t3，当前为 t4（batchFirst 由 claimWait 得出）。
        val route=ChatImageRoute(store,vault,client,t4,cfg,AppMutationGate.dataEpoch(),batchFirst=t3.userMessageId){true}
        assertTrue(route.complete(cfg,"synthetic-key-only",built) is TextChatResult.Success)
        assertTrue("必须取回窗外老图",hashes.isNotEmpty())
        assertEquals("整份请求仅附 1 份引用老图",listOf(expected),hashes.last())
        assertTrue("原图授权不延续：发送的是高清副本而非原字节",rawHash!=hashes.last().single())
        val totalImages=captured.last().messages.sumOf{it.images.size}
        assertEquals(1,totalImages)
        val carrier=captured.last().messages.single{it.images.isNotEmpty()}
        assertEquals("引用图补挂在发起引用的用户消息上",t3.userMessageId.toString(),carrier.sourceMessageId)
        finish(t4)
    }
}
