package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

enum class SourceMemoryChoice { KEEP, INVALIDATE }

data class SourceImpact(val dialogue:SourceDialogue,val side:String,val text:String,val retract:Boolean,val memories:List<StoredMemory>,val candidates:List<ProcessingRepository.Candidate>,val stamp:String,val choice:SourceMemoryChoice=SourceMemoryChoice.KEEP)

internal data class ChatBubbleTarget(val id:Long,val index:Int,val kind:String)
internal data class ChatSelectionKey(val messageId:Long,val index:Int=0,val kind:String="whole") {
    val isWhole:Boolean get() = kind=="whole"
    fun toBubbleTarget():ChatBubbleTarget? = if(isWhole) null else ChatBubbleTarget(messageId,index,kind)
}
internal data class ChatDeletion(
    val role:String,
    val ids:Set<Long>,
    val memories:List<StoredMemory>,
    val stamp:String,
    val bubbles:List<ChatBubbleTarget> = emptyList(),
    val selectedCount:Int = if(bubbles.isNotEmpty()) bubbles.size else ids.size
) {
    val bubble:ChatBubbleTarget? get() = if(ids.isEmpty() && bubbles.size==1) bubbles.single() else null
    val hasWholeDeletes:Boolean get() = ids.isNotEmpty()
    val hasBubbleEdits:Boolean get() = bubbles.isNotEmpty()
    val affectedMessageIds:Set<Long> get() = ids + bubbles.mapTo(hashSetOf()){it.id}
}

internal data class RegenerationPreview(
    val role:String,
    val turn:ChatTurn,
    val assistantMessageId:Long,
    val assistantBody:String,
    val assistantLayout:String?,
    val batchStart:Long,
    val batchTurnIds:List<String>,
    val batchUserMessageIds:List<Long>,
    val researchMessageIds:List<Long>,
    val followupMessageIds:List<Long>,
    val memories:List<StoredMemory>,
    val candidates:List<ProcessingRepository.Candidate>,
    val sourceRevision:Long,
    val expectedEpoch:Long,
    val oldVoiceKeys:List<String>,
    val stamp:String,
) {
    val linkedMessageIds:List<Long> get()=(researchMessageIds+followupMessageIds).distinct()
    val affectedMessageIds:Set<Long> get()=(linkedMessageIds+listOf(assistantMessageId)).toSet()
}
internal data class RegenerationResult(val turn:ChatTurn,val oldMessageIds:Set<Long>,val oldVoiceKeys:List<String>)

/** Preview and confirmation use the same source+affected-memory stamp; cancellation never writes. */
class SourceChanges(private val repo:ProcessingRepository){
    private fun MemoryEvidence.touches(role:String,ids:Set<Long>) =
        source.characterId==role && source.turnId in ids ||
            image?.imageSource?.let{it.characterId==role && it.turnId in ids}==true

