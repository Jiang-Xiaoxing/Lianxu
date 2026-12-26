package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

/** 同一轮里记账只显示一个结果：有一份记上了，失败那份就不再挂「没记下」；整轮都没记上照旧「没记下」。 */
class ChatRecordPillMergeTest {
    private fun rec(id:String,state:String,attempt:Int=1,before:String="")=ChatToolActivity(id,attempt,"嗯…我记住了",state,before,kind=ChatToolActivity.WRITE,tool=CompanionRecord.NAME)
    private fun shown(items:List<ChatToolActivity>)=mergeRecordPills(items).filter{it.state!=ChatToolActivity.SUPERSEDED}.map{it.id to it.label()}

    @Test fun parallelCallsOneLandedShowOnlySuccess(){
        // MiniMax 同一步交两份：一份成功，一份缺 experience 报错。
        val items=listOf(rec("ok","success"),rec("bad","failed"))
        assertEquals(listOf("ok" to "嗯…我记住了"),shown(items))
        assertEquals("存档里失败那份原样保留，诊断照样看得到","failed",items[1].state)
    }
    @Test fun resendThatLandsHidesTheEarlierFailure(){
        // 要求补发那轮：先失败，补发后暂存（随回话一起保存），活动预览里也不再显示「没记下」。
        assertEquals(listOf("again" to "嗯…我记住了"),shown(listOf(rec("first","failed"),rec("again","staged"))))
        assertEquals(listOf("again" to "嗯…我记住了"),shown(listOf(rec("first","failed"),rec("again","success"))))
    }
    @Test fun wholeTurnFailedStillSaysNotSaved(){
        assertEquals(listOf("a" to "没记下","b" to "没记下"),shown(listOf(rec("a","failed"),rec("b","failed"))))
    }
    @Test fun stagedThatDoesNotLandBringsTheFailureBack(){
        val settled=ChatToolJournal.settleRows(listOf(rec("first","failed"),rec("again","staged")),1,committed=true,recordSaved=false,memorySaved=true)
        assertEquals("最后没保存成功，就都如实显示没记下",listOf("first" to "没记下","again" to "没记下"),shown(settled))
    }
    @Test fun onlySameAttemptCounts(){
        val items=listOf(rec("old","success",attempt=1),rec("new","failed",attempt=2))
        assertEquals(listOf("old" to "嗯…我记住了","new" to "没记下"),shown(items))
    }
    @Test fun otherToolsAreUntouched(){
        val memory=ChatToolActivity("m",1,"嗯…我记住了","failed",kind=ChatToolActivity.WRITE,tool="agent_memory_update")
        val read=ChatToolActivity("r",1,"让我查一下聊天记录","failed",kind=ChatToolActivity.READ,tool="agent_history_search")
        assertEquals(listOf("ok" to "嗯…我记住了","m" to "没记住","r" to "没想起来"),shown(listOf(rec("ok","success"),memory,read)))
    }
    @Test fun hiddenPillKeepsItsTextAndDoesNotCutThinking(){
        val merged=mergeRecordPills(listOf(rec("bad","failed",before="先说一句"),rec("ok","success")))
        assertEquals("模型在那次调用前说的话还在","先说一句",merged[0].before)
        val parts=chatThinkingParts("先想A再想B",listOf(ChatThinkingBreak(3,"bad"),ChatThinkingBreak(5,"ok")),merged)!!
        assertEquals(listOf("先想A再想","ok","B"),parts.map{when(it){is ChatThinkingPart.Text->it.text;is ChatThinkingPart.Tool->it.item.id}})
    }
    @Test fun replyReceiptWritesMergesSameAttemptOperationWhileKeepingDistinctAndNullOps(){
        fun upd(id:String,state:String,op:String?,attempt:Int=1,memoryId:String?=null,detail:String="")=
            ChatToolActivity(id,attempt,ChatToolActivity.UPDATING_MEMORY,state,detail=detail,kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation=op,memoryId=memoryId)
        val mergedPending=replyReceiptWrites(listOf(
            upd("p1","failed","op-same",detail=ChatToolActivity.PENDING_CONFIRM_DETAIL),
            upd("p2","failed","op-same",detail=ChatToolActivity.PENDING_CONFIRM_DETAIL),
            upd("other","failed","op-other",detail=ChatToolActivity.PENDING_CONFIRM_DETAIL),
            upd("next-att","failed","op-same",attempt=2,detail=ChatToolActivity.PENDING_CONFIRM_DETAIL),
            upd("null-1","failed",null,detail="历史无操作键一"),
            upd("null-2","failed",null,detail="历史无操作键二"),
        ))
        assertEquals(listOf("p1","other","next-att","null-1","null-2"),mergedPending.map{it.id})

        val mergedSuccess=replyReceiptWrites(listOf(
            upd("f1","failed","op-win",detail=ChatToolActivity.PENDING_CONFIRM_DETAIL),
            upd("s1","success","op-win",memoryId="mem-1"),
        ))
        assertEquals(listOf("s1"),mergedSuccess.map{it.id})

        val mergedRetract=replyReceiptWrites(listOf(
            upd("rf1","failed","op-del",detail=ChatToolActivity.PENDING_CONFIRM_DETAIL),
            upd("rr1",ChatToolActivity.RETRACTED,"op-del",detail="被删正文"),
        ))
        assertEquals(listOf("rr1"),mergedRetract.map{it.id})
    }
}