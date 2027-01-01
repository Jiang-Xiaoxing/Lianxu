package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

internal fun deletedOperationJson(raw:String)=JSONObject().put("op",JSONObject(raw).getString("op")).toString()

internal fun deletedText(text:String)=Normalizer.normalize(text,Normalizer.Form.NFKC).trim().replace('。','.').replace('、',',')
/** 删掉的记忆可以因为新聊天重新记下（新编号，不复活墓碑）；只拦旧来源补回：目标就是已删那条，或同文本且证据用的是删除前的旧轮次。 */
internal fun deletionBlocks(m:StoredMemory,friend:String,id:String,text:String,proof:List<MemoryEvidence>)=m.userDeleted&&m.friendId==friend&&(m.id==id||deletedText(m.text)==deletedText(text)&&deletionStaleProof(m,proof))
/** 证据为空、和已删条目共用任一 SourceRef，或全部早于删除时间（旧数据没有删除时间就只看 SourceRef），都算旧来源。 */
internal fun deletionStaleProof(m:StoredMemory,proof:List<MemoryEvidence>):Boolean {
    val old=m.evidence.map{it.source}.toSet()
    return proof.isEmpty()||proof.any{it.source in old}||m.deletedAt?.let{at->proof.all{it.sourceAt<=at}}==true
}
/** 删记忆时同一来源的经历也真删：原话、经历、关系那一笔都清掉，以后她读不到，感觉里也撤回。没东西可清返回 null。 */
internal fun deletionExperience(raw:String):String? {
    val gson=com.google.gson.Gson()
    val p=runCatching{gson.fromJson(raw,ExperienceProposal::class.java)}.getOrNull()?:return null
    if(p.memory.isBlank()&&p.quote.isBlank()&&p.relationInput==null)return null
    return gson.toJson(p.copy(quote="",memory="",emotion="unknown",valence=0,relationship="none",relationInput=null))
}
internal fun deletionVersion(m:StoredMemory,at:Long=AppServices.companionClock())=m.copy(version=m.version+1,valid=false,life=MemoryLife.RETRACTED,userDeleted=true,deletedAt=at)
internal fun deletionEdges(raw:String,id:String):String {
    val graph=JSONArray(raw);val kept=JSONArray()
    for(i in 0 until graph.length()){val edge=graph.getJSONObject(i);if(edge.optString("source")!=id&&edge.optString("target")!=id)kept.put(edge)}
    return kept.toString()
}
internal fun ProcessingRepository.deletedMatch(db:SQLiteDatabase,friend:String,id:String,text:String,proof:List<MemoryEvidence>):StoredMemory? =
    db.rawQuery("SELECT json FROM memory_current WHERE friend_id=?",arrayOf(friend)).use{c->
        var found:StoredMemory?=null
        while(c.moveToNext()){
            val m=StoredMemory.from(JSONObject(c.getString(0)))
            if(deletionBlocks(m,friend,id,text,proof))found=m
        };found
    }

suspend fun ProcessingRepository.deleteMemory(friend:String,id:String)=tx{db->
    store.memorySummary.requireEditable(friend)
    val old=memory(db,friend,id)?:throw ProcessingRejected("SOURCE_CHANGED")
    rejectUnless(!old.userDeleted,"SOURCE_CHANGED")
    deleteMemory(db,old)
}

internal fun StoredMemory.visibleInMemoryUi(): Boolean = !(!valid && life == MemoryLife.RETRACTED)

