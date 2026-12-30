package app.lianxu.independent

import com.google.gson.Gson

internal inline fun fittingPrefix(size:Int, fits:(Int)->Boolean):Int {
    if(size<=1 || fits(size))return size
    var low=1
    var high=size-1
    while(low<high){
        val mid=low+(high-low+1)/2
        if(fits(mid))low=mid else high=mid-1
    }
    return low
}

/** Local planning only. The ratios and relevance floor are conservative starting values, not learned optima. */
internal object AdaptiveContext {
    const val TRIGGER = 0.80
    const val TARGET = 0.60
    const val MIN_RELEVANCE = 0.12
    /** 自适应软上限：日常单轮历史预算、触发/目标轮数，而非前台物理硬容量。 */
    const val CHAT_HISTORY_CAP_TOKENS = 20_000
    const val TRIGGER_ROUNDS = 64
    const val TARGET_ROUNDS = 48
    const val MAX_AUTO_REFERENCES = 15
    const val MAX_AUTO_REFERENCE_TOKENS = 4_000
    const val MAX_NOTES_TOKENS = 2_000
    /** 自适应单批双限：一次总结最多带走的轮数与原话 token，避免 90 秒超时。 */
    const val MAX_SUMMARY_BATCH_ROUNDS = 16
    const val MAX_SUMMARY_BATCH_TOKENS = 6_000
    /** 从最早轮次累加，最多取前 maxCount 轮且合计不超过 6000 token；首轮自身超限仍返回 1，由后续容量校验再裁。 */
    fun batchPrefixCount(costs:List<Int>,maxCount:Int):Int {
        if(costs.isEmpty()||maxCount<=0)return 0
        var total=0L;var count=0
        val limit=minOf(maxCount,MAX_SUMMARY_BATCH_ROUNDS)
        while(count<limit&&count<costs.size){
            if(count>0&&total+costs[count]>MAX_SUMMARY_BATCH_TOKENS)break
            total+=costs[count];count++
        }
        return count.coerceAtLeast(1)
    }
    private val gson = Gson()

    fun inputLimit(capacity:Int,output:Int,tools:Int=0):Int =
        (capacity.toLong()-output-tools-maxOf(256,capacity/20)).coerceIn(0,Int.MAX_VALUE.toLong()).toInt()

    fun historyCap(available:Int)=minOf(available.coerceAtLeast(0),CHAT_HISTORY_CAP_TOKENS)

    /** 后台软阈值：轮数>1 且（历史触及可用上限的 80% 或轮数超过 64 轮）。绝不能直接当作前台发消息的阻断条件。 */
    fun needsSummary(historyTokens:Int,available:Int,rounds:Int):Boolean =
        rounds>1 && (historyTokens>=(historyCap(available)*TRIGGER).toInt() || rounds>TRIGGER_ROUNDS)
    /** 后台追平判停：历史仍在目标之上（>60% H 或 >48 轮）时继续；已达标即停。 */
    fun aboveTarget(historyTokens:Int,available:Int,rounds:Int):Boolean =
        historyTokens>(historyCap(available)*TARGET).toLong() || rounds>TARGET_ROUNDS

    /** 从最旧整轮累加，直到剩余 token 与剩余轮数同时达标；永远保留至少最后 1 轮。 */
    /** 末尾连续未答连发组的起点下标；其后（含）永不被总结退掉。空历史返回 0。 */
    fun unansweredTailStart(answered:List<Boolean>):Int {
        var i=answered.size
        while(i>0&&!answered[i-1])i--
        return i
    }
    /** 常规保留最近完整问答 + 末尾未答组；仅物理硬溢出（allowLastAnswered）时允许退最近完整问答，但永不触碰末尾未答组。 */
    fun retirableCount(answered:List<Boolean>,allowLastAnswered:Boolean=false):Int {
        val tail=unansweredTailStart(answered)
        if(allowLastAnswered)return tail
        if(tail==0)return 0
        return (tail-1).coerceAtLeast(0)
    }
    /** 从最旧整轮累加，直到剩余 token 与轮数同时达标；实际退轮数绝不超过 maxRetirable，永远保留至少最后 1 轮。 */
    fun summaryCount(costs:List<Int>,available:Int,maxRetirable:Int=Int.MAX_VALUE):Int {
        if(costs.size<2||maxRetirable==0)return 0
        val tokenTarget=(historyCap(available)*TARGET).toLong()
        var remaining=costs.sumOf{it.toLong()}
        var count=0
        while(count<costs.lastIndex&&count<maxRetirable&&(remaining>tokenTarget||costs.size-count>TARGET_ROUNDS)){remaining-=costs[count];count++}
        return count
    }

