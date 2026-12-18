package app.lianxu.independent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import kotlin.math.sqrt

/** Return control at the caller's deadline even while a platform read is unwinding. */
private suspend fun <T> cancellableIndexRead(abort:()->Unit={},block:suspend ()->T):T =
    suspendCancellableCoroutine { caller ->
        val job=CoroutineScope(caller.context.minusKey(Job)+Dispatchers.IO).launch {
            caller.resumeWith(runCatching { block() })
        }
        caller.invokeOnCancellation { job.cancel();abort() }
    }

internal interface MemoryEmbeddingClient {suspend fun embed(credential:ModelCredential,texts:List<String>,timeout:Int):List<DoubleArray>}
/** Independent adapter using the project's HTTPS validation/auth rules; no upstream network client copied. */
internal class HttpsMemoryEmbeddingClient(private val factory:HttpsConnectionFactory=HttpsConnectionFactory{it.openConnection() as HttpsURLConnection}):MemoryEmbeddingClient {
    override suspend fun embed(credential:ModelCredential,texts:List<String>,timeout:Int):List<DoubleArray> = withContext(Diagnostics.networkContext("embedding")){
      val diagnosticRequest=Diagnostics.requestState()
      try{
       val open=AtomicReference<HttpsURLConnection?>()
       val result=withTimeoutOrNull(timeout.toLong()){cancellableIndexRead(abort={
           open.getAndSet(null)?.let{c->Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext,Runnable{runCatching{c.disconnect()}})}
       }){
        Diagnostics.registerSecret(credential.key);val start=System.nanoTime()
        Diagnostics.event("embedding.http.request",mapOf("endpoint" to credential.config.baseUrl,"provider" to credential.config.providerId,"model" to credential.config.modelId,"input_count" to texts.size,"input_chars" to texts.map{it.length},"timeout_ms" to timeout),secrets=listOf(credential.key))
        require(ProviderCatalog.modelKind(credential.config)!=ProviderModelKind.OTHER_PROTOCOL){"embedding_protocol_not_adapted"}
        require(!ProviderRequestMetadata.blockedGoPreset(credential.config)){"go_endpoint_unverified"}
        require(ConfigRules.validate(credential.config,credential.key)==null&&texts.size in 1..2048)
        diagnosticRequest?.phase("open_connection_object")
        val c=try{factory.open(URL(credential.config.baseUrl.trimEnd('/')+"/embeddings"))}catch(e:Exception){diagnosticRequest?.failure("embedding.http.open_failed",e);throw e}
        open.set(c)
        var failureStage="request"
        try{
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            c.instanceFollowRedirects=false;c.connectTimeout=timeout;c.readTimeout=timeout;c.requestMethod="POST";c.doOutput=true
            val p=ProviderPresets.get(credential.config.providerId);c.setRequestProperty(p.authHeader,if(p.authHeader=="Authorization")"Bearer ${credential.key}" else credential.key)
            if(ProviderRequestMetadata.verifiedGoBase(credential.config.baseUrl)){c.setRequestProperty("User-Agent",ProviderRequestMetadata.USER_AGENT);c.setRequestProperty("x-opencode-session","lianxu-embedding")}
            c.setRequestProperty("Content-Type","application/json; charset=utf-8")
            val bytes=JSONObject().put("model",credential.config.modelId).put("input",JSONArray(texts)).toString().toByteArray(Charsets.UTF_8)
            failureStage="request_size"
            require(bytes.size<=256*1024)
            failureStage="request"
            c.setFixedLengthStreamingMode(bytes.size)
            diagnosticRequest?.phase("acquire_output_stream",mapOf("planned_body_bytes" to bytes.size))
            try {
                c.outputStream.use { out ->
                    diagnosticRequest?.phase("write_body")
                    (diagnosticRequest?.observe(out) ?: out).write(bytes)
                    diagnosticRequest?.phase("close_output_stream")
                }
            } finally { bytes.fill(0) }
            diagnosticRequest?.stage("embedding.http.request_sent",mapOf("request_bytes" to bytes.size))
            diagnosticRequest?.phase("await_response_headers")
            val status=c.responseCode;Diagnostics.event("embedding.http.status",mapOf("status" to status),secrets=listOf(credential.key))
            diagnosticRequest?.phase("read_response_body",mapOf("http_status" to status))
            failureStage="status"
            require(status in 200..299){"embedding_response"}
            failureStage="read"
            val raw=(diagnosticRequest?.count(c.inputStream)?:c.inputStream).use{input->val out=java.io.ByteArrayOutputStream();val buffer=ByteArray(8192);while(out.size()<=16*1024*1024){val n=input.read(buffer,0,minOf(buffer.size,16*1024*1024+1-out.size()));if(n<0)break;out.write(buffer,0,n)};out.toByteArray()}
            failureStage="response_size";require(raw.size<=16*1024*1024)
            Diagnostics.event("embedding.http.response",mapOf("response_bytes" to raw.size),elapsed=(System.nanoTime()-start)/1_000_000,secrets=listOf(credential.key))
            failureStage="parse"
            val rows=JSONObject(String(raw,Charsets.UTF_8)).getJSONArray("data");require(rows.length()==texts.size)
            val indexed=(0 until rows.length()).map{rows.getJSONObject(it)}.associateBy{it.getInt("index")};require(indexed.keys==(texts.indices).toSet())
            texts.indices.map{i->val a=indexed.getValue(i).getJSONArray("embedding");DoubleArray(a.length()){a.getDouble(it)}.also{require(MemoryVectorIndex.valid(it))}}
                .also{require(it.map{v->v.size}.distinct().size==1);Diagnostics.event("embedding.http.parsed",mapOf("vectors" to it.size,"dimensions" to it.firstOrNull()?.size))}
        }catch(e:Exception){diagnosticRequest?.failure(when(failureStage){"parse"->"embedding.http.parse_failed";"status"->"embedding.http.status_rejected";"request_size"->"embedding.http.request_size_rejected";"response_size"->"embedding.http.response_size_rejected";else->"embedding.http.transport_failed"},e);throw e}finally{open.compareAndSet(c,null);diagnosticRequest?.transferEnd(null);try{c.disconnect()}catch(e:Exception){diagnosticRequest?.failure("embedding.http.disconnect_failed",e)}}
       }} ?: throw java.net.SocketTimeoutException("embedding deadline")
       if(diagnosticRequest?.finish("SUCCESS")!=false)Diagnostics.event("embedding.http.result",mapOf("status" to "success"))
       result
      }catch(e:CancellationException){diagnosticRequest?.cancel(e);if(diagnosticRequest?.finish("CANCELLED")!=false)Diagnostics.event("embedding.http.cancelled");throw e}
      catch(e:Exception){if(diagnosticRequest?.finish("EXCEPTION")!=false)Diagnostics.event("embedding.http.failed",mapOf("error_type" to e.javaClass.simpleName));throw e}
    }
}