internal fun ProcessingRepository.deleteMemoryStorage(db:SQLiteDatabase,old:StoredMemory,excludeCandidateId:String?=null){
    ContactSchedule.cancelMemory(db,old.friendId,old.id)
    val friend=old.friendId
    val id=old.id
    HistoryReasoningIndex.clearRole(db,friend)
    db.delete("memory_current","friend_id=? AND id=?",arrayOf(friend,id))
    val roleBatches="batch_id IN (SELECT id FROM memory_batches WHERE friend_id=?)"
    db.delete("memory_batch_reviews","memory_id=? AND $roleBatches",arrayOf(id,friend))
    // Committed batches keep countable tombstones; non-committed batches (including ARCHIVED/INVALIDATED) drop dangling ops.
    val nonCommittedToClean=linkedMapOf<String,String>()
    fun detach(result:String){
        val ops=db.rawQuery(
            """SELECT o.batch_id,o.op_key,o.json,b.state FROM memory_operations o
               JOIN memory_batches b ON b.id=o.batch_id
               WHERE o.result_id=? AND b.friend_id=?""",
            arrayOf(result,friend),
        ).use{c->
            buildList{while(c.moveToNext())add(listOf(c.getString(0),c.getString(1),c.getString(2),c.getString(3)))}
        }
        val receipt="deleted:"+java.util.UUID.randomUUID()
        for(row in ops){
            val batch=row[0];val key=row[1];val rawJson=row[2];val state=row[3]
            if(state=="COMMITTED"){
                db.execSQL(
                    "UPDATE memory_operations SET result_id=?,json=? WHERE batch_id=? AND op_key=?",
                    arrayOf(receipt,deletedOperationJson(rawJson),batch,key),
                )
            }else{
                nonCommittedToClean[batch]=state
            }
        }
    }
    detach(id)
    db.delete("memory_recall_state","friend_id=? AND memory_id=?",arrayOf(friend,id))
    db.delete("memory_vectors","friend_id=? AND memory_id=?",arrayOf(friend,id))
    MemoryVectorRamCache.invalidateEntry(friend,id)
    val kept=deletionEdges(MemoryAssociations(this).raw(db,friend),id)
    db.update("preferences",ContentValues().apply{put("value",kept)},"key=?",arrayOf(MemoryAssociations.key(friend)))
    val pending=candidates(db,friend).filter{it.targetId==id||it.proposed.id==id}
    pending.forEach{candidate->
        if(candidate.id!=excludeCandidateId){
            markCandidateReceiptTargetDeleted(db,friend,candidate.id,readCandidateReceiptById(db,friend,candidate.id))
        }
        db.delete("candidate_injections","friend_id=? AND candidate_id=?",arrayOf(friend,candidate.id))
        db.delete("memory_candidates","friend_id=? AND id=?",arrayOf(friend,candidate.id))
        if(memory(db,friend,candidate.proposed.id)==null)detach(candidate.proposed.id)
    }
    db.execSQL("UPDATE memory_candidates SET target_id=NULL WHERE friend_id=? AND target_id=?",arrayOf(friend,id))
    nonCommittedToClean.forEach{(batchId,state)->
        db.delete("memory_operations","batch_id=?",arrayOf(batchId))
        db.delete("memory_batch_reviews","batch_id=?",arrayOf(batchId))
        val nextState=if(state=="ARCHIVED")"ARCHIVED" else "INVALIDATED"
        db.update(
            "memory_batches",
            ContentValues().apply{put("state",nextState);putNull("error");put("next_retry",0)},
            "id=? AND friend_id=?",
            arrayOf(batchId,friend),
        )
    }
}

internal fun ProcessingRepository.deleteMemory(db:SQLiteDatabase,old:StoredMemory,excludeCandidateId:String?=null){
    deleteMemoryStorage(db,old,excludeCandidateId)
    val friend=old.friendId
    var cleared=0
    old.evidence.map{it.source}.filter{it.characterId==friend}.distinct().forEach{ref->
        val args=arrayOf(friend,ref.turnId.toString(),ref.version.toString())
        val raw=db.rawQuery("SELECT proposal FROM companion_sources WHERE role=? AND source_id=? AND revision=?",args).use{if(it.moveToFirst())it.getString(0)else null}?:return@forEach
        val updated=deletionExperience(raw)?:return@forEach
        db.update("companion_sources",ContentValues().apply{put("proposal",updated)},"role=? AND source_id=? AND revision=?",args);cleared++
    }
    if(cleared>0){
        // 当场撤回那几笔带来的感觉变化（只撤这几笔，不重算）。
        CompanionRepository.bump(db,friend,sourceOnly=true);CompanionRepository(store).relationship(db,friend)
        Diagnostics.event("memory.delete.experience",mapOf("count" to cleared))
    }
}