    fun cost(ref:PromptReference)=ConservativeTokens.tokens(ref.label+":\n"+ref.text)+8

    /** Exact duplicate content+sources only: two similar events must never collapse by wording alone. */
    fun references(query:String,values:List<PromptReference>,budget:Int,maxReferences:Int=MAX_AUTO_REFERENCES):List<PromptReference> {
        fun keyOf(ref:PromptReference)=if(ref.memoryId.isNotBlank())"id:${ref.memoryId}" else "${ref.sources.sortedBy{r->r.turnId}}:${ref.label}:${ref.text}"
        val unique=values.sortedByDescending{it.mandatory}.distinctBy(::keyOf)
        val mandatory=unique.filter{it.mandatory}
        val seen=mutableSetOf<Pair<Set<SourceRef>,String>>()
        mandatory.filter{it.sources.isNotEmpty()}.forEach{seen+=it.sources to it.text.trim()}
        var physicalRoom=(budget-mandatory.sumOf(::cost)).coerceAtLeast(0)
        // 自动晋升核心（priority >= 2.0 且非 related）已受 coreGoal 约束，不占动态召回的 15 条 / 4K 配额，仅受剩余物理预算约束。
        fun isAutoCore(ref:PromptReference)=!ref.mandatory && !ref.related && ref.memoryId.isNotBlank() && ref.priority>=2.0
        val autoCore=unique.filter(::isAutoCore).sortedByDescending{it.priority}
        val selectedAutoCore=mutableListOf<PromptReference>()
        for(ref in autoCore){
            val key=ref.sources to ref.text.trim()
            val size=cost(ref)
            if(size<=physicalRoom && (ref.sources.isEmpty() || key !in seen)){
                physicalRoom-=size
                selectedAutoCore+=ref
                if(ref.sources.isNotEmpty())seen+=key
            }
        }
        // 自适应瘦身：动态召回等非必需项独立最多 maxReferences 条、合计不超过 min(max(4K, maxReferences*260), 剩余物理预算)；弱相关不补齐。
        val refCap=maxReferences.coerceAtLeast(1)
        val optional=unique.filter{!it.mandatory && !isAutoCore(it)}
        var tokenRoom=minOf(physicalRoom,maxOf(MAX_AUTO_REFERENCE_TOKENS,refCap*260))
        var picked=0
        val latestWritten=optional.firstOrNull{it.recentWritten}?.let(::keyOf)
        val ranked=optional.map{it to maxOf(it.priority,MemoryRecall.relevance(query,it.text))}
            .filter{it.first.associated || it.first.recentWritten || it.second>=MIN_RELEVANCE}.sortedWith(compareByDescending<Pair<PromptReference,Double>>{it.second}.thenBy{it.first.memoryId.ifBlank{it.first.label}})
        val direct=ranked.filterNot{it.first.associated}
        val associated=ranked.filter{it.first.associated}.take(MemoryRecall.ASSOCIATION_SLOTS)
        var order=direct.take(MemoryRecall.ASSOCIATION_SLOTS)+associated+direct.drop(MemoryRecall.ASSOCIATION_SLOTS)
        // Keep the newest freshly written ordinary memory inside the slot window when the
        // caller's list would otherwise let direct+associated seats push it past the cap.
        if(latestWritten!=null){
            val position=order.indexOfFirst{keyOf(it.first)==latestWritten}
            if(position>=refCap){
                val rescued=order[position]
                val remaining=order.filterIndexed{i,_->i!=position}
                val insertAt=minOf(refCap-1,remaining.size)
                order=remaining.take(insertAt)+rescued+remaining.drop(insertAt)
            }
        }
        return mandatory+selectedAutoCore+order.mapNotNull{(ref,_)->
            val key=ref.sources to ref.text.trim()
            val size=cost(ref)
            if(picked>=refCap||size>tokenRoom||ref.sources.isNotEmpty()&&key in seen)null else {tokenRoom-=size;picked++;if(ref.sources.isNotEmpty())seen+=key;ref}
        }
    }

