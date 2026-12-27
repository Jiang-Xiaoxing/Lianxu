package app.lianxu.independent

import org.json.JSONObject

internal data class SelectedEvidence(
    val primary:MemoryEvidence,
    val extras:List<MemoryEvidence> = emptyList(),
) {
    val all:List<MemoryEvidence> get() = listOf(primary)+extras
}

/** Only numbered, verbatim user messages actually supplied in this request can be cited. */
internal object ImmediateMemoryEvidence {
    fun base(old:StoredMemory?,proposed:StoredMemory?,alreadyResolved:Boolean=false):StoredMemory?=
        if(alreadyResolved)old?:throw ProcessingRejected("SOURCE_CHANGED")else proposed?:old
    fun visible(proof:MemoryEvidence,messages:List<WireMessage>,current:Boolean=false):Boolean {
        val lastUser=messages.indexOfLast{it.role=="user"}
        return messages.withIndex().any{(index,m)->
            if(m.role!="user")return@any false
            val body=m.content
            if(m.sourcePrefix !in 0..body.length)return@any false
            val text=body.substring(m.sourcePrefix)
            fun matches(value:String)=value==proof.snapshot||(current&&value.removeSuffix("\n\n"+CompanionPrompt.THINKING_REMINDER)==proof.snapshot)
            if(m.sourceMessageId.isNotEmpty())m.sourceMessageId==proof.source.turnId.toString()&&matches(text)
            else current&&index==lastUser&&matches(text)
        }
    }
    private fun usable(proof:MemoryEvidence?):MemoryEvidence?=proof?.takeIf{it.snapshot.isNotBlank()}
    fun aliases(current:MemoryEvidence,history:List<MemoryEvidence>,messages:List<WireMessage>):Map<String,MemoryEvidence> = buildMap{
        if(current.snapshot.isNotBlank()&&visible(current,messages,true))put("S1",current)
        history.filter{it.side=="user"&&it.snapshot.isNotBlank()&&it.source.characterId==current.source.characterId&&it.source.turnId!=current.source.turnId&&visible(it,messages)}
            .distinctBy{it.source}.forEachIndexed{index,proof->put("S${index+2}",proof)}
    }
    fun matchByQuote(quote:String,available:Map<String,MemoryEvidence>):MemoryEvidence? {
        if(quote.isBlank())return null
        usable(available["S1"])?.takeIf{quote in it.snapshot}?.let{return it}
        return available.asSequence().filter{(alias,proof)->alias!="S1" && usable(proof)!=null && quote in proof.snapshot}
            .map{it.value}.maxByOrNull{it.source.turnId}
    }
    fun batchSources(available:Map<String,MemoryEvidence>,batchRange:LongRange?):List<MemoryEvidence> {
        if(batchRange==null)return emptyList()
        return available.values.asSequence()
            .filter{it.side=="user"&&it.snapshot.isNotBlank()&&it.source.turnId in batchRange}
            .distinctBy{it.source}
            .sortedBy{it.source.turnId}
            .toList()
    }
    private const val MAX_MATCH_STEPS = 4096
    private fun matchAdjacentLines(
        lines:List<String>,
        batch:List<MemoryEvidence>,
        msgIdx:Int,
        lineIdx:Int,
        acc:MutableList<MemoryEvidence>,
        failed:BooleanArray,
        steps:IntArray,
    ):Boolean {
        if(lineIdx==lines.size)return acc.size>=2
        if(msgIdx>=batch.size)return false
        val stateIdx=msgIdx*(lines.size+1)+lineIdx
        if(failed[stateIdx])return false
        if(++steps[0]>MAX_MATCH_STEPS){failed[stateIdx]=true;return false}
        val msg=batch[msgIdx]
        for(end in lines.size downTo lineIdx+1){
            val segment=lines.subList(lineIdx,end).joinToString("\n")
            if(segment in msg.snapshot){
                acc.add(msg.copy(quote=segment))
                if(matchAdjacentLines(lines,batch,msgIdx+1,end,acc,failed,steps))return true
                acc.removeAt(acc.lastIndex)
            }
        }
        failed[stateIdx]=true
        return false
    }
    private fun matchBatchLines(quote:String,args:JSONObject,batch:List<MemoryEvidence>):SelectedEvidence? {
        if('\n' !in quote || batch.size<2)return null
        val lines=quote.split('\n').map{it.removeSuffix("\r")}.filter{it.isNotBlank()}
        if(lines.size<2)return null
        val failed=BooleanArray(batch.size*(lines.size+1))
        val steps=IntArray(1)
        var matched:List<MemoryEvidence>?=null
        for(startIdx in batch.lastIndex downTo 0){
            if(steps[0]>=MAX_MATCH_STEPS)break
            val acc=mutableListOf<MemoryEvidence>()
            if(matchAdjacentLines(lines,batch,startIdx,0,acc,failed,steps)){matched=acc;break}
        }
        val hits=matched?:return null
        val expression=optionalText(args,"time_text")
        val primary=if(expression.isNotBlank()){
            val timeHits=hits.filter{expression in it.quote && app.lianxu.independent.time.TimeWordEngine.isValidInSource(expression,it.snapshot,it.quote)}
            if(timeHits.size!=1)throw ProcessingRejected("DATE_EVIDENCE","time_text：应逐字引用所选用户原话中的完整时间词，且在本次跨行引用中只落在唯一一条消息里")
            timeHits.single()
        }else hits.maxBy{it.source.turnId}
        return SelectedEvidence(primary,hits.filterNot{it.source==primary.source})
    }
    fun select(args:JSONObject,available:Map<String,MemoryEvidence>):MemoryEvidence {
        val e=args.optJSONArray("evidence")
        val quote=args.opt("quote") as? String
        if(!args.has("evidence") || e?.length()==0)
            return quote?.let{matchByQuote(it,available)} ?: usable(available["S1"]) ?: throw ProcessingRejected("EVIDENCE")
        rejectUnless(e?.length()==1,"EVIDENCE")
        val alias=e!!.opt(0) as? String?:throw ProcessingRejected("EVIDENCE")
        val selected=usable(available[alias])?:throw ProcessingRejected("EVIDENCE")
        if(alias=="S1" && !quote.isNullOrBlank() && quote !in selected.snapshot)
            return matchByQuote(quote,available) ?: selected
        return selected
    }
    fun selectWithBatch(args:JSONObject,available:Map<String,MemoryEvidence>,batchRange:LongRange?=null):SelectedEvidence {
        val e=args.optJSONArray("evidence")
        val quote=args.opt("quote") as? String
        val omitted=!args.has("evidence") || e?.length()==0
        if(omitted){
            quote?.let{matchByQuote(it,available)?.let{hit->return SelectedEvidence(hit)}}
            if(quote!=null && '\n' in quote){
                matchBatchLines(quote,args,batchSources(available,batchRange))?.let{return it}
            }
            return SelectedEvidence(usable(available["S1"])?:throw ProcessingRejected("EVIDENCE"))
        }
        rejectUnless(e?.length()==1,"EVIDENCE")
        val alias=e!!.opt(0) as? String?:throw ProcessingRejected("EVIDENCE")
        val selected=usable(available[alias])
        if(selected==null){
            if(alias=="S1" && quote!=null && '\n' in quote){
                matchBatchLines(quote,args,batchSources(available,batchRange))?.let{return it}
            }
            throw ProcessingRejected("EVIDENCE")
        }
        if(alias=="S1" && !quote.isNullOrBlank() && quote !in selected.snapshot){
            matchByQuote(quote,available)?.let{return SelectedEvidence(it)}
            if('\n' in quote){
                matchBatchLines(quote,args,batchSources(available,batchRange))?.let{return it}
            }
        }
        return SelectedEvidence(selected)
    }
    fun quoteSelected(selected:SelectedEvidence,args:JSONObject):SelectedEvidence =
        if(selected.extras.isNotEmpty())selected else SelectedEvidence(quote(selected.primary,args))
    fun quote(proof:MemoryEvidence,args:JSONObject):MemoryEvidence {
        if(!args.has("quote"))return proof
        val op=args.optString("op")
        val raw=if(args.isNull("quote")) null else args.opt("quote")
        if(raw==null || (raw is String && raw.isBlank())){
            if(op in setOf("retract","cancel","complete"))return proof
            throw ProcessingRejected("USER_EVIDENCE")
        }
        val quote=raw as? String?:throw ProcessingRejected("USER_EVIDENCE")
        rejectUnless(quote.isNotBlank()&&quote in proof.snapshot,"USER_EVIDENCE")
        return proof.copy(quote=quote)
    }
    fun withDateType(args:JSONObject,inherited:String?):JSONObject=JSONObject(args.toString()).apply{
        if(isNull("time_text"))remove("time_text")
        if(isNull("date_type"))remove("date_type")
        if(!has("date_type")&&has("time_text"))put("date_type",inherited?:"day")
    }
    private fun optionalText(args:JSONObject,key:String)=if(args.isNull(key))"" else args.optString(key)
    private fun dateType(args:JSONObject)=if(args.isNull("date_type"))"day" else args.optString("date_type","day")
    fun dateProblem(args:JSONObject,proof:MemoryEvidence):Pair<String,String>? {
        val expression=optionalText(args,"time_text");val type=dateType(args)
        if(expression.isNotEmpty()&&expression !in proof.quote)return "time_text" to "逐字引用所选用户原话中的时间词，不能改引当前确认句或编造日期"
        if(expression.isBlank())return null
        if(!app.lianxu.independent.time.TimeWordEngine.isValidInSource(expression,proof.snapshot,proof.quote))
            return "time_text" to "引用完整时间词，不能从11月等词中截取1月或删去已知年份"
        val resolves=MemoryDates.resolve(expression,proof.sourceAt,proof.zone)!=null || MemoryDates.birthday(expression).second!=null
        if(resolves && type=="habit")return "date_type" to "具体日期不能标成habit，使用day或birthday"
        return null
    }
    fun dates(args:JSONObject,proof:MemoryEvidence):Pair<String?,String?> {
        dateProblem(args,proof)?.let{(field,expected)->throw ProcessingRejected("DATE_EVIDENCE","$field：应$expected")}
        val expression=optionalText(args,"time_text").takeIf{it.isNotBlank()}
        val type=dateType(args)
        if(type=="habit")return null to null
        if(type=="birthday"){
            val birthday=MemoryDates.birthday(expression)
            // Relative birthdays identify the annual day, never an invented birth year.
            return if(birthday.second!=null)birthday else null to MemoryDates.resolve(expression,proof.sourceAt,proof.zone)?.takeLast(5)
        }
        return MemoryDates.resolve(expression,proof.sourceAt,proof.zone) to null
    }
    fun stamp(proof:MemoryEvidence,op:JSONObject):JSONObject=op.put("source_role",proof.source.characterId).put("source_turn",proof.source.turnId).put("source_version",proof.source.version)
        .put("source_digest",stableDigest(proof.snapshot)).put("source_at",proof.sourceAt).put("source_zone",proof.zone).put("source_quote",proof.quote)
    fun stampAll(selected:SelectedEvidence,op:JSONObject):JSONObject {
        stamp(selected.primary,op)
        if(selected.extras.isNotEmpty()){
            val arr=org.json.JSONArray()
            selected.extras.forEach{arr.put(stamp(it,JSONObject()))}
            op.put("extra_sources",arr)
        }else op.remove("extra_sources")
        return op
    }
    fun revalidate(op:JSONObject,valid:List<MemoryEvidence>):MemoryEvidence = valid.singleOrNull{
        it.side=="user"&&it.source.characterId==op.optString("source_role")&&it.source.turnId==op.optLong("source_turn",-1)&&it.source.version==op.optLong("source_version",-1)&&
            stableDigest(it.snapshot)==op.optString("source_digest")&&it.sourceAt==op.optLong("source_at",-1)&&it.zone==op.optString("source_zone")
    }?.let{source->val quote=op.optString("source_quote");rejectUnless(quote.isNotBlank()&&quote in source.snapshot,"SOURCE_CHANGED");source.copy(quote=quote)}?:throw ProcessingRejected("SOURCE_CHANGED")
    fun revalidateAll(op:JSONObject,valid:List<MemoryEvidence>):SelectedEvidence {
        val primary=revalidate(op,valid)
        val arr=op.optJSONArray("extra_sources")?:return SelectedEvidence(primary)
        val extras=(0 until arr.length()).map{i->
            val entry=arr.optJSONObject(i)?:throw ProcessingRejected("SOURCE_CHANGED")
            revalidate(entry,valid)
        }
        return SelectedEvidence(primary,extras)
    }
}
