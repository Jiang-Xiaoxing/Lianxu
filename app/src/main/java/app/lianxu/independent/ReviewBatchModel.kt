package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

internal data class ReviewMemoryRef(
    val id:String,
    val version:Int,
    val text:String,
    val fingerprint:String,
    val core:Boolean,
)
internal data class InnerResult(
    val records:Map<Long,JsonObject?>,
    val events:List<InnerEvent>,
    val usedMemoryRefs:List<ReviewMemoryRef> = emptyList(),
    val usedTargetIds:List<String> = emptyList(),
)
internal object ReviewBatchModel {
    private class ReviewStreamAbort(val failure:ChatFailure):Exception()
    const val HEADING="[段后回味 v2]"
    const val STREAM_TOTAL_TIMEOUT_MS=180_000
    const val STREAM_IDLE_TIMEOUT_MS=60_000
    const val MAX_STREAM_CHARS=256*1024
    const val MAX_MEMORY_REFS=6
    private val topicAliases=setOf("spark","care","promise","knot")

    private fun notesJson(gson:Gson,targets:List<InnerEvent>,learning:List<RoleLearningState>,memoryRefs:List<ReviewMemoryRef> = emptyList()):String =
        gson.toJson(buildMap<String,Any>{
            put("可更新的挂念",targets.mapIndexed{i,t->buildMap<String,Any>{
                put("id",i+1);put("topic",t.topic.orEmpty());put("内容",t.line)
                if(t.fadedByAge)put("状态","已淡去")
            }})
            put("可修订的学习",learning.map{mapOf("id" to it.id,"内容" to it.content,"scope" to it.scope,"kind" to it.kind,"阶段" to it.evidenceLabel)})
            if(memoryRefs.isNotEmpty())put("已知长期记忆参考",memoryRefs.map{mapOf("内容" to it.text)})
        })

    private fun packNotes(
        gson:Gson,
        query:String,
        thoughts:List<InnerEvent>,
        learning:List<RoleLearningState>,
        memoryRefs:List<ReviewMemoryRef>,
        spare:Int,
    ):Triple<List<InnerEvent>,List<RoleLearningState>,List<ReviewMemoryRef>> {
        if(spare<=0||(thoughts.isEmpty()&&learning.isEmpty()&&memoryRefs.isEmpty()))
            return Triple(emptyList(),emptyList(),emptyList())
        data class Entry(val score:Double,val recency:Long,val key:String,val thought:InnerEvent?=null,val learn:RoleLearningState?=null)
        val ranked=(thoughts.map{Entry(MemoryRecall.relevance(query,it.line),it.at,"T:${it.id}",thought=it)}+
            learning.map{Entry(MemoryRecall.relevance(query,"${it.scope} ${it.content}"),it.source.turnId,"L:${it.id}",learn=it)})
            .sortedWith(compareByDescending<Entry>{it.score}.thenByDescending{it.recency}.thenBy{it.key})
        val pickedThoughts=mutableListOf<InnerEvent>()
        val pickedLearning=mutableListOf<RoleLearningState>()
        for(entry in ranked){
            if(entry.thought!=null)pickedThoughts+=entry.thought else pickedLearning+=entry.learn!!
            val cost=ConservativeTokens.tokens(notesJson(gson,pickedThoughts,pickedLearning))+8
            if(cost>spare){
                if(entry.thought!=null)pickedThoughts.removeAt(pickedThoughts.lastIndex)
                else pickedLearning.removeAt(pickedLearning.lastIndex)
            }
        }
        val pickedMemories=mutableListOf<ReviewMemoryRef>()
        for(mem in memoryRefs.take(MAX_MEMORY_REFS)){
            pickedMemories+=mem
            val cost=ConservativeTokens.tokens(notesJson(gson,pickedThoughts,pickedLearning,pickedMemories))+8
            if(cost>spare)pickedMemories.removeAt(pickedMemories.lastIndex)
        }
        return Triple(pickedThoughts,pickedLearning,pickedMemories)
    }

    suspend fun run(client:TextChatClient,config:ModelConfig,key:String,batch:ReplyAccountingQueue.Batch,items:List<ReplyAccountingQueue.Item>,
                    thoughts:List<InnerEvent>,learning:List<RoleLearningState>,profile:String,now:Long,active:()->Boolean):InnerResult =
        run(client,config,key,batch,items,thoughts,learning,profile,now,active,active)

