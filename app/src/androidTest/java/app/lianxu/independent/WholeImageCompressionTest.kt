package app.lianxu.independent

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.Base64

class WholeImageCompressionTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var store:Store;private lateinit var vault:ModelVault;private lateinit var ledger:ChatLedger;private lateinit var name:String
    @Before fun setup()=runBlocking{name="compression-${System.nanoTime()}.db";store=Store(context,name);ledger=ChatLedger(store);store.add(listOf(Friend("r","合成角色","合成测试")),false);vault=ModelVault(context,"compression-${System.nanoTime()}",store)}
    @After fun cleanup(){vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase(name)}
    private fun config(id:String="chat",base:String="https://example.invalid/v1")=ModelConfig(id,"合成$id","custom",base,id,128000,2048)
    private fun setupModels(base:String,aux:Boolean){vault.save(config(base=base),"synthetic-key-only");vault.setPurpose(ModelPurpose.CHAT,"chat");vault.save(config("vision",base),"synthetic-key-only");vault.setPurpose(ModelPurpose.AUX_VISION,"vision");ChatImages.setEnabled(store.writableDatabase,aux)}
    private fun image(bytes:Int,width:Int=120,height:Int=100)=ChatImages.prepare(OriginalImageFixtures.paddedJpeg(bytes,width,height).inputStream(),context.cacheDir)
    private fun request(t:ChatTurn,refs:List<ChatImageRef>)=TextChatRequest(listOf(WireMessage("user",runBlocking{ledger.context(t.id)}.input,sourceMessageId=t.userMessageId.toString(),imageRefs=refs)))
    private fun evidence(name:String,j:JSONObject){val dir=File(context.getExternalFilesDir(null),"compression-evidence").apply{mkdirs()};File(dir,"$name.json").writeText(j.toString(2))}
    @Test fun formatsExifAndOldBackupsKeepTheirOriginalMeaning():Unit=runBlocking{
        for(format in listOf(Bitmap.CompressFormat.PNG,Bitmap.CompressFormat.JPEG,Bitmap.CompressFormat.WEBP_LOSSLESS)){
            val raw=OriginalImageFixtures.picture(format=format);ChatImages.prepare(raw.inputStream(),context.cacheDir).use{assertArrayEquals(raw,it.bytes)}
        }
        assertTrue(runCatching{ChatImages.prepare(OriginalImageFixtures.png16(animated=true).inputStream(),context.cacheDir)}.isFailure)
        assertTrue(runCatching{ChatImages.prepare("unsupported".byteInputStream(),context.cacheDir)}.isFailure)
        val file=File.createTempFile("exif-",".jpg",context.cacheDir)
        try{
            file.writeBytes(OriginalImageFixtures.picture(120,200,Bitmap.CompressFormat.JPEG))
            ExifInterface(file.path).apply{setAttribute(ExifInterface.TAG_ORIENTATION,"6");setAttribute(ExifInterface.TAG_ARTIST,"synthetic-only");saveAttributes()}
            val raw=OriginalImageFixtures.padJpeg(file.readBytes(),20_000_001);val p=ChatImages.prepare(raw.inputStream(),context.cacheDir);val t=ledger.begin("r","方向","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!
            WholeImageDelivery.prepare(context,listOf(ref),{ChatImages.source(store.readableDatabase,it)},{ }).use{d->val copy=d.images.values.single();val info=ChatImages.inspect(copy.source);assertEquals(200,info.width);assertEquals(120,info.height);assertEquals(1,info.orientation);assertNull(copy.source.input().use{ExifInterface(it).getAttribute(ExifInterface.TAG_ARTIST)})}
            assertEquals("synthetic-only",ChatImages.source(store.readableDatabase,ref).input().use{ExifInterface(it).getAttribute(ExifInterface.TAG_ARTIST)});ledger.finishWithMemory(t.id,1,"结束",onCompleted={})
        }finally{file.delete()}
    }
    @Test fun oldBackupAndVersion17MigrationRemainHistoricalCopies():Unit=runBlocking{
        val old=OriginalImageFixtures.picture(format=Bitmap.CompressFormat.JPEG);val p=ChatImages.prepare(old.inputStream(),context.cacheDir);val t=ledger.begin("r","旧副本","chat",image=p);p.close();ledger.finishWithMemory(t.id,1,"结束",onCompleted={})
        store.writableDatabase.execSQL("UPDATE chat_images SET storage_kind='legacy-normalized' WHERE message_id=?",arrayOf(t.userMessageId))
        val backup=BackupRepository(store,vault);val out=backup.export("r");out.root["roles"].asJsonArray[0].asJsonObject["tables"].asJsonObject["chat_images"].asJsonArray.forEach{if(it.asJsonObject["message_id"].asLong==t.userMessageId)it.asJsonObject.remove("storage_kind")}
        val added=backup.commit(backup.preview(BackupArchive.Package(out.root,out.files,"synthetic-old"),"ADD"),true).single();val legacy=store.messages().single{it.friendId==added&&it.mine&&it.text=="旧副本"}.image!!;assertEquals("legacy-normalized",legacy.storageKind);assertArrayEquals(old,ChatImages.read(store.readableDatabase,legacy))
        store.close()
        android.database.sqlite.SQLiteDatabase.openDatabase(context.getDatabasePath(name).path,null,android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use{db->
            db.legacyTestTable("chat_images", """
                friend_id TEXT NOT NULL REFERENCES friends(id),message_id INTEGER PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,
                path TEXT NOT NULL,mime TEXT NOT NULL,hash TEXT NOT NULL,width INTEGER NOT NULL,
                height INTEGER NOT NULL,revision INTEGER NOT NULL,FOREIGN KEY(friend_id,path) REFERENCES role_assets(friend_id,path)
            """, "storage_kind")
            db.version=17
        }
        val namespace=vault.statusNamespace;store=Store(context,name);vault=ModelVault(context,namespace,store);ledger=ChatLedger(store);
        assertEquals(28,store.readableDatabase.version)
        val migrated=requireNotNull(ChatImages.ref(store.readableDatabase,t.userMessageId))
        assertEquals("legacy-normalized",migrated.storageKind)
        assertArrayEquals(old,ChatImages.read(store.readableDatabase,migrated))
        assertEquals(2,store.messages().count{it.mine})
    }
    @Test fun chunkFailureRollsBackAndCorruptChunkCannotRestoreAnOriginal():Unit=runBlocking{
        val p=image(20_000_001);store.writableDatabase.execSQL("CREATE TEMP TRIGGER reject_image_part BEFORE INSERT ON role_assets WHEN NEW.path LIKE '%part-00001.bin' BEGIN SELECT RAISE(ABORT,'synthetic disk write failure'); END")
        assertTrue(runCatching{ledger.begin("r","不完整","chat",image=p)}.isFailure);assertTrue(store.messages().isEmpty());assertEquals(0,store.readableDatabase.rawQuery("SELECT count(*) FROM role_assets",null).use{it.moveToFirst();it.getInt(0)})
        store.writableDatabase.execSQL("DROP TRIGGER reject_image_part");val t=ledger.begin("r","完整","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;assertEquals(ref.hash,ChatImages.source(store.readableDatabase,ref).hash());ImageDisk.clearReadCache()
        store.writableDatabase.execSQL("UPDATE role_assets SET data=zeroblob(length(data)) WHERE path LIKE '%part-00001.bin'")
        assertTrue(runCatching{ChatImages.source(store.readableDatabase,ref)}.isFailure);assertFalse(File(ImageDisk.root(),"${ref.hash}.image").exists())
    }
    @Test fun interruptedImportAndCancelledCompressionRemoveOnlyTheirPrivateTemps(){
        val root=ImageDisk.root(context.cacheDir);val before=root.listFiles()!!.map{it.name}.toSet()
        val input=object:java.io.InputStream(){var n=0;override fun read():Int{if(n++>1000)throw java.io.IOException("synthetic read failure");return 1}}
        assertTrue(runCatching{ChatImages.prepare(input,context.cacheDir)}.isFailure);assertEquals(before,root.listFiles()!!.map{it.name}.toSet())
        val p=image(20_000_001);try{val ref=ChatImageRef("r",1,"synthetic",p.mime,p.hash,p.width,p.height,storageKind="original");var checks=0
            val error=runCatching{WholeImageDelivery.prepare(context,listOf(ref),{p.source},{if(++checks>=2)throw kotlinx.coroutines.CancellationException("synthetic cancel")})}.exceptionOrNull();assertTrue(error is kotlinx.coroutines.CancellationException);assertTrue(p.source.file!!.exists());assertFalse(root.listFiles()!!.any{it.name.startsWith("send-")})
        }finally{p.close()}
    }
    @Test fun exactThresholdStoresOriginalAndProducesExactlyOneWireImage():Unit=runBlocking{
        for(size in listOf(19_999_999,20_000_000,20_000_001)){
            val p=image(size);val hash=p.hash;val t=ledger.begin("r","边界$size","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;val original=ChatImages.source(store.readableDatabase,ref);assertEquals(size.toLong(),original.size);assertEquals(hash,original.hash())
            // 默认（未勾选发原图）：一律高清轻压缩，本地原件哈希不变。
            WholeImageDelivery.prepare(context,listOf(ref),{original},{ }).use{delivery->val wire=delivery.images.values.single();assertNotEquals(hash,wire.source.hash());assertTrue(wire.source.size<=ImagePolicy.HD_SOFT_LIMIT);assertTrue(wire.label.contains("高清轻压缩副本"));assertEquals(hash,original.hash())}
            // 显式「发原图」且 ≤20MB：原字节发送；超 20MB 即使勾选也不可直发，回落高清轻压缩。
            WholeImageDelivery.prepare(context,listOf(ref),{original},{ },setOf(ref.messageId)).use{delivery->val wire=delivery.images.values.single();assertTrue(wire.source.size<=20_000_000);if(size<=20_000_000)assertEquals(hash,wire.source.hash())else{assertNotEquals(hash,wire.source.hash());assertTrue(wire.label.contains("高清轻压缩副本"))};assertEquals(hash,original.hash());evidence("boundary-$size",JSONObject().put("originalBytes",size).put("wireBytes",wire.source.size).put("wireImages",delivery.images.size).put("originalHash",hash).put("wireHash",wire.source.hash()))}
            assertTrue(ledger.finishWithMemory(t.id,1,"结束",onCompleted={}))
        }
    }
    @Test fun aboveFortyMbUsesChunkedStorageWithoutReplacingOriginal():Unit=runBlocking{
        val p=image(45_000_001,2400,1600);val hash=p.hash;val t=ledger.begin("r","大原件","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;assertEquals("chunked-original",ref.storageKind)
        val original=ChatImages.source(store.readableDatabase,ref);assertEquals(45_000_001L,original.size);assertEquals(hash,original.hash())
        WholeImageDelivery.prepare(context,listOf(ref),{original},{ }).use{d->val copy=d.images.values.single();assertTrue(copy.source.size<=20_000_000);assertEquals(hash,original.hash());val info=ChatImages.inspect(copy.source);assertEquals(1920,info.width);assertEquals(1280,info.height);evidence("above40",JSONObject().put("originalBytes",original.size).put("wireBytes",copy.source.size).put("originalPreserved",true).put("width",info.width).put("height",info.height))}
        val max=store.readableDatabase.rawQuery("SELECT max(length(data)) FROM role_assets",null).use{it.moveToFirst();it.getLong(0)};assertTrue(max<=OriginalChunks.CHUNK)
    }
    @Test fun defaultHdCompressionCapsOrdinaryPhotoLongEdgeAndSoftSize():Unit=runBlocking{
        // 4000×3000 合成照片：默认高清轻压缩长边≤1920、软目标≤2MB、JPEG、去元数据转正，本地原件哈希不变。
        val w=4000;val h=3000;val b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);val c=android.graphics.Canvas(b)
        c.drawColor(android.graphics.Color.rgb(225,232,205));val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        for(i in 0..40){paint.color=android.graphics.Color.rgb(60+i*3,90+i*2,120+i);c.drawCircle((i*97)%w.toFloat(),(i*211)%h.toFloat(),180f,paint)}
        for(y in 0 until h step 90){paint.color=android.graphics.Color.rgb(40,60,40);paint.textSize=44f;c.drawText("合成照片行 $y ABC 123",60f,(y+60).toFloat(),paint)}
        val jpeg=java.io.ByteArrayOutputStream().also{b.compress(Bitmap.CompressFormat.JPEG,95,it);b.recycle()}.toByteArray()
        val p=ChatImages.prepare(OriginalImageFixtures.padJpeg(jpeg,14_800_000).inputStream(),context.cacheDir);val hash=p.hash;val t=ledger.begin("r","普通照片","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;val original=ChatImages.source(store.readableDatabase,ref)
        WholeImageDelivery.prepare(context,listOf(ref),{original},{ }).use{d->
            val copy=d.images.values.single();val info=ChatImages.inspect(copy.source)
            assertEquals("image/jpeg",copy.mime);assertTrue("long=${maxOf(info.width,info.height)}",maxOf(info.width,info.height)<=1920);assertEquals(1920,info.width);assertEquals(1440,info.height)
            assertTrue("wire=${copy.source.size}",copy.source.size<=ImagePolicy.HD_SOFT_LIMIT)
            assertEquals(1,info.orientation);assertTrue(copy.label.contains("高清轻压缩副本"));assertTrue(copy.label.contains("JPEG质量"));assertTrue(copy.label.contains("元数据已移除"));assertTrue(copy.label.contains("本地原件未修改"))
            assertEquals(hash,original.hash())
            copy.source.input().use{input->assertNull(ExifInterface(input).getAttribute(ExifInterface.TAG_ARTIST))}
            evidence("hd-ordinary",JSONObject().put("originalBytes",original.size).put("wireBytes",copy.source.size).put("width",info.width).put("height",info.height))
        }
        assertTrue(ledger.finishWithMemory(t.id,1,"结束",onCompleted={}))
    }
    @Test fun transparentPngKeepsPngAndAlphaUnderHdLimit():Unit=runBlocking{
        val p=ChatImages.prepare(OriginalImageFixtures.noisyTransparentPng().inputStream(),context.cacheDir);val hash=p.hash;val t=ledger.begin("r","透明图","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;val src=ChatImages.source(store.readableDatabase,ref)
        WholeImageDelivery.prepare(context,listOf(ref),{src},{ }).use{d->
            val copy=d.images.values.single();assertEquals("image/png",copy.mime);assertTrue(copy.source.size<=20_000_000);assertTrue(copy.label.contains("保留透明度"));assertTrue(copy.label.contains("8位"))
            val info=ChatImages.inspect(copy.source);assertTrue("long=${maxOf(info.width,info.height)}",maxOf(info.width,info.height)<=1920)
            val decoded=copy.source.decode(BitmapFactory.Options())!!;assertTrue(decoded.hasAlpha());assertTrue(decoded.width<=1920);assertTrue(decoded.height<=1783);decoded.recycle();assertEquals(hash,src.hash())
        }
        assertTrue(ledger.finishWithMemory(t.id,1,"结束",onCompleted={}))
    }
    @Test fun longScreenshotKeepsTextReadableUnderSixMegapixelAnd6144Cap():Unit=runBlocking{
        // 1200×6000（比例 5）文字截图：按 6MP/≤6144px 等比缩放，绝不压成 1920 长边；2MB 只是软线。
        val w=1200;val h=6000;val b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);val c=android.graphics.Canvas(b);c.drawColor(android.graphics.Color.WHITE)
        val paint=android.graphics.Paint().apply{isAntiAlias=true;textSize=34f;color=android.graphics.Color.rgb(25,25,25)}
        for(y in 0 until h step 60)c.drawText("ROW ${y/60}：合成文字截图 0123456789 ABC xyz",20f,(y+40).toFloat(),paint)
        val png=java.io.ByteArrayOutputStream().also{b.compress(Bitmap.CompressFormat.JPEG,95,it);b.recycle()}.toByteArray()
        val p=ChatImages.prepare(OriginalImageFixtures.padJpeg(png,22_000_000).inputStream(),context.cacheDir);val hash=p.hash;val t=ledger.begin("r","超长截图","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;val original=ChatImages.source(store.readableDatabase,ref)
        WholeImageDelivery.prepare(context,listOf(ref),{original},{ }).use{d->
            val copy=d.images.values.single();val info=ChatImages.inspect(copy.source)
            assertEquals("image/jpeg",copy.mime)
            assertTrue("pixels=${info.width.toLong()*info.height}",info.width.toLong()*info.height<=ImagePolicy.LONG_SHOT_MAX_PIXELS)
            assertTrue("edge=${maxOf(info.width,info.height)}",maxOf(info.width,info.height)<=ImagePolicy.LONG_SHOT_MAX_EDGE)
            assertTrue("long shot must stay far above 1920: ${info.height}",info.height>1920)
            assertEquals(1095,info.width);assertEquals(5477,info.height)
            assertTrue("wire=${copy.source.size}",copy.source.size<=ImagePolicy.LONG_SHOT_SOFT_LIMIT)
            assertEquals(hash,original.hash());assertTrue(copy.label.contains("高清轻压缩副本"))
            evidence("long-shot",JSONObject().put("originalBytes",original.size).put("wireBytes",copy.source.size).put("width",info.width).put("height",info.height))
        }
        assertTrue(ledger.finishWithMemory(t.id,1,"结束",onCompleted={}))
    }
    @Test fun exactTwentyMbOriginalActuallyStreamsOverTlsWithExactBodyHash():Unit=runBlocking{
        val p=image(20_000_000);val t=ledger.begin("r","20 MB原件","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;var received=0;var receivedHash=""
        fun digestText(d:java.security.MessageDigest)=d.digest().joinToString(""){"%02x".format(it)}
        TextTlsMock(maxBodyBytes=ImagePolicy.REQUEST_LIMIT,requestSink={input,size->val digest=java.security.MessageDigest.getInstance("SHA-256");val buffer=ByteArray(8192);var left=size;while(left>0){val n=input.read(buffer,0,minOf(buffer.size,left));check(n>0);digest.update(buffer,0,n);left-=n};received=size;receivedHash=digestText(digest)}).use{server->
            WholeImageDelivery.prepare(context,listOf(ref),{ChatImages.source(store.readableDatabase,it)},{ },setOf(ref.messageId)).use{d->
                val wire=d.images.values.single();assertEquals(ref.hash,wire.source.hash());val req=TextChatRequest(listOf(WireMessage("user","合成原件",images=listOf(wire.wire()))));val cfg=config(base=server.base);val body=ImageWire.body(cfg,req,false)
                val expected=java.security.MessageDigest.getInstance("SHA-256");ImageWire.write(body,req,object:java.io.OutputStream(){override fun write(b:Int){expected.update(b.toByte())};override fun write(b:ByteArray,off:Int,len:Int){expected.update(b,off,len)}})
                val expectedHash=digestText(expected);assertTrue(server.client(15000).complete(cfg,"synthetic-key-only",req) is TextChatResult.Success);assertEquals(1,server.calls.get());assertEquals(ImageWire.size(body,req),received.toLong());assertEquals(expectedHash,receivedHash)
                evidence("original-http",JSONObject().put("sourceBytes",wire.source.size).put("requestBytes",received).put("expectedBodySha256",expectedHash).put("receivedBodySha256",receivedHash).put("originalHash",ref.hash))
            }
        }
    }
    @Test fun alphaAndSixteenBitCopiesKeepOneWholeFrameAndDeclareConversion():Unit=runBlocking{
        for(raw in listOf(OriginalImageFixtures.noisyTransparentPng(),OriginalImageFixtures.png16(20_000_000))){
            val p=ChatImages.prepare(raw.inputStream(),context.cacheDir);val t=ledger.begin("r","透明图","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;val src=ChatImages.source(store.readableDatabase,ref)
            WholeImageDelivery.prepare(context,listOf(ref),{src},{ }).use{d->val copy=d.images.values.single();assertEquals("image/png",copy.mime);assertTrue(copy.source.size<=20_000_000);val b=copy.source.decode(BitmapFactory.Options())!!;assertTrue(b.hasAlpha());assertTrue(copy.label.contains("8位"));assertEquals(ref.hash,src.hash());b.recycle()};ledger.finishWithMemory(t.id,1,"结束",onCompleted={})
        }
    }
    @Test fun actualHttpBothRoutesAndNewQuestionUseOneFullCopyWithoutExtraJudgement():Unit=runBlocking{
        for(aux in listOf(false,true)){
            val seen=mutableListOf<Pair<String,List<String>>>();var expected=""
            val observation="主体绿色，右边有蓝色三角形7"
            val auxChat=mutableListOf<String>()
            fun reply(text:String)=JSONObject().put("choices",org.json.JSONArray().put(JSONObject().put("finish_reason","stop").put("message",JSONObject().put("content",text)))).toString()
            TextTlsMock(maxRequests=4,responder={raw->val j=JSONObject(raw);val hashes=mutableListOf<String>();val ms=j.getJSONArray("messages");for(i in 0 until ms.length()){val c=ms.getJSONObject(i).optJSONArray("content")?:continue;for(k in 0 until c.length()){val b=c.getJSONObject(k);if(b.optString("type")=="image_url")hashes.add(RoleArchive.hash(Base64.getDecoder().decode(b.getJSONObject("image_url").getString("url").substringAfter(','))))}}
                assertTrue(hashes.size<=1);if(hashes.isNotEmpty())assertEquals(expected,hashes.single());assertFalse(raw.contains("局部1/")||raw.contains("本批"));seen.add(j.getString("model") to hashes)
                val model=j.getString("model")
                if(aux && model=="chat" && hashes.isEmpty()){
                    assertFalse("image_url" in raw || "data:image" in raw)
                    auxChat += (0 until ms.length()).joinToString("\n") { ms.getJSONObject(it).getString("content") }
                }
                reply(when {
                    model=="vision" && hashes.isNotEmpty() -> observation
                    raw.contains("追问此前没提的细节") && (hashes.isNotEmpty() || observation in raw) -> "蓝色三角形7"
                    else -> "主体绿色"
                })
            }).use{server->setupModels(server.base,aux);var ref:ChatImageRef?=null
                repeat(2){round->val p=if(round==0)image(45_000_001)else null;val t=ledger.begin("r",if(round==0)"先说主体"else"追问此前没提的细节","chat",image=p);p?.close();if(round==0){ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;WholeImageDelivery.prepare(context,listOf(ref!!),{ChatImages.source(store.readableDatabase,it)},{ }).use{expected=it.images.values.single().source.hash()}}
                    val route=ChatImageRoute(store,vault,server.client(15000),t,config(base=server.base),AppMutationGate.dataEpoch()){true};val answer=route.complete(config(base=server.base),"synthetic-key-only",request(t,listOf(ref!!))) as TextChatResult.Success;if(round==1)assertTrue(answer.text.contains("蓝色三角形7"));assertTrue(ledger.finishWithMemory(t.id,1,answer.text,onCompleted={route.commit(it)}))
                }
                val images=seen.count { it.second.isNotEmpty() }
                assertEquals(if(aux)3 else 2,server.calls.get())
                assertEquals(if(aux) listOf("vision","chat","chat") else listOf("chat","chat"),seen.map{it.first})
                assertEquals(if(aux)1 else 2,images)
                assertTrue(seen.filter{it.second.isNotEmpty()}.all{it.first==if(aux)"vision"else"chat"})
                if(aux){
                    val original=requireNotNull(ref)
                    val stored=store.readableDatabase.rawQuery(
                        "SELECT body FROM image_observations WHERE friend_id=? AND message_id=? AND image_hash=?",
                        arrayOf("r",original.messageId.toString(),original.hash)
                    ).use { c -> buildList { while(c.moveToNext())add(c.getString(0)) } }
                    assertEquals(listOf(observation),stored)
                    assertEquals(2,auxChat.size)
                    for (body in auxChat) {
                        assertTrue("观察须标注来源消息", "辅助模型图片观察，非用户原话；来源消息${original.messageId}；" in body)
                        assertTrue("观察须指向同一原件", "原件/保存文件SHA256 ${original.hash}" in body)
                        assertTrue(stored.single() in body)
                    }
                }
                evidence("http-$aux",JSONObject().put("auxiliary",aux).put("calls",server.calls.get())
                    .put("imageCalls",images).put("wireImagesPerImageCall",seen.maxOf{it.second.size})
                    .put("wireHash",expected).put("nextQuestionRereads",!aux).put("nextQuestionReusedObservation",aux))
            }
        }
    }
    @Test fun fullRequestOverLimitNeverDropsImagesOrMakesAuxiliaryCalls():Unit=runBlocking{
        // 显式「发原图」两张 13 MB 原字节：编码后合起来超过 32 MiB 硬上限，两条路线都明确报错、零模型调用。
        val refs=mutableListOf<ChatImageRef>();var batchFirst=0L
        repeat(2){val p=image(13_000_000+it);val t=ledger.begin("r","原件","chat",image=p,sendOriginal=true);p.close();if(batchFirst==0L)batchFirst=t.userMessageId;refs.add(ChatImages.ref(store.readableDatabase,t.userMessageId)!!);ledger.finishWithMemory(t.id,1,"结束",onCompleted={})}
        for(aux in listOf(false,true)){setupModels("https://example.invalid/v1",aux);val t=ledger.begin("r","本轮","chat");var calls=0;val c=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;return TextChatResult.Success("不应发生")}}
            val route=ChatImageRoute(store,vault,c,t,config(),AppMutationGate.dataEpoch(),batchFirst=batchFirst){true};val e=runCatching{route.complete(config(),"synthetic-key-only",request(t,refs))}.exceptionOrNull() as CompanionModelFailure;assertEquals(ChatFailure.IMAGE_LIMIT,e.failure);assertEquals(0,calls);ledger.fail(t.id,1,e.failure)
        }
    }
    @Test fun originalChunkBackupRoundTripAndMissingChunkAreValidated():Unit=runBlocking{
        val p=image(45_000_001);val hash=p.hash;val t=ledger.begin("r","备份原件","chat",image=p);p.close();ledger.finishWithMemory(t.id,1,"结束",onCompleted={})
        val backup=BackupRepository(store,vault);val out=backup.export("r");val zip=File.createTempFile("compression-backup-",".zip",context.cacheDir)
        try{zip.outputStream().use{BackupArchive.write(out.root,out.files,it)};val pack=zip.inputStream().use{BackupArchive.read(it)};val target=backup.commit(backup.preview(pack,"ADD"),true).single();val ref=store.messages().single{it.friendId==target&&it.mine}.image!!;assertEquals(hash,ChatImages.source(store.readableDatabase,ref).hash());assertEquals("chunked-original",ref.storageKind)
            val broken=pack.copy(files=pack.files.toMutableMap().apply{remove(keys.first())});assertTrue(runCatching{backup.preview(broken,"ADD")}.isFailure)
        }finally{zip.delete()}
    }
    @Test fun sourceChangeDuringAuxiliaryReplyAndRetryKeepOriginalAndSingleMessage():Unit=runBlocking{
        setupModels("https://example.invalid/v1",true);val p=image(20_000_001);val t=ledger.begin("r","原问题","chat",image=p);p.close();val ref=ChatImages.ref(store.readableDatabase,t.userMessageId)!!;var calls=0
        val c=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;ChatImages.setEnabled(store.writableDatabase,false);ChatImages.setEnabled(store.writableDatabase,true);return TextChatResult.Success("迟到结果")}}
        val route=ChatImageRoute(store,vault,c,t,config(),AppMutationGate.dataEpoch()){true};val e=runCatching{route.complete(config(),"synthetic-key-only",request(t,listOf(ref)))}.exceptionOrNull() as CompanionModelFailure;assertEquals(ChatFailure.SOURCE_CHANGED,e.failure);assertEquals(1,calls);ledger.fail(t.id,1,e.failure)
        val retry=ledger.retry(t.id,"chat")!!;assertEquals(t.userMessageId,retry.userMessageId);assertEquals(ref.hash,ChatImages.source(store.readableDatabase,ref).hash());assertEquals(1,store.messages().count{it.mine})
    }
}
