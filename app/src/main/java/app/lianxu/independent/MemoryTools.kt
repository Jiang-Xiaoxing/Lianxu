package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Gson
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

private fun guardedGuide(text:String,tools:Set<String>)=
    WireMessage("system",text,toolInstructions=listOf(ToolInstruction(0,text,tools)))

internal fun initialToolMessages(request:TextChatRequest,userMessageId:Long,stickerGuide:String?,writeGuide:WireMessage?):List<WireMessage> {
    if(stickerGuide==null && writeGuide==null)return request.messages
    return request.messages.toMutableList().apply{
        if(stickerGuide!=null){
            val head=first()
            check(head.role=="system")
            this[0]=head.copy(content=head.content+stickerGuide,toolInstructions=head.toolInstructions+
                ToolInstruction(head.content.length,stickerGuide,setOf(SendSticker.NAME)))
        }
        if(writeGuide!=null){
            // 编号说明进入顶部动态区，贴着其他参考资料，绝不挤进历史/连发与当前用户之间。
            add(CompanionPrompt.dynamicInsertIndex(this),writeGuide)
        }
    }
}

internal fun estimatedToolReserve(schema:String,recall:Boolean,stickerGuide:String?):Int =
    ConservativeTokens.tokens(schema) +
        (stickerGuide?.let{ConservativeTokens.tokens(it)-ConservativeTokens.tokens("")} ?: 0) + 768

private const val PARALLEL_STICKER_RETRY_LIMIT=3
/** 一轮聊天里角色最多能自己发几次查资料：够补查和读原文，也不会把这一轮拖成死循环。 */
internal const val RESEARCH_CALL_LIMIT=3
/** The decoded prose written immediately before the last valid memory-write tool hop. */
internal data class MemoryWriteLead(val text:String,val activityId:String)
internal enum class SilentWriteOutcome { SUCCESS, PENDING, FAILED }

private val MEMORY_PARAM_ERROR_CODES = setOf("invalid_arguments","FORMAT","EVIDENCE","USER_EVIDENCE","DATE_EVIDENCE","UNKNOWN_TARGET")
/**
 * A failed add/update whose own arguments failed field validation is an internal retry, never the final receipt.
 * DATE_EVIDENCE can early-return with only [detail], while the other validation codes carry explicit [problems].
 */
internal fun isMemoryParameterErrorWrite(callName:String,arguments:String,retracts:Boolean,output:Map<String,Any>):Boolean {
    if(callName!="agent_memory_update"||retracts||output["success"]!=false)return false
    val errorCode=output["error"] as? String ?: return false
    if(errorCode !in MEMORY_PARAM_ERROR_CODES)return false
    val hasProblems=(output["problems"] as? List<*>)?.isNotEmpty()==true
    val dateDetail=errorCode=="DATE_EVIDENCE"&&(output["detail"] as? String)?.isNotBlank()==true
    if(!hasProblems&&!dateDetail)return false
    return runCatching{JSONObject(arguments).optString("op")}.getOrNull() in setOf("add","update")
}

/** 暂存时就把这次操作真正的归宿告诉模型，免得“待确认”被当成“已经记住”。 */
internal enum class MemoryStagePlan(val note:String){
    WRITE("最终回复保存时写入；失败或取消不会改动原记忆"),
    PENDING("这条先记为待确认，回复保存后等你确认；确认之前不算已经记住"),
    RETRACT("最终回复保存时从记忆里撤掉这条，原聊天保留；失败或取消不会改动原记忆"),
    UPDATE("最终回复保存时更新这条状态；失败或取消不会改动原记忆")
}
/** 回复事务会不会把这条暂存直接写成记忆：锁定、核心、带疑点和已失效的旧记忆都先交给人确认。 */
internal fun memoryStageWritesDirectly(op:String,locked:Boolean,core:Boolean,doubt:String,life:MemoryLife?)=
    op in setOf("add","update")&&!locked&&!core&&doubt.isBlank()&&(life==null||life==MemoryLife.ACTIVE)
internal fun memoryStagePlan(op:String,locked:Boolean,core:Boolean,doubt:String,life:MemoryLife?):MemoryStagePlan=when{
    memoryStageWritesDirectly(op,locked,core,doubt,life)->MemoryStagePlan.WRITE
    op in setOf("add","update")||locked||core||doubt.isNotBlank()->MemoryStagePlan.PENDING
    op=="retract"->MemoryStagePlan.RETRACT
    else->MemoryStagePlan.UPDATE
}

/** 回复事务真的把这批写入写下去，才算表情、语音这些动作可以接着发；交给人确认的写入不算。 */
internal fun successfulStickerSideEffect(name:String,output:Map<String,Any>):Boolean =
    output["success"]==true && (name=="agent_memory_update" && output["pending_confirmation"]!=true ||
        name==AppointmentTool.NAME && "appointments" !in output)

/** The memory-write tool schema; the recall hint is only useful when a recall tool is actually offered. */
internal fun memoryWriteToolDefinition(includeRecallHint:Boolean=true):Map<String,Any> {
    fun field(type:String,description:String)=mapOf("type" to type,"description" to description)
    val base="依据可见的用户原话写记忆，随回复提交，保留锁定或核心记忆保护。先对照已有记忆，相同就跳过，新增事实用 add；修改、删除或改状态时，在 target_text 里填写本轮能看到的那条记忆正文或大意；仅当返回多条重名候选时，按候选提供的临时 target 重试。发现旧记忆明确错误、过期作废，或两条记忆冲突重复需删掉多余旧条时，用 retract 删除（可与 update 同轮配合解决两条冲突记忆；锁定或核心记忆会转为待确认，不直接改删）。"
    val hint=if(includeRecallHint)"拿不准是否记过，先查记忆。" else ""
    val tail="把要记住的用户原话逐字填进 quote（当前句或前面可见的用户原话均可），系统会自动匹配来源并按该句发送时间与时区计算相对日期。"
    return mapOf("type" to "function","function" to mapOf("name" to "agent_memory_update","description" to base+hint+tail,
        "parameters" to mapOf("type" to "object","properties" to mapOf(
            "op" to mapOf("type" to "string","enum" to listOf("add","update","cancel","complete","retract"),"description" to "add新增；update修改已有记忆；retract删除明确错误、过期作废或冲突重复的旧记忆（可与update同轮使用）；cancel/complete更新约定状态"),
            "target_text" to field("string","修改、删除或改状态时，填写本轮上下文中能看到的那条旧记忆正文或大意片段；add 不填"),
            "target" to field("string","仅在返回多条重名候选时，填写候选里的临时定位键；平时用 target_text，add 不填"),
            "content" to field("string","仅概括所引用户事实"),
            "quote" to field("string","逐字引用要记住的用户原话（当前句或前面可见的用户原话），默认当前整句；日期事实须含完整时间词，不绑定无关日期"),
            "category" to mapOf("type" to "string","enum" to MemoryCategory.entries.filter{it.modern}.map{it.name},
                "description" to "STATE_FACT：现状事实与日常习惯；PREFERENCE_BOUNDARY：偏好与边界；EXPERIENCE_MEMORY：经历与回忆；COMMITMENT_OPEN：约定与未竟事项"),
            "about" to mapOf("type" to "string","enum" to MemoryAbout.entries.map{it.name}),
            "importance" to mapOf("type" to "string","enum" to MemoryImportance.entries.map{it.name}),"gist" to field("string","40字内的大意，不带数字、地名和原句细节"),"trace" to field("string","8字内印象"),
            "evidence" to mapOf("type" to "array","items" to mapOf("type" to "string","description" to "通常不填，系统按 quote 自动定位可见用户原话；仅兼容显式 S 编号"),"maxItems" to 1),
            "time_text" to field("string","有时间词时逐字引用所选用户原话；不确定可留空，不猜日期"),"date_type" to mapOf("type" to "string","enum" to listOf("day","habit","birthday"),"description" to "生日不猜年份；habit仅用于无具体日期的习惯"),
            "tags" to mapOf("type" to "array","items" to mapOf("type" to "string")),"doubt" to field("string","仍拿不准时填写理由，不能伪装成已确定事实")),"required" to listOf("op"))))
}

/** Only memory writes and appointment set/update/cancel are silent side effects; list and all reads keep their own prose. */
internal fun isPureSilentWriteCall(call:ChatToolCall):Boolean=when(call.name){
    "agent_memory_update"->true
    AppointmentTool.NAME->runCatching{JSONObject(call.arguments).optString("action") in setOf("set","update","cancel")}.getOrDefault(false)
    else->false
}
internal fun isSilentWithPendingPresentationHop(calls:List<ChatToolCall>,hasResearch:Boolean):Boolean {
    if(hasResearch||calls.isEmpty())return false
    return calls.any(::isPureSilentWriteCall) &&
        calls.any{it.name==SendSticker.NAME||it.name==OrderedChatReply.TOOL_NAME||it.name==AssistantReplyQuotes.TOOL_NAME} &&
        calls.all{isPureSilentWriteCall(it)||it.name==SendSticker.NAME||it.name==OrderedChatReply.TOOL_NAME||it.name==AssistantReplyQuotes.TOOL_NAME}
}
private fun computeSilentOutcome(quietWriteHop:Boolean,pendingConfirmation:Boolean,writesOk:Boolean):SilentWriteOutcome? =
    if(!quietWriteHop)null else when{
        pendingConfirmation->SilentWriteOutcome.PENDING
        writesOk->SilentWriteOutcome.SUCCESS
        else->SilentWriteOutcome.FAILED
    }
private fun isValidWriteSource(proof:MemoryEvidence,valid:List<MemoryEvidence>):Boolean = valid.any{
    it.side=="user"&&it.source==proof.source&&it.snapshot==proof.snapshot&&it.sourceAt==proof.sourceAt&&it.zone==proof.zone
}

