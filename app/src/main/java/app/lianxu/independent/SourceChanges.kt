package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

enum class SourceMemoryChoice { KEEP, INVALIDATE }

data class SourceImpact(val dialogue:SourceDialogue,val side:String,val text:String,val retract:Boolean,val memories:List<StoredMemory>,val candidates:List<ProcessingRepository.Candidate>,val stamp:String,val choice:SourceMemoryChoice=SourceMemoryChoice.KEEP)

internal data class ChatBubbleTarget(val id:Long,val index:Int,val kind:String)
internal data class ChatDeletion(val role:String,val ids:Set<Long>,val memories:List<StoredMemory>,val stamp:String,val bubble:ChatBubbleTarget?=null)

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

    internal suspend fun previewChatDeletion(role:String,ids:Set<Long>)=repo.read{chatDeletion(it,role,ids).plan}

    private data class BubbleSnapshot(val target:DeletionTarget,val message:Message,val layout:String?) {
        fun edit(bubble:ChatBubbleTarget)=removeReplyBubble(message,target.turn!=null,layout,bubble.index,bubble.kind)
        fun stamp(bubble:ChatBubbleTarget)=stableDigest(AppMutationGate.epoch().toString()+message.friendId+
            target.copy(body=stableDigest(target.body)).toString()+layout+message.sticker+message.stickerPosition+bubble)
    }

    private fun bubbleSnapshot(db:SQLiteDatabase,role:String,id:Long):BubbleSnapshot {
        val target=deletionTargets(db,role,setOf(id)).single()
        val (sticker,position)=db.rawQuery("SELECT ${Stickers.snapshotColumns("st")},st.position FROM message_stickers st WHERE st.message_id=?",
            arrayOf(id.toString())).use{if(it.moveToFirst())Stickers.readSnapshot(it,0) to it.getInt(4) else null to 0}
        val layout=target.turn?.let {
            db.rawQuery("SELECT value FROM preferences WHERE key=?",arrayOf(OrderedChatReply.PREFIX+it))
                .use{cursor->if(cursor.moveToFirst())cursor.getString(0)else null}
        }
        return BubbleSnapshot(target,Message(id,role,target.body,target.mine,0,sticker=sticker,stickerPosition=position),layout)
    }

    internal suspend fun previewChatBubbleDeletion(message:Message,index:Int,kind:String,layout:String?)=repo.read{db->
        val snapshot=bubbleSnapshot(db,message.friendId,message.id)
        val current=snapshot.message
        rejectUnless(current.text==message.text && current.mine==message.mine && current.sticker==message.sticker &&
            current.stickerPosition==message.stickerPosition && snapshot.layout==layout,"SOURCE_CHANGED")
        val bubble=ChatBubbleTarget(message.id,index,kind)
        if(snapshot.edit(bubble)==null)chatDeletion(db,message.friendId,setOf(message.id)).plan
        else ChatDeletion(message.friendId,setOf(message.id),emptyList(),snapshot.stamp(bubble),bubble)
    }

    private fun deleteBubble(db:SQLiteDatabase,plan:ChatDeletion,bubble:ChatBubbleTarget):Boolean {
        val current=bubbleSnapshot(db,plan.role,bubble.id)
        rejectUnless(current.stamp(bubble)==plan.stamp,"SOURCE_CHANGED")
        val edit=current.edit(bubble)?:throw ProcessingRejected("SOURCE_CHANGED")
        val args=arrayOf(bubble.id.toString(),plan.role)
        val target=current.target
        val userSource=target.source?.let { id->repo.sources(db,plan.role,id-1,id).singleOrNull() }
        db.update("messages",ContentValues().apply{put("body",edit.body)},"id=? AND friend_id=?",args)
        val removedSticker=edit.stickerPosition==null && current.message.sticker!=null
        if(removedSticker)db.delete("message_stickers","message_id=? AND friend_id=?",args)
        else edit.stickerPosition?.let { position ->
            db.update("message_stickers",ContentValues().apply{put("position",position)},"message_id=? AND friend_id=?",args)
        }
        revise(db,bubble.id,target.revision+1,deleted=false)
        target.turn?.let { turn ->
            db.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(turn))
            val key=OrderedChatReply.PREFIX+turn
            if(edit.layout==null)db.delete("preferences","key=?",arrayOf(key))
            else db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)",arrayOf(key,edit.layout))
        }
        val ids=setOfNotNull(target.source,bubble.id)
        ids.forEach{db.delete("companion_vectors","role=? AND source_id=?",arrayOf(plan.role,it.toString()))}
        target.source?.let { id ->
            db.execSQL("""INSERT OR IGNORE INTO memory_retired(friend_id,source_user_id,source_version,batch_id)
                SELECT friend_id,source_user_id,source_version+1,batch_id FROM memory_retired WHERE friend_id=? AND source_user_id=? AND source_version=?""",
                arrayOf<Any>(plan.role,id,target.sourceRevision))
            keepUserEvidence(db,SourceRef(plan.role,id,target.sourceRevision),userSource)
        }
        CompanionRepository.bump(db,plan.role)
        CompanionRepository(repo.store).relationship(db,plan.role)
        return removedSticker
    }

    private fun keepUserEvidence(db:SQLiteDatabase,old:SourceRef,source:SourceDialogue?) {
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
        for(memory in repo.memories(db,old.characterId).filter{it.valid && it.evidence.any{e->e.touches(old.characterId,ids)}}){
            val evidence=rebind(memory.evidence)
            repo.saveMemory(db,memory.copy(version=memory.version+1,valid=evidence!=null,evidence=evidence?:memory.evidence))
            if(evidence!=null)versions[memory.id]=memory.version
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
    }

    internal suspend fun confirmChatDeletion(plan:ChatDeletion,deleteMemories:Boolean):Boolean=repo.tx{db->
        plan.bubble?.let{return@tx deleteBubble(db,plan,it)}
        val current=chatDeletion(db,plan.role,plan.ids)
        rejectUnless(current.plan.stamp==plan.stamp,"SOURCE_CHANGED")
        val role=plan.role
        val targets=current.targets
        targets.forEach{revise(db,it.id,it.revision+1,deleted=true)}
        targets.mapNotNull{it.turn}.distinct().forEach{
            db.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(it))
        }
        (plan.ids+targets.mapNotNull{it.source}).forEach{
            db.delete("companion_vectors","role=? AND source_id=?",arrayOf(role,it.toString()))
        }
        CompanionRepository.bump(db,role)
        current.candidates.forEach{repo.invalidateCandidate(db,role,it.id)}
        val choice=if(deleteMemories)SourceMemoryChoice.INVALIDATE else SourceMemoryChoice.KEEP
        current.plan.memories.forEach{m->invalidate(db,m,choice,"chat-delete-${plan.stamp}-${m.id}")}
        CompanionRepository(repo.store).relationship(db,role)
        false
    }

    private fun preview(db:SQLiteDatabase,friendId:String,turnId:Long,side:String,text:String,retract:Boolean):SourceImpact {
        require(side in setOf("user","assistant"));require(retract||text.isNotBlank()&&text.length<=8000)
        val source=repo.sources(db,friendId).firstOrNull{it.source.turnId==turnId}?:throw ProcessingRejected("SOURCE_CHANGED")
        rejectUnless(side=="user"||source.assistant!=null,"SOURCE_CHANGED")
        val sources=setOf(turnId)
        val affected=repo.memories(db,friendId).filter{m->m.evidence.any{it.touches(friendId,sources)}}
        val candidates=repo.candidates(db,friendId).filter{c->c.proposed.evidence.any{it.touches(friendId,sources)}}
        val stamp=stableDigest(source.json().toString()+affected.joinToString{it.json().toString()}+candidates.joinToString{it.toString()})
        return SourceImpact(source,side,text,retract,affected,candidates,stamp)
    }
    suspend fun preview(friendId:String,turnId:Long,side:String,text:String,retract:Boolean)=repo.read{preview(it,friendId,turnId,side,text,retract)}
    suspend fun confirm(impact:SourceImpact)=repo.tx{db->
        repo.store.memorySummary.requireEditable(impact.dialogue.source.characterId)
        val old=impact.dialogue;val check=preview(db,old.source.characterId,old.source.turnId,impact.side,impact.text,impact.retract)
        rejectUnless(check.stamp==impact.stamp,"SOURCE_CHANGED")
        val message=if(impact.side=="user")old.user else requireNotNull(old.assistant)
        val revision=db.rawQuery("SELECT revision FROM message_state WHERE message_id=?",arrayOf(message.id.toString())).use {
            if(it.moveToFirst())it.getLong(0)+1 else 2L
        }
        val body=if(impact.retract)message.text else impact.text
        db.update("messages",ContentValues().apply{put("body",body)},"id=? AND friend_id=?",arrayOf(message.id.toString(),old.source.characterId))
        revise(db,message.id,revision,deleted=impact.retract)
        db.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?",arrayOf(old.requestId))
        CompanionRepository.bump(db,old.source.characterId)
        db.execSQL("DELETE FROM companion_vectors WHERE role=? AND source_id=?",arrayOf<Any>(old.source.characterId,old.source.turnId))
        impact.candidates.forEach{repo.invalidateCandidate(db,old.source.characterId,it.id)}
        impact.memories.forEach{m->invalidate(db,m,impact.choice,"source-${message.id}-$revision-${m.id}")}
        CompanionRepository(repo.store).relationship(db,old.source.characterId);Unit
    }
}