    /** Derived view only. Full context continues to validate sources, learning and actual outcomes. */
    fun roleView(
        context:RoleContext,
        query:String,
        budget:Int,
        semantic:Map<SourceRef,Double> = emptyMap(),
        learningSemantic:Map<String,Double> = emptyMap(),
        includeSoftImpressions:Boolean = false,
        includeActions:Boolean = true,
        includeEntries:Boolean = true,
    ):RoleContext {
        val full=context.visibleLearning()
        var view=full.copy(knownSources=mapOf(full.current.turnId to full.current),entries=emptyList(),actions=emptyList(),learning=emptyList(),facts=emptyList(),softImpressions=emptyList())
        data class Unit(val score:Double,val key:String,val add:(RoleContext)->RoleContext)
        val units=mutableListOf<Unit>()
        fun score(source:SourceRef,text:String)=maxOf(semantic[source]?:0.0,MemoryRecall.relevance(query,text))
        val pinnedLearning=full.learning.filter{it.eligible&&it.pinned}
            .sortedWith(compareByDescending<RoleLearningState>{it.source.turnId}.thenBy{it.id})
        val pinnedIds=pinnedLearning.map{it.id}.toSet()
        for(item in pinnedLearning){
            var next=view.copy(learning=view.learning+item)
            val refs=(next.entries.map{it.source}+next.actions.map{it.source}+next.facts.map{it.source}+next.learning.map{it.source}+full.current).toSet()
            next=next.copy(knownSources=full.knownSources.filterValues{it in refs})
            if(ConservativeTokens.tokens(gson.toJson(next))<=budget)view=next
        }
        full.learning.filterNot{it.id in pinnedIds}.forEach{item->
            val base=maxOf(learningSemantic[item.id]?:0.0,score(item.source,item.scope+" "+item.content))
            val boost=if(item.state in setOf("active","paused"))0.6 else 0.2
            units+=Unit(maxOf(boost,base+if(item.eligible)0.5 else 0.0),"learning:${item.id}"){it.copy(learning=it.learning+item)}
        }
        if(includeEntries)full.entries.forEach{entry->
            val latest=entry==full.entries.lastOrNull()
            units+=Unit(maxOf(if(latest)1.1 else 0.0,score(entry.source,entry.flow.appraisal?.event.orEmpty()+" "+entry.flow.appraisal?.meaning)),"entry:${entry.source.turnId}"){it.copy(entries=it.entries+entry)}
        }
        if(includeActions)full.actions.forEach{action->units+=Unit(maxOf(if(action==full.actions.lastOrNull())1.2 else 0.0,score(action.source,action.reply)),"action:${action.replyId}"){it.copy(actions=it.actions+action)}}
        full.facts.forEach{fact->units+=Unit(score(fact.source,fact.text),"fact:${fact.source.turnId}"){it.copy(facts=it.facts+fact)}}
        for(unit in units.filter{it.score>=MIN_RELEVANCE}.sortedWith(compareByDescending<Unit>{it.score}.thenBy{it.key})){
            var next=unit.add(view)
            val refs=(next.entries.map{it.source}+next.actions.map{it.source}+next.facts.map{it.source}+next.learning.map{it.source}+full.current).toSet()
            next=next.copy(knownSources=full.knownSources.filterValues{it in refs})
            if(ConservativeTokens.tokens(gson.toJson(next))<=budget)view=next
        }
        // Single-day soft impressions fill remaining budget only (max 3), never displacing eligible learning.
        val soft=if(includeSoftImpressions){
            val softPicked=mutableListOf<RoleLearningState>()
            val candidates=context.learning
                .filter{!it.eligible&&it.state in setOf("candidate","developing")&&context.learningControls[it.id]?.let{c->!c.paused&&!c.deleted}!=false}
                .map{it to maxOf(learningSemantic[it.id]?:0.0,score(it.source,"${it.scope} ${it.content}"))}
                .filter{it.second>=MIN_RELEVANCE}
                .sortedWith(compareByDescending<Pair<RoleLearningState,Double>>{it.second}.thenByDescending{it.first.source.turnId}.thenBy{it.first.id})
            for((item,_) in candidates){
                if(softPicked.size>=3)break
                val trial=view.copy(softImpressions=softPicked+item)
                val extraTokens=ConservativeTokens.tokens((softPicked+item).joinToString("\n"){"${it.scope} ${it.content}"})
                if(ConservativeTokens.tokens(gson.toJson(view))+extraTokens<=budget)softPicked+=item
            }
            softPicked
        }else emptyList()
        return view.copy(entries=view.entries.sortedBy{it.source.turnId},actions=view.actions.sortedBy{it.replyId},softImpressions=soft)
    }
}