internal data class SemanticVectorResult(val byText:Map<String,DoubleArray>,val matchedOld:List<Pair<SemanticFact,DoubleArray>>,val oldCapExceeded:Boolean=false)
/** Port of our CompanionHybridSearch cache policy; target storage/client/cosine are independently adapted. */
internal class MemoryVectorIndex(private val repo:ProcessingRepository,private val access:ModelAccess,private val client:MemoryEmbeddingClient=HttpsMemoryEmbeddingClient(),
    private val afterIndexBatch:suspend ()->Unit={},private val afterCachePage:suspend (String)->Unit={}) {
    private fun fingerprint(m:StoredMemory)=stableDigest(m.id+"@"+m.version+":"+m.text+":"+m.tags.joinToString(" ")+":"+m.eventDate.orEmpty())
    private fun text(m:StoredMemory)=(m.text+" "+m.tags.joinToString(" ")+" "+m.eventDate.orEmpty()).take(8000)
    internal fun semanticText(m:StoredMemory)=text(m)
    private fun embeddingBatches(config:ModelConfig,limits:MemoryEmbeddingLimits,texts:List<String>):List<List<String>> {
        if(texts.isEmpty())return emptyList()
        val cap=minOf(limits.items,16)
        return limits.batches(config,texts).flatMap{it.chunked(cap)}
    }
    private fun safeScore(a:DoubleArray,b:DoubleArray):Double? {
        if(!valid(a)||!valid(b)||a.size!=b.size)return null
        val an=sqrt(a.sumOf{it*it});val bn=sqrt(b.sumOf{it*it})
        if(!an.isFinite()||an<=0.0||!bn.isFinite()||bn<=0.0)return null
        val dot=a.indices.sumOf{a[it]*b[it]}
        return (dot/(an*bn)).coerceIn(0.0,1.0)
    }
    private suspend fun semanticCurrent(taskCurrent:()->Boolean,credential:ModelCredential) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        rejectUnless(taskCurrent()&&access.current(ModelPurpose.EMBEDDING,credential.stamp),"CANCELLED")
    }
    internal suspend fun memoriesCurrent(friend:String,expected:Collection<StoredMemory>):Boolean {
        if(expected.isEmpty())return true
        return repo.read{db->
            val latest=repo.usableMemories(db,friend).associateBy{it.id}
            expected.all{m->latest[m.id]?.let{it.version==m.version&&fingerprint(it)==fingerprint(m)}==true}
        }
    }
    private suspend fun cachedPages(friend:String,stamp:String,expected:Map<String,String>,reason:String,limit:Int=32,
        check:suspend ()->Unit={},onPage:suspend (List<Pair<String,String>>)->Boolean) {
        if(expected.isEmpty())return
        var after:String?=null
        while(true){
            check()
            val page=repo.read{db->MemoryVectorStore.page(db,friend,stamp,after,expected,limit)}
            afterCachePage(reason)
            if(page.rows.isNotEmpty()&&!onPage(page.rows))return
            after=page.nextAfter?:return
        }
    }
    /** Legacy direct lookup retained for focused index tests; short-lock paginated cache + bounded sub-batches. */
    internal suspend fun semanticVectors(friend:String,facts:List<SemanticFact>,credential:ModelCredential,taskCurrent:()->Boolean):Map<String,DoubleArray>{
        val limits=MemoryEmbeddingLimits.of(credential.config)
        val memories=facts.map{it.memory}.distinctBy{it.id}
        val byId=memories.associateBy{it.id}
        val saved=repo.read{db->MemoryVectorStore.fingerprints(db,friend,credential.stamp)}
        val cached=linkedMapOf<String,DoubleArray>()
        val expected=memories.filter{saved[it.id]==fingerprint(it)}.associate{it.id to fingerprint(it)}
        cachedPages(friend,credential.stamp,expected,"semantic-legacy",check={semanticCurrent(taskCurrent,credential)}){rows->
            for((id,raw) in rows){
                semanticCurrent(taskCurrent,credential)
                val m=byId[id]?:continue
                val t=text(m)
                if(t in cached)continue
                val vector=MemoryVectorStore.decodeVector(raw)?:continue
                cached[t]=vector
            }
            true
        }
        semanticCurrent(taskCurrent,credential)
        val missing=facts.map{text(it.memory)}.distinct().filterNot{it in cached}
        val allowed=missing.filter{limits.accepts(credential.config,it)}
        val groups=embeddingBatches(credential.config,limits,allowed)
        for(batch in groups){
            semanticCurrent(taskCurrent,credential)
            val vectors=client.embed(credential,batch,15000)
            require(vectors.size==batch.size&&vectors.all(::valid)&&vectors.map{it.size}.distinct().size==1)
            batch.zip(vectors).forEach{(input,vector)->cached[input]=vector}
        }
        semanticCurrent(taskCurrent,credential)
        require(cached.values.map{it.size}.distinct().size<=1)
        Diagnostics.event("memory.semantic.vectors",mapOf("character" to friend,"documents" to facts.size,"missing_texts" to missing.size,"oversized_count" to (missing.size-allowed.size),"embedding_calls" to groups.size))
        return facts.mapNotNull{fact->cached[text(fact.memory)]?.let{fact.ref to it}}.toMap()
    }
    /**
     * New/old semantic candidate pool: cache by exact semanticText, small cold-start single batch,
     * large-library fresh-only embedding, then short-lock paginated screening of suspicious old vectors.
     */
    internal suspend fun semanticVectors(
        friend:String,
        fresh:List<SemanticFact>,
        old:List<SemanticFact>,
        credential:ModelCredential,
        taskCurrent:()->Boolean,
        cachePool:List<StoredMemory> = emptyList(),
        onVectors:(Map<String,DoubleArray>)->Unit = {}
    ):SemanticVectorResult {
        val config=credential.config
        val limits=MemoryEmbeddingLimits.of(config)
        val byText=linkedMapOf<String,DoubleArray>()
        fun publish(){onVectors(byText.toMap())}
        val cacheMemories=(cachePool+old.map{it.memory}).distinctBy{it.id}
        val cacheById=cacheMemories.associateBy{it.id}
        val saved=repo.read{db->MemoryVectorStore.fingerprints(db,friend,credential.stamp)}
        val freshTexts=fresh.map{text(it.memory)}.distinct()
        val freshTextSet=freshTexts.toSet()
        val expectedFresh=cacheMemories.filter{saved[it.id]==fingerprint(it)&&text(it) in freshTextSet}.associate{it.id to fingerprint(it)}
        if(expectedFresh.isNotEmpty())cachedPages(friend,credential.stamp,expectedFresh,"semantic-fresh",check={semanticCurrent(taskCurrent,credential)}){rows->
            for((id,raw) in rows){
                semanticCurrent(taskCurrent,credential)
                val m=cacheById[id]?:continue
                val t=text(m)
                if(t in byText)continue
                val vector=MemoryVectorStore.decodeVector(raw)?:continue
                byText[t]=vector
            }
            !freshTexts.all{it in byText}
        }
        publish()
        val cachedOldTexts=buildSet{
            addAll(byText.keys)
            for(m in cacheMemories)if(saved[m.id]==fingerprint(m))add(text(m))
        }
        val missingFreshRaw=freshTexts.filterNot{it in byText}
        val missingOldRaw=old.map{text(it.memory)}.distinct().filterNot{it in cachedOldTexts}
        val missingFresh=missingFreshRaw.filter{limits.accepts(config,it)}
        val missingOld=missingOldRaw.filter{limits.accepts(config,it)}
        val combined=(missingFresh+missingOld).distinct()
        val combinedBatches=embeddingBatches(config,limits,combined)
        val smallMerge=missingOld.isNotEmpty()&&combinedBatches.size==1
        val batches=if(smallMerge)combinedBatches else embeddingBatches(config,limits,missingFresh)
        for(batch in batches){
            semanticCurrent(taskCurrent,credential)
            if(smallMerge){
                val batchOld=old.map{it.memory}.distinctBy{it.id}.filter{text(it) in batch}
                rejectUnless(memoriesCurrent(friend,batchOld),"SOURCE_CHANGED")
            }
            val vectors=client.embed(credential,batch,15000)
            require(vectors.size==batch.size&&vectors.all(::valid)&&vectors.map{it.size}.distinct().size==1)
            batch.zip(vectors).forEach{(input,vector)->byText[input]=vector}
            publish()
        }
        semanticCurrent(taskCurrent,credential)
        require(byText.values.map{it.size}.distinct().size<=1)
        val freshVectors=fresh.mapNotNull{f->byText[text(f.memory)]?.let{f to it}}
        val oldByText=if(old.isEmpty())emptyMap() else old.groupBy{text(it.memory)}
        val evaluatedOldTexts=mutableSetOf<String>()
        val oldVectorsByRef=linkedMapOf<String,DoubleArray>()
        var matchedCount=0
        var capExceeded=false
        fun considerOldText(t:String,vector:DoubleArray){
            if(t in evaluatedOldTexts||capExceeded)return
            evaluatedOldTexts+=t
            val candidates=oldByText[t]?:return
            if(!valid(vector))return
            for(fact in candidates){
                val match=freshVectors.any{(f,fv)->
                    f.memory.id!=fact.memory.id&&f.memory.friendId==fact.memory.friendId&&f.memory.about==fact.memory.about&&
                        fv.size==vector.size&&(safeScore(fv,vector)?:-1.0)>=MemorySemanticPlan.THRESHOLD
                }
                if(match&&fact.ref !in oldVectorsByRef){
                    oldVectorsByRef[fact.ref]=vector
                    matchedCount++
                    if(matchedCount>64){capExceeded=true;return}
                }
            }
        }
        if(freshVectors.isNotEmpty()&&old.isNotEmpty()){
            for((t,vector) in byText){
                if(t in oldByText){considerOldText(t,vector);if(capExceeded)break}
            }
            if(!capExceeded){
                val expectedOld=cacheMemories.filter{saved[it.id]==fingerprint(it)&&text(it) in oldByText&&text(it) !in evaluatedOldTexts}.associate{it.id to fingerprint(it)}
                cachedPages(friend,credential.stamp,expectedOld,"semantic-old",check={semanticCurrent(taskCurrent,credential)}){rows->
                    for((id,raw) in rows){
                        semanticCurrent(taskCurrent,credential)
                        val m=cacheById[id]?:continue
                        val t=text(m)
                        if(t in evaluatedOldTexts)continue
                        val vector=MemoryVectorStore.decodeVector(raw)?:continue
                        considerOldText(t,vector)
                        if(capExceeded)return@cachedPages false
                    }
                    !capExceeded
                }
            }
        }
        val matchedOld=old.filter{it.ref in oldVectorsByRef}.map{it to oldVectorsByRef.getValue(it.ref)}
        Diagnostics.event("memory.semantic.vectors",mapOf("character" to friend,"documents" to (fresh.size+old.size),"missing_fresh" to missingFreshRaw.size,"missing_old" to missingOldRaw.size,"small_merge" to smallMerge,"embedding_calls" to batches.size,"matched_old" to matchedOld.size))
        return SemanticVectorResult(byText.toMap(),matchedOld,capExceeded)
    }
    internal suspend fun rememberSemantic(friend:String,snapshots:List<StoredMemory>,byText:Map<String,DoubleArray>,credential:ModelCredential,taskCurrent:()->Boolean)=repo.tx{db->
        if(!taskCurrent()||!access.current(ModelPurpose.EMBEDDING,credential.stamp))return@tx
        val latest=repo.usableMemories(db,friend).associateBy{it.id}
        val saved=MemoryVectorStore.fingerprints(db,friend,credential.stamp)
        for(m in snapshots){
            val vector=byText[text(m)]?:continue
            val stamp=fingerprint(m)
            if(saved[m.id]!=stamp && latest[m.id]?.let(::fingerprint)==stamp)
                MemoryVectorStore.put(db,friend,m.id,credential.stamp,stamp,vector)
        }
    }
    suspend fun index(friend:String){
        try{withTimeoutOrNull(60000){mutexes.getOrPut(friend){Mutex()}.withLock{
            val credentials=access.credential(ModelPurpose.EMBEDDING)?:run{Diagnostics.event("embedding.index.skipped",mapOf("character" to friend,"reason" to "not_configured"));return@withLock}
            val (memories,saved)=repo.read{db->repo.usableMemories(db,friend) to MemoryVectorStore.fingerprints(db,friend,credentials.stamp)}
            val limits=MemoryEmbeddingLimits.of(credentials.config)
            var skipped=0
            val missing=memories.asSequence().filter{saved[it.id]!=fingerprint(it)}.filter { m ->
                limits.accepts(credentials.config,text(m)).also{if(!it)skipped++}
            }.take(64).toList()
            Diagnostics.event("embedding.index.batch",mapOf("character" to friend,"missing_count" to missing.size,"cached_count" to saved.size,"oversized_count" to skipped))
            val batches=embeddingBatches(credentials.config,limits,missing.map(::text))
            var offset=0
            for(inputs in batches){
                val batch=missing.subList(offset,offset+inputs.size)
                offset+=inputs.size
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(!access.current(ModelPurpose.EMBEDDING,credentials.stamp))return@withLock
                if(!memoriesCurrent(friend,batch))return@withLock
                val vectors=client.embed(credentials,inputs,15000);require(vectors.size==batch.size&&vectors.all(::valid)&&vectors.map{it.size}.distinct().size==1)
                repo.tx{db->if(access.current(ModelPurpose.EMBEDDING,credentials.stamp)&&db.rawQuery("SELECT 1 FROM friends WHERE id=?",arrayOf(friend)).use{it.moveToFirst()}){
                    val latest=repo.usableMemories(db,friend).associateBy{it.id}
                    batch.zip(vectors).forEach{(m,v)->
                        val stamp=fingerprint(m)
                        if(latest[m.id]?.let(::fingerprint)==stamp) MemoryVectorStore.put(db,friend,m.id,credentials.stamp,stamp,v)
                    }
                }}
                afterIndexBatch()
            }
        }}.also{if(it==null)Diagnostics.event("embedding.index.timeout",mapOf("character" to friend))}}catch(e:CancellationException){Diagnostics.event("embedding.index.cancelled",mapOf("character" to friend));throw e}catch(e:Exception){Diagnostics.failure("embedding.index.fallback",e,mapOf("character" to friend))/* Rebuildable cache. Raw dialogue and memory transactions are unaffected. */}
    }
    /** Foreground: cached documents only; one query embedding at most; no fallback provider. */
    suspend fun scores(friend:String,query:String,queryCache:QueryEmbeddingCache?=null,canEmbed:suspend()->Boolean={true}):Map<String,Double> {
        if(query.isBlank())return emptyMap()
        return try{withTimeoutOrNull(3000){cancellableIndexRead {
            val credentials=access.credential(ModelPurpose.EMBEDDING)?:run{Diagnostics.event("embedding.query.fallback",mapOf("character" to friend,"reason" to "not_configured"));return@cancellableIndexRead emptyMap()}
            val queryContext=kotlinx.coroutines.currentCoroutineContext()
            val (expected,versions,hasValidCache)=repo.read{db->
                queryContext.ensureActive()
                val usable=repo.usableMemories(db,friend)
                val expected=usable.associate{it.id to fingerprint(it)}
                val saved=MemoryVectorStore.fingerprints(db,friend,credentials.stamp)
                Triple(expected,usable.associate{it.id to it.version},saved.any{(id,fp)->expected[id]==fp})
            }
            if(expected.isEmpty()||!hasValidCache){Diagnostics.event("embedding.query.fallback",mapOf("character" to friend,"reason" to "no_valid_cache"));return@cancellableIndexRead emptyMap()}
            queryContext.ensureActive()
            if(!access.current(ModelPurpose.EMBEDDING,credentials.stamp))return@cancellableIndexRead emptyMap()
            // Re-check the query's source snapshot immediately before any query embedding can leave the device.
            if(!canEmbed()){Diagnostics.event("embedding.query.fallback",mapOf("character" to friend,"reason" to "query_invalid"));return@cancellableIndexRead emptyMap()}
            // One query embedding, generated outside the read-only cache scan below.
            val text=query.take(8000)
            val q=queryCache?.vector(credentials,text,2000,client)?:client.embed(credentials,listOf(text),2000).single();require(valid(q))
            if(!access.current(ModelPurpose.EMBEDDING,credentials.stamp))return@cancellableIndexRead emptyMap()
            val scores=linkedMapOf<String,Double>()
            var after:String?=null
            while(true){
                queryContext.ensureActive()
                if(!access.current(ModelPurpose.EMBEDDING,credentials.stamp))return@cancellableIndexRead emptyMap()
                val page=repo.read{db->queryContext.ensureActive();MemoryVectorStore.page(db,friend,credentials.stamp,after,expected,32)}
                afterCachePage("score")
                for((id,raw) in page.rows){
                    queryContext.ensureActive()
                    if(!access.current(ModelPurpose.EMBEDDING,credentials.stamp))return@cancellableIndexRead emptyMap()
                    val vector=MemoryVectorStore.decodeVector(raw)?:continue
                    val score=safeScore(q,vector)?:continue
                    scores[id]=score
                }
                if(!access.current(ModelPurpose.EMBEDDING,credentials.stamp))return@cancellableIndexRead emptyMap()
                after=page.nextAfter?:break
            }
            scores.mapNotNull{(id,score)->versions[id]?.let{"$id@$it" to score}}.toMap().also{Diagnostics.event("embedding.query.scored",mapOf("character" to friend,"score_count" to it.size))}
        }}.also{if(it==null)Diagnostics.event("embedding.query.fallback",mapOf("character" to friend,"reason" to "timeout"))}?:emptyMap()}catch(e:CancellationException){Diagnostics.event("embedding.query.cancelled",mapOf("character" to friend));throw e}catch(e:Exception){Diagnostics.failure("embedding.query.fallback",e,mapOf("character" to friend));emptyMap()}
    }
    companion object {
        private val mutexes=ConcurrentHashMap<String,Mutex>()
        internal fun valid(v:DoubleArray)=v.isNotEmpty()&&v.size<=8192&&v.all{it.isFinite()}&&v.any{it!=0.0}&&v.sumOf{it*it}.let{it.isFinite()&&it>0}
        // Independent numerical implementation; LocalKnowledgeSearch is not a dependency.
        internal fun cosine(a:DoubleArray,b:DoubleArray):Double {
            require(a.size==b.size&&valid(a)&&valid(b));val norm=sqrt(a.sumOf{it*it})*sqrt(b.sumOf{it*it});require(norm.isFinite()&&norm>0)
            return a.indices.sumOf{a[it]*b[it]}/norm
        }
    }
}