    private fun revise(db:SQLiteDatabase,id:Long,revision:Long,deleted:Boolean){
        db.insertWithOnConflict("message_state",null,ContentValues().apply{
            put("message_id",id);put("revision",revision);put("deleted",if(deleted)1 else 0)
        },SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun invalidate(db:SQLiteDatabase,m:StoredMemory,choice:SourceMemoryChoice,reviewId:String){
        if(choice==SourceMemoryChoice.INVALIDATE&&!m.manual&&!m.locked){
            repo.deleteMemoryStorage(db,m)
            return
        }
        val life=if(choice==SourceMemoryChoice.INVALIDATE&&!m.manual&&!m.locked)MemoryLife.RETRACTED else m.life
        // Evidence may already be invalid after KEEP; lifecycle changes still need a version.
        if(m.valid||life!=m.life)repo.saveMemory(db,m.copy(version=m.version+1,valid=false,life=life))
        if(m.locked||m.manual)repo.candidate(db,m.friendId,m.id,m,"来源已修改或撤回，请人工核对；保留原话快照。",reviewId)
    }

    private data class DeletionTarget(val id:Long,val body:String,val mine:Boolean,val revision:Long,val turn:String?,val source:Long?,
                                      val sourceRevision:Long,val state:String?)

    private data class DeletionSnapshot(val plan:ChatDeletion,val targets:List<DeletionTarget>,
                                        val candidates:List<ProcessingRepository.Candidate>)

    private fun deletionTargets(db:SQLiteDatabase,role:String,ids:Set<Long>):List<DeletionTarget> {
        require(ids.isNotEmpty())
        repo.store.memorySummary.requireEditable(role)
        val targets=ids.sorted().chunked(400).flatMap { chunk ->
            db.rawQuery("""SELECT m.id,m.body,m.mine,COALESCE(s.revision,1),t.id,t.user_message_id,t.source_revision,t.state
                FROM messages m LEFT JOIN message_state s ON s.message_id=m.id
                LEFT JOIN chat_turns t ON t.friend_id=m.friend_id AND m.id IN(t.user_message_id,t.assistant_message_id)
                WHERE m.friend_id=? AND COALESCE(s.deleted,0)=0 AND m.id IN(${chunk.joinToString(","){"?"}}) ORDER BY m.id""",
                (listOf(role)+chunk.map(Long::toString)).toTypedArray()).use{c->buildList{
                while(c.moveToNext())add(DeletionTarget(c.getLong(0),c.getString(1),c.getInt(2)!=0,c.getLong(3),c.getString(4),
                    c.getLong(5).takeUnless{c.isNull(5)},c.getLong(6),c.getString(7)))
            }}
        }
        rejectUnless(targets.size==ids.size,"SOURCE_CHANGED")
        rejectUnless(targets.none{it.state==TurnState.PENDING.name},"MESSAGE_REPLY_PENDING")
        return targets
    }

    private fun chatDeletion(db:SQLiteDatabase,role:String,ids:Set<Long>):DeletionSnapshot {
        val targets=deletionTargets(db,role,ids)
        val sourceIds=ids+targets.mapNotNull{it.source}
        val memories=repo.memories(db,role).filter{m->m.evidence.any{it.touches(role,sourceIds)}}
        val candidates=repo.candidates(db,role).filter{c->c.proposed.evidence.any{it.touches(role,sourceIds)}}
        val stamp=stableDigest(AppMutationGate.epoch().toString()+role+targets.joinToString{it.copy(body=stableDigest(it.body)).toString()}+
            memories.joinToString{it.json().toString()}+candidates.joinToString())
        return DeletionSnapshot(ChatDeletion(role,ids.toSet(),memories.filter{it.valid},stamp),targets,candidates)
    }

    private data class BubbleSnapshot(val target:DeletionTarget,val message:Message,val layout:String?) {
        fun edit(bubbles:Collection<ChatBubbleTarget>)=removeReplyBubbles(message,target.turn!=null || layout!=null,layout,bubbles)
        fun stamp(bubbles:List<ChatBubbleTarget>)=stableDigest(AppMutationGate.epoch().toString()+message.friendId+
            target.copy(body=stableDigest(target.body)).toString()+layout+message.sticker+message.stickerPosition+bubbles)
    }

    private data class BubblePlanEntry(val snapshot:BubbleSnapshot,val targets:List<ChatBubbleTarget>,val edit:ReplyBubbleEdit)
    private data class CombinedPlan(val plan:ChatDeletion,val whole:DeletionSnapshot?,val edits:List<BubblePlanEntry>)

    private fun bubbleSnapshot(db:SQLiteDatabase,role:String,id:Long):BubbleSnapshot {
        val target=deletionTargets(db,role,setOf(id)).single()
        val (sticker,position)=db.rawQuery("SELECT ${Stickers.snapshotColumns("st")},st.position FROM message_stickers st WHERE st.message_id=?",
            arrayOf(id.toString())).use{if(it.moveToFirst())Stickers.readSnapshot(it,0) to it.getInt(4) else null to 0}
        val layout=target.turn?.let {
            db.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf(OrderedChatReply.PREFIX+it))
                .use{cursor->if(cursor.moveToFirst())cursor.getString(0)else null}
        }
        val research = if (target.turn == null && !target.mine) researchId(db,id) else null
        return BubbleSnapshot(target,Message(id,role,target.body,target.mine,0,sticker=sticker,stickerPosition=position),
            layout ?: research?.let { ResearchDelivery.metadata(db,it)?.optString("layout") })
    }

    private fun researchId(db:SQLiteDatabase, message:Long):String? =
        db.rawQuery("SELECT id FROM research_tasks WHERE message_id=? AND state='done'", arrayOf(message.toString())).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun buildCombinedPlan(
        db:SQLiteDatabase,
        role:String,
        wholeIdsInput:Set<Long>,
        bubblesInput:List<ChatBubbleTarget>,
        selectedCount:Int
    ):CombinedPlan {
        require(wholeIdsInput.isNotEmpty() || bubblesInput.isNotEmpty())
        repo.store.memorySummary.requireEditable(role)
        val wholeIds=wholeIdsInput.toMutableSet()
        val edits=mutableListOf<BubblePlanEntry>()
        val grouped=bubblesInput.groupBy{it.id}.toSortedMap()
        for((id,rawTargets) in grouped){
            if(id in wholeIds) continue
            val sortedTargets=rawTargets.sortedWith(compareBy<ChatBubbleTarget>({it.index},{it.kind}))
            val snapshot=bubbleSnapshot(db,role,id)
            val edit=snapshot.edit(sortedTargets)
            if(edit==null) wholeIds+=id
            else edits+=BubblePlanEntry(snapshot,sortedTargets,edit)
        }
        val whole=if(wholeIds.isEmpty()) null else chatDeletion(db,role,wholeIds)
        val normalizedBubbles=edits.flatMap{it.targets}
        val stamp=stableDigest(buildString {
            append(AppMutationGate.epoch()).append('|').append(role).append('|')
            append(whole?.plan?.stamp.orEmpty()).append('|')
            edits.forEach { entry -> append(entry.snapshot.stamp(entry.targets)).append(';') }
        })
        val plan=ChatDeletion(
            role=role,
            ids=whole?.plan?.ids ?: emptySet(),
            memories=whole?.plan?.memories ?: emptyList(),
            stamp=stamp,
            bubbles=normalizedBubbles,
            selectedCount=selectedCount
        )
        return CombinedPlan(plan,whole,edits)
    }

    internal suspend fun previewChatDeletion(role:String,ids:Set<Long>)=repo.read{
        buildCombinedPlan(it,role,ids,emptyList(),ids.size).plan
    }

    internal suspend fun previewChatSelectionDeletion(role:String,selected:Set<ChatSelectionKey>)=repo.read{db->
        val wholeIds=selected.filter{it.isWhole}.mapTo(hashSetOf()){it.messageId}
        val bubbles=selected.mapNotNull{it.toBubbleTarget()}
        buildCombinedPlan(db,role,wholeIds,bubbles,selected.size).plan
    }

    internal suspend fun previewChatBubbleDeletion(message:Message,index:Int,kind:String,layout:String?)=repo.read{db->
        val snapshot=bubbleSnapshot(db,message.friendId,message.id)
        val current=snapshot.message
        rejectUnless(current.text==message.text && current.mine==message.mine && current.sticker==message.sticker &&
            current.stickerPosition==message.stickerPosition && snapshot.layout==layout,"SOURCE_CHANGED")
        val bubble=ChatBubbleTarget(message.id,index,kind)
        buildCombinedPlan(db,message.friendId,emptySet(),listOf(bubble),1).plan
    }

    private fun applyBubbleEdit(
        db:SQLiteDatabase,
        role:String,
        entry:BubblePlanEntry,
        userSource:SourceDialogue?,
        wholeTurnIds:Set<String>,
        wholeSourceIds:Set<Long>
    ):Boolean {
        val current=entry.snapshot
        val edit=entry.edit
        val target=current.target
        val args=arrayOf(target.id.toString(),role)
        db.update("messages",ContentValues().apply{put("body",edit.body)},"id=? AND friend_id=?",args)
        val removedSticker=edit.stickerPosition==null && current.message.sticker!=null
        if(removedSticker)db.delete("message_stickers","message_id=? AND friend_id=?",args)
        else edit.stickerPosition?.let { position ->
            db.update("message_stickers",ContentValues().apply{put("position",position)},"message_id=? AND friend_id=?",args)
        }
        revise(db,target.id,target.revision+1,deleted=false)
        target.turn?.let { turn ->
            if(turn !in wholeTurnIds) db.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(turn))
            val key=OrderedChatReply.PREFIX+turn
            if(edit.layout==null)db.delete("preferences","key=?",arrayOf(key))
            else db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)",arrayOf(key,edit.layout))
            edit.keptOldIndices?.let { kept ->
                val remapped=AssistantReplyQuotes.remapAfterDelete(AssistantReplyQuotes.read(db,turn),kept)
                AssistantReplyQuotes.save(db,turn,remapped)
            }
        }
        if (target.turn == null && current.layout != null) researchId(db, target.id)?.let { id ->
            ResearchDelivery.write(db, id, edit.layout?.let { org.json.JSONObject().put("layout", it).toString() })
            db.execSQL("UPDATE research_tasks SET answer=? WHERE id=?", arrayOf(edit.body, id))
        }
        val ids=setOfNotNull(target.source,target.id)
        ids.forEach{db.delete("companion_vectors","role=? AND source_id=?",arrayOf(role,it.toString()))}
        HistoryReasoningIndex.invalidateMessages(db,role,ids)
        target.source?.let{ChatToolJournal.scrubRetractedBySources(db,role,listOf(it))}
        target.source?.takeIf{it !in wholeSourceIds}?.let { id ->
            db.execSQL("""INSERT OR IGNORE INTO memory_retired(friend_id,source_user_id,source_version,batch_id)
                SELECT friend_id,source_user_id,source_version+1,batch_id FROM memory_retired WHERE friend_id=? AND source_user_id=? AND source_version=?""",
                arrayOf<Any>(role,id,target.sourceRevision))
            keepUserEvidence(db,SourceRef(role,id,target.sourceRevision),userSource,"chat-bubble-${target.id}-${target.revision+1}")
        }
        return removedSticker
    }

    private fun keepUserEvidence(db:SQLiteDatabase,old:SourceRef,source:SourceDialogue?,reviewPrefix:String) {
        val ids=setOf(old.turnId)
        val next=old.copy(version=old.version+1)
        fun rebind(proof:List<MemoryEvidence>):List<MemoryEvidence>? = proof.map { evidence ->
            if(!evidence.touches(old.characterId,ids)) evidence
            else if(source?.source==old && evidence.source==old && evidence.side=="user" && evidence.image==null &&
                evidence.snapshot==source.user.text && evidence.quote.isNotBlank() && evidence.quote in evidence.snapshot &&
                evidence.sourceAt==source.user.created && evidence.zone==source.zone) evidence.copy(source=next)
            else return null
        }
        val versions=mutableMapOf<String,Int>()
        val invalidated=mutableListOf<StoredMemory>()
        for(memory in repo.memories(db,old.characterId).filter{it.valid && it.evidence.any{e->e.touches(old.characterId,ids)}}){
            val evidence=rebind(memory.evidence)
            if(evidence!=null){
                repo.saveMemory(db,memory.copy(version=memory.version+1,valid=true,evidence=evidence))
                versions[memory.id]=memory.version
            } else {
                invalidated+=memory
            }
        }
        for(candidate in repo.candidates(db,old.characterId)){
            val proof=candidate.proposed.evidence
            val touched=proof.any{it.touches(old.characterId,ids)}
            val targetVersion=candidate.targetId?.let { versions[it] }?.takeIf { it==candidate.targetVersion }
            if(!touched && targetVersion==null)continue
            val rebound=if(touched)rebind(proof) else proof
            if(rebound==null){repo.invalidateCandidate(db,old.characterId,candidate.id);continue}
            val args=arrayOf(candidate.id,old.characterId)
            val json=db.rawQuery("SELECT json FROM memory_candidates WHERE id=? AND friend_id=?",args)
                .use{check(it.moveToFirst());org.json.JSONObject(it.getString(0))}
            json.put("proposed",candidate.proposed.copy(evidence=rebound).json())
            if(targetVersion!=null)json.put("targetVersion",targetVersion+1)
            db.update("memory_candidates",ContentValues().apply{put("json",json.toString())},"id=? AND friend_id=?",args)
        }
        invalidated.forEach{memory->invalidate(db,memory,SourceMemoryChoice.KEEP,"$reviewPrefix-${memory.id}")}
    }

    private data class BatchTurn(val id:String,val userId:Long,val state:String,val sourceRevision:Long)

    private fun regenerationBoundary(db:SQLiteDatabase,role:String,turn:ChatTurn):List<BatchTurn> {
        // Regeneration requires the durable merged-send boundary saved by this build; old packages never guess it.
        val raw=db.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf(ReplyDelay.BATCH_PREFIX+turn.id)).use{if(it.moveToFirst())it.getString(0) else null}
        val start=raw?.trim()?.toLongOrNull()?:throw ProcessingRejected("LEGACY_BATCH_UNKNOWN","旧版记录没有合并连发边界，请重新发送这条原话")
        rejectUnless(start in 1..turn.userMessageId,"LEGACY_BATCH_UNKNOWN")
        val rows=db.rawQuery("SELECT id,user_message_id,state,source_revision FROM chat_turns WHERE friend_id=? AND user_message_id>=? AND user_message_id<=? ORDER BY user_message_id",arrayOf(role,start.toString(),turn.userMessageId.toString())).use{c->buildList{while(c.moveToNext())add(BatchTurn(c.getString(0),c.getLong(1),c.getString(2),c.getLong(3)))}}
        rejectUnless(rows.isNotEmpty()&&rows.first().userId==start&&rows.last().id==turn.id,"SOURCE_CHANGED")
        for(b in rows){
            rejectUnless(b.state!="PENDING","MESSAGE_REPLY_PENDING")
            val msg=db.rawQuery("SELECT m.friend_id,m.mine,COALESCE(s.deleted,0) FROM messages m LEFT JOIN message_state s ON s.message_id=m.id WHERE m.id=?",arrayOf(b.userId.toString())).use{if(it.moveToFirst())Triple(it.getString(0),it.getInt(1),it.getInt(2))else null}?:throw ProcessingRejected("SOURCE_CHANGED")
            rejectUnless(msg.first==role&&msg.second==1&&msg.third==0,"SOURCE_CHANGED")
        }
        return rows
    }

    private fun regenerationVoiceKeys(db:SQLiteDatabase,role:String,turn:ChatTurn,body:String,layout:String?,researchMessageIds:List<Long>):List<String> {
        val keys=linkedSetOf<String>()
        fun addTurn(turnId:String,attempt:Int,text:String,replyLayout:String?){
            val t=ChatTurn(turnId,role,turn.userMessageId,if(turnId.startsWith("research-"))null else turn.assistantMessageId,TurnState.COMPLETED,attempt,"",null,replyLayout=replyLayout)
            OrderedChatReply.decode(text,replyLayout)?.forEachIndexed { index,part -> if(part.voice)keys+=OrderedChatReply.audioKey(t,text,index,part) }
            keys+=ChatVoiceDelivery.key(role,turnId,attempt,text)
        }
        addTurn(turn.id,turn.attempt,body,layout)
        for(messageId in researchMessageIds){
            val row=db.rawQuery("""SELECT r.id,r.revision,r.attempt,m.body,p.value FROM research_tasks r
                JOIN messages m ON m.id=r.message_id
                LEFT JOIN preferences p ON p.key=?||r.id
                WHERE r.message_id=? AND r.friend_id=? AND r.state='done'""",arrayOf(ResearchDelivery.PREFIX,messageId.toString(),role)).use{
                if(it.moveToFirst())QuadText(it.getString(0),it.getLong(1),it.getInt(2),it.getString(3),if(it.isNull(4))null else it.getString(4))else null
            }?:continue
            val layout=runCatching{org.json.JSONObject(row.extra.orEmpty()).optString("layout").takeIf{it.isNotBlank()}}.getOrNull()
            addTurn("research-${row.id}",row.attempt,row.body,layout)
        }
        return keys.toList()
    }
    private data class QuadText(val id:String,val revision:Long,val attempt:Int,val body:String,val extra:String?)

    private fun buildRegenerationPreview(db:SQLiteDatabase,message:Message,expectedEpoch:Long):RegenerationPreview {
        val role=message.friendId
        rejectUnless(db.rawQuery("SELECT 1 FROM friends WHERE id=?",arrayOf(role)).use{it.moveToFirst()},"STALE_TASK")
        val latestId=db.rawQuery("SELECT id FROM chat_turns WHERE friend_id=? ORDER BY user_message_id DESC LIMIT 1",arrayOf(role)).use{if(it.moveToFirst())it.getString(0)else null}?:throw ProcessingRejected("SOURCE_CHANGED")
        val turn=ChatLedger(repo.store).turnById(db,latestId)?:throw ProcessingRejected("SOURCE_CHANGED")
        rejectUnless(turn.state==TurnState.COMPLETED&&turn.assistantMessageId!=null,"SOURCE_CHANGED")
        if(message.mine)rejectUnless(turn.userMessageId==message.id,"STALE_TASK")
        else rejectUnless(turn.assistantMessageId==message.id,"STALE_TASK")
        val sourceRevision=db.rawQuery("SELECT source_revision FROM chat_turns WHERE id=?",arrayOf(turn.id)).use{if(it.moveToFirst())it.getLong(0)else throw ProcessingRejected("SOURCE_CHANGED")}
        val user=db.rawQuery("SELECT m.friend_id,m.mine,m.body,COALESCE(s.deleted,0) FROM messages m LEFT JOIN message_state s ON s.message_id=m.id WHERE m.id=?",arrayOf(turn.userMessageId.toString())).use{if(it.moveToFirst())Triple(it.getString(0),it.getInt(1),it.getInt(3))else null}
        rejectUnless(user!=null&&user.first==role&&user.second==1&&user.third==0,"SOURCE_CHANGED")
        val assistantId=requireNotNull(turn.assistantMessageId)
        val assistant=db.rawQuery("SELECT m.friend_id,m.mine,m.body,COALESCE(s.deleted,0) FROM messages m LEFT JOIN message_state s ON s.message_id=m.id WHERE m.id=?",arrayOf(assistantId.toString())).use{if(it.moveToFirst())Triple(it.getString(0),it.getInt(1),it.getInt(3)) to it.getString(2) else null}
        rejectUnless(assistant!=null&&assistant.first.first==role&&assistant.first.second==0&&assistant.first.third==0,"SOURCE_CHANGED")
        val assistantBody=requireNotNull(assistant).second
        val layout=db.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf(OrderedChatReply.PREFIX+turn.id)).use{if(it.moveToFirst())it.getString(0)else null}
        if(layout!=null)rejectUnless(OrderedChatReply.decode(assistantBody,layout)!=null,"SOURCE_CHANGED")
        val cursor=repo.cursor(db,role)
        val retired=db.rawQuery("SELECT 1 FROM memory_retired WHERE friend_id=? AND source_user_id=? AND source_version=?",arrayOf(role,turn.userMessageId.toString(),sourceRevision.toString())).use{it.moveToFirst()}
        rejectUnless(!retired&&!SourceRef(role,turn.userMessageId,sourceRevision).coveredByCursor(cursor),"SOURCE_RETIRED")
        rejectUnless(MemoryBatchRepository(repo).reviews(db,role).none{!it.acknowledged},"BATCH_REVIEW_REQUIRED")
        val batch=regenerationBoundary(db,role,turn)
        val batchTurnIds=batch.map{it.id}
        val batchUserIds=batch.map{it.userId}
        val researchIds=db.rawQuery("SELECT message_id FROM research_tasks WHERE friend_id=? AND turn_id=? AND message_id IS NOT NULL AND message_id<>?",arrayOf(role,turn.id,assistantId.toString())).use{c->buildList{while(c.moveToNext())add(c.getLong(0))}}
        val followupIds=if(batchUserIds.isEmpty())emptyList() else {
            val marks=batchUserIds.joinToString(","){"?"}
            db.rawQuery("SELECT DISTINCT r.message_id FROM companion_receipts r JOIN companion_opportunities o ON o.id=r.opportunity_id WHERE r.role=? AND o.kind='followup' AND o.source_id IN ($marks) AND r.message_id<>?",arrayOf(role)+batchUserIds.map{it.toString()}+assistantId.toString()).use{c->buildList{while(c.moveToNext())add(c.getLong(0))}}
        }
        val sourceIds=batchUserIds.toSet()
        val memories=repo.memories(db,role).filter{it.valid&&it.evidence.any{e->e.touches(role,sourceIds)}}
        val candidates=repo.candidates(db,role).filter{c->c.proposed.evidence.any{e->e.touches(role,sourceIds)}}
        val voiceKeys=regenerationVoiceKeys(db,role,turn,assistantBody,layout,researchIds)
        val stamp=stableDigest(listOf(expectedEpoch.toString(),role,turn.id,turn.userMessageId.toString(),assistantId.toString(),turn.attempt.toString(),sourceRevision.toString(),assistantBody,layout.orEmpty(),batch.joinToString(","){"${it.id}:${it.userId}:${it.state}:${it.sourceRevision}"},researchIds.sorted().joinToString(","),followupIds.sorted().joinToString(","),memories.joinToString("|"){"${it.id}@${it.version}"},candidates.joinToString("|"){it.id},voiceKeys.joinToString("|")).joinToString("\u0000"))
        return RegenerationPreview(role,turn,assistantId,assistantBody,layout,batch.first().userId,batchTurnIds,batchUserIds,researchIds,followupIds,memories,candidates,sourceRevision,expectedEpoch,voiceKeys,stamp)
    }

    internal suspend fun previewRegeneration(message:Message):RegenerationPreview=repo.read{db->
        repo.store.memorySummary.requireEditable(message.friendId)
        buildRegenerationPreview(db,message,AppMutationGate.dataEpoch())
    }

    internal suspend fun confirmRegeneration(preview:RegenerationPreview,retractMemories:Boolean,currentConfigId:String,expectedEpoch:Long=preview.expectedEpoch):RegenerationResult=repo.txData{db->
        rejectUnless(currentConfigId.isNotBlank(),"MISSING_CONFIG")
        rejectUnless(AppMutationGate.dataEpoch()==expectedEpoch&&expectedEpoch==preview.expectedEpoch,"SOURCE_CHANGED")
        repo.store.memorySummary.requireEditable(preview.role)
        val fresh=buildRegenerationPreview(db,Message(preview.turn.assistantMessageId!!,preview.role,"",false,0),preview.expectedEpoch)
        rejectUnless(fresh.stamp==preview.stamp,"SOURCE_CHANGED")
        val role=preview.role;val turn=preview.turn;val assistantId=preview.assistantMessageId
        val affectedIds=setOf(assistantId)+fresh.linkedMessageIds
        fun softDelete(id:Long){
            val next=db.rawQuery("SELECT COALESCE(MAX(revision),1) FROM message_state WHERE message_id=?",arrayOf(id.toString())).use{if(it.moveToFirst())it.getLong(0)else 1L}+1L
            db.insertWithOnConflict("message_state",null,ContentValues().apply{put("message_id",id);put("revision",next);put("deleted",1)},SQLiteDatabase.CONFLICT_REPLACE)
        }
        affectedIds.forEach(::softDelete)
        for(ids in affectedIds.toList().chunked(400)){
            val marks=ids.joinToString(","){"?"}
            db.delete("message_stickers","message_id IN ($marks)",ids.map{it.toString()}.toTypedArray())
            db.delete("message_reasoning","message_id IN ($marks)",ids.map{it.toString()}.toTypedArray())
            db.delete("companion_receipts","message_id IN ($marks)",ids.map{it.toString()}.toTypedArray())
        }
        val pillAnchors=(fresh.batchUserMessageIds+affectedIds.toList()).distinct()
        for(ids in pillAnchors.chunked(400))db.delete("chat_memory_pills","friend_id=? AND after_message_id IN (${ids.joinToString(","){"?"}})",arrayOf(role)+ids.map{it.toString()})
        if(fresh.batchUserMessageIds.isNotEmpty()){
            val marks=fresh.batchUserMessageIds.joinToString(","){"?"}
            db.execSQL("UPDATE companion_opportunities SET state='cancelled',owner='' WHERE role=? AND kind='followup' AND source_id IN ($marks) AND state IN ('queued','running')",arrayOf(role)+fresh.batchUserMessageIds.map{it.toString()})
        }
        val removedKeys=listOf(OrderedChatReply.PREFIX+turn.id,AssistantReplyQuotes.key(turn.id),ChatToolJournal.key(turn.id),ChatLedger.PARTIAL_REASONING_PREFIX+turn.id,ChatLedger.ERROR_PREFIX+turn.id,ChatLedger.ERROR_META_PREFIX+turn.id)
        removedKeys.chunked(400).forEach{part->db.delete("preferences","key IN (${part.joinToString(","){"?"}})",part.toTypedArray())}
        ChatToolJournal.scrubRetractedBySources(db,role,fresh.batchUserMessageIds)
        ChatToolJournal.scrubRetractedDetails(db,listOf(turn.id),role)
        HistoryReasoningIndex.invalidateMessages(db,role,affectedIds)
        ImageGenJobs.invalidateByTurn(db,turn.id)
        ImageGenJobs.invalidateBySource(db,role,fresh.batchUserMessageIds.toSet())
        ImageGenJobs.clearDescAndSourceByUserMessages(db,role,fresh.batchUserMessageIds.toSet())
        affectedIds.forEach{ImageGenJobs.cleanupAssistantImage(db,role,it)}
        (fresh.batchTurnIds+turn.id).distinct().forEach{id->db.delete("preferences","key=?",arrayOf(ReplyAccountingQueue.readsKey(id)))}
        fresh.candidates.forEach{repo.invalidateCandidate(db,role,it.id)}
        val choice=if(retractMemories)SourceMemoryChoice.INVALIDATE else SourceMemoryChoice.KEEP
        fresh.memories.forEach{m->invalidate(db,m,choice,"chat-regenerate-${turn.id}-${fresh.sourceRevision+1}-${m.id}")}
        (fresh.batchUserMessageIds+affectedIds.toList()).distinct().forEach{id->
            db.delete("companion_vectors","role=? AND source_id=?",arrayOf(role,id.toString()))
        }
        val updated=db.update("chat_turns",ContentValues().apply{
            put("config_id",currentConfigId)
            putNull("assistant_message_id");put("state",TurnState.PENDING.name);put("attempt",turn.attempt+1)
            put("source_revision",fresh.sourceRevision+1);putNull("error_code");put("owner_session",ChatLedger.processSession)
        },"id=? AND friend_id=? AND state='COMPLETED' AND attempt=? AND source_revision=? AND assistant_message_id=?",arrayOf(turn.id,role,turn.attempt.toString(),fresh.sourceRevision.toString(),assistantId.toString()))
        rejectUnless(updated==1,"SOURCE_CHANGED")
        db.delete("received_chat_replies","turn_id=?",arrayOf(turn.id))
        ReplyAccountingQueue.enqueue(db,turn.id)
        CompanionRepository.bump(db,role,keepAppointments=false,sourceOnly=true)
        CompanionRepository(repo.store).relationship(db,role)
        val next=ChatLedger(repo.store).turnById(db,turn.id)?:throw ProcessingRejected("SOURCE_CHANGED")
        RegenerationResult(next,fresh.affectedMessageIds,fresh.oldVoiceKeys)
    }

    internal suspend fun confirmChatDeletion(plan:ChatDeletion,deleteMemories:Boolean):Boolean=repo.txData{db->
        val role=plan.role
        val current=buildCombinedPlan(db,role,plan.ids,plan.bubbles,plan.selectedCount)
        rejectUnless(current.plan.stamp==plan.stamp && current.plan.ids==plan.ids && current.plan.bubbles==plan.bubbles,"SOURCE_CHANGED")
        val userSources=current.edits.associate { entry ->
            val sid=entry.snapshot.target.source
            entry.snapshot.target.id to sid?.let { id -> repo.sources(db,role,id-1,id).singleOrNull() }
        }
        val wholeTargets=current.whole?.targets.orEmpty()
        val wholeTurnIds=wholeTargets.mapNotNull{it.turn}.toSet()
        val wholeSourceIds=plan.ids + wholeTargets.mapNotNull{it.source}
        current.whole?.let { whole ->
            wholeTargets.forEach{target->
                revise(db,target.id,target.revision+1,deleted=true)
                target.source?.let { sourceId ->
                    db.execSQL("""INSERT OR IGNORE INTO memory_retired(friend_id,source_user_id,source_version,batch_id)
                        SELECT friend_id,source_user_id,source_version+1,batch_id FROM memory_retired WHERE friend_id=? AND source_user_id=? AND source_version=?""",
                        arrayOf<Any>(role,sourceId,target.sourceRevision))
                }
            }
            wholeTurnIds.forEach{
                db.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(it))
            }
            if(wholeTurnIds.isNotEmpty())ChatToolJournal.scrubRetractedDetails(db,wholeTurnIds,role)
            wholeSourceIds.forEach{
                db.delete("companion_vectors","role=? AND source_id=?",arrayOf(role,it.toString()))
            }
            whole.candidates.forEach{repo.invalidateCandidate(db,role,it.id)}
            val choice=if(deleteMemories)SourceMemoryChoice.INVALIDATE else SourceMemoryChoice.KEEP
            whole.plan.memories.forEach{m->invalidate(db,m,choice,"chat-delete-${plan.stamp}-${m.id}")}
        }
        var removedSticker=false
        for(entry in current.edits){
            if(applyBubbleEdit(db,role,entry,userSources[entry.snapshot.target.id],wholeTurnIds,wholeSourceIds)) removedSticker=true
        }
        if(wholeSourceIds.isNotEmpty())ChatToolJournal.scrubRetractedBySources(db,role,wholeSourceIds)
        if(wholeTargets.isNotEmpty()||current.edits.isNotEmpty())HistoryReasoningIndex.clearRole(db,role)
        wholeTargets.filter{!it.mine}.forEach{ImageGenJobs.cleanupAssistantImage(db,role,it.id)}
        wholeTurnIds.forEach{ImageGenJobs.invalidateByTurn(db,it)}
        if(wholeSourceIds.isNotEmpty()){
            ImageGenJobs.invalidateBySource(db,role,wholeSourceIds)
            ImageGenJobs.clearDescAndSourceByUserMessages(db,role,wholeSourceIds)
        }
        CompanionRepository.bump(db,role)
        CompanionRepository(repo.store).relationship(db,role)
        removedSticker
    }

    private fun preview(
        db:SQLiteDatabase,friendId:String,turnId:Long,side:String,text:String,retract:Boolean,
        expectedVersion:Long?=null,expectedRequestId:String?=null,expectedTargetMessageId:Long?=null,
    ):SourceImpact {
        require(side in setOf("user","assistant"))
        val source=repo.sourceByTurnId(db,friendId,turnId)?:throw ProcessingRejected("SOURCE_CHANGED")
        rejectUnless(side=="user"||source.assistant!=null,"SOURCE_CHANGED")
        if(expectedVersion!=null)rejectUnless(source.source.version==expectedVersion,"SOURCE_CHANGED")
        if(expectedRequestId!=null)rejectUnless(source.requestId==expectedRequestId,"SOURCE_CHANGED")
        val targetMsgId=if(side=="user")source.user.id else requireNotNull(source.assistant).id
        if(expectedTargetMessageId!=null)rejectUnless(targetMsgId==expectedTargetMessageId,"SOURCE_CHANGED")
        val existingLen=if(side=="user")source.user.text.length else requireNotNull(source.assistant).text.length
        val maxLen=maxOf(8000,existingLen)
        require(retract||(text.isNotBlank()&&text.length<=maxLen))
        val sources=setOf(turnId)
        val affected=repo.memories(db,friendId).filter{m->m.evidence.any{it.touches(friendId,sources)}}
        val candidates=repo.candidates(db,friendId).filter{c->c.proposed.evidence.any{it.touches(friendId,sources)}}
        val stamp=stableDigest(source.json().toString()+affected.joinToString{it.json().toString()}+candidates.joinToString{it.toString()})
        return SourceImpact(source,side,text,retract,affected,candidates,stamp)
    }
    suspend fun preview(
        friendId:String,turnId:Long,side:String,text:String,retract:Boolean,
        expectedVersion:Long?=null,expectedRequestId:String?=null,expectedTargetMessageId:Long?=null,
    )=repo.read{preview(it,friendId,turnId,side,text,retract,expectedVersion,expectedRequestId,expectedTargetMessageId)}
    suspend fun confirm(impact:SourceImpact)=repo.txData{db->
        repo.store.memorySummary.requireEditable(impact.dialogue.source.characterId)
        val old=impact.dialogue
        val message=if(impact.side=="user")old.user else requireNotNull(old.assistant)
        val check=preview(db,old.source.characterId,old.source.turnId,impact.side,impact.text,impact.retract,
            expectedVersion=old.source.version,expectedRequestId=old.requestId,expectedTargetMessageId=message.id)
        rejectUnless(check.stamp==impact.stamp,"SOURCE_CHANGED")
        val revision=db.rawQuery("SELECT revision FROM message_state WHERE message_id=?",arrayOf(message.id.toString())).use {
            if(it.moveToFirst())it.getLong(0)+1 else 2L
        }
        val body=if(impact.retract)message.text else impact.text
        db.update("messages",ContentValues().apply{put("body",body)},"id=? AND friend_id=?",arrayOf(message.id.toString(),old.source.characterId))
        revise(db,message.id,revision,deleted=impact.retract)
        db.execSQL("""INSERT OR IGNORE INTO memory_retired(friend_id,source_user_id,source_version,batch_id)
            SELECT friend_id,source_user_id,source_version+1,batch_id FROM memory_retired WHERE friend_id=? AND source_user_id=? AND source_version=?""",
            arrayOf<Any>(old.source.characterId,old.source.turnId,old.source.version))
        db.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(old.requestId))
        if(impact.retract)ChatToolJournal.scrubRetractedDetails(db,listOf(old.requestId),old.source.characterId)
        ChatToolJournal.scrubRetractedBySources(db,old.source.characterId,listOf(old.source.turnId))
        HistoryReasoningIndex.clearRole(db,old.source.characterId)
        ImageGenJobs.invalidateBySource(db,old.source.characterId,setOf(old.source.turnId))
        ImageGenJobs.clearDescAndSourceByUserMessages(db,old.source.characterId,setOf(old.source.turnId))
        CompanionRepository.bump(db,old.source.characterId)
        db.execSQL("DELETE FROM companion_vectors WHERE role=? AND source_id=?",arrayOf<Any>(old.source.characterId,old.source.turnId))
        check.candidates.forEach{repo.invalidateCandidate(db,old.source.characterId,it.id)}
        check.memories.forEach{m->invalidate(db,m,impact.choice,"source-${message.id}-$revision-${m.id}")}
        CompanionRepository(repo.store).relationship(db,old.source.characterId);Unit
    }
}
