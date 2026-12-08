package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID

internal data class InnerResult(val records:Map<Long,JsonObject?>,val events:List<InnerEvent>)
internal object ReviewBatchModel {
    const val HEADING="[段后回味 v2]"
    suspend fun run(client:TextChatClient,config:ModelConfig,key:String,batch:ReplyAccountingQueue.Batch,items:List<ReplyAccountingQueue.Item>,
                    thoughts:List<InnerEvent>,learning:List<RoleLearningState>,profile:String,now:Long,active:()->Boolean):InnerResult {
        val guide="""$HEADING $profile
            仅从用户本段原话提取明确依据，已发回复只是背景。假设、转述和玩笑须保留原来的语境，不能把它们写成已发生的事。普通闲聊可全空。输出完整 JSON：
            {"records":[{"source":1,"record":null}],"events":[]}。records 按输入顺序每轮一项。
            events 每段最多一条 atmosphere、两次 thought、一条 moment。每项给 kind、op、line 和 evidence 数组，每份依据如 {"source":1,"quote":"用户逐字原话"}。
            atmosphere 用 set，line 为35字内第一人称当时的心境；沉默不证明想念。
            moment 用 set。thought 的 topic 选 spark/care/promise/knot；create 新建，promote/update/settle 必须用 target 填所给的挂念编号，不能猜；update/settle 沿用原 topic。promote 只将 spark 升为 care/promise/knot，默认 care。只在有新原话支持时改动或了却。
            records 可含 learning，填 id、kind(viewpoint/interest/habit)、scope、content、phase(propose/revise/pause)、quote(本轮逐字短引)、basis(observe/confirm/change/direct)；新项 id 空，已有项只用所给编号，直接叮嘱才用 direct。不要用历史解释作为证据。
        """.trimIndent()
        val remainingSlots=(0..3).filterNot{it in batch.usedSlots.orEmpty()}
        val data=Gson().toJson(items.mapIndexed{i,it->mapOf("source" to i+1,"用户原话" to it.input,"已实际说过的正文" to it.spoken)})
        val fixed=listOf(WireMessage("system",guide+"\n本子批可用名额：余温 ${remainingSlots.count{it==0}}，念头 ${remainingSlots.count{it in 1..2}}，点滴 ${remainingSlots.count{it==3}}。"),WireMessage("user",data))
        val spare=AdaptiveContext.inputLimit(config.contextTokens,config.outputTokens)-fixed.sumOf{ConservativeTokens.tokens(it.content)+8}
        if(spare<0)throw CompanionModelFailure(ChatFailure.CONTEXT_CAPACITY)
        val targets=thoughts.take(12)
        val notes=Gson().toJson(mapOf("可更新的挂念" to targets.mapIndexed{i,t->mapOf("id" to i+1,"topic" to t.topic,"内容" to t.line)},"可修订的学习" to learning.takeLast(16).map{mapOf("id" to it.id,"内容" to it.content,"scope" to it.scope,"kind" to it.kind)}))
        val include=ConservativeTokens.tokens(notes)+8<=spare
        val messages=if(include)listOf(fixed.first(),WireMessage("system",notes),fixed.last())else fixed
        return StructuredModelCall(client).generate("reply_batch_review",config,key,messages,active=active){raw->
            parse(raw,batch,items,if(include)targets else emptyList(),now,if(include)learning.takeLast(16).map{it.id}.toSet() else emptySet())
        }
    }
    private fun verifiedQuote(raw:String,input:String):String {
        val quote=raw.trim().trim('「','」','“','”','"')
        require(quote.isNotBlank() && quote in input)
        return quote
    }
    fun parse(raw:String,batch:ReplyAccountingQueue.Batch,items:List<ReplyAccountingQueue.Item>,targets:List<InnerEvent>,now:Long,allowedLearning:Set<String> = emptySet()):InnerResult {
        val obj=JsonParser.parseString(raw).asJsonObject
        val rows=obj.getAsJsonArray("records")
        require(rows.size()==items.size)
        val records=items.mapIndexed{i,item->
            val row=rows[i].asJsonObject
            require(row["source"].asBigDecimal.intValueExact()==i+1 && row.has("record"))
            val rawLearning=row["record"]?.takeIf{it.isJsonObject}?.asJsonObject?.get("learning")
            val learning=runCatching{rawLearning?.takeIf{it.isJsonObject}?.asJsonObject?.deepCopy()?.apply{
                require(get("phase").asString=="propose" || get("id").asString in allowedLearning)
                addProperty("quote",verifiedQuote(get("quote").asString,item.input))
                require(get("basis").asString in setOf("observe","confirm","change","direct"))
                add("evidence",Gson().toJsonTree(listOf(mapOf("layer" to "fact","source" to item.source.turnId))))
            }}.onFailure{Diagnostics.event("review.field.ignored",mapOf("field" to "learning"))}.getOrNull()
            item.source.turnId to learning?.let{JsonObject().apply{add("learning",it)}}
        }.toMap()
        val used=batch.usedSlots.orEmpty().toMutableSet()
        val events=mutableListOf<InnerEvent>()
        for(v in obj["events"]?.takeIf{it.isJsonArray}?.asJsonArray?.asList().orEmpty()){
            val e=runCatching{
                val j=v.asJsonObject
                val kind=j["kind"].asString;val op=j["op"].asString;val rawLine=j["line"].asString.trim()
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
                fun suppliedTopic()=j["topic"]?.takeUnless{it.isJsonNull}?.asString
                val topic=if(kind=="thought")when(op){
                    "create"->suppliedTopic().also{require(it in setOf("spark","care","promise","knot"))}
                    "update","settle"->requireNotNull(prior).topic
                    "promote"->{
                        require(prior?.topic=="spark")
                        val requested=suppliedTopic()
                        if(requested==null || requested=="spark")"care"
                        else requested.also{require(it in setOf("care","promise","knot"))}
                    }
                    else->error("thought operation")
                }else{
                    require(op=="set" && suppliedTopic()==null)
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