    suspend fun run(client:TextChatClient,config:ModelConfig,key:String,batch:ReplyAccountingQueue.Batch,items:List<ReplyAccountingQueue.Item>,
                    thoughts:List<InnerEvent>,learning:List<RoleLearningState>,profile:String,now:Long,
                    active:()->Boolean,streamAlive:()->Boolean,
                    memoryRefs:List<ReviewMemoryRef> = emptyList(),
                    onRequestMemoryRefs:(List<ReviewMemoryRef>)->Unit = {},
                    onRequestTargets:(List<String>)->Unit = {}):InnerResult {
        val guide="""$HEADING $profile
            仅从用户本段原话提取明确依据，已发回复只是背景。假设、转述和玩笑须保留原来的语境，按本段用户原话里真实出现的内容记录；普通寒暄保持 "events":[]。输出完整 JSON：
            {"records":[{"source":1,"record":null}],"events":[]}。records 按输入顺序每轮一项。
            先逐条对照「可修订的学习」（每条标注当前阶段，如「观察中」「已成默契」）：本段用户原话印证已有条目时，沿用原 id、kind、scope，输出 phase="revise"、basis="confirm"；偏好或看法发生变化时，沿用原 id、kind，输出 phase="revise"、basis="change"；出现全新习惯或看法时，输出 phase="propose"、id=""。每条 quote 都须取自本轮用户逐字原话，直接叮嘱才用 direct。
            有学习时该轮填 {"source":1,"record":{"learning":{"id":"","kind":"habit","scope":"...","content":"...","phase":"propose","quote":"本轮逐字原话","basis":"observe"}}}。learning 为单个对象。
            可结合「已知长期记忆参考」与本段用户原话自然归纳习惯或生出贴心挂念；每条 quote 仍须逐字取自本段用户原话。
            events 每段最多一条 atmosphere、两次 thought、一条 moment。每项给 kind、op、line 和 evidence 数组，每份依据如 {"source":1,"quote":"用户逐字原话"}。
            atmosphere 用 set，line 为35字内第一人称当时的心境，可选附 tone（MISSING/HAPPY/CALM/HURT/ANGRY/KNOT）；沉默不证明想念。
            moment 用 set。thought 的 topic 选 spark/care/promise/knot；create 新建，promote/update/settle 必须用 target 填所给的挂念编号；update/settle 沿用原 topic。promote 只将 spark 升为 care/promise/knot，默认 care。只在有新原话支持时改动或了却。
            kind 选 viewpoint/interest/habit，phase 选 propose/revise/pause，basis 选 observe/confirm/change/direct。
        """.trimIndent()
        val remainingSlots=(0..3).filterNot{it in batch.usedSlots.orEmpty()}
        val gson=Gson()
        val data=gson.toJson(items.mapIndexed{i,it->mapOf("source" to i+1,"用户原话" to it.input,"已实际说过的正文" to it.spoken)})
        val fixed=listOf(WireMessage("system",guide+"\n本子批可用名额：余温 ${remainingSlots.count{it==0}}，念头 ${remainingSlots.count{it in 1..2}}，点滴 ${remainingSlots.count{it==3}}。"),WireMessage("user",data))
        val spare=AdaptiveContext.inputLimit(config.contextTokens,config.outputTokens)-fixed.sumOf{ConservativeTokens.tokens(it.content)+8}
        if(spare<0)throw CompanionModelFailure(ChatFailure.CONTEXT_CAPACITY)
        val query=items.joinToString("\n"){it.input}
        val (packedTargets,packedLearning,packedMemories)=packNotes(gson,query,thoughts,learning,memoryRefs,spare)
        suspend fun attempt(t:List<InnerEvent>,l:List<RoleLearningState>,m:List<ReviewMemoryRef>):InnerResult {
            onRequestMemoryRefs(m)
            onRequestTargets(t.map{it.id})
            val messages=if(t.isNotEmpty()||l.isNotEmpty()||m.isNotEmpty()){
                listOf(fixed.first(),WireMessage("system",notesJson(gson,t,l,m)),fixed.last())
            }else fixed
            val allowedLearning=l.map{it.id}.toSet()
            return StructuredModelCall(client).generate(
                stage="reply_batch_review",
                config=config,
                key=key,
                messages=messages,
                active=active,
                execute={req->
                    val collected=StringBuilder()
                    val res=try{
                        client.streamEvents(config,key,req){event->
                            if(!streamAlive())throw ReviewStreamAbort(ChatFailure.SOURCE_CHANGED)
                            if(event is TextStreamEvent.Content){
                                if(collected.length+event.text.length>MAX_STREAM_CHARS)throw ReviewStreamAbort(ChatFailure.STREAM_LIMIT)
                                collected.append(event.text)
                            }
                        }
                    }catch(e:ReviewStreamAbort){
                        TextChatResult.Failure(e.failure)
                    }
                    if(res is TextChatResult.Success&&(collected.isNotEmpty()||res.text=="stream-complete"))res.copy(text=collected.toString())
                    else res
                },
                timeoutMillis=STREAM_TOTAL_TIMEOUT_MS,
                streamIdleTimeoutMillis=STREAM_IDLE_TIMEOUT_MS,
            ){raw->
                parse(raw,batch,items,t,now,allowedLearning).copy(usedMemoryRefs=m,usedTargetIds=t.map{it.id})
            }
        }
        // Strict capacity fallback order: drop memory refs -> drop notes -> rethrow for batch split.
        var curT=packedTargets;var curL=packedLearning;var curM=packedMemories
        while(true){
            try{
                return attempt(curT,curL,curM)
            }catch(e:CompanionModelFailure){
                if(e.failure!=ChatFailure.CONTEXT_CAPACITY)throw e
                when{
                    curM.isNotEmpty()->curM=emptyList()
                    curT.isNotEmpty()||curL.isNotEmpty()->{curT=emptyList();curL=emptyList()}
                    else->throw e
                }
            }
        }
    }
    private fun verifiedQuote(raw:String,input:String):String {
        val quote=raw.trim().trim('「','」','“','”','"')
        require(quote.isNotBlank() && quote in input)
        return quote
    }
    private fun learningCandidates(row:JsonObject):Sequence<JsonElement> {
        val record=row["record"]?.takeIf{it.isJsonObject}?.asJsonObject
        val flat=record?.takeIf{it.has("kind") || it.has("phase") || it.has("content")}
        return sequenceOf(record?.get("learning"),row["learning"],flat)
            .filterNotNull().filterNot{it.isJsonNull}
            .flatMap{if(it.isJsonArray)it.asJsonArray.asSequence()else sequenceOf(it)}
    }

