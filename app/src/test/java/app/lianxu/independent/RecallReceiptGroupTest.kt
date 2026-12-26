package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class RecallReceiptGroupTest {
    private fun row(id:String,group:String?="response",state:String="success",detail:String="",attempt:Int=1,tool:String="agent_memory_read")=
        ChatToolActivity(id,attempt,"让我想一想",state,detail=detail,kind=ChatToolActivity.READ,tool=tool,reasoningAt=10,reasoningKnown=true,recallGroup=group)
    @Test fun oneResponseHasOneGroupWithBothActualReceipts(){
        val rows=listOf(row("a"),row("b",tool="agent_recall_search"))
        val map=recallReceiptGroups(rows)
        assertSame(map["a"],map["b"]);assertEquals(rows,map.getValue("a").items)
        assertEquals("想起来了",map.getValue("a").label());assertTrue(map.getValue("a").succeeded)
    }
    @Test fun separateResponsesAtTheSameThinkingOffsetNeverMerge(){
        val groups=recallReceiptGroups(listOf(row("a","one"),row("b","two")))
        assertNotEquals(groups["a"],groups["b"])
    }
    @Test fun attemptsAreIsolatedEvenIfAnImportedGroupMarkerRepeats(){
        val groups=recallReceiptGroups(listOf(row("a",attempt=1),row("b",attempt=2)))
        assertNotEquals(groups["a"],groups["b"])
    }
    @Test fun oldReceiptsWithoutAGroupAreNotGuessedTogether(){
        val groups=recallReceiptGroups(listOf(row("a",null),row("b",null)))
        assertNotEquals(groups["a"],groups["b"])
    }
    @Test fun otherToolsNeverJoinARecallGroup(){
        val groups=recallReceiptGroups(listOf(row("hidden",state=ChatToolActivity.SUPERSEDED),row("a"),row("write",tool="agent_memory_update"),row("history",tool="agent_history_read")))
        assertEquals(setOf("a","history"),groups.keys)
        assertSame(groups["a"],groups["history"])
        assertEquals("想起来了",groups.getValue("a").label())
    }
    @Test fun actualResultMappingKeepsDeduplicatedHitsSuccessfulAndMissesSeparateFromErrors(){
        val pending=row("a",state="running")
        val found=ChatToolJournal.result(pending,mapOf("success" to true,"status" to "already_in_context","results" to listOf(mapOf("content" to "已在上方参考资料中"))))
        val miss=ChatToolJournal.result(pending,mapOf("success" to true,"results" to emptyList<Any>()))
        val error=ChatToolJournal.result(pending,mapOf("success" to false,"error" to "invalid_arguments"))
        assertEquals(RecallDisplayOutcome.FOUND,found.recallOutcome())
        assertEquals(RecallDisplayOutcome.NOT_FOUND,miss.recallOutcome())
        assertEquals(RecallDisplayOutcome.ERROR,error.recallOutcome())
        assertEquals("response",found.recallGroup)
    }
    @Test fun aCollapsedMixedGroupExplicitlyShowsFailureAndKeepsEachResult(){
        val rows=listOf(row("found"),row("miss",state="failed"),row("error",state="failed",detail="操作未完成"))
        val group=recallReceiptGroups(rows).getValue("found")
        assertEquals("想起来了 · 部分失败",group.label());assertTrue(group.hasFailure);assertFalse(group.succeeded)
        assertEquals(listOf("想起来了","没找到","回想出错"),group.items.map{it.recallOutcome().label})
        assertEquals(rows,group.items)
    }
    @Test fun unfinishedAndUnconfirmedResultsCannotClaimWholeGroupSuccess(){
        val running=RecallReceiptGroup(listOf(row("a"),row("b",state="running"),row("c",state="failed")))
        assertEquals("让我想一想 · 已有失败",running.label());assertFalse(running.succeeded)
        val unknown=RecallReceiptGroup(listOf(row("a"),row("b",state="unknown")))
        assertTrue(unknown.label().contains("未确认"));assertFalse(unknown.succeeded)
    }
    @Test fun groupMetadataSurvivesBackupAndOldReceiptsRemainValid(){
        val raw=Gson().toJson(listOf(row("a"),row("b",state="failed")))
        val backup=ChatToolJournal.forBackup(raw,emptySet())
        ChatToolJournal.validateBackup(backup,emptySet())
        val rows=JsonParser.parseString(backup).asJsonArray
        assertEquals("response",rows[0].asJsonObject["recallGroup"].asString)
        ChatToolJournal.validateBackup("""[{"id":"old","attempt":1,"title":"让我想一想","state":"failed"}]""",emptySet())
    }
    @Test fun startAddsOnlyDisplayMetadataToRecallTools(){
        val call=ChatToolCall("call","agent_memory_read","""{"query":"合成"}""")
        val before=call.copy()
        val item=ChatToolJournal.start(call,2,"原话","batch")
        assertEquals("batch",item.recallGroup);assertEquals("running",item.state)
        assertEquals(before,call)
        assertEquals("batch",ChatToolJournal.start(call.copy(name="agent_history_search"),2,"","batch").recallGroup)
        assertEquals("batch",ChatToolJournal.start(call.copy(name="agent_history_read"),2,"","batch").recallGroup)
        assertNull(ChatToolJournal.start(ChatToolCall("call",RelationshipRecall.NAME,"{}"),2,"","batch").recallGroup)
    }
    @Test fun aSkippedRepeatNeverPollutesTheRealHitOfTheSameGroup(){
        val hit=row("hit")
        val skipped=ChatToolJournal.result(row("dup",state="running"),mapOf("success" to true,"status" to "already_checked","query_duplicate" to true))
        assertEquals(ChatToolActivity.SKIPPED,skipped.state)
        val group=recallReceiptGroups(listOf(hit,skipped)).getValue("hit")
        assertEquals("想起来了",group.label())
        assertTrue("同组真实命中仍然算成功",group.succeeded);assertFalse(group.hasFailure)
        // 只有跳过时照实说跳过，不冒充成功。
        val alone=recallReceiptGroups(listOf(skipped)).getValue("dup")
        assertEquals("没有重复查",alone.label());assertFalse(alone.succeeded);assertFalse(alone.hasFailure)
        assertEquals(RecallDisplayOutcome.SKIPPED,skipped.recallOutcome())
        assertEquals("",skipped.detail)
    }
    @Test fun aStoppedCallIsReportedAsTheBoundaryAndKeepsTheRealHit(){
        val stopped=ChatToolJournal.result(row("stop",state="running"),mapOf("success" to true,"recall_stopped" to true,"reason" to "PERMISSION_DENIED"))
        assertEquals(ChatToolActivity.STOPPED,stopped.state)
        assertEquals("已到回查边界",recallReceiptGroups(listOf(stopped)).getValue("stop").label())
        val mixed=recallReceiptGroups(listOf(row("hit"),stopped)).getValue("hit")
        assertEquals("想起来了",mixed.label());assertTrue(mixed.succeeded)
        // 边界与真失败同时存在时，只把真失败算作失败，结论按真实读到的说。
        val realFailure=row("bad",state="failed")
        val mixedFailure=recallReceiptGroups(listOf(realFailure,stopped)).getValue("bad")
        assertEquals("没找到",mixedFailure.label());assertTrue(mixedFailure.hasFailure)
        assertEquals(RecallDisplayOutcome.NOT_FOUND,realFailure.recallOutcome())
    }
    @Test fun historyReadJoinsUnifiedRecallAndLegacyEmptyReadStaysNotFound(){
        assertEquals(setOf("agent_recall_search","agent_memory_read","agent_history_search","agent_history_read"),ChatToolActivity.RECALL_TOOLS)
        val hit=ChatToolActivity("h",1,"让我查一下聊天记录","success",kind=ChatToolActivity.READ,tool="agent_history_read")
        assertTrue(hit.belowReply())
        val legacy=ChatToolActivity("old-read",1,"让我查一下聊天记录","failed",detail="没找到符合的内容",kind=ChatToolActivity.READ,tool="agent_history_read")
        assertEquals(RecallDisplayOutcome.NOT_FOUND,legacy.recallOutcome())
        assertEquals("没找到",recallReceiptGroups(listOf(legacy)).getValue(legacy.id).label())
    }
    @Test fun relationshipRecallSettlesIntoOwnBelowReplyGroupSummary(){
        val found=ChatToolJournal.result(row("rel",state="running",tool=RelationshipRecall.NAME),mapOf("status" to "ok","events" to listOf(mapOf("消息" to 1L))))
        assertTrue(found.belowReply())
        assertEquals("想起来了",RecallReceiptGroup(listOf(found)).label())
        val receipt=ReplyReceipt(emptyList(),emptyList(),emptyList(),emptyList(),relations=listOf(found))
        assertFalse(receipt.isEmpty);assertTrue(receipt.hasDetails)
        assertEquals("想起来了",receipt.summary)
        assertFalse(found.tool in ChatToolActivity.RECALL_TOOLS)
        assertNull(found.recallRefs)
        val failed=found.copy(state="failed",detail="没想起来")
        assertTrue(failed.belowReply())
        assertEquals("没想起来",ReplyReceipt(emptyList(),emptyList(),emptyList(),emptyList(),relations=listOf(failed)).summary)
        val withWrite=ReplyReceipt(emptyList(),listOf(ChatToolActivity("w",1,"我记住了","success",kind=ChatToolActivity.WRITE,tool="agent_memory_update",memoryId="m")),emptyList(),emptyList(),relations=listOf(found))
        assertTrue("回忆" in withWrite.summary)
    }
    @Test fun aWithdrawnMemoryReceiptIsNotACountOfNewWrites(){
        val withdrawn=ChatToolActivity("w",1,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="这条已经从记忆里撤掉，原来的聊天仍然保留",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d1",retracts=true,reasoningAt=10,reasoningKnown=true)
        assertFalse(withdrawn.canOpenMemory)
        assertEquals("这条不记了",withdrawn.label())
        assertTrue("撤回后仍在回复下方如实显示",withdrawn.belowReply())
        val receipt=ReplyReceipt(emptyList(),listOf(withdrawn),emptyList(),emptyList())
        assertEquals("这条不记了",receipt.summary)
        assertEquals(0,receipt.saved)
        assertTrue(receipt.hasDetails)
    }
    @Test fun blankRetractedHasDetailsAndSameAttemptDuplicateRetractsDeduplicate(){
        val addedThenRetracted=ChatToolActivity("add1",1,"正在记住",ChatToolActivity.RETRACTED,detail="偏好 · 爱喝乌龙",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-add",retracts=false)
        val retract=ChatToolActivity("ret1",1,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="偏好 · 爱喝乌龙",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-ret",retracts=true)
        val dupRetract=ChatToolActivity("ret2",1,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="偏好 · 爱喝乌龙",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-ret2",retracts=true)
        val otherAttempt=ChatToolActivity("ret3",2,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="偏好 · 爱喝乌龙",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-ret3",retracts=true)
        val blank1=ChatToolActivity("b1",1,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-b1",retracts=true)
        val blank2=ChatToolActivity("b2",1,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-b2",retracts=true)
        val writes=replyReceiptWrites(listOf(addedThenRetracted,retract,dupRetract,otherAttempt,blank1,blank2))
        assertEquals(listOf("ret1","ret3","b1","b2"),writes.map{it.id})
        val blankReceipt=ReplyReceipt(emptyList(),listOf(blank1),emptyList(),emptyList())
        assertTrue(blankReceipt.hasDetails)
    }
    @Test fun pureUpdateAndMixedWriteReceiptsFormatClearly(){
        val upd=ChatToolActivity("u1",1,ChatToolActivity.UPDATING_MEMORY,"success",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",memoryId="m1")
        val add=ChatToolActivity("a1",1,"正在记住","success",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",memoryId="m2")
        val pureUpdate=ReplyReceipt(emptyList(),listOf(upd),emptyList(),emptyList())
        assertEquals("更新了 1 条记忆",pureUpdate.summary)
        val pureAdd=ReplyReceipt(emptyList(),listOf(add),emptyList(),emptyList())
        assertEquals("记下了 1 件事",pureAdd.summary)
        val mixed=ReplyReceipt(emptyList(),listOf(upd,add),emptyList(),emptyList())
        assertEquals("记忆变动（2）",mixed.summary)
    }
}
