package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Only private synthetic databases, fake vectors and a fake text client. */
class MemorySemanticAndroidTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var name:String;private lateinit var store:Store;private lateinit var repo:ProcessingRepository
    private lateinit var vault:ModelVault;private lateinit var scope:CoroutineScope
    @Before fun setup()=runBlocking {
        name="semantic-${System.nanoTime()}";store=Store(context,"$name.db");repo=ProcessingRepository(store)
        store.add(listOf(Friend("a","A","合成"),Friend("b","B","合成")),false)
        vault=ModelVault(context,name);scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        val c=ModelConfig("summary","合成总结","custom","https://example.invalid/v1","mock",64000,8192)
        vault.save(c,"synthetic-summary-only");vault.setPurpose(ModelPurpose.MEMORY,c.id)
        vault.save(c.copy(id="embedding",name="合成向量"),"synthetic-embedding-only");vault.setPurpose(ModelPurpose.EMBEDDING,"embedding")
    }
    @After fun close()=runBlocking {scope.cancel();vault.list().forEach{vault.delete(it.id)};store.close();context.deleteDatabase("$name.db");Unit}
    private suspend fun source(text:String):SourceDialogue {val l=ChatLedger(store);val t=l.begin("a",text,"synthetic");assertTrue(l.finish(t.id,t.attempt,"合成回复"));return repo.sources("a").last()}
    private fun operation(s:SourceDialogue,text:String,id:String="one",target:String="new:one")=JSONObject().put("id",id).put("op","ADD").put("target",target).put("category","PREFERENCE_BOUNDARY").put("about","USER").put("text",text).put("core",false).put("evidence",JSONArray().put(JSONObject().put("turn",s.source.turnId).put("version",s.source.version).put("side","user").put("quote",s.user.text)))
    private suspend fun old():StoredMemory {
        val s=source("我一直不喝咖啡。");val b=MemoryBatchRepository(repo);val w=b.prepare("a",listOf(s),"synthetic");b.beginAttempt(w,"synthetic")
        val id=b.apply(w,operation(s,"我不喝咖啡了"));assertTrue(b.complete(w,setOf("one"),1,w.id));return repo.memories("a").single{it.id==id}
    }
    private class Embeddings:MemoryEmbeddingClient {
        val requests=mutableListOf<List<String>>()
        var values:(String)->DoubleArray={doubleArrayOf(1.0,0.0)}
        var fail=false
        override suspend fun embed(credential:ModelCredential,texts:List<String>,timeout:Int):List<DoubleArray>{requests+=texts;if(fail)error("synthetic failure");return texts.map(values)}
    }
    private class Model(var texts:List<String>):TextChatClient {
        var summaries=0;var judgments=0;var incomplete=false
        val judgmentBodies=mutableListOf<JSONObject>()
        var beforeJudge:suspend()->Unit={}
        var verdict:(String,String)->String={a,b->if("咖啡" in a&&"咖啡" in b)"DUPLICATE"else"DIFFERENT"}
        override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
            val d=JSONObject(request.messages.last().content)
            if(!d.has("facts")){
                summaries++;val ops=JSONArray();texts.forEachIndexed{i,t->ops.put(JSONObject().put("id","op$i").put("op","ADD").put("target","N${i+1}").put("category","PREFERENCE_BOUNDARY").put("about","USER").put("text",t).put("core",false).put("evidence",JSONArray().put("S1")))}
                return TextChatResult.Success(JSONObject().put("batch_id",d.getString("batch_id")).put("character_id","a").put("operations",ops).put("operation_count",ops.length()).put("complete",true).put("end_marker",d.getString("batch_id")).toString())
            }
            judgments++;beforeJudge();judgmentBodies+=d;val facts=d.getJSONArray("facts").let{a->(0 until a.length()).map{a.getJSONObject(it)}.associateBy{it.getString("ref")}}
            val response=JSONObject().put("batch_id",d.getString("batch_id")).put("complete",true)
            for(kind in listOf("new_old","new_new")){
                val rows=JSONArray();val pairs=d.getJSONArray(kind)
                for(i in 0 until pairs.length()){
                    val p=pairs.getJSONObject(i);val a=facts.getValue(p.getString("left")).getString("text");val b=facts.getValue(p.getString("right")).getString("text")
                    rows.put(JSONObject().put("id",p.getString("id")).put("verdict",verdict(a,b)).put("left_quote",a).put("right_quote",b).put("reason","合成配对判断"))
                }
                response.put(kind,rows)
            }
            if(incomplete&&response.getJSONArray("new_new").length()>0)response.getJSONArray("new_new").remove(0)
            return TextChatResult.Success(response.toString())
        }
    }
    private fun engine(model:Model,embedding:Embeddings,timeout:Long=300000)=MemoryEngine(scope,repo,ModelAccess(vault),model,{},timeout).also{it.semanticEmbeddingClient=embedding}
    @Test fun onePoolAndOneJudgmentCoverNewOldAndNewNewWithEvidenceAndCacheReuse()=runBlocking {
        val old=old();source("我不喝咖啡，咖啡已经不喝了，我喜欢茶。")
        val m=Model(listOf("我不喝咖啡","我不再喝咖啡","我喜欢茶"));val e=Embeddings()
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success)
        assertEquals(1,m.summaries);assertEquals(1,m.judgments);assertEquals(1,e.requests.size)
        val values=repo.memories("a");assertEquals(2,values.size);val coffee=values.single{it.id==old.id}
        assertEquals(old.text,coffee.text);assertEquals(2,coffee.evidence.size);assertEquals(2,coffee.version)
        assertEquals(3,repo.read{it.rawQuery("SELECT 1 FROM memory_operations WHERE batch_id<>(SELECT batch_id FROM memory_retired ORDER BY rowid LIMIT 1)",null).use{c->c.count}})
        MemoryVectorIndex(repo,ModelAccess(vault),e).index("a");assertEquals(1,e.requests.size)
    }
    @Test fun newNewDuplicateDoesNotNeedAnOldMemoryAndKeepsBothAliases()=runBlocking {
        source("我不喝咖啡，已经不喝咖啡了，也喜欢茶。");val m=Model(listOf("我不喝咖啡","我不再喝咖啡","我喜欢茶"));val e=Embeddings()
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success);assertEquals(2,repo.memories("a").size);assertEquals(1,m.judgments)
        val aliases=repo.read{db->db.rawQuery("SELECT result_id FROM memory_operations WHERE op_key IN('op0','op1') ORDER BY op_key",null).use{c->buildList{while(c.moveToNext())add(c.getString(0))}}};assertEquals(2,aliases.size);assertEquals(aliases[0],aliases[1])
    }
    @Test fun noEmbeddingConfigKeepsOriginalSummaryAndMakesNoExtraCalls()=runBlocking {
        vault.setPurpose(ModelPurpose.EMBEDDING,"");source("我喜欢茶。");val m=Model(listOf("我喜欢茶"));val e=Embeddings()
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success);assertEquals(1,m.summaries);assertEquals(0,m.judgments);assertTrue(e.requests.isEmpty())
    }
    @Test fun noSuspiciousGroupMakesNoJudgmentRequest()=runBlocking {
        old();source("我喜欢茶。");val m=Model(listOf("我喜欢茶"));val e=Embeddings().apply{values={if("咖啡" in it)doubleArrayOf(1.0,0.0)else doubleArrayOf(0.0,1.0)}}
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success);assertEquals(0,m.judgments);assertEquals(2,repo.memories("a").size)
    }
    @Test fun incompleteJudgmentsFallBackToAllOriginalFactsWithoutAPartialMerge()=runBlocking {
        val before=old();source("我不喝咖啡，也喜欢茶。");val m=Model(listOf("我不喝咖啡","我不再喝咖啡","我喜欢茶")).apply{incomplete=true};val e=Embeddings()
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success);assertEquals(4,repo.memories("a").size);assertEquals(before,repo.memories("a").single{it.id==before.id})
    }
    @Test fun protectedDuplicateBecomesOneCandidateAndNeverOverwritesTheManualMemory()=runBlocking {
        val automatic=old();val protected=repo.manualSave("a",MemoryEditTarget(automatic),automatic.text,automatic.category,false,true,MemoryAbout.USER)
        source("我仍不喝咖啡，咖啡不喝。");val m=Model(listOf("我不喝咖啡","我不再喝咖啡"));val e=Embeddings()
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success);assertEquals(protected,repo.memories("a").single());assertEquals(1,repo.candidates("a").size)
        assertTrue(repo.candidates("a").single().proposed.evidence.isNotEmpty())
    }
    @Test fun correctionRequiresCandidateConfirmationAndPreservesThePreviousFact()=runBlocking {
        val before=old();source("更正一下，我现在喜欢喝咖啡了。");val m=Model(listOf("我现在喜欢喝咖啡")).apply{verdict={_,_->"CORRECTION"}};val e=Embeddings()
        assertTrue(engine(m,e).ensureRoom("a",forceOne=true).success);assertEquals(before,repo.memories("a").single())
        val candidate=repo.candidates("a").single();assertEquals("我现在喜欢喝咖啡",candidate.proposed.text);assertTrue(candidate.valid)
        repo.resolveCandidate("a",candidate.id,true,before.version);assertEquals(candidate.proposed.text,repo.memories("a").single().text)
    }
    /**
     * 2026-11-02 requirement change approved by 小星: when a related memory changes during the request the whole batch is
     * invalidated and re-summarized from the latest content. Previously the run had to fail; now the stale result is
     * still never published (the concurrent correction stays), and a fresh summary over the latest state is made.
     */
    @Test fun lateJudgmentCannotOverwriteAConcurrentAutomaticCorrection()=runBlocking {
        val before=old();source("我不喝咖啡。");val m=Model(listOf("我不喝咖啡"));val e=Embeddings()
        m.beforeJudge={repo.tx{db->repo.saveMemory(db,before.copy(text="并发写入的正确事实",version=before.version+1))}}
        // Fresh judgment against the latest state: the corrected memory no longer mentions 咖啡, so the fixture verdict is
        // DIFFERENT and the new fact is added beside it; the concurrent correction itself is never overwritten.
        val result=engine(m,e).ensureRoom("a",forceOne=true);assertTrue(result.toString(),result.success);assertEquals(2,m.summaries)
        assertEquals("并发写入的正确事实",repo.memories("a").single{it.id==before.id}.text);assertEquals(before.version+1,repo.memories("a").single{it.id==before.id}.version)
        assertEquals(setOf("并发写入的正确事实","我不喝咖啡"),repo.memories("a").map{it.text}.toSet());assertEquals(0,repo.recentSources("a").size)
    }
    @Test fun cancelDuringJudgmentRejectsItsLateDecisionAndReleasesManualEditing()=runBlocking {
        old();source("我不喝咖啡。");val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val m=Model(listOf("我不喝咖啡")).apply{beforeJudge={withContext(NonCancellable){entered.complete(Unit);release.await()}}};val e=Embeddings();val engine=engine(m,e)
        val job=scope.async{engine.ensureRoom("a",forceOne=true)};withTimeout(5000){entered.await()};engine.cancel("a");repo.manualSave("b",null,"其他角色",MemoryCategory.STATE_FACT,false,true,MemoryAbout.USER)
        store.memorySummary.requireEditable("a");release.complete(Unit);runCatching{job.await()};assertEquals(1,repo.memories("a").size);assertEquals(1,repo.recentSources("a").size)
    }
    @Test fun invalidReceiptRollsBackTheWholeResolvedBatch()=runBlocking {
        val s=source("我喜欢茶，也喜欢散步。");val b=MemoryBatchRepository(repo);val w=b.prepare("a",listOf(s),"synthetic");b.beginAttempt(w,"synthetic")
        val ops=listOf(operation(s,"我喜欢茶","one","new:one"),operation(s,"我喜欢散步","two","new:two"));val snapshot=b.previewSemantic(w,ops){true}
        assertTrue(repo.memories("a").isEmpty());assertTrue(runCatching{b.applySemantic(w,ops,ops,snapshot,1,w.id,{true},ChatAttemptLease())}.isFailure)
        assertTrue(repo.memories("a").isEmpty());assertTrue(b.applied(w).isEmpty());assertEquals(0L,repo.cursor("a"))
    }
    private suspend fun saveRows(prefix:String,count:Int,about:MemoryAbout=MemoryAbout.USER,text:(Int)->String):List<StoredMemory>{
        val rows=(0 until count).map{i->StoredMemory("$prefix-$i","a",MemoryCategory.STATE_FACT,text(i),manual=true,about=about)}
        repo.tx{db->rows.forEach{repo.saveMemory(db,it)}}
        return rows
    }
    private fun testFingerprint(m:StoredMemory)=stableDigest(m.id+"@"+m.version+":"+m.text+":"+m.tags.joinToString(" ")+":"+m.eventDate.orEmpty())
    private suspend fun cacheRows(rows:List<StoredMemory>,vector:(StoredMemory)->DoubleArray){
        val embedding=requireNotNull(ModelAccess(vault).credential(ModelPurpose.EMBEDDING))
        repo.tx{db->rows.forEach{m->MemoryVectorStore.put(db,"a",m.id,embedding.stamp,testFingerprint(m),vector(m))}}
    }
    private fun vectorAt(degrees:Double)=doubleArrayOf(cos(degrees*PI/180),sin(degrees*PI/180))
    @Test fun largeLibraryDeduplicatesBridgeAndExpandsSharedSemanticTextCache()=runBlocking{
        val oldRows=saveRows("large",2197){i->"large old unrelated $i"}
        val oldBridge=StoredMemory("large-bridge-old","a",MemoryCategory.STATE_FACT,"bridge old target",manual=true,about=MemoryAbout.USER)
        val shared1=StoredMemory("large-shared-1","a",MemoryCategory.STATE_FACT,"shared cache semantic text",manual=true,about=MemoryAbout.USER)
        val shared2=StoredMemory("large-shared-2","a",MemoryCategory.STATE_FACT,"shared cache semantic text",manual=true,about=MemoryAbout.USER)
        repo.tx{db->listOf(oldBridge,shared1,shared2).forEach{repo.saveMemory(db,it)}}
        cacheRows(oldRows+oldBridge+shared1){m->when(m.id){
            "large-bridge-old"->vectorAt(20.0)
            "large-shared-1"->vectorAt(0.0)
            else->vectorAt(90.0)
        }}
        source("合成大库来源")
        val model=Model(listOf("bridge fresh one","bridge fresh two"))
        val embeddings=Embeddings().apply{values={raw->when(raw.trim()){
            "bridge fresh one"->vectorAt(0.0)
            "bridge fresh two"->vectorAt(-20.0)
            else->vectorAt(90.0)
        }}}
        val result=engine(model,embeddings).ensureRoom("a",forceOne=true)
        assertTrue(result.toString(),result.success)
        assertEquals(1,embeddings.requests.size)
        val sent=embeddings.requests.single().map{it.trim()}
        assertTrue(sent.containsAll(listOf("bridge fresh one","bridge fresh two")))
        assertTrue("large old rows must not be embedded",sent.none{it.startsWith("large old unrelated")||it=="bridge old target"||it=="shared cache semantic text"})
        assertEquals(1,model.judgments)
        val payload=model.judgmentBodies.single()
        val facts=payload.getJSONArray("facts").let{a->(0 until a.length()).map{a.getJSONObject(it)}}
        val textByRef=facts.associate{it.getString("ref") to it.getString("text")}
        val pairs=payload.getJSONArray("new_old").let{a->(0 until a.length()).map{a.getJSONObject(it)}}
        assertTrue("bridge endpoint must ask fresh2 vs old1",pairs.any{p->textByRef[p.getString("left")]=="bridge fresh two"&&textByRef[p.getString("right")]=="bridge old target"})
        val sharedRefs=facts.filter{it.getString("text")=="shared cache semantic text"}.map{it.getString("ref")}.toSet()
        assertEquals(2,sharedRefs.size)
        assertTrue(sharedRefs.all{ref->pairs.any{it.getString("left")==ref||it.getString("right")==ref}})
        assertEquals(2202,repo.memories("a").size)
    }
    @Test fun largeColdLibraryOnlyEmbedsFreshWhileSmallColdLibraryMergesOnce()=runBlocking{
        saveRows("cold80",80){i->"cold old uncached $i"}
        source("合成冷库来源")
        val model=Model(listOf("cold fresh fact"));val embeddings=Embeddings()
        val result=engine(model,embeddings).ensureRoom("a",forceOne=true)
        assertTrue(result.toString(),result.success)
        assertEquals(listOf(listOf("cold fresh fact")),embeddings.requests.map{list->list.map{it.trim()}})
        assertEquals(0,model.judgments)
        assertEquals(81,repo.memories("a").size)
    }
    @Test fun degenerateVectorCapsFallBackWithoutJudgeAndStillCacheFreshVectors()=runBlocking{
        val embeddingCred=requireNotNull(ModelAccess(vault).credential(ModelPurpose.EMBEDDING))
        val summaryConfig=ModelConfig("tiny","合成小输出","custom","https://example.invalid/v1","mock",64000,1024)
        val summaryCred=ModelCredential(summaryConfig,"synthetic-summary-key","synthetic-summary-stamp")
        val embeddings=Embeddings()
        val index=MemoryVectorIndex(repo,ModelAccess(vault),embeddings)
        val judge=object:TextChatClient{var calls=0;override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult{calls++;error("judge must not be called")}}
        suspend fun scenario(tag:String,oldCount:Int,freshCount:Int){
            val oldRows=saveRows("$tag-old",oldCount){i->"$tag old $i"}
            cacheRows(oldRows){vectorAt(0.0)}
            val freshRows=(0 until freshCount).map{i->StoredMemory("$tag-fresh-$i","a",MemoryCategory.STATE_FACT,"$tag fresh $i",manual=true,about=MemoryAbout.USER)}
            repo.tx{db->freshRows.forEach{repo.saveMemory(db,it)}}
            val freshFacts=freshRows.mapIndexed{i,m->SemanticFact("N${i+1}",m,"op$i","ADD")}
            val ops=freshRows.mapIndexed{i,_->JSONObject().put("id","op$i")}
            val before=ops.map{it.toString()}
            val work=MemoryWork("$tag-work","a",emptyList(),0,"","",runId="$tag-run")
            val result=MemorySemanticDeduplicator(index,judge).resolve(work,ops,MemoryBatchRepository.SemanticSnapshot(oldRows,freshFacts),summaryCred,embeddingCred){true}
            assertEquals(tag,before,result.operations.map{it.toString()})
            assertEquals(tag,0,judge.calls)
            assertTrue(tag,result.byText.keys.containsAll(freshRows.map{index.semanticText(it)}))
            index.rememberSemantic("a",freshRows,result.byText,embeddingCred){true}
            val saved=MemoryVectorStore.fingerprints(store.readableDatabase,"a",embeddingCred.stamp)
            freshRows.forEach{m->assertEquals(tag,testFingerprint(m),saved[m.id])}
        }
        scenario("suspect",70,1)
        scenario("pair",9,9)
        scenario("judge",4,4)
    }
    @Test fun concurrentMemoryEditDuringPaginatedScanInvalidatesStaleResult()=runBlocking{
        val oldRows=saveRows("race-old",1){i->"race old $i"}
        cacheRows(oldRows){vectorAt(0.0)}
        val target=oldRows.single()
        source("合成并发改源来源")
        val model=Model(listOf("race fresh fact"));val embeddings=Embeddings()
        val engine=engine(model,embeddings)
        var mutated=false
        engine.afterCachePageHook={reason->
            if(!mutated&&reason=="semantic-old"){
                mutated=true
                repo.tx{db->repo.saveMemory(db,target.copy(text="并发写入的正确事实",version=2))}
            }
        }
        val result=engine.ensureRoom("a",forceOne=true)
        assertTrue(result.toString(),result.success)
        assertTrue("paginated old cache scan must have run",mutated)
        val current=repo.memories("a").single{it.id==target.id}
        assertEquals("并发写入的正确事实",current.text);assertEquals(2,current.version)
        assertTrue(repo.memories("a").any{it.text=="race fresh fact"})
        assertEquals(2,model.summaries)
    }
    @Test fun deletedOldMemoryDuringPaginatedScanNeverReachesJudgeAndConvergesSourceChanged()=runBlocking{
        val old=saveRows("deleted-old",1){"被删旧记忆正文"}.single()
        cacheRows(listOf(old)){vectorAt(0.0)}
        source("合成删除旧记忆来源")
        val model=Model(listOf("fresh after delete"));val embeddings=Embeddings()
        val engine=engine(model,embeddings)
        var deleted=false
        engine.afterCachePageHook={reason->
            if(!deleted&&reason=="semantic-old"){
                deleted=true
                repo.tx{db->repo.memory(db,"a",old.id)?.let{repo.deleteMemory(db,it)}}
            }
        }
        val result=engine.ensureRoom("a",forceOne=true)
        assertTrue(result.toString(),result.success)
        assertTrue("semantic-old page scan must have run",deleted)
        assertEquals(0,model.judgments)
        assertTrue(model.judgmentBodies.none{it.toString().contains(old.text)})
        assertTrue(repo.memories("a").none{it.id==old.id})
        assertEquals(1,repo.memories("a").count{it.text=="fresh after delete"})
        assertEquals(2,model.summaries)
    }
    @Test fun semanticFreshCrossPageCacheReuseDoesNotStopEarly()=runBlocking{
        val rows=(0 until 60).map{i->StoredMemory("fresh-page-${i.toString().padStart(3,'0')}","a",MemoryCategory.STATE_FACT,"cached page text $i",manual=true,about=MemoryAbout.USER)}
        cacheRows(rows){vectorAt(0.0)}
        val embeddingCred=requireNotNull(ModelAccess(vault).credential(ModelPurpose.EMBEDDING))
        val embeddings=Embeddings();var freshPages=0
        val index=MemoryVectorIndex(repo,ModelAccess(vault),embeddings,afterCachePage={reason->if(reason=="semantic-fresh")freshPages++})
        val fresh=listOf(
            SemanticFact("N1",rows[0].copy(id="fresh-cross-1"),"op1","ADD"),
            SemanticFact("N2",rows[40].copy(id="fresh-cross-2"),"op2","ADD")
        )
        val result=index.semanticVectors("a",fresh,emptyList(),embeddingCred,{true},cachePool=rows)
        assertEquals(2,freshPages)
        assertTrue(embeddings.requests.isEmpty())
        assertTrue(result.byText.keys.containsAll(fresh.map{index.semanticText(it.memory)}))
    }
    @Test fun semanticFreshStopsAfterFirstPageWhenAllFreshTextsCached()=runBlocking{
        val rows=(0 until 100).map{i->StoredMemory("fresh-stop-${i.toString().padStart(3,'0')}","a",MemoryCategory.STATE_FACT,"cached stop text $i",manual=true,about=MemoryAbout.USER)}
        cacheRows(rows){vectorAt(0.0)}
        val embeddingCred=requireNotNull(ModelAccess(vault).credential(ModelPurpose.EMBEDDING))
        val embeddings=Embeddings();var freshPages=0
        val index=MemoryVectorIndex(repo,ModelAccess(vault),embeddings,afterCachePage={reason->if(reason=="semantic-fresh")freshPages++})
        val fresh=listOf(SemanticFact("N1",rows[0].copy(id="fresh-stop-one"),"op1","ADD"))
        val result=index.semanticVectors("a",fresh,emptyList(),embeddingCred,{true},cachePool=rows)
        assertEquals(1,freshPages)
        assertTrue(embeddings.requests.isEmpty())
        assertTrue(result.byText.keys.containsAll(fresh.map{index.semanticText(it.memory)}))
    }
}