    private fun parseLearning(row:JsonObject,item:ReplyAccountingQueue.Item,allowedLearning:Set<String>):JsonObject? {
        var found=false
        val learning=learningCandidates(row).firstNotNullOfOrNull { value ->
            found=true
            runCatching {
                val candidate=value.asJsonObject
                fun text(key:String,limit:Int=1200,allowEmpty:Boolean=false):String {
                    val field=requireNotNull(candidate[key])
                    require(field.isJsonPrimitive && field.asJsonPrimitive.isString)
                    return field.asString.also{require(it.length<=limit && (allowEmpty || it.isNotBlank()))}
                }
                require(text("kind") in setOf("viewpoint","interest","habit"))
                val phase=text("phase")
                require(phase in setOf("propose","revise","pause"))
                val id=text("id",160,allowEmpty=true)
                require(phase=="propose" || id in allowedLearning)
                text("scope")
                text("content")
                val quote=verifiedQuote(text("quote"),item.input)
                require(text("basis") in setOf("observe","confirm","change","direct"))
                candidate.deepCopy().apply{
                    addProperty("quote",quote)
                    add("evidence",Gson().toJsonTree(listOf(mapOf("layer" to "fact","source" to item.source.turnId))))
                }
            }.getOrNull()
        }
        if(found && learning==null)Diagnostics.event("review.field.ignored",mapOf("field" to "learning"))
        return learning
    }

    private fun unwrapJsonFence(raw:String):String {
        val text=raw.trim()
        if(!text.startsWith("```") || !text.endsWith("```"))return raw
        val newline=text.indexOf('\n')
        if(newline<0)return raw
        val header=text.substring(0,newline).trim()
        if(header!="```" && !header.equals("```json",ignoreCase=true))return raw
        val body=text.substring(newline+1,text.length-3).trim()
        return body.ifBlank{raw}
    }