/** Adapts our optional recall tools and FusedMemoryWriter to Lianxu's source/version transactions. */
internal class MemoryTools(private val repo:ProcessingRepository,private val turn:ChatTurn,private val input:String,
    private val initial:ProcessingRepository.References,private val allowWrite:Boolean=true,private val memoryVectors:MemoryVectorIndex?=null,private val queryCache:QueryEmbeddingCache?=null,private val relationEnabled:Boolean=false,private val recordTool:(suspend(String)->Map<String,Any>)?=null,private val recordNeedsExperience:Boolean=false,private val contactChanged:(suspend()->Unit)?=null,private val contactTime:Long=0,private val contactZone:java.time.ZoneId=java.time.ZoneId.systemDefault(),private val contactScheduling:Boolean=true,private val contactPolicyVersion:Long?=null,private val voiceEligibility:()->VoiceEligibility={VoiceEligibility(reason=VoiceReason.SERVICE_NOT_READY)},private val stickerOffer:StickerCandidates?=null,private val researchTargets:()->List<ResearchTarget> = { emptyList() },private val research:(suspend (String,ResearchTarget,ResearchReadPlan?)->ResearchInlineResult)?=null,
    private val startRecallRevokeEpoch:Long=repo.recallRevokeEpoch(),private val startWriteRevokeEpoch:Long=repo.writeRevokeEpoch(),private val voiceDirector:()->VoiceDirectorConfig={VoiceDirectorConfig()},private val allowQuotes:Boolean=true,private val hopShown:suspend()->Boolean={false},
    private val onSilentWriteLocked:suspend (cleanedText:String,rawText:String)->Unit={_,_->},
    private val onSilentWriteFinal:suspend ()->Unit={},
    private val onSilentWriteReleased:suspend (flushBuffered:Boolean,plainFinal:Boolean)->Unit={_,_->},
    private val imageGenOffered:Boolean=false,
    private val pluginDispatcher:PluginHopDispatcher?=null,
    private val liveStickerOffer:(()->StickerCandidates?)?=null,
    private val active:()->Boolean) {
    private var contactAttempts=0
    private var recordAttempts=0
    /** Staged memory capsules whose candidates a later control in the same turn discards. */
    val relationSeen=mutableSetOf<Long>()
    private val relationQueries=mutableSetOf<String>()
    private var relationCalls=0
    private val recallAt=initial.at
    private val recalled=linkedMapOf<String,RecallSource>()
    private val deliveredMemories=mutableSetOf<String>()
    private val clarities=mutableMapOf<String,Double>()
    private val recallContent=RecallContentCapture(repo,turn.friendId)
    private val speakerName:String by lazy {
        repo.store.readableDatabase.rawQuery("SELECT name FROM friends WHERE id=?",arrayOf(turn.friendId))
            .use { if(it.moveToFirst()) it.getString(0).orEmpty() else "" }.trim()
    }
    private fun stripLegacy(text:String):String =
        if(text.contains("[历史记录]")) StickerBracketFallback.stripLegacyHistoryStickerLines(text,speakerName).first else text
    private class HopText(val prose:String,val cleanRaw:String,val followMinutes:Int?)
    private fun decodeHopText(raw:String):HopText {
        val tail=FollowupTail.read(ChatDisplayDecoder().append(raw))
        return HopText(stripLegacy(tail.first),stripLegacy(raw),tail.second)
    }
    private fun finishEmptyToolHop(result:TextChatResult.Success,offered:List<Map<String,Any>>):TextChatResult {
        stickerFallbackAllowed=deferredSticker==null && offered.any{toolNameOf(it)==SendSticker.NAME} && parallelStickerRetries==0
        val opening=orderedReply
        if(opening==null && deferredSticker==null){
            val decoded=ChatDisplayDecoder().append(result.text)
            val (emptyOrSingleTag,markerMinutes)=FollowupTail.matchEmptyOrSingleValidTag(decoded)
            if(emptyOrSingleTag){
                val lead=validRecoveredWriteLead()
                if(lead!=null){
                    recoveredWriteLead=lead.text to markerMinutes
                    spanResolved=true
                    finalReasoningSpan=null
                    return result.copy(text=lead.text,toolCalls=emptyList(),displayReasoning=displayReasoning)
                }
            }
            return result.copy(displayReasoning=displayReasoning)
        }
        val hop=decodeHopText(result.text)
        val fallbackTagMinutes=if(deferredSticker!=null && opening==null && hop.prose.isBlank())
            FollowupTail.matchEmptyOrSingleValidTag(ChatDisplayDecoder().append(result.text)).second
        else null
        val minutes=hop.followMinutes ?: fallbackTagMinutes ?: deferredFollowMinutes ?: opening?.followMinutes
        val merged=deferredStickerLayout(opening?.parts.orEmpty(),hop.prose,minutes)
            ?: return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
        val mergedBody=OrderedChatReply.body(merged.parts)
        orderedReply=merged
        if(deferredSticker!=null)selectedSticker=deferredSticker
        spokenReply=spokenReply?.let{RequestedVoiceReply(mergedBody,it.target)}
        return result.copy(text=mergedBody,toolCalls=emptyList(),displayReasoning=displayReasoning)
    }
    private fun remembered(db:SQLiteDatabase,m:StoredMemory):String {
        val clarity=clarities.getOrPut(m.id){MemoryForgetting.state(db,m,recallAt).clarity(recallAt)}
        return MemoryForgetting.text(m,clarity){repo.describeNatural(m)}
    }
    private suspend fun searchRelation(args:JSONObject):Map<String,Any> {
        if(!relationQueries.add(canonicalJson(args)))return mapOf("success" to true,"status" to "duplicate_query","query_duplicate" to true,
            "note" to "这条查询本轮已经查过，没有重复查；可以换个说法或时间范围再看看。")
        if(relationCalls>=RelationshipRecall.LIMIT){Diagnostics.event("relation.recall.quota",mapOf("count" to relationCalls));return mapOf("status" to "quota_exhausted")}
        relationCalls++
        return try{repo.read{db->
            val repository=CompanionRepository(repo.store);val view=repository.relationship(db,turn.friendId)
            val now=AppServices.companionClock();val terms=recallSearchTerms(args.optString("query"));val kind=args.optString("kind","全部")
            val min=args.optLong("days_ago_min",0).coerceAtLeast(0);val max=args.optLong("days_ago_max",RelationshipRecall.SEARCH_DAYS).coerceAtLeast(min)

            val content=RelationshipRecall.resolver(repo,db,turn.friendId,now)
            val events=mutableListOf<Map<String,Any>>()
            for(row in view.inputs.sortedByDescending{it.at}){

                if(!RelationshipRecall.matches(row,view.state,kind))continue
                if((now-row.at)/RelationshipProjector.DAY !in min..max||!repository.refCurrent(db,row.source)||!CompanionRepository.aiAllowed(db,turn.friendId,row.source.turnId))continue
                val text=db.rawQuery("SELECT body FROM messages WHERE friend_id=? AND id=?",arrayOf(turn.friendId,row.source.turnId.toString())).use{if(it.moveToFirst())it.getString(0)else ""}
                if(terms.isNotEmpty()&&terms.none{it in text.lowercase()})continue
                val rememberedContent=content(row.source);if(rememberedContent.isBlank())continue
                val event=RelationshipRecall.event(row,view.state,rememberedContent)
                if(gson.toJson(events+listOf(event)).length>RelationshipRecall.SEARCH_CHARS)break
                events.add(event)
                if(events.size>=args.optInt("limit",RelationshipRecall.SEARCH_LIMIT).coerceIn(1,RelationshipRecall.SEARCH_LIMIT))break
            }
            mapOf("status" to "ok","events" to events,"note" to "只列仍记着的事；没列出的不要假装记得")
        }}catch(e:kotlinx.coroutines.CancellationException){throw e}catch(e:Exception){Diagnostics.event("relation.recall.failed",mapOf("code" to e.javaClass.simpleName));mapOf("status" to "error")}
    }
    internal var completedReads:Int=0;private set
    private data class Target(val id:String,val version:Int,val candidate:String?=null)
    private val stagedMemories=mutableMapOf<String,String>()
    private val stagedMemoryTexts=mutableMapOf<String,String>()
    private val visibleTargets=mutableListOf<VisibleMemoryTarget>()
    private var nextAlias=1
    private val targets=linkedMapOf<String,Target>()
    private val gson=Gson()
    private var writeEvidence=emptyMap<String,MemoryEvidence>()
    private var writeSourceAllowed=true
    private var writeRevoked=false
    private fun validWriteEvidence(db:SQLiteDatabase):List<MemoryEvidence> {
        rejectUnless(CompanionRepository.aiAllowed(db,turn.friendId,turn.userMessageId),"SOURCE_CHANGED")
        val current=db.rawQuery("SELECT t.source_revision,t.source_zone,m.created,m.body FROM chat_turns t JOIN messages m ON m.id=t.user_message_id LEFT JOIN message_state s ON s.message_id=m.id WHERE t.id=? AND t.friend_id=? AND t.user_message_id=? AND m.mine=1 AND COALESCE(s.deleted,0)=0",arrayOf(turn.id,turn.friendId,turn.userMessageId.toString())).use{c->
            rejectUnless(c.moveToFirst()&&c.getString(3)==input,"SOURCE_CHANGED")
            MemoryEvidence(SourceRef(turn.friendId,turn.userMessageId,c.getLong(0)),"user",input,input,c.getLong(2),c.getString(1))
        }
        return (listOf(current)+repo.recentSources(db,turn.friendId).map{s->MemoryEvidence(s.source,"user",s.user.text,s.user.text,s.user.created,s.zone)}).distinctBy{it.source}
    }
    private val stageKey="memory-tools:${turn.id}:${turn.attempt}"
    private val usageKey="memory-recall-usage:${turn.id}"
    private fun pref(key:String)=repo.store.readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf(key)).use{if(it.moveToFirst())it.getString(0) else null}
    private fun savePref(key:String,value:String){repo.store.writableDatabase.insertWithOnConflict("preferences",null,ContentValues().apply{put("key",key);put("value",value)},SQLiteDatabase.CONFLICT_REPLACE)}
    private val rulesState=repo.memoryRules(repo.store.readableDatabase)
    private val rules=rulesState.first
    private fun liveRules()=repo.memoryRules(repo.store.readableDatabase).first
    // Tool switches are checked live (off is immediate, on never expands an already-started turn).
    // The revoke epoch survives off→on so work begun before the close cannot be revived.
    private fun recallCurrent()=active()&&rules.proactiveRecall&&liveRules().proactiveRecall&&repo.recallRevokeEpoch()==startRecallRevokeEpoch
    private fun writeCurrent()=active()&&rules.immediateWrite&&liveRules().immediateWrite&&allowWrite&&repo.writeRevokeEpoch()==startWriteRevokeEpoch
    private fun authorized(write:Boolean=false):Boolean = if(write) writeCurrent() else recallCurrent()
    private fun rulesCoreDigest(value:MemoryRules)=stableDigest(gson.toJson(value.copy(proactiveRecall=false,immediateWrite=false)))
    private val budget=CompanionRecallBudget({CompanionRecallSettings(rules.recallRounds,rules.recallTokens,rules.recallPerCall)}, {pref(usageKey)}, {savePref(usageKey,it)},adaptive=true)
    private val reader=object:AgentRecallReader {
        override suspend fun isAvailable(sessionId:String)=sessionId==turn.friendId&&authorized()
        override suspend fun searchRecall(sessionId:String,terms:List<String>,limit:Int):List<AgentRecallCandidate>{
            val scores=memoryVectors?.scores(sessionId,terms.firstOrNull().orEmpty(),queryCache).orEmpty()
            return (repo.read{db->
            repo.usableMemories(db,sessionId).filter{m->terms.any{it in (m.text+" "+m.tags.joinToString(" ")+" "+m.eventDate.orEmpty()).lowercase()}||(scores["${m.id}@${m.version}"]?:0.0)>=AdaptiveContext.MIN_RELEVANCE}
                .map{m->val body=remembered(db,m);AgentRecallCandidate(m.id,"companion_memory",if(clarities.getValue(m.id)>60)m.category.label else "",body,if(clarities.getValue(m.id)>60)m.tags else emptyList(),sessionId,startMessageId=if(clarities.getValue(m.id)>60)m.evidence.firstOrNull()?.source?.turnId?.toString()else null,startedAt=if(clarities.getValue(m.id)>60)m.eventDate else null,current=true,vectorScore=(scores["${m.id}@${m.version}"]?:0.0).toFloat(),displayVersion=m.version,displayMode=if(clarities.getValue(m.id)>60)"full"else if(clarities.getValue(m.id)>=20)"gist"else"trace")}
                .filter{it.content.isNotBlank()}
                .sortedWith(compareByDescending<AgentRecallCandidate>{recallScore(it,terms)}.thenBy{it.id}).take(limit)
        }+CompanionRepository(repo.store).recall(sessionId,terms,limit)).sortedWith(compareByDescending<AgentRecallCandidate>{recallScore(it,terms)}.thenBy{it.id}).take(limit)
        }
        override suspend fun searchHistory(sessionId:String,terms:List<String>,limit:Int)=repo.read{db->recallReadSnapshot(db){
            val versions=db.rawQuery("SELECT m.id,COALESCE(s.revision,1) FROM messages m LEFT JOIN message_state s ON s.message_id=m.id WHERE m.friend_id=?",arrayOf(sessionId)).use{c->buildMap{while(c.moveToNext())put(c.getLong(0),c.getInt(1))}}
            repo.sources(db,sessionId).flatMap{it.messages}
                .filter{m->terms.any{it in m.searchText.lowercase()}}.sortedWith(compareByDescending<Message>{m->terms.sumOf{if(it in m.searchText.lowercase())it.length.coerceAtMost(8) else 0}}.thenByDescending{it.created})
                .take(limit).map{m->history(m).copy(displayVersion=versions[m.id])}
        }}
        override suspend fun readHistory(sessionId:String,anchorMessageId:String,before:Int,after:Int):List<AgentHistoryMessage> {
            return repo.read{db->recallReadSnapshot(db){
                val rows=repo.sources(db,sessionId).flatMap{it.messages}
                val index=rows.indexOfFirst{it.id.toString()==anchorMessageId}
                if(index<0)return@recallReadSnapshot emptyList()
                val window=rows.subList((index-before).coerceAtLeast(0),(index+after+1).coerceAtMost(rows.size))
                val marks=window.joinToString(","){"?"}
                val versions=db.rawQuery("SELECT m.id,COALESCE(s.revision,1) FROM messages m LEFT JOIN message_state s ON s.message_id=m.id WHERE m.id IN ($marks)",window.map{it.id.toString()}.toTypedArray()).use{c->buildMap{while(c.moveToNext())put(c.getLong(0),c.getInt(1))}}
                window.map{m->history(m).copy(displayVersion=versions[m.id])}
            }}
        }
    }
    private fun history(m:Message)=AgentHistoryMessage(m.id.toString(),if(m.mine)"user" else "assistant",m.searchText,Instant.ofEpochMilli(m.created).toString())
    private val recall=AgentRecallToolHandler(turn.friendId,reader,true)
    private fun register(id:String,version:Int,candidate:String?=null):String {
        targets.entries.firstOrNull{it.value==Target(id,version,candidate)}?.let{return it.key}
        return "M${nextAlias++}".also{targets[it]=Target(id,version,candidate)}
    }
    /** Legacy receipts may still carry recoveredWrites; new turns rely on the explicit parameter-error marker. */
    internal fun recoveredWrites():Map<String,String> = emptyMap()
    private fun writeDefinition(includeRecallHint:Boolean=true):Map<String,Any> = memoryWriteToolDefinition(includeRecallHint)
    suspend fun run(config:ModelConfig,key:String,request:TextChatRequest,client:TextChatClient,onResponseStart:(suspend()->Unit)?=null,onEvent:(suspend(TextStreamEvent)->Unit)?=null,onToolActivity:(suspend(ChatToolActivity)->Unit)?=null):TextChatResult {
        return try {
            val result=runLoop(config,key,request,client,onResponseStart,onEvent,onToolActivity)
            if(lockedSilentWrite!=null){
                lockedSilentWrite=null
                onSilentWriteReleased(false,false)
            }
            result
        }catch(e:Throwable){
            if(lockedSilentWrite!=null){
                lockedSilentWrite=null
                onSilentWriteReleased(false,false)
            }
            throw e
        }
    }
    /** A rejected structured candidate cannot leave writes for the next candidate to commit. */
    suspend fun discardCandidate()=repo.tx{db->db.delete("preferences","key=?",arrayOf(stageKey));Unit}
    var orderedReply: OrderedChatReply.Parsed? = null
        private set
    var spokenReply: RequestedVoiceReply? = null
        private set

    var selectedSticker:StickerSnapshot?=null
        private set
    internal var pendingImageGen:ImageGenIntent?=null
        private set
    var stickerFallbackAllowed:Boolean=false
        private set
    private var stickerCatalogRevoked:Boolean=false
    internal val isStickerOfferActive:Boolean get()=stickerOffer!=null && !stickerCatalogRevoked
    private val stickerGuide=stickerOffer?.guide

    private fun syncLiveStickerOffer() {
        val activeOffer=stickerOffer ?: return
        val liveFn=liveStickerOffer ?: return
        if(stickerCatalogRevoked)return
        val live=runCatching{liveFn()}.getOrNull()
        val stillValid=live!=null && activeOffer.entries.all{(display,entry)->
            val match=live.byLabel[StickerCandidates.lookupKey(display)]
            match!=null && match.hash==entry.hash &&
                StickerCandidates.normalizeLabel(match.label)==StickerCandidates.normalizeLabel(entry.label)
        }
        if(!stillValid){
            stickerCatalogRevoked=true
            stickerFallbackAllowed=false
            messages.removeAll{it.stickerReminder}
            val guide=stickerGuide
            if(guide!=null && messages.isNotEmpty() && messages[0].role=="system"){
                val head=messages[0]
                val inst=head.toolInstructions.lastOrNull{it.tools==setOf(SendSticker.NAME) && it.text==guide}
                if(inst!=null){
                    val canRemove=inst.shown && inst.start>=0 && inst.start+inst.text.length<=head.content.length &&
                        head.content.substring(inst.start,inst.start+inst.text.length)==inst.text
                    val newContent=if(canRemove)head.content.removeRange(inst.start,inst.start+inst.text.length) else head.content
                    val removedLen=head.content.length-newContent.length
                    val newInstructions=head.toolInstructions.mapNotNull{part->
                        when{
                            part===inst->null
                            part.start>inst.start->part.copy(start=part.start-removedLen)
                            else->part
                        }
                    }
                    messages[0]=head.copy(content=newContent,toolInstructions=newInstructions)
                }
            }
        }
    }

    private fun handleImageGenCall(call:ChatToolCall,offeredNames:Set<String>):Map<String,Any> {
        if(call.name !in offeredNames)return mapOf("ok" to false,"error" to "tool_unavailable")
        if(pendingImageGen!=null)return mapOf("ok" to false,"error" to "already_queued","note" to "本轮已登记一张待确认的画图草稿，直接照常回复文字即可。")
        val intent=ImageGenJobs.parseIntent(call.id,call.arguments)
            ?:return mapOf("ok" to false,"error" to "invalid_arguments","note" to "prompt 须为 1～1500 字，aspect 可选 portrait、square 或 landscape。")
        pendingImageGen=intent
        return mapOf("ok" to true,"status" to "awaiting_confirm","note" to "已生成待对方确认的画图草稿，收到结果后正常回复文字即可。")
    }
    private fun drainPresentationImageGen(calls:List<ChatToolCall>,offeredNames:Set<String>):List<ChatToolCall> {
        for(c in calls)if(c.name==ImageGenJobs.TOOL_NAME&&pendingImageGen==null)handleImageGenCall(c,offeredNames)
        return calls.filterNot{it.name==ImageGenJobs.TOOL_NAME}
    }

    private fun definitions(target:VoiceTarget?=voiceEligibility().target,sources:List<ResearchTarget> = researchTargets()):List<Map<String,Any>> {
        val live=liveRules()
        val director=voiceDirector()
        val offerSticker=isStickerOfferActive && selectedSticker==null
        val offerVoice=target!=null
        val offerQuote=allowQuotes
        return listOfNotNull(
            SendSticker.definition(offerVoice, director, withQuotes = offerQuote).takeIf { offerSticker },
            ResearchRuntime.definition(sources).takeIf { research!=null && researchCalls<RESEARCH_CALL_LIMIT },
            AssistantReplyQuotes.definition(withStickers = offerSticker, withVoice = offerVoice).takeIf { offerQuote },
            ImageGenJobs.definition.takeIf { imageGenOffered && pendingImageGen == null },
        )+(if(offerVoice)listOf(OrderedChatReply.definition(director, withStickers = offerSticker, withQuotes = offerQuote))else emptyList())+(if(contactScheduling&&contactChanged!=null)listOf(AppointmentTool.definition)else emptyList())+(if(recordTool!=null)listOf(CompanionRecord.definition(turn.userMessageId,recordNeedsExperience))else emptyList())+(if(recallCurrent())buildAgentRecallToolDefinitions(true) else emptyList())+(if(writeCurrent()&&writeSourceAllowed)listOf(writeDefinition()) else emptyList())+pluginDispatcher?.definitions().orEmpty()
    }
    internal fun reservedTokens():Int {
        val offered=definitions()+(if(relationEnabled)listOf(RelationshipRecall.definition)else emptyList())
        return if(offered.isEmpty()) 0 else estimatedToolReserve(gson.toJson(offered),rules.proactiveRecall&&liveRules().proactiveRecall,stickerGuide)
    }
    /** Strict full-request capacity check without silently stripping any optional context block. */
    internal suspend fun fitsStrictly(config:ModelConfig,request:TextChatRequest):Boolean {
        val initialMessages=initialMessages(request)
        val noToolsNow=noTools()
        val offered=if(noToolsNow)emptyList() else definitions()+(if(relationEnabled)listOf(RelationshipRecall.definition)else emptyList())
        val outgoing=CompanionPrompt.forSend(request.copy(messages=initialMessages),offered)
        return requestCost(outgoing,offered)<config.contextTokens
    }
    /** Read-only planning, before any model/tool execution. Same messages and cost as the first send. */
    internal suspend fun initialCapacityFailure(config:ModelConfig,request:TextChatRequest):ChatFailure? {
        val initialMessages=initialMessages(request)
        val noToolsNow=noTools()
        val offered=if(noToolsNow)emptyList() else definitions()+(if(relationEnabled)listOf(RelationshipRecall.definition)else emptyList())
        val outgoing=CompanionPrompt.forSend(request.copy(messages=initialMessages),offered)
        if(requestCost(outgoing,offered)<config.contextTokens)return null
        val noReminder=CompanionPrompt.stripStickerReminder(request)
        if(noReminder!==request){
            val noReminderOut=CompanionPrompt.forSend(noReminder.copy(messages=initialMessages(noReminder)),offered)
            if(requestCost(noReminderOut,offered)<config.contextTokens)return null
        }
        val noPlugin=PluginTurnPlan.strip(noReminder)
        if(noPlugin!==noReminder){
            val noPluginOut=CompanionPrompt.forSend(noPlugin.copy(messages=initialMessages(noPlugin)),offered)
            if(requestCost(noPluginOut,offered)<config.contextTokens)return null
        }
        val stripped=WorldBookEngine.strip(noPlugin)
        if(stripped!==noPlugin){
            val strippedOut=CompanionPrompt.forSend(stripped.copy(messages=initialMessages(stripped)),offered)
            if(requestCost(strippedOut,offered)<config.contextTokens)return null
        }
        return ChatFailure.CONTEXT_CAPACITY
    }
    internal var writeLead:MemoryWriteLead?=null
        private set
    internal var recoveredWriteLead:Pair<String,Int?>?=null
        private set
    private var writeLeadNeedsMemoryAuth:Boolean=false
    private fun clearWriteLead(){
        writeLead=null
        writeLeadNeedsMemoryAuth=false
    }
    private fun validRecoveredWriteLead():MemoryWriteLead? =
        writeLead?.takeIf{!writeRevoked && (!writeLeadNeedsMemoryAuth || writeCurrent()) && it.text.isNotBlank() && it.text.length<=16_000}
    private fun updateWriteLeadAfterHop(pureSilentHop:Boolean,expressionOnly:Boolean,silentOutcome:SilentWriteOutcome?,hopProse:String,proseShown:Boolean,hopLeadActivityId:String?,calls:List<ChatToolCall>){
        if(pureSilentHop){
            if(silentOutcome!=SilentWriteOutcome.SUCCESS || writeRevoked || lockedSilentWrite!=null){
                clearWriteLead()
                return
            }
            val touchesMemory=calls.any{it.name=="agent_memory_update"}
            if(hopProse.isNotBlank()){
                if(!proseShown && hopProse.length<=16_000 && hopLeadActivityId!=null){
                    writeLead=MemoryWriteLead(hopProse,hopLeadActivityId)
                    writeLeadNeedsMemoryAuth=touchesMemory
                }else{
                    clearWriteLead()
                }
            }else if(writeLead!=null && touchesMemory){
                writeLeadNeedsMemoryAuth=true
            }
        }else if(!expressionOnly){
            clearWriteLead()
        }
    }
    internal var sameHopLead:MemoryWriteLead?=null
        private set
    /** Every pure silent-write hop activity of this attempt; kept apart from draft prose and never cleared by retries. */
    internal val silentWriteActivityIds=mutableListOf<String>()
    private data class LockedSilentWrite(val cleanedText:String,val rawText:String,val followMinutes:Int?)
    private var lockedSilentWrite:LockedSilentWrite?=null
    // Per-run state pulled out of runLoop so the tool loop stays below the DEX register ceiling.
    private var runConfig:ModelConfig?=null
    private var runKey=""
    private var runRequest:TextChatRequest?=null
    private var runClient:TextChatClient?=null
    private var runOnResponseStart:(suspend()->Unit)?=null
    private var runOnEvent:(suspend(TextStreamEvent)->Unit)?=null
    private var runOnToolActivity:(suspend(ChatToolActivity)->Unit)?=null
    private var requestNumber=0L
    private var messages:MutableList<WireMessage> = mutableListOf()
    private var progress:RecallProgress = RecallProgress()
    private val failedRecords=mutableSetOf<Int>()
    private var writeBatches=0
    private var step=0L
    private var displayReasoning=""
    private var parallelStickerRetries=0
    private var deferredSticker:StickerSnapshot?=null
    private var deferredQuoteText:String?=null
    private var deferredFollowMinutes:Int?=null
    private var lastOutgoingMessages:List<WireMessage> = emptyList()
    internal var finalReasoningSpan:HistoryReasoningSpan?=null
        private set
    private var currentHopReasoningSpan:HistoryReasoningSpan?=null
    private var spanResolved=false
    private fun captureNativeSpan(start:Int,result:TextChatResult.Success):HistoryReasoningSpan? {
        val raw=result.nativeReasoning?.wireValue().orEmpty()
        if(raw.isEmpty()||raw!=result.displayReasoning)return null
        return HistoryReasoningSpan(start,start+raw.length,stableDigest(raw))
    }
    private val seenResearch=mutableSetOf<String>()
    private var voiceWasOffered=false
    var researchUsed=false
        private set
    /** 这一轮已经真的查过几次；查满上限就不再提供这个工具。 */
    private var researchCalls=0
    /** 这一轮真实查到的结果：回复提交时挂到那条回话上，没有回话就随收尾一并收掉。 */
    internal val researchJournal=ResearchInlineJournal()
    /** 同轮联网结果只走工具消息,不再保留系统背景便签。 */
    private fun noTools(eligibility:VoiceEligibility=voiceEligibility()):Boolean {
        val live=liveRules()
        return (research==null || researchCalls>=RESEARCH_CALL_LIMIT || researchTargets().isEmpty())&&!isStickerOfferActive&&eligibility.target==null&&contactChanged==null&&recordTool==null&&!relationEnabled&&!allowQuotes&&!recallCurrent()&&!(writeCurrent()&&writeSourceAllowed)&&pluginDispatcher?.hasTools()!=true
    }
    private fun messageMaps(messages:List<WireMessage>)=messages.map{m->buildMap<String,Any>{
        put("role",m.role);put("content",m.content)
        if(m.name.isNotEmpty())put("name",m.name)
        if(m.toolCallId.isNotEmpty())put("tool_call_id",m.toolCallId)
        if(m.toolCalls.isNotEmpty())put("tool_calls",m.toolCalls.map{mapOf("id" to it.id,"type" to "function","function" to mapOf("name" to it.name,"arguments" to it.arguments))})
        if(m.sourceMessageId.isNotEmpty())put(CompanionRecallBudget.SOURCE_META,mapOf("id" to m.sourceMessageId,"revision" to stableDigest(m.content.substring(m.sourcePrefix.coerceIn(0,m.content.length))),"prefix" to m.sourcePrefix))
        if(m.memoryIds.isNotEmpty())put("_companion_memory_ids",m.memoryIds)
    }}
    private fun requestCost(request:TextChatRequest,offered:List<Map<String,Any>>)=
        estimateLocalMessagesTokens(messageMaps(request.messages).map(::cleanRecallMessage))+request.messages.sumOf{it.continuation?.tokenCost?:0}+ConservativeTokens.tokens(gson.toJson(offered))+request.outputLimit
    private suspend fun initialMessages(request:TextChatRequest,references:ProcessingRepository.References=initial):List<WireMessage> {
        if(writeCurrent()||contactScheduling) prepareVisibleTargets(request)
        val write=if(writeCurrent()) writeGuide(request,references) else null
        return initialToolMessages(request,turn.userMessageId,stickerGuide,write)
    }

    private suspend fun prepareVisibleTargets(request:TextChatRequest) {
        repo.read{db->
            visibleTargets.clear()
            val visibleMemIds=request.messages.flatMap{it.memoryIds}.toSet()
            visibleMemIds.forEach{id->
                val m=repo.memory(db,turn.friendId,id)?:return@forEach
                if(!m.valid)return@forEach
                val clarity=MemoryForgetting.state(db,m,recallAt).clarity(recallAt)
                val shown=MemoryForgetting.text(m,clarity){repo.describeNatural(m)}
                if(shown.isNotBlank())visibleTargets+=VisibleMemoryTarget(m.id,m.version,null,shown,clarity)
            }
            val visibleCandIds=request.messages.flatMap{it.candidateIds}.toSet()
            repo.candidates(db,turn.friendId).filter{it.valid&&it.id in visibleCandIds}.forEach{c->
                val shown=repo.describeNatural(c.proposed)
                if(shown.isNotBlank())visibleTargets+=VisibleMemoryTarget(c.targetId?:c.proposed.id,c.targetVersion?:0,c.id,shown,100.0)
            }
        }
    }

    private suspend fun writeGuide(request:TextChatRequest,references:ProcessingRepository.References):WireMessage? {
        if(!writeCurrent())return null
        repo.read{db->
            writeSourceAllowed=CompanionRepository.aiAllowed(db,turn.friendId,turn.userMessageId)
            if (!writeSourceAllowed) return@read
            val evidence=validWriteEvidence(db)
            writeEvidence=ImmediateMemoryEvidence.aliases(evidence.first(),evidence.drop(1),request.messages)
        }
        return null
    }
    private fun trace(target:VoiceTarget?)=VoiceTrace(turn.id,turn.attempt,target?.provider ?: VoiceVendor.UNKNOWN)
    private suspend fun send(value:TextChatRequest, eligibility: VoiceEligibility, fallback: Boolean = false): TextChatResult =
            withContext(Diagnostics.linkedContext(mapOf("turn" to turn.id, "attempt" to turn.attempt, "request_role" to "ordinary_chat", "request_number" to ++requestNumber))) {
            val target = eligibility.target
            val voice = trace(target)
            val provided = value.tools.any { toolNameOf(it) == OrderedChatReply.TOOL_NAME }
            runOnResponseStart?.invoke()
            voice.offer(provided, eligibility.reason, fallback)
            val wire=value.copy(allowUnknownToolResults=true)
            val result=if(runOnEvent==null)runClient!!.complete(runConfig!!,runKey,wire)else runClient!!.streamEvents(runConfig!!,runKey,wire,runOnEvent!!)
            voiceRejection(result,value)?.let { reason ->
                trace(target).rejected(target,reason)
            }
            voice.response(provided, result)
            result
        }
    private suspend fun withoutTools(eligibility: VoiceEligibility):TextChatResult {
            if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
            val start=displayReasoning.length
            val result=send(CompanionPrompt.forSend(runRequest!!,emptyList()), eligibility)
            if(result is TextChatResult.Success&&result.toolCalls.isNotEmpty())return TextChatResult.Failure(ChatFailure.TOOLS_UNAVAILABLE)
            if(result is TextChatResult.Success){spanResolved=true;finalReasoningSpan=captureNativeSpan(start,result)}
            return result
        }
    private fun visibleProse(text:String)=FollowupTail.parse(ChatDisplayDecoder().append(text)).first.isNotBlank()
    private fun bindQuotes(parts:List<ReplyPart>):List<ReplyPart> {
        if(!allowQuotes || parts.none{it.quoteText!=null})return parts
        val candidates=AssistantReplyQuotes.collectQuotableCandidates(repo,turn.friendId,lastOutgoingMessages)
        return AssistantReplyQuotes.resolveParts(parts,candidates)
    }
    private fun parseSticker(result:TextChatResult.Success,call:ChatToolCall,offeredVoice:VoiceTarget?):SendSticker.Selection? {
            syncLiveStickerOffer()
            val offer=stickerOffer?.takeIf{!stickerCatalogRevoked}?:return null
            return SendSticker.parse(call.arguments,offer,allowVoice=offeredVoice!=null,
                keepContentIfMissing=result.toolCalls.all {
                    it.name==SendSticker.NAME||it.name==OrderedChatReply.TOOL_NAME||it.name==AssistantReplyQuotes.TOOL_NAME||it.name==ResearchRuntime.TOOL
                }
            ){ Stickers.resolve(repo.store,turn,it) }
        }
        /** Validate shape/segments without resolving or pinning anything. */
    private fun peekSticker(result:TextChatResult.Success,call:ChatToolCall,offeredVoice:VoiceTarget?):SendSticker.Selection? {
            syncLiveStickerOffer()
            val offer=stickerOffer?.takeIf{!stickerCatalogRevoked}?:return null
            return SendSticker.parse(call.arguments,offer,allowVoice=offeredVoice!=null,
                keepContentIfMissing=result.toolCalls.all {
                    it.name==SendSticker.NAME||it.name==OrderedChatReply.TOOL_NAME||it.name==AssistantReplyQuotes.TOOL_NAME||it.name==ResearchRuntime.TOOL
                }
            ){ StickerSnapshot(it.hash,it.label,it.origin) }
        }
    private fun finishQuote(result:TextChatResult.Success,call:ChatToolCall,attachDeferredSticker:Boolean=true):TextChatResult? {
            if(!allowQuotes)return null
            val parsed=AssistantReplyQuotes.parse(call.arguments)?:return null
            val opening=orderedReply
            val tailSticker=if(attachDeferredSticker) deferredSticker?.let{listOf(ReplyPart("",false,sticker=true,quoteText=deferredQuoteText))}.orEmpty() else emptyList()
            val combined=bindQuotes(opening?.parts.orEmpty()+parsed.parts+tailSticker)
            val body=OrderedChatReply.body(combined)
            if(body.length>16_000||OrderedChatReply.decode(body,OrderedChatReply.encode(combined))==null)return null
            if(tailSticker.isNotEmpty())selectedSticker=deferredSticker
            orderedReply=OrderedChatReply.Parsed(combined,parsed.followMinutes ?: (if(attachDeferredSticker) deferredFollowMinutes else null) ?: opening?.followMinutes)
            spokenReply=spokenReply?.let{RequestedVoiceReply(body,it.target)}
            return result.copy(text=body,toolCalls=emptyList(),continuation=null,displayReasoning=displayReasoning)
        }
    private fun finishSticker(result:TextChatResult.Success,call:ChatToolCall,offeredVoice:VoiceTarget?,preparsed:SendSticker.Selection?=null):TextChatResult.Success? {
            val selection = preparsed ?: parseSticker(result,call,offeredVoice) ?: return null
            val opening=orderedReply
            val rawCombined=if(opening!=null) opening.parts+selection.parts else selection.parts
            val currentVoice=voiceEligibility().target
            val voiceTarget=spokenReply?.target?.takeIf{it==currentVoice} ?: offeredVoice?.takeIf { it==currentVoice }
            val keepVoice=rawCombined.any{it.voice}&&voiceTarget!=null
            val combined=bindQuotes(if(rawCombined.any{it.voice}&&!keepVoice)rawCombined.map{ if(it.voice)it.copy(voice=false,audioOrigin=null) else it } else rawCombined)
            val body=OrderedChatReply.body(combined)
            if(body.length>16_000)return null
            if (keepVoice && voiceTarget != null) {
                spokenReply = RequestedVoiceReply(body, voiceTarget)
            } else if(rawCombined.any{it.voice}) spokenReply=null
            selectedSticker=selection.snapshot
            orderedReply=OrderedChatReply.Parsed(combined,selection.followMinutes ?: opening?.followMinutes)
            return if (selection.snapshot != null) result.copy(toolCalls=emptyList(),displayReasoning=displayReasoning)
            else result.copy(text=body,toolCalls=emptyList(),continuation=null,
                displayReasoning=displayReasoning)
        }
    private fun finishSpeech(result: TextChatResult.Success, call: ChatToolCall, target: VoiceTarget?, attachDeferredSticker:Boolean=true):TextChatResult {
            val opening=orderedReply
            var parsedNext:OrderedChatReply.Parsed?=null
            var voiceNext:RequestedVoiceReply?=null
            val outcome=finishVoiceTool(result.copy(toolCalls = listOf(call)), displayReasoning, target,
                { voiceEligibility().target }, trace(target), onReply={ parsedNext=it }) { voiceNext=it }
            if(outcome !is TextChatResult.Success)return outcome
            val nextRaw=parsedNext ?: return outcome
            val voiceActive=voiceNext!=null
            // Withdrawn or changed voice permission falls back to ordinary text bubbles, never an error turn.
            val next=if(voiceActive) nextRaw else nextRaw.copy(parts=nextRaw.parts.map{ if(it.voice)it.copy(voice=false,audioOrigin=null) else it })
            val tailSticker=if(attachDeferredSticker) deferredSticker?.let{listOf(ReplyPart("",false,sticker=true,quoteText=deferredQuoteText))}.orEmpty() else emptyList()
            if(opening!=null || tailSticker.isNotEmpty() || next.parts.any{it.quoteText!=null}){
                val combinedRaw=opening?.parts.orEmpty()+next.parts+tailSticker
                val combined=bindQuotes(if(voiceActive) combinedRaw else combinedRaw.map{ if(it.voice)it.copy(voice=false,audioOrigin=null) else it })
                val body=OrderedChatReply.body(combined)
                if(body.length<=16_000 && OrderedChatReply.decode(body,OrderedChatReply.encode(combined))!=null){
                    val deferredMinutes=if(attachDeferredSticker) deferredFollowMinutes else null
                    orderedReply=OrderedChatReply.Parsed(combined,next.followMinutes ?: deferredMinutes ?: opening?.followMinutes)
                    if(tailSticker.isNotEmpty())selectedSticker=deferredSticker
                    val activeVoice=if(voiceActive) voiceNext?.target ?: spokenReply?.target else null
                    if(activeVoice!=null)spokenReply=RequestedVoiceReply(body,activeVoice) else if(!voiceActive||combinedRaw.any{it.voice})spokenReply=null
                    return outcome.copy(text=body)
                }
                if(attachDeferredSticker && deferredSticker!=null)return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
            }
            orderedReply=next
            if(voiceNext!=null)spokenReply=voiceNext else if(!voiceActive)spokenReply=null
            return outcome
        }
    private suspend fun executeResearch(call:ChatToolCall,sources:List<ResearchTarget>,offeredNames:Set<String>,before:String,consumeBefore:()->Unit):TextChatResult.Failure? {
            currentCoroutineContext().ensureActive()
            if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
            fun appendError(code:String,note:String){
                messages+=WireMessage("tool",gson.toJson(mapOf("success" to false,"error" to code,"note" to note)),toolCallId=call.id,name=call.name)
                Diagnostics.event("tool.result",mapOf("character" to turn.friendId,"turn" to turn.id,"call_id" to call.id,"name" to call.name,"status" to code))
            }
            if(ResearchRuntime.TOOL !in offeredNames){appendError("tool_unavailable","本轮没有提供这个工具，未执行。");return null}
            val lookup=research
            if(lookup==null){appendError("tool_unavailable","本轮没有提供这个工具，未执行。");return null}
            if(researchCalls>=RESEARCH_CALL_LIMIT){appendError("quota_exceeded","本轮查询次数已达上限，未执行这次查询。");return null}
            val currentTargets=researchTargets()
            val invocation=ResearchRuntime.invocation(call.arguments,sources,currentTargets)
            if(invocation==null){
                val declared=runCatching{JSONObject(call.arguments).optString("source")}.getOrNull()
                if(!declared.isNullOrBlank()&&currentTargets.none{it.id==declared})
                    appendError("tool_unavailable","这个资料来源已关闭或已变更，本次未执行。")
                else appendError("invalid_arguments","这次查询的参数无效，未执行。")
                return null
            }
            val activity=ChatToolJournal.start(call,turn.attempt,before)
            consumeBefore()
            runOnToolActivity?.invoke(activity)
            val dedupeKey=invocation.target.id+"|"+invocation.question.trim().lowercase()+"|"+(invocation.plan?.toString().orEmpty())
            if(!seenResearch.add(dedupeKey)) {
                val dupOutput=mapOf("success" to true,"status" to "already_checked","note" to "这一问本轮已经查过，沿用刚才的结果，不再重查。")
                runOnToolActivity?.invoke(ChatToolJournal.result(activity, dupOutput))
                messages += WireMessage("tool", gson.toJson(dupOutput), toolCallId = call.id, name = call.name)
                Diagnostics.event("tool.result", mapOf("character" to turn.friendId, "turn" to turn.id,
                    "call_id" to call.id, "name" to call.name, "status" to "already_checked"))
                currentCoroutineContext().ensureActive()
                if (!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
                return null
            }
            researchCalls++
            researchUsed = true
            Diagnostics.event("tool.call", mapOf("character" to turn.friendId, "turn" to turn.id, "step" to step,
                "call_id" to call.id, "name" to call.name, "arguments" to Diagnostics.raw(call.arguments)))
            val outcome = try {
                lookup(invocation.question, invocation.target, invocation.plan)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                ResearchInlineResult("", invocation.target.id, "", invocation.question, input, "offline")
            }
            researchJournal.add(outcome)
            val output = outcome.output()
            runOnToolActivity?.invoke(ChatToolJournal.result(activity, output))
            messages += WireMessage("tool", gson.toJson(output), toolCallId = call.id, name = call.name)
            Diagnostics.event("tool.result", mapOf("character" to turn.friendId, "turn" to turn.id,
                "call_id" to call.id, "name" to call.name, "status" to outcome.status))
            currentCoroutineContext().ensureActive()
            if (!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
            return null
        }
    /** Shared merge for deferred sticker + prose: validates complete ordered layout before delivery. */
    private fun deferredStickerLayout(base:List<ReplyPart>,prose:String,minutes:Int?):OrderedChatReply.Parsed? {
            val parts=bindQuotes(base+(if(prose.isNotBlank())ChatBubbleSegments.split(prose).map{ReplyPart(it,false)} else emptyList())+
                listOfNotNull(deferredSticker?.let{ReplyPart("",false,sticker=true,quoteText=deferredQuoteText)}))
            if(parts.isEmpty())return null
            val body=OrderedChatReply.body(parts)
            if(body.length>16_000||OrderedChatReply.decode(body,OrderedChatReply.encode(parts))==null)return null
            return OrderedChatReply.Parsed(parts,minutes)
        }
    private fun findWithWrite(calls:List<ChatToolCall>,hasResearch:Boolean,offeredNames:Set<String>,offeredVoice:VoiceTarget?=null,result:TextChatResult.Success?=null):SendSticker.PresentationPlan? {
        if(hasResearch || calls.size<=1)return null
        val writeCalls=calls.filter{it.name=="agent_memory_update"}
        val exprCalls=calls.filter{isPresentationTool(it.name)}
        if(writeCalls.isEmpty()||exprCalls.isEmpty()||writeCalls.size+exprCalls.size!=calls.size)return null
        if(exprCalls.size==1 && exprCalls[0].name==SendSticker.NAME)return null
        val plan=SendSticker.presentationPlan(
            exprCalls,
            stickers=SendSticker.NAME in offeredNames,
            voice=OrderedChatReply.TOOL_NAME in offeredNames,
            quotes=allowQuotes && AssistantReplyQuotes.TOOL_NAME in offeredNames,
        ) ?: return null
        return when(plan.merged.name){
            SendSticker.NAME -> {
                if(result==null)return null
                val probe=peekSticker(result,plan.merged,offeredVoice)?:return null
                if(probe.parts.isEmpty()||probe.snapshot==null&&!probe.parts.any{!it.sticker})null else plan
            }
            OrderedChatReply.TOOL_NAME -> plan.takeIf{OrderedChatReply.parse(it.merged.arguments)!=null}
            AssistantReplyQuotes.TOOL_NAME -> plan.takeIf{allowQuotes && AssistantReplyQuotes.parse(it.merged.arguments)!=null}
            else -> null
        }
    }
    private fun acceptResearchExpressions(result:TextChatResult.Success,offeredNames:Set<String>,offeredVoice:VoiceTarget?):Set<String> {
        val expressions=result.toolCalls.filter{
            it.name==SendSticker.NAME || it.name==OrderedChatReply.TOOL_NAME || it.name==AssistantReplyQuotes.TOOL_NAME
        }
        if(expressions.isEmpty())return emptySet()
        val presentation=SendSticker.presentation(
            expressions,
            SendSticker.NAME in offeredNames,
            OrderedChatReply.TOOL_NAME in offeredNames,
            quotes=allowQuotes && AssistantReplyQuotes.TOOL_NAME in offeredNames,
        )
        val ok=when(presentation?.name){
            SendSticker.NAME -> SendSticker.NAME in offeredNames &&
                finishSticker(result.copy(toolCalls=expressions),presentation,offeredVoice)!=null
            OrderedChatReply.TOOL_NAME -> OrderedChatReply.TOOL_NAME in offeredNames &&
                finishSpeech(result.copy(toolCalls=listOf(presentation)),presentation,offeredVoice,attachDeferredSticker=false) is TextChatResult.Success
            AssistantReplyQuotes.TOOL_NAME -> allowQuotes && AssistantReplyQuotes.TOOL_NAME in offeredNames &&
                finishQuote(result.copy(toolCalls=listOf(presentation)),presentation,attachDeferredSticker=false) is TextChatResult.Success
            else -> false
        }
        return if(ok) expressions.map{it.id}.toSet() else emptySet()
    }
    private fun tryFinishPresentationHop(result:TextChatResult.Success,offeredNames:Set<String>,offeredVoice:VoiceTarget?):TextChatResult? {
        val plan=SendSticker.presentationPlan(
            result.toolCalls,
            SendSticker.NAME in offeredNames,
            OrderedChatReply.TOOL_NAME in offeredNames,
            quotes=allowQuotes && AssistantReplyQuotes.TOOL_NAME in offeredNames,
        )
        val group=plan?.merged
        if(group?.name==SendSticker.NAME && parallelStickerRetries<PARALLEL_STICKER_RETRY_LIMIT){
            if(plan.voiceStickerFallback){
                if(peekSticker(result,group,offeredVoice)!=null)finishSticker(result,group,offeredVoice)?.let{return it}
            }else finishSticker(result,group,offeredVoice)?.let{return it}
        }
        if(group?.name==OrderedChatReply.TOOL_NAME) return finishSpeech(result,group,offeredVoice)
        if(group?.name==AssistantReplyQuotes.TOOL_NAME) finishQuote(result,group)?.let{return it}
        if(result.toolCalls.any{it.name==OrderedChatReply.TOOL_NAME})
            trace(offeredVoice).rejected(offeredVoice,VoiceReason.INVALID_CALL)
        return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
    }
    private fun isPresentationTool(name:String):Boolean =
        name==SendSticker.NAME || name==OrderedChatReply.TOOL_NAME || name==AssistantReplyQuotes.TOOL_NAME
    private fun hasPluginCalls(calls:List<ChatToolCall>):Boolean = pluginDispatcher?.hasCalls(calls)==true
    private suspend fun sanitizePluginBeforeSend() {
        val updates = pluginDispatcher?.sanitizeBeforeSend(messages, active).orEmpty()
        for (act in updates) runOnToolActivity?.invoke(act)
    }
    private suspend fun runPluginCall(call:ChatToolCall,beforeTool:String) {
        val dispatcher=pluginDispatcher?:return
        val activity=dispatcher.startActivity(call,turn.attempt,beforeTool)
        dispatcher.trackActivity(call.id,activity)
        runOnToolActivity?.invoke(activity)
        val rawOutput=dispatcher.execute(call,active)
        val output=if(!active()||!dispatcher.isCallStillAuthorized(call)){
            mapOf("success" to false,"error" to "plugin_revoked","note" to "该插件已停用、更新或移出当前角色。")
        }else rawOutput
        val done=dispatcher.finishActivity(activity,output)
        dispatcher.trackActivity(call.id,done)
        runOnToolActivity?.invoke(done)
        messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
        Diagnostics.event("tool.result",mapOf("character" to turn.friendId,"turn" to turn.id,"call_id" to call.id,"name" to call.name,"status" to if(output["success"]==true)"ok" else output["error"]?.toString().orEmpty()))
    }
    private suspend fun recordBuiltinCallResult(call:ChatToolCall,output:Map<String,Any>,resultActivity:ChatToolActivity,shown:ChatToolActivity) {
        @Suppress("UNCHECKED_CAST")
        val returned=((output["results"]?:output["messages"]) as? List<Map<String,Any>>).orEmpty()
        if(call.name==RelationshipRecall.NAME){
            @Suppress("UNCHECKED_CAST")
            val events=(output["events"] as? List<Map<String,Any>>).orEmpty()
            val ids=events.mapNotNull{(it["消息"] as? Number)?.toLong()}.toSet()
            relationSeen.addAll(ids)
            if(ids.isNotEmpty())repo.tx{db->
                if(active())ReplyAccountingQueue.rememberReads(db,turn.id,CompanionRepository(repo.store).relationshipInputs(db,turn.friendId).filter{it.source.turnId in ids}.map{it.source})
            }
        }
        if(call.name in setOf("agent_recall_search","agent_memory_read") &&
            resultActivity.state=="success" &&
            output["recall_stopped"]!=true &&
            output["success"]!=false){
            val shownIds=returned.mapNotNull{it["id"]?.toString()}+
                shown.recallRefs.orEmpty().filterNotNull().filter{it.kind=="memory"}.map{it.id}
            shownIds.toSet().forEach{recalled[it]=RecallSource.TOOL_HIT}
        }
        if(call.name in setOf("agent_history_search","agent_history_read")){
            val ids=returned.mapNotNull{(it["message_id"]?:it["id"])?.toString()?.toLongOrNull()}.toSet()
            repo.read{db->val sources=repo.sources(db,turn.friendId).filter{it.user.id in ids||it.assistant?.id in ids}.map{it.source}.toSet()
                repo.usableMemories(db,turn.friendId).filter{m->m.evidence.any{it.source in sources}}.forEach{recalled[it.id]=RecallSource.HISTORY_HIT}}
        }
        Diagnostics.event("tool.result",mapOf("character" to turn.friendId,"turn" to turn.id,"call_id" to call.id,"name" to call.name,"output" to Diagnostics.rawJson(output)))
    }
    private fun handleSingleUnoffered(result:TextChatResult.Success,only:ChatToolCall,offeredVoice:VoiceTarget?):TextChatResult {
        if(only.name==OrderedChatReply.TOOL_NAME && voiceWasOffered){
            val parsed=OrderedChatReply.parse(only.arguments)
            if(parsed!=null){
                val plain=parsed.parts.map{ if(it.voice)it.copy(voice=false,audioOrigin=null) else it }
                val opening=orderedReply
                val combined=bindQuotes(if(opening!=null)opening.parts+plain else plain)
                orderedReply=OrderedChatReply.Parsed(combined,parsed.followMinutes ?: opening?.followMinutes)
                spokenReply=null
                trace(offeredVoice).rejected(offeredVoice,VoiceReason.NOT_OFFERED)
                return result.copy(text=OrderedChatReply.body(combined),toolCalls=emptyList(),continuation=null,displayReasoning=displayReasoning)
            }
        }
        if(only.name==OrderedChatReply.TOOL_NAME) trace(offeredVoice).rejected(offeredVoice,VoiceReason.NOT_OFFERED)
        return TextChatResult.Failure(ChatFailure.TOOLS_UNAVAILABLE)
    }
    private fun tryAppendDeferredOrRejectedCall(
        call:ChatToolCall,
        hasResearch:Boolean,
        offeredNames:Set<String>,
        expressionAcceptedIds:Set<String>,
        deferredWriteExprIds:Set<String>,
        hopDeferredCallId:String?,
    ):Boolean {
        if(hasResearch && isPresentationTool(call.name)){
            val offeredHere=call.name in offeredNames
            val accepted=offeredHere&&call.id in expressionAcceptedIds
            val output=if(accepted) mapOf("success" to true,"status" to "accepted")
                else mapOf("success" to false,"status" to "not_sent",
                    "error" to if(offeredHere) "invalid_arguments" else "tool_unavailable",
                    "note" to if(offeredHere) "这次表达没有发出，请检查参数后重试。" else "本轮没有提供这个工具，未执行。")
            messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
            return true
        }
        if(call.id==hopDeferredCallId){
            val output=mapOf("success" to true,"status" to "sticker_ready","note" to "表情已备好，将接在你接下来的回复末尾一起发出；请直接写出你想对对方说的话。")
            messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
            return true
        }
        if(call.id in deferredWriteExprIds){
            val err=when(call.name){
                AssistantReplyQuotes.TOOL_NAME->"quote_deferred"
                SendSticker.NAME->"sticker_deferred"
                else->"voice_deferred"
            }
            val output=mapOf("success" to false,"error" to err,"note" to "请结合记忆处理结果重新组织这次回复。")
            messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
            return true
        }
        if(call.name==ImageGenJobs.TOOL_NAME){
            messages+=WireMessage("tool",gson.toJson(handleImageGenCall(call,offeredNames)),toolCallId=call.id,name=call.name)
            return true
        }
        if(call.name==SendSticker.NAME){
            if(SendSticker.NAME !in offeredNames){
                val output=mapOf("success" to false,"error" to "tool_unavailable","note" to "本轮没有提供这个工具，未执行。")
                messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
                Diagnostics.event("tool.result",mapOf("character" to turn.friendId,"turn" to turn.id,"call_id" to call.id,"name" to call.name,"status" to "tool_unavailable"))
                return true
            }
            val note=if(parallelStickerRetries+1>=PARALLEL_STICKER_RETRY_LIMIT)
                "本轮不能再发表情，请继续处理其他工具结果或用文字回复。"
            else "本次没有发表情。请先处理其他工具结果，最终回复时可用有效参数单独调用 send_sticker。"
            val output=mapOf("success" to false,"error" to "sticker_not_sent","note" to note)
            messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
            return true
        }
        return false
    }
    private suspend fun handleSingleStickerPrecheck(
        result:TextChatResult.Success,
        singleSticker:ChatToolCall,
        eligibility:VoiceEligibility,
        offered:List<Map<String,Any>>,
        offeredVoice:VoiceTarget?,
    ):Pair<String?,TextChatResult?> {
        val offeredHere=offered.any{toolNameOf(it)==SendSticker.NAME}
        val selection=if(offeredHere)parseSticker(result,singleSticker,offeredVoice) else null
        val pureSticker=selection!=null && selection.snapshot!=null && selection.parts.isNotEmpty() &&
            selection.parts.all{it.sticker} && !selection.stickerOnly
        if(offeredHere && selection!=null && pureSticker && !visibleProse(result.text) && deferredSticker==null){
            deferredSticker=selection.snapshot
            deferredQuoteText=selection.parts.firstOrNull{it.sticker}?.quoteText
            deferredFollowMinutes=selection.followMinutes
            selectedSticker=selection.snapshot
            return singleSticker.id to null
        }
        if(offeredHere && selection!=null)finishSticker(result,singleSticker,offeredVoice,selection)?.let{return null to it}
        if(result.text.isNotBlank())return null to result.copy(toolCalls=emptyList(),displayReasoning=displayReasoning)
        val plain=withoutTools(eligibility)
        return null to (if(plain is TextChatResult.Success) plain.copy(displayReasoning=displayReasoning+plain.displayReasoning) else plain)
    }
    private fun tryDeferHopSticker(result:TextChatResult.Success,stickers:List<ChatToolCall>,hasResearch:Boolean,offeredNames:Set<String>,offeredVoice:VoiceTarget?):String? {
        if(hasResearch || deferredSticker!=null || SendSticker.NAME !in offeredNames || visibleProse(result.text))return null
        if(result.toolCalls.any{it.name==AssistantReplyQuotes.TOOL_NAME})return null
        val voiceCandidates=result.toolCalls.filter{it.name==OrderedChatReply.TOOL_NAME}
        val candidate=stickers.singleOrNull()?.takeIf{voiceCandidates.isEmpty()}
            ?: voiceCandidates.singleOrNull()?.takeIf{stickers.isEmpty() && OrderedChatReply.TOOL_NAME in offeredNames}
            ?: return null
        val norm=if(candidate.name==OrderedChatReply.TOOL_NAME){
            SendSticker.presentationPlan(listOf(candidate),true,true,false)?.takeIf{it.voiceStickerFallback}?.merged
        }else candidate
        val probe=norm?.let{peekSticker(result,it,offeredVoice)}?:return null
        if(probe.snapshot==null || probe.parts.isEmpty() || !probe.parts.all{it.sticker} || probe.stickerOnly)return null
        val selection=parseSticker(result,norm,offeredVoice)?:return null
        if(selection.snapshot==null || selection.parts.isEmpty() || !selection.parts.all{it.sticker} || selection.stickerOnly)return null
        deferredSticker=selection.snapshot
        deferredQuoteText=selection.parts.firstOrNull{it.sticker}?.quoteText
        deferredFollowMinutes=selection.followMinutes
        selectedSticker=selection.snapshot
        return candidate.id
    }
    private fun finishWritePresentation(result:TextChatResult.Success,plan:SendSticker.PresentationPlan,offeredVoice:VoiceTarget?):TextChatResult {
        val merged=plan.merged
        return when(merged.name){
            SendSticker.NAME -> finishSticker(result,merged,offeredVoice) ?: TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
            AssistantReplyQuotes.TOOL_NAME -> finishQuote(result,merged) ?: TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
            else -> finishSpeech(result,merged,offeredVoice)
        }
    }
    private suspend fun finishLockedSilentSuccess():TextChatResult {
        val locked=requireNotNull(lockedSilentWrite)
        lockedSilentWrite=null
        onSilentWriteFinal()
        spanResolved=true;finalReasoningSpan=null
        if(deferredSticker!=null){
            val merged=deferredStickerLayout(emptyList(),locked.cleanedText,locked.followMinutes ?: deferredFollowMinutes ?: orderedReply?.followMinutes)
                ?: return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
            val body=OrderedChatReply.body(merged.parts)
            orderedReply=merged
            selectedSticker=deferredSticker
            spokenReply=spokenReply?.let{RequestedVoiceReply(body,it.target)}
            return TextChatResult.Success(body,toolCalls=emptyList(),displayReasoning=displayReasoning)
        }
        return TextChatResult.Success(locked.rawText,toolCalls=emptyList(),displayReasoning=displayReasoning)
    }
    private fun finishPureSilentReply(result:TextChatResult.Success,hop:HopText,hopProse:String,hopLeadActivityId:String?):TextChatResult {
        if(hopLeadActivityId!=null)sameHopLead=MemoryWriteLead(hopProse.take(16000),hopLeadActivityId)
        if(deferredSticker!=null){
            val opening=orderedReply
            val merged=deferredStickerLayout(opening?.parts.orEmpty(),hopProse,hop.followMinutes ?: deferredFollowMinutes ?: opening?.followMinutes)
                ?: return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
            val body=OrderedChatReply.body(merged.parts)
            orderedReply=merged
            selectedSticker=deferredSticker
            spokenReply=spokenReply?.let{RequestedVoiceReply(body,it.target)}
            return result.copy(text=body,toolCalls=emptyList(),displayReasoning=displayReasoning)
        }
        return result.copy(text=hop.cleanRaw,toolCalls=emptyList(),displayReasoning=displayReasoning)
    }
    private suspend fun recordAndAppendBuiltinCall(
        call:ChatToolCall,
        activity:ChatToolActivity,
        executed:RawToolResult.Output,
        result:TextChatResult.Success,
        recordOnly:Boolean,
        progress:RecallProgress,
    ):Map<String,Any>? {
        val output=ToolArgumentDiagnosis.retryExhausted(call.name,if(call.name==AppointmentTool.NAME)contactAttempts else recordAttempts,executed.internal)
        val outbound=executed.outbound
        val paramErrorWrite=isMemoryParameterErrorWrite(call.name,call.arguments,activity.retracts,output)
        val resultActivity=ChatToolJournal.result(if(paramErrorWrite)activity.copy(operation=ChatToolActivity.PARAM_ERROR_WRITE) else activity,output)
        val shown=if(call.name in ChatToolActivity.RECALL_TOOLS&&resultActivity.state=="success"){
            val refs=try{recallContent.capture(executed.recallRows,output,executed.recallOrigins)}
            catch(e:kotlinx.coroutines.CancellationException){throw e}catch(_:Exception){null}
            resultActivity.copy(recallRefs=refs)
        }else resultActivity
        runOnToolActivity?.invoke(shown)
        if(call.name in CompanionRecallBudget.readNames){progress.accept(output);progress.stopped?.let{Diagnostics.event("recall.stopped",mapOf("reason" to it,"turn" to turn.id,"step" to step))}}
        currentCoroutineContext().ensureActive();if(!active())return null
        if(call.name==CompanionRecord.NAME&&output["success"]==true){
            val resolved=RecordRetryContext.resolve(messages,failedRecords,true)
            messages.clear();messages.addAll(resolved);failedRecords.clear()
        }
        if(call.name==CompanionRecord.NAME&&output["success"]==false)failedRecords.add(messages.size)
        if(recordOnly&&output["success"]==true){
            messages.removeAt(messages.lastIndex)
            if(result.text.isNotBlank())messages+=WireMessage("assistant",result.text,continuation=result.continuation)
            messages+=WireMessage("system",CompanionRecord.receiptNote(output))
        }else messages+=WireMessage("tool",gson.toJson(outbound),toolCallId=call.id,name=call.name)
        recordBuiltinCallResult(call,output,resultActivity,shown)
        return output
    }
    private suspend fun handleSuccessHop(result:TextChatResult.Success,eligibility:VoiceEligibility,sources:List<ResearchTarget>,offered:List<Map<String,Any>>,offeredVoice:VoiceTarget?,availableWriteEvidence:Map<String,MemoryEvidence>,stepTargets:Map<String,Target>,stepVisibleTargets:List<VisibleMemoryTarget>,stepStagedMemories:Map<String,String>,stepStagedTexts:Map<String,String>,actor:String):TextChatResult? {
            val pureSilentHop=!hasPluginCalls(result.toolCalls)&&result.toolCalls.isNotEmpty()&&result.toolCalls.all(::isPureSilentWriteCall)
            if(lockedSilentWrite!=null && !pureSilentHop){
                lockedSilentWrite=null
                clearWriteLead()
                onSilentWriteReleased(true,result.toolCalls.isEmpty())
            }
            var hopDeferredCallId:String?=null
            // Thinking is kept across tool rounds: the saved display must match what the user watched.
            if(result.toolCalls.isEmpty())return finishEmptyToolHop(result,offered)
            val singleSticker=result.toolCalls.singleOrNull()?.takeIf{it.name==SendSticker.NAME}
            if(singleSticker!=null && parallelStickerRetries<PARALLEL_STICKER_RETRY_LIMIT) {
                val (deferredId,finished)=handleSingleStickerPrecheck(result,singleSticker,eligibility,offered,offeredVoice)
                if(finished!=null)return finished
                hopDeferredCallId=deferredId
            }
            val offeredNames=offered.map(::toolNameOf).toSet()
            if(result.toolCalls.size>8) return TextChatResult.Failure(ChatFailure.TOOLS_UNAVAILABLE)
            val singleUnoffered=result.toolCalls.size==1 && result.toolCalls[0].name !in offeredNames
            // 查资料的非提供/超额/坏参数按调用编号单独回错；其余单调用未提供保持原有整轮拒绝。
            if(singleUnoffered && result.toolCalls[0].name!=ResearchRuntime.TOOL) {
                return handleSingleUnoffered(result,result.toolCalls[0],offeredVoice)
            }
            val hasResearch=result.toolCalls.any{it.name==ResearchRuntime.TOOL}
            val stickers=result.toolCalls.filter{it.name==SendSticker.NAME}
            if(hopDeferredCallId==null) hopDeferredCallId=tryDeferHopSticker(result,stickers,hasResearch,offeredNames,offeredVoice)
            val writeMatch = if(hopDeferredCallId==null) findWithWrite(result.toolCalls,hasResearch||hasPluginCalls(result.toolCalls),offeredNames,offeredVoice,result) else null
            val deferredWriteExprIds = writeMatch?.rawCallIds.orEmpty()
            if (!hasResearch && !hasPluginCalls(result.toolCalls) && hopDeferredCallId==null && writeMatch == null && result.toolCalls.any { it.name == OrderedChatReply.TOOL_NAME || it.name == AssistantReplyQuotes.TOOL_NAME }) {
                val filtered=drainPresentationImageGen(result.toolCalls,offeredNames)
                return tryFinishPresentationHop(result.copy(toolCalls=filtered),offeredNames,offeredVoice)
            }
            var canFinish = !hasResearch && !hasPluginCalls(result.toolCalls) && hopDeferredCallId==null &&
                ((stickers.size == 1 && SendSticker.NAME in offeredNames) || writeMatch != null)
            val quietWriteHop=pureSilentHop || (!hasPluginCalls(result.toolCalls) && isSilentWithPendingPresentationHop(result.toolCalls,hasResearch))
            val hop=decodeHopText(result.text)
            val hopProse=hop.prose
            // Decide before publishing this hop's first tool activity whether its prose is already confirmed.
            val proseShown=if(quietWriteHop&&hopProse.isNotBlank())hopShown() else false
            var beforeTool=hopProse
            val hopActivities=mutableListOf<ChatToolActivity>()
            var hopLeadActivityId:String?=null
            var silentSideEffect=quietWriteHop
            var pendingConfirmation=false
            // Display metadata only: even two responses at the same thinking offset stay separate.
            val recallDisplayGroup=java.util.UUID.randomUUID().toString()
            if(result.toolCalls.any{it.name=="agent_memory_update"})writeBatches++
            // A successful record is accounting, not dialogue. Keeping its payload in the next request
            // can push an otherwise-fitting reply past the local budget and fail the whole turn, so the
            // exchange is folded into a short note. A rejected record keeps the normal tool result so
            // the model can read the error code and try once more.
            val recordOnly=result.toolCalls.size==1&&result.toolCalls[0].name==CompanionRecord.NAME
            // 含查资料时先只对表达子集（表情/语音/引用）验证并执行一次搜前表达，其余调用交给原序循环逐个处理。
            val expressionAcceptedIds=if(hasResearch) acceptResearchExpressions(result,offeredNames,offeredVoice) else emptySet()
            messages+=WireMessage("assistant",result.text,result.toolCalls,continuation=result.continuation)
            for(call in result.toolCalls){
                currentCoroutineContext().ensureActive()
                if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
                if(tryAppendDeferredOrRejectedCall(call,hasResearch,offeredNames,expressionAcceptedIds,deferredWriteExprIds,hopDeferredCallId))continue
                if(call.name==ResearchRuntime.TOOL){
                    val failure=executeResearch(call,sources,offeredNames,beforeTool){beforeTool=""}
                    if(failure!=null)return failure
                    continue
                }
                if(pluginDispatcher?.handles(call.name)==true){
                    runPluginCall(call,beforeTool)
                    beforeTool=""
                    continue
                }
                if(call.name !in offeredNames){
                    canFinish=false
                    silentSideEffect=false
                    val output=mapOf("success" to false,"error" to "tool_unavailable","note" to "本轮没有提供这个工具，未执行。")
                    messages+=WireMessage("tool",gson.toJson(output),toolCallId=call.id,name=call.name)
                    Diagnostics.event("tool.result",mapOf("character" to turn.friendId,"turn" to turn.id,"call_id" to call.id,"name" to call.name,"status" to "tool_unavailable"))
                    continue
                }
                // Memory writes show the same human receipt as every other tool; nothing is hidden.
                // Pure silent write hops and silent-write + pending-presentation hops never expose hop prose as activity.before.
                val activity=ChatToolJournal.start(call,turn.attempt,if(quietWriteHop)"" else beforeTool,recallDisplayGroup)
                if((if(quietWriteHop) hopProse.isNotBlank() else beforeTool.isNotBlank()) && hopLeadActivityId==null)hopLeadActivityId=activity.id
                if(quietWriteHop)silentWriteActivityIds+=activity.id
                beforeTool=""
                runOnToolActivity?.invoke(activity)
                Diagnostics.event("tool.call",mapOf("character" to turn.friendId,"turn" to turn.id,"step" to step,"call_id" to call.id,"name" to call.name,"arguments" to Diagnostics.raw(call.arguments)))
                if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
                val executed=executeRawTool(call,progress,availableWriteEvidence,stepTargets,stepVisibleTargets,stepStagedMemories,stepStagedTexts,actor)
                if(executed is RawToolResult.ContextCapacity)return TextChatResult.Failure(ChatFailure.CONTEXT_CAPACITY)
                val output=recordAndAppendBuiltinCall(call,activity,executed as RawToolResult.Output,result,recordOnly,progress)
                    ?: return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
                if(quietWriteHop && output["pending_confirmation"]==true)pendingConfirmation=true
                canFinish = canFinish && successfulStickerSideEffect(call.name,output)
                silentSideEffect = silentSideEffect && successfulStickerSideEffect(call.name,output)
            }
            val silentOutcome=computeSilentOutcome(quietWriteHop,pendingConfirmation,silentSideEffect)
            val hadLockedSilentWrite=lockedSilentWrite!=null
            if(pureSilentHop && hadLockedSilentWrite){
                when(silentOutcome){
                    SilentWriteOutcome.SUCCESS->return finishLockedSilentSuccess()
                    SilentWriteOutcome.PENDING->{
                        lockedSilentWrite=null
                        onSilentWriteReleased(true,false)
                    }
                    else->Unit
                }
            }else if(quietWriteHop && lockedSilentWrite==null && silentOutcome in setOf(SilentWriteOutcome.FAILED,SilentWriteOutcome.PENDING) &&
                proseShown && hopProse.isNotBlank()){
                // Already shown/confirmed prose must be locked before the retry hop reuses the same attempt.
                onSilentWriteLocked(hopProse,hop.cleanRaw)
                lockedSilentWrite=LockedSilentWrite(hopProse,hop.cleanRaw,hop.followMinutes)
            }
            if (canFinish) {
                if (writeMatch != null) {
                    val finished=finishWritePresentation(result,writeMatch,offeredVoice)
                    if(finished is TextChatResult.Success&&hopProse.isNotBlank()&&hopLeadActivityId!=null)
                        sameHopLead=MemoryWriteLead(hopProse.take(16000),hopLeadActivityId)
                    return finished
                }
                val finished=finishSticker(result,stickers.single(),offeredVoice)
                if(finished!=null&&hopProse.isNotBlank()&&hopLeadActivityId!=null)
                    sameHopLead=MemoryWriteLead(hopProse.take(16000),hopLeadActivityId)
                if(finished!=null)return finished
            }
            // Pure silent side effects (staged memory writes / scheduled appointments) can close the
            // reply in this same hop when its prose has already been shown or carries a followup tail.
            // Otherwise the not-yet-shown prose stays as a tool draft for the next final reply.
            if(pureSilentHop&&lockedSilentWrite==null&&silentSideEffect&&hopProse.isNotBlank()&&(hop.followMinutes!=null||proseShown)){
                return finishPureSilentReply(result,hop,hopProse,hopLeadActivityId)
            }
            val expressionOnly=result.toolCalls.isNotEmpty()&&result.toolCalls.all{isPresentationTool(it.name)}
            updateWriteLeadAfterHop(pureSilentHop,expressionOnly,silentOutcome,hopProse,proseShown,hopLeadActivityId,result.toolCalls)
            if(!hasResearch && stickers.isNotEmpty() && hopDeferredCallId==null && SendSticker.NAME in offeredNames)parallelStickerRetries++
            return null
    }
    private suspend fun runLoop(config:ModelConfig,key:String,request:TextChatRequest,client:TextChatClient,onResponseStart:(suspend()->Unit)?,onEvent:(suspend(TextStreamEvent)->Unit)?,onToolActivity:(suspend(ChatToolActivity)->Unit)?):TextChatResult {
        runConfig=config;runKey=key;runRequest=request;runClient=client
        runOnResponseStart=onResponseStart;runOnEvent=onEvent;runOnToolActivity=onToolActivity
        clearWriteLead()
        recoveredWriteLead=null
        sameHopLead=null
        lockedSilentWrite=null
        silentWriteActivityIds.clear()
        stagedMemoryTexts.clear()
        deliveredMemories.clear();deliveredMemories.addAll(request.messages.flatMap{it.memoryIds})
        requestNumber=0L;writeBatches=0;step=0L;displayReasoning="";parallelStickerRetries=0
        deferredSticker=null;deferredQuoteText=null;deferredFollowMinutes=null;lastOutgoingMessages=emptyList()
        finalReasoningSpan=null;currentHopReasoningSpan=null;spanResolved=false
        progress=RecallProgress();failedRecords.clear();seenResearch.clear();voiceWasOffered=false
        voiceEligibility().let { if(noTools(it))return withoutTools(it) }
        messages=initialMessages(runRequest!!).toMutableList()
        voiceEligibility().let { if(noTools(it))return withoutTools(it) }
        // The old 8-step loop allowed 7 tool batches before a no-tool answer. Keep that
        // write boundary independently; reads have no program-defined round/deadline/quota.
        // 同一轮里已经真正执行过的查资料问题：模型重复再问同一句时直接按 already_checked 回，不再重查。
        while(true){
            kotlinx.coroutines.yield()
            currentCoroutineContext().ensureActive();if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
            val actor="${turn.id}:${turn.attempt}:$step"
            // A write revoked mid-turn drops what was staged before this hop; off→on must not revive it.
            if(!writeCurrent()&&pref(stageKey)!=null){repo.tx{db->discardStaged(db)};writeRevoked=true;clearWriteLead()}
            // Aliases registered by this hop's own recall calls stay invisible until the next request.
            val stepTargets=targets.toMap()
            val stepVisibleTargets=visibleTargets.toList()
            val stepStagedMemories=stagedMemories.toMap()
            val stepStagedTexts=stagedMemoryTexts.toMap()
            sanitizePluginBeforeSend()
            syncLiveStickerOffer()
            val eligibility=voiceEligibility()
            val offeredVoice=eligibility.target
            if(offeredVoice!=null)voiceWasOffered=true
            val sources=researchTargets()
            val definitions=definitions(offeredVoice,sources)+(if(relationEnabled)listOf(RelationshipRecall.definition)else emptyList())
            val stepDefinitions=definitions.filterNot{
                val name=toolNameOf(it)
                (contactAttempts>=3&&name==AppointmentTool.NAME)||(recordAttempts>=3&&name==CompanionRecord.NAME)||
                    (relationCalls>RelationshipRecall.LIMIT&&name==RelationshipRecall.NAME)||(writeBatches>=7&&name=="agent_memory_update")||
                    (progress.stopped!=null&&name in CompanionRecallBudget.readNames)||
                    ((deferredSticker!=null||selectedSticker!=null)&&name==SendSticker.NAME)||
                    (parallelStickerRetries>=PARALLEL_STICKER_RETRY_LIMIT&&name==SendSticker.NAME)
            }
            val preparedMessages=CompanionPrompt.forSend(request.copy(messages=messages.toList()),stepDefinitions).messages
            val continuationCost=preparedMessages.sumOf{it.continuation?.tokenCost?:0}
            if(continuationCost>=config.contextTokens-request.outputLimit)return TextChatResult.Failure(ChatFailure.CONTEXT_CAPACITY)
            val budgetMax=config.contextTokens-continuationCost
            var activeDefs=stepDefinitions
            var prepared=prepareOrNull(actor,request,activeDefs,budgetMax)
            if(prepared==null&&messages.any{it.stickerReminder}){
                messages.removeAll{it.stickerReminder}
                prepared=prepareOrNull(actor,request,activeDefs,budgetMax)
            }
            if(prepared==null&&messages.any{it.pluginContext}){
                messages.removeAll{it.pluginContext}
                prepared=prepareOrNull(actor,request,activeDefs,budgetMax)
            }
            if(prepared==null&&messages.any{it.worldBook}){
                messages.removeAll{it.worldBook}
                prepared=prepareOrNull(actor,request,activeDefs,budgetMax)
            }
            if(prepared==null&&step>0L&&hasRecallTool(activeDefs)){
                stopRecallForCapacity()
                activeDefs=withoutRecallTools(activeDefs)
                prepared=prepareOrNull(actor,request,activeDefs,budgetMax)
            }
            val readyPrepared=prepared?:return TextChatResult.Failure(ChatFailure.CONTEXT_CAPACITY)
            var offered=offeredFor(readyPrepared.tools)
            sanitizePluginBeforeSend()
            var outgoing=CompanionPrompt.forSend(request.copy(messages=messages.toList()),offered)
            if(requestCost(outgoing,offered)>config.contextTokens&&messages.any{it.stickerReminder}){
                messages.removeAll{it.stickerReminder}
                outgoing=CompanionPrompt.forSend(request.copy(messages=messages.toList()),offered)
            }
            if(requestCost(outgoing,offered)>config.contextTokens&&messages.any{it.pluginContext}){
                messages.removeAll{it.pluginContext}
                outgoing=CompanionPrompt.forSend(request.copy(messages=messages.toList()),offered)
            }
            if(requestCost(outgoing,offered)>config.contextTokens&&messages.any{it.worldBook}){
                messages.removeAll{it.worldBook}
                outgoing=CompanionPrompt.forSend(request.copy(messages=messages.toList()),offered)
            }
            if(requestCost(outgoing,offered)>config.contextTokens&&step>0L&&hasRecallTool(offered)){
                stopRecallForCapacity()
                activeDefs=withoutRecallTools(activeDefs)
                val shrunk=prepareOrNull(actor,request,activeDefs,budgetMax)?:return TextChatResult.Failure(ChatFailure.CONTEXT_CAPACITY)
                offered=offeredFor(shrunk.tools)
                outgoing=CompanionPrompt.forSend(request.copy(messages=messages.toList()),offered)
            }
            if(requestCost(outgoing,offered)>config.contextTokens)return TextChatResult.Failure(ChatFailure.CONTEXT_CAPACITY)
            val availableWriteEvidence=writeEvidence.filter{(alias,proof)->ImmediateMemoryEvidence.visible(proof,outgoing.messages,alias=="S1")}
            lastOutgoingMessages=outgoing.messages
            // One batch span per model request so its reasoning, tool calls and reply can be tied
            // back to the same turn even when the tool loop runs several requests.
            val hopStart=displayReasoning.length
            val result=Diagnostics.span("model.batch",mapOf("turn" to turn.id,"attempt" to turn.attempt,"step" to step,"offered_tools" to offered.map(::toolNameOf))){send(outgoing,eligibility)}
            currentHopReasoningSpan=if(result is TextChatResult.Success)captureNativeSpan(hopStart,result) else null
            if(result is TextChatResult.Success&&result.displayReasoning.isNotEmpty())displayReasoning+=result.displayReasoning
            currentCoroutineContext().ensureActive();if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
            if(step==0L&&offered.isNotEmpty()&&result is TextChatResult.Failure&&result.reason==ChatFailure.UNSUPPORTED_TOOLS){
                if(!active())return TextChatResult.Failure(ChatFailure.SOURCE_CHANGED)
                val fbStart=displayReasoning.length
                val fallback=send(CompanionPrompt.forSend(request,emptyList()),eligibility,fallback=true)
                if(fallback is TextChatResult.Success&&fallback.toolCalls.isNotEmpty())return TextChatResult.Failure(ChatFailure.TOOLS_UNAVAILABLE)
                if(fallback is TextChatResult.Success){finalReasoningSpan=captureNativeSpan(fbStart,fallback);return fallback.copy(displayReasoning=displayReasoning+fallback.displayReasoning)}
                return fallback
            }
            if(result is TextChatResult.Failure && result.emptyNormalCompletion && deferredSticker!=null){
                val opening=orderedReply
                val merged=bindQuotes(opening?.parts.orEmpty()+ReplyPart("",false,sticker=true,quoteText=deferredQuoteText))
                val body=OrderedChatReply.body(merged)
                if(body.length>16_000 || OrderedChatReply.decode(body,OrderedChatReply.encode(merged))==null)return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
                orderedReply=OrderedChatReply.Parsed(merged,deferredFollowMinutes ?: opening?.followMinutes)
                selectedSticker=deferredSticker
                finalReasoningSpan=null
                return TextChatResult.Success("",displayReasoning=displayReasoning)
            }
            if(result is TextChatResult.Failure && result.emptyNormalCompletion && orderedReply==null && deferredSticker==null){
                val lead=validRecoveredWriteLead()
                if(lead!=null){
                    recoveredWriteLead=lead.text to null
                    spanResolved=true
                    finalReasoningSpan=null
                    return TextChatResult.Success(lead.text,toolCalls=emptyList(),displayReasoning=displayReasoning)
                }
            }
            if(result !is TextChatResult.Success)return result
            spanResolved=false;finalReasoningSpan=null
            val handled=handleSuccessHop(result,eligibility,sources,offered,offeredVoice,availableWriteEvidence,stepTargets,stepVisibleTargets,stepStagedMemories,stepStagedTexts,actor)
            if(handled!=null){
                if(handled is TextChatResult.Success&&!spanResolved){
                    val spoken=orderedReply?.let{OrderedChatReply.body(it.parts)}?:handled.text
                    finalReasoningSpan=if(spoken.isNotBlank())currentHopReasoningSpan else null
                }
                return handled
            }
            step++
        }
    }
    private fun hasRecallTool(defs:List<Map<String,Any>>)=defs.any{
        val n=toolNameOf(it);n in CompanionRecallBudget.readNames||n==RelationshipRecall.NAME
    }
    private fun withoutRecallTools(defs:List<Map<String,Any>>)=defs.filterNot{
        val n=toolNameOf(it);n in CompanionRecallBudget.readNames||n==RelationshipRecall.NAME
    }
    private fun offeredFor(preparedTools:List<Map<String,Any>>)=
        if(preparedTools.any{toolNameOf(it)=="agent_memory_update"}&&preparedTools.none{toolNameOf(it) in ChatToolActivity.RECALL_TOOLS})
            preparedTools.map{tool->if(toolNameOf(tool)=="agent_memory_update")writeDefinition(includeRecallHint=false) else tool}
        else preparedTools
    private fun stopRecallForCapacity(){
        progress.accept(mapOf("success" to true,"recall_stopped" to true,"reason" to "context_full"))
        Diagnostics.event("recall.stopped",mapOf("reason" to "context_full","turn" to turn.id,"step" to step))
    }
    private suspend fun prepareOrNull(actor:String,request:TextChatRequest,defs:List<Map<String,Any>>,budgetMax:Int):CompanionRecallRequest? =
        try{budget.prepare(actor,messageMaps(CompanionPrompt.forSend(request.copy(messages=messages.toList()),defs).messages),defs,budgetMax,request.outputLimit)}
        catch(_:RecallContextCapacity){null}
    private sealed interface RawToolResult {
        data class Output(val internal:Map<String,Any>,val outbound:Map<String,Any> = internal,val recallRows:List<Map<String,Any>>?=null,val recallOrigins:List<RecallContentOrigin> = emptyList()):RawToolResult
        data object ContextCapacity:RawToolResult
    }
    private suspend fun projectRecallAfterBudget(callName:String,internal:Map<String,Any>):Map<String,Any> {
        if(callName !in setOf("agent_memory_read","agent_recall_search","agent_history_search","agent_history_read"))return internal
        val isMemory=callName in setOf("agent_memory_read","agent_recall_search")
        val out=internal.toMutableMap()
        suspend fun projectField(key:String) {
            @Suppress("UNCHECKED_CAST")
            val rows=internal[key] as? List<Map<String,Any>> ?: return
            out[key]=rows.map{row->
                val cleaned=if(isMemory)row-"id"-"start_message_id"-"source_session_id" else row-"source_session_id"
                if(isMemory&&row["in_reference"]!=true){
                    val id=row["id"] as? String
                    val found=id?.let{repo.read{db->repo.memory(db,turn.friendId,it)?.takeIf{r->r.valid}?.let{r->r to MemoryForgetting.state(db,r,recallAt).clarity(recallAt)}}}
                    if(found!=null){
                        val (m,clarity)=found
                        val shown=(row["content"] as? String).orEmpty()
                        if(shown.isNotBlank()&&visibleTargets.none{it.candidateId==null&&it.id==m.id&&it.shownText==shown}){
                            visibleTargets+=VisibleMemoryTarget(m.id,m.version,null,shown,clarity)
                        }
                    }
                    cleaned
                }else if(isMemory&&row["in_reference"]==true){
                    val body=(row["content"] as? String).orEmpty()
                    cleaned+("content" to body.substringAfter('：',body))
                }else cleaned
            }
        }
        projectField("results")
        projectField("messages")
        return out
    }
    private fun resolveAppointmentMemoryText(query:String,stepVisibleTargets:List<VisibleMemoryTarget>,stepStagedMemories:Map<String,String>,stepStagedTexts:Map<String,String>):MemoryTextResolution {
        val staged=stepStagedTexts.map{(id,text)->VisibleMemoryTarget(id,1,null,text,100.0)}
        val pool=stepVisibleTargets.filter{it.candidateId==null}+staged
        val matches=MemoryTargetMatcher.match(query,pool)
        return when{
            matches.isEmpty()->MemoryTextResolution.None
            matches.size==1->MemoryTextResolution.Unique(matches.single().id)
            else->MemoryTextResolution.Ambiguous(matches.take(5).map{m->
                val ref=stepStagedMemories.entries.firstOrNull{it.value==m.id}?.key?:register(m.id,m.version)
                mapOf("memory_id" to ref,"text" to MemoryTargetMatcher.snippet(m.shownText))
            })
        }
    }
    private suspend fun executeRawTool(call:ChatToolCall,progress:RecallProgress,available:Map<String,MemoryEvidence>,stepTargets:Map<String,Target>,stepVisibleTargets:List<VisibleMemoryTarget>,stepStagedMemories:Map<String,String>,stepStagedTexts:Map<String,String>,actor:String):RawToolResult {
        if(call.name==AppointmentTool.NAME)contactAttempts++
        var recallRows:List<Map<String,Any>>?=null
        var recallOrigins:List<RecallContentOrigin> = emptyList()
        var outboundOverride:Map<String,Any>?=null
        val output=try {
            val args=JSONObject(call.arguments)
            when(call.name){
                AppointmentTool.NAME->{
                    if(!contactScheduling || contactChanged==null)throw RoleContractViolation("SCHEDULING_DISABLED")
                    AppointmentTool.run(repo,turn,args,contactTime,{stepStagedMemories[it]?:stepTargets[it]?.takeIf{t->t.candidate==null}?.id},stepStagedMemories.values,policyVersion=contactPolicyVersion,active=active,resolveText={resolveAppointmentMemoryText(it,stepVisibleTargets,stepStagedMemories,stepStagedTexts)}).also{contactChanged.invoke()}
                }
                CompanionRecord.NAME->{recordAttempts++;recordTool!!.invoke(call.arguments)}
                RelationshipRecall.NAME->budget.read(actor){searchRelation(args).also{if(it["status"]=="quota_exhausted")relationCalls++}}
                "agent_memory_update"->stage(call,args,available,stepTargets,stepVisibleTargets)
                else->{
                    rejectUnless(authorized(),"TOOLS_DISABLED")
                    if(!progress.begin(call.name+":"+canonicalJson(args)))progress.blockedResult()
                    else {
                        val finalInternal=budget.read(actor){
                            val converted=gson.fromJson(call.arguments,Map::class.java).entries.filter{it.value!=null}.associate{it.key.toString() to it.value!!}
                            val name=if(call.name=="agent_memory_read")"agent_recall_search" else call.name
                            val raw=recall.execute(name,converted)
                            if(!recallCurrent())mapOf("success" to false,"error" to "TOOLS_DISABLED","note" to "记忆回查已在本轮撤回，本次结果不使用。")
                            else {
                                completedReads++
                                recallOrigins=recall.displayOrigins
                                @Suppress("UNCHECKED_CAST")
                                if(call.name in ChatToolActivity.RECALL_TOOLS){
                                    recallRows=((raw["results"]?:raw["messages"]) as? List<Map<String,Any>>)
                                }
                                raw
                            }
                        }
                        outboundOverride=projectRecallAfterBudget(call.name,finalInternal)
                        finalInternal
                    }
                }
            }
        }catch(e:kotlinx.coroutines.CancellationException){throw e}
        catch(_:RecallContextCapacity){
            if(call.name==RelationshipRecall.NAME)mapOf("status" to "context_full")
            else if(call.name in ChatToolActivity.RECALL_TOOLS)mapOf(
                "success" to true,
                "recall_stopped" to true,
                "reason" to "context_full",
                "status" to "stopped",
                "note" to "上下文空间已接近上限，请直接依据已经查到的内容自然回复，不要再继续查找。",
            )
            else return RawToolResult.ContextCapacity
        }catch(e:Exception){
            ToolArgumentDiagnosis.writeFailure(call.name,call.arguments,input,stepTargets.keys,mapOf("success" to false,"error" to ((e as? ProcessingRejected)?.code?:"invalid_arguments")),e,available,turn.userMessageId,batchRange=batchRange())
        }
        return RawToolResult.Output(output,outboundOverride?:output,recallRows,recallOrigins)
    }
    private fun batchRange():LongRange {
        val raw=pref(ReplyDelay.BATCH_PREFIX+turn.id)?.toLongOrNull()?:turn.userMessageId
        return minOf(raw,turn.userMessageId)..turn.userMessageId
    }
    private suspend fun stage(call:ChatToolCall,args:JSONObject,available:Map<String,MemoryEvidence>,stepTargets:Map<String,Target>,stepVisibleTargets:List<VisibleMemoryTarget>):Map<String,Any> {
        rejectUnless(writeCurrent(),"TOOLS_DISABLED")
        val selectedEvidence=ImmediateMemoryEvidence.quoteSelected(ImmediateMemoryEvidence.selectWithBatch(args,available,batchRange()),args)
        return repo.tx{db->
            // A forget request remains visible for this reply, but is not a new memory source.
            rejectUnless(writeCurrent(),"TOOLS_DISABLED")
            rejectUnless(pending(db)&&CompanionRepository.aiAllowed(db,turn.friendId,turn.userMessageId),"SOURCE_CHANGED")
            val validSources=validWriteEvidence(db)
            rejectUnless(selectedEvidence.all.all{isValidWriteSource(it,validSources)},"SOURCE_CHANGED")
        val op=args.getString("op");rejectUnless(op in setOf("add","update","cancel","complete","retract"))
        fun text(key:String)=if(args.isNull(key))"" else args.optString(key)
        val rawTarget=text("target").trim()
        val rawTargetText=text("target_text").trim()
        val target:Target?=if(op=="add"){
            rejectUnless(rawTarget.isEmpty()&&rawTargetText.isEmpty());null
        }else if(rawTarget.isNotEmpty()){
            stepTargets[rawTarget]?:throw ProcessingRejected("UNKNOWN_TARGET")
        }else if(rawTargetText.isNotEmpty()){
            val matches=MemoryTargetMatcher.match(rawTargetText,stepVisibleTargets)
            if(matches.isEmpty())throw ProcessingRejected("UNKNOWN_TARGET")
            if(matches.size>1){
                val options=matches.take(5).map{m->
                    val ref=register(m.id,m.version,m.candidateId)
                    mapOf("target" to ref,"text" to MemoryTargetMatcher.snippet(m.shownText))
                }
                return@tx mapOf("success" to false,"error" to "AMBIGUOUS_TARGET","note" to "匹配到多条回忆，请用下列对应的 target 编号重试","candidates" to options)
            }
            val hit=matches.single()
            Target(hit.id,hit.version,hit.candidateId)
        }else throw ProcessingRejected("UNKNOWN_TARGET")
        val old=target?.let{repo.memory(db,turn.friendId,it.id)}
        val lowClarity=old!=null&&MemoryForgetting.state(db,old,recallAt).clarity(recallAt)<20.0
        if(target!=null&&target.candidate==null)rejectUnless(old!=null&&old.version==target.version&&old.valid,"SOURCE_CHANGED")
        val proposed=target?.candidate?.let{id->repo.candidates(db,turn.friendId).firstOrNull{it.id==id&&it.valid}?:throw ProcessingRejected("SOURCE_CHANGED")}
        val base=ImmediateMemoryEvidence.base(old,proposed?.proposed)
        val content=text("content").ifBlank{base?.text.orEmpty()};rejectUnless(content.isNotBlank()&&content.length<=4000)
        val category=text("category").ifBlank{base?.category?.name.orEmpty()};val parsedCategory=MemoryCategory.valueOf(category);if(op!="retract")rejectUnless(parsedCategory.modern)
        val about=text("about").ifBlank{base?.about?.name.orEmpty()};if(op!="retract"||about.isNotBlank())MemoryAbout.valueOf(about)
        val dateArgs=ImmediateMemoryEvidence.withDateType(args,base?.dateType)
        ImmediateMemoryEvidence.dates(dateArgs,selectedEvidence.primary)
        rejectUnless(dateArgs.optString("date_type","day") in setOf("day","habit","birthday"))
        val data=ImmediateMemoryEvidence.stampAll(selectedEvidence,dateArgs).put("content_supplied",text("content").isNotBlank()).put("category_supplied",text("category").isNotBlank()).put("about_supplied",text("about").isNotBlank()).put("content",content).put("category",category).put("about",about).put("target_id",target?.id?:JSONObject.NULL).put("target_version",target?.version?:0).put("candidate",target?.candidate?:JSONObject.NULL)
        if(lowClarity)data.put("low_clarity",true)
        val digest=stableDigest(canonicalJson(data));data.put("digest",digest)
        val stages=JSONArray(pref(stageKey)?:"[]");rejectUnless(stages.length()<16,"TOOL_LIMIT")
        val doubt=text("doubt")
        val plan=memoryStagePlan(op,old?.locked==true||lowClarity,old?.core==true,doubt,old?.life)
        val result=mutableMapOf<String,Any>("success" to true,"status" to "staged_until_reply_commit","operation" to digest,"note" to plan.note)
        if(plan==MemoryStagePlan.PENDING)result["pending_confirmation"]=true
        if(plan==MemoryStagePlan.WRITE){
            val id=old?.id?:proposed?.proposed?.id?:stagedId(digest)
            val ref=stepTargets.entries.firstOrNull{it.value.id==id && it.value.candidate==null}?.key
                ?:stagedMemories.entries.firstOrNull{it.value==id}?.key?:"M${nextAlias++}"
            stagedMemories[ref]=id
            stagedMemoryTexts[id]=content
            if(old==null)data.put("staged_id",id)
            result["memory_id"]=ref
            result["note"]="最终回复保存时写入；同轮设提醒可直接传此 memory_id"
        }
        if((0 until stages.length()).none{stages.getJSONObject(it).getString("digest")==digest}){stages.put(data);savePref(stageKey,stages.toString())}
        result
        }
    }
    private fun stagedId(digest:String)="tool-"+stableDigest(turn.id+digest).take(40)
    private fun pending(db:SQLiteDatabase)=db.rawQuery("SELECT 1 FROM chat_turns t JOIN messages m ON m.id=t.user_message_id WHERE t.id=? AND t.friend_id=? AND t.attempt=? AND t.state='PENDING' AND m.body=?",arrayOf(turn.id,turn.friendId,turn.attempt.toString(),input)).use{it.moveToFirst()}
    /** Invoked inside ChatLedger's final reply transaction, after its ownership/context/config guards. */
    fun receivedEffects():ReceivedMemoryEffects {
        val hits=recalled.toMutableMap()
        initial.freshMemoryIds.filter{it in deliveredMemories}.forEach{hits.putIfAbsent(it,RecallSource.CUE_HIT)}
        return ReceivedMemoryEffects(hits,recallAt,rulesCoreDigest(rules))
    }
    fun commit(db:SQLiteDatabase)=commit(db,receivedEffects())
    /** Returns true when the normal memory commit path ran; false when a withdrawn write switch dropped staged writes only. */
    fun commit(db:SQLiteDatabase,effects:ReceivedMemoryEffects,recoveredWrites:Map<String,String> = emptyMap()):Boolean {
        effects.recalls.forEach{(id,source)->MemoryForgetting.recalled(db,turn.friendId,id,effects.at,source)}
        // 这一轮真的查过资料：结果挂到刚写下的这条回话上，一条消息一份回执。
        // 放在最前面，是因为后面的记忆暂存可能一条都没有、也可能半路退出，回执不能跟着丢。
        researchJournal.commit(db,turn)
        Diagnostics.event("tool.commit.staged",mapOf("character" to turn.friendId,"turn" to turn.id,"attempt" to turn.attempt))
        val raw=pref(stageKey)
        if(raw==null)return !writeRevoked
        val liveRulesState=repo.memoryRules(db)
        val live=liveRulesState.first
        val legacyStamp=stableDigest(gson.toJson(liveRulesState))
        rejectUnless(effects.rulesStamp==rulesCoreDigest(live)||effects.rulesStamp==legacyStamp,"SOURCE_CHANGED")
        if(!live.immediateWrite||!allowWrite||repo.writeRevokeEpoch()!=startWriteRevokeEpoch){
            // Withdrawn "write memory" permission (even if re-enabled later this turn) drops only this
            // turn's staged writes and appointment links; the reply and research receipts survive.
            discardStaged(db)
            writeRevoked=true
            return false
        }
        val stages=JSONArray(raw)
        val source=repo.sources(db,turn.friendId,turn.userMessageId-1,turn.userMessageId).firstOrNull{it.requestId==turn.id}?:throw ProcessingRejected("SOURCE_CHANGED")
        rejectUnless(source.user.text==input,"SOURCE_CHANGED")
        val written=mutableMapOf<String,Int>()
        /** stage digest -> the stored row it really produced, so its receipt can read that row later. */
        val linked=mutableMapOf<String,String>()
        val resolved=mutableMapOf<String,ProcessingRepository.Candidate>()
        /** 这次回复里真正撤掉的暂存：它们按“已撤回”结算，既不算新写入，也不再指向旧记录。 */
        val retracted=mutableSetOf<String>()
        val retractedTexts=mutableMapOf<String,String>()
        val retractedMemoryIds=mutableSetOf<String>()
        val retractedSources=mutableMapOf<String,List<Long>>()
        val updatedDigests=mutableSetOf<String>()
        val addedDigests=mutableSetOf<String>()
        val committedWritten=mutableListOf<String>()
        val validSources=validWriteEvidence(db)
        for(i in 0 until stages.length()){
            val op=stages.getJSONObject(i);val selectedEvidence=ImmediateMemoryEvidence.revalidateAll(op,validSources);val evidence=selectedEvidence.primary;val allEvidence=selectedEvidence.all;val target=if(op.isNull("target_id"))null else op.getString("target_id");var old=target?.let{repo.memory(db,turn.friendId,it)}
            val candidate=if(op.isNull("candidate"))null else (resolved[op.getString("candidate")]?:repo.candidates(db,turn.friendId).firstOrNull{it.id==op.getString("candidate")&&it.valid})?:throw ProcessingRejected("SOURCE_CHANGED")
            if(target!=null&&old!=null)rejectUnless(old.version==(written[target]?:op.getInt("target_version")),"SOURCE_CHANGED")
            if(target!=null&&old==null)rejectUnless(candidate!=null&&candidate.targetId==null,"SOURCE_CHANGED")
            val base=ImmediateMemoryEvidence.base(old,candidate?.proposed,candidate?.id in resolved)
            val kind=op.getString("op")
            val hasTime=op.has("time_text")&&!op.isNull("time_text");val hasDateType=op.has("date_type")&&!op.isNull("date_type")
            val expression=if(!hasTime&&!hasDateType)base?.dateExpression else if(hasTime&&(!hasDateType||op.optString("date_type")!="habit"))op.optString("time_text").takeIf{it.isNotBlank()} else null
            val dateType=if(hasDateType)op.getString("date_type") else base?.dateType
            val content=if(!op.optBoolean("content_supplied")&&base!=null)base.text else op.getString("content")
            val dates=if(!hasTime&&!hasDateType)base?.eventDate to base?.annualMonthDay else ImmediateMemoryEvidence.dates(op,evidence)
            val eventDate=dates.first
            val category=if(!op.optBoolean("category_supplied")&&base!=null)base.category else MemoryCategory.valueOf(op.getString("category"))
            val about=if(!op.optBoolean("about_supplied")&&base!=null)base.about else op.optString("about").takeIf{it.isNotBlank()}?.let(MemoryAbout::valueOf)
            val id=old?.id?:candidate?.proposed?.id?:stagedId(op.getString("digest"))
            val tags=op.optJSONArray("tags")?.let{a->MemoryFacets.tags((0 until a.length()).map{a.getString(it)})}?:old?.tags?:emptyList()
            var value=StoredMemory(id,turn.friendId,category,content,when(kind){"cancel"->MemoryLife.CANCELLED;"complete"->MemoryLife.COMPLETED;"retract"->MemoryLife.RETRACTED;else->old?.life?:MemoryLife.ACTIVE},old?.core?:false,old?.locked?:false,false,(old?.version?:0)+1,true,expression,eventDate,MemoryEvidenceRules.merge(base?.evidence.orEmpty(),allEvidence),about,tags,old?.dueExpression,old?.dueDate,old?.expiresAt,dateType,dates.second)
            value=MemoryForgetting.metadata(value,op,old)
            if(kind=="add"&&old==null&&candidate==null){
                old=repo.memories(db,turn.friendId).firstOrNull{it.valid&&MemoryEvidenceRules.sameFact(it,value)&&MemoryEvidenceRules.overlaps(it.evidence,allEvidence)}
                old?.let{value=value.copy(id=it.id,version=it.version+1,evidence=MemoryEvidenceRules.merge(it.evidence,allEvidence))}
            }
            val digest=op.getString("digest")
            val doubt=if(op.isNull("doubt"))"" else op.optString("doubt")
            val lowClarity=op.optBoolean("low_clarity",false)||(old!=null&&MemoryForgetting.state(db,old,recallAt).clarity(recallAt)<20.0)
            val protected=old?.locked==true||old?.core==true||lowClarity||doubt.isNotBlank()
            // 已失效或非进行中的旧记忆不再直接改写，先交给人确认；暂存时的说明与此一致。
            val keepsProtection=protected||(kind in setOf("add","update")&&!memoryStageWritesDirectly(kind,old?.locked==true||lowClarity,old?.core==true,doubt,old?.life))
            if(kind!="retract"&&candidate==null&&doubt.isBlank()&&old!=null&&MemoryEvidenceRules.repeated(old,value,allEvidence)){
                written[old.id]=old.version;linked[digest]=old.id;updatedDigests.add(digest)
            }else if(keepsProtection){
                val reason=if(lowClarity)"锁定、核心或低清晰残影记忆受保护；$doubt".trimEnd('；') else "锁定或核心记忆受保护；$doubt".trimEnd('；')
                val receipt=JSONObject().put("user_message_id",turn.userMessageId).put("attempt",turn.attempt).put("operation",digest)
                repo.candidate(db,turn.friendId,target,value,reason,"tool-candidate-"+stableDigest(turn.id+digest).take(40),receipt)
            }else{
                if(kind=="retract"){
                    // 真正撤回只删除记忆行，原聊天保留；同批指向这一行的回执一并改成已撤回。
                    if(old!=null){
                        val sourceIds=old.evidence.filter{it.source.characterId==turn.friendId}.map{it.source.turnId}.distinct()
                        repo.deleteMemory(db,old)
                        retractedMemoryIds.add(old.id)
                        val display=MemoryDates.display(old.text,old.eventDate).trim().take(460)
                        retractedTexts[digest]=display
                        if(sourceIds.isNotEmpty())retractedSources[digest]=sourceIds
                        committedWritten.removeAll{it==old.id}
                        linked.filterValues{it==old.id}.keys.toList().forEach{
                            linked.remove(it);retracted.add(it);retractedTexts[it]=display
                            if(sourceIds.isNotEmpty())retractedSources[it]=sourceIds
                        }
                    }
                    retracted.add(digest)
                }else{
                    repo.saveMemory(db,value);written[value.id]=value.version;linked[digest]=value.id
                    if(old!=null)updatedDigests.add(digest) else addedDigests.add(digest)
                    committedWritten+=value.id
                }
                if(candidate!=null){db.update("memory_candidates",ContentValues().apply{put("resolved",1)},"id=? AND friend_id=?",arrayOf(candidate.id,turn.friendId));resolved[candidate.id]=candidate}
            }
            val provisional=op.optString("staged_id")
            if(provisional.isNotEmpty() && linked[digest]!=provisional){
                db.execSQL("UPDATE companion_opportunities SET memory_id=? WHERE role=? AND memory_id=?",arrayOf(linked[digest],turn.friendId,provisional))
            }
        }
        db.delete("preferences","key=?",arrayOf(stageKey))
        // The receipt may only offer the row this transaction really wrote.
        ChatToolJournal.linkMemory(db,turn.id,turn.attempt,linked,retracted,recoveredWrites,retractedTexts,retractedMemoryIds,updatedDigests,addedDigests)
        if(retractedSources.isNotEmpty())ChatToolJournal.recordRetractedSources(db,turn.friendId,turn.id,turn.attempt,retractedSources)
        if(committedWritten.isNotEmpty())MemoryReferenceHistory.appendWritten(db,turn.friendId,turn.userMessageId,committedWritten)
        return true
    }
    /** Same cleanup as ChatLedger.discardStaged: unlink staged memory ids from pending appointments and drop stages. */
    private fun discardStaged(db:SQLiteDatabase){
        val raw=pref(stageKey)?:return
        val stages=JSONArray(raw)
        for(i in 0 until stages.length()){
            val staged=stages.getJSONObject(i).optString("staged_id")
            if(staged.isNotEmpty())db.execSQL("""UPDATE companion_opportunities SET memory_id=NULL
                WHERE role=(SELECT friend_id FROM chat_turns WHERE id=?) AND memory_id=?
                AND NOT EXISTS(SELECT 1 FROM memory_current WHERE friend_id=role AND id=?)""",arrayOf(turn.id,staged,staged))
        }
        db.delete("preferences","key=?",arrayOf(stageKey))
    }
}

internal fun voiceRejection(result: TextChatResult, request: TextChatRequest): VoiceReason? {
    val sawVoice = when (result) {
        is TextChatResult.Failure -> result.rejectedVoiceCall
        is TextChatResult.Success -> result.toolCalls.any { it.name == OrderedChatReply.TOOL_NAME }
    }
    if (!sawVoice) return null
    if (request.tools.none { toolNameOf(it) == OrderedChatReply.TOOL_NAME }) return VoiceReason.NOT_OFFERED
    if (result !is TextChatResult.Failure) return null
    return when (result.reason) {
        ChatFailure.TOOLS_UNAVAILABLE, ChatFailure.FORMAT, ChatFailure.REPLY_TEXT_INVALID -> VoiceReason.INVALID_CALL
        else -> VoiceReason.INCOMPLETE_RESPONSE
    }
}

internal fun finishVoiceTool(result:TextChatResult.Success,displayReasoning:String,offeredVoice:VoiceTarget?,
    voiceTarget:(()->VoiceTarget?)?,trace:VoiceTrace,onReply:(OrderedChatReply.Parsed)->Unit={},accept:(RequestedVoiceReply)->Unit):TextChatResult {
    val speech=result.toolCalls.singleOrNull()?.takeIf{it.name==OrderedChatReply.TOOL_NAME}
    val reply=speech?.let { OrderedChatReply.parse(it.arguments) }
    if(reply==null) {
        trace.rejected(offeredVoice,VoiceReason.INVALID_CALL)
        return TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
    }
    val sentence=OrderedChatReply.body(reply.parts)
    onReply(reply)
    if(offeredVoice!=null && voiceTarget?.invoke()==offeredVoice) {
        accept(RequestedVoiceReply(sentence,offeredVoice))
        trace.record(VoiceStage.TOOL,VoiceStatus.ACCEPTED)
    } else {
        trace.rejected(offeredVoice,VoiceReason.TARGET_CHANGED)
        ChatVoiceDiagnostics.outcome(trace,VoiceStatus.TEXT_FALLBACK,VoiceReason.TARGET_CHANGED)
    }
    return result.copy(text=sentence,toolCalls=emptyList(),continuation=null,displayReasoning=displayReasoning)
}