    fun parse(raw:String,batch:ReplyAccountingQueue.Batch,items:List<ReplyAccountingQueue.Item>,targets:List<InnerEvent>,now:Long,allowedLearning:Set<String> = emptySet()):InnerResult {
        val obj=JsonParser.parseString(unwrapJsonFence(raw)).asJsonObject
        val rows=obj.getAsJsonArray("records")
        require(rows.size()==items.size)
        val records=items.mapIndexed{i,item->
            val row=rows[i].asJsonObject
            require(row["source"].asBigDecimal.intValueExact()==i+1 && (row.has("record") || row.has("learning")))
            val learning=parseLearning(row,item,allowedLearning)
            item.source.turnId to learning?.let{JsonObject().apply{add("learning",it)}}
        }.toMap()
        val used=batch.usedSlots.orEmpty().toMutableSet()
        val events=mutableListOf<InnerEvent>()
        for(v in obj["events"]?.takeIf{it.isJsonArray}?.asJsonArray?.asList().orEmpty()){
            val e=runCatching{
                val j=v.asJsonObject
                val rawKind=j["kind"].asString;val op=j["op"].asString;val rawLine=j["line"].asString.trim()
                val rawTopic=j["topic"]?.takeUnless{it.isJsonNull}?.asString?.takeIf{it.isNotBlank()}
                val aliasNormalized=rawKind in topicAliases && (op=="create"||(op=="promote"&&rawTopic==null))
                val kind=if(aliasNormalized)"thought" else rawKind
                val slots=when(kind){"atmosphere"->0..0;"thought"->1..2;"moment"->3..3;else->error("kind")}
                val slot=slots.first{it !in used}
                val length=rawLine.codePointCount(0,rawLine.length)
                require(length in 1..(if(kind=="atmosphere")80 else 160))
                val line=if(kind=="atmosphere" && length>35)rawLine.substring(0,rawLine.offsetByCodePoints(0,34))+"…" else rawLine
                val suppliedTone=j["tone"]?.takeUnless{it.isJsonNull}
                require(kind=="atmosphere" || suppliedTone==null)
                val tone=suppliedTone?.takeIf{it.isJsonPrimitive && it.asJsonPrimitive.isString}
                    ?.asString?.uppercase()?.takeIf{it in InnerEvents.tones}
                val prior=if(op in setOf("promote","update","settle")) targets[j["target"].asBigDecimal.intValueExact()-1] else null
                require(prior==null || events.none{it.previous==prior.id})
                val effectiveTopic=if(aliasNormalized)rawKind else rawTopic
                val topic=if(kind=="thought")when(op){
                    "create"->effectiveTopic.also{require(it in topicAliases)}
                    "update","settle"->requireNotNull(prior).topic
                    "promote"->{
                        require(prior?.topic=="spark")
                        if(effectiveTopic==null || effectiveTopic=="spark")"care"
                        else effectiveTopic.also{require(it in setOf("care","promise","knot"))}
                    }
                    else->error("thought operation")
                }else{
                    require(op=="set" && rawTopic==null)
                    null
                }
                val cited=j.getAsJsonArray("evidence").map{proof->
                    val p=proof.asJsonObject;val item=items[p["source"].asBigDecimal.intValueExact()-1]
                    verifiedQuote(p["quote"].asString,item.input)
                    item
                }.distinctBy{it.source}
                require(cited.isNotEmpty())
                val at=cited.maxOf{it.at}
                require(prior==null || prior.at<=at)
                InnerEvent(UUID.randomUUID().toString(),batch.segment,slot,kind,topic,op,prior?.let{it.root?:it.id},prior?.id,"model",tone,line,
                    maxOf(at,prior?.let{it.at+1}?:at),now,cited.map{InnerEvidence(it.source,RelationshipBackup.hash(it.input))})
            }.onFailure{Diagnostics.event("review.field.ignored",mapOf("field" to "inner_event"))}.getOrNull()?:continue
            used+=e.slot;events+=e
        }
        return InnerResult(records,events)
    }
}
