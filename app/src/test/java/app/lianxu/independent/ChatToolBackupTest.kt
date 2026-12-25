package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

/** 旧轮次工具胶囊进备份：导出时落定、格式校验、恢复时跟着记忆换编号。 */
class ChatToolBackupTest {
    private fun row(id:String,state:String,memoryId:String?=null,tool:String="agent_memory_update")=
        ChatToolActivity(id,1,"嗯…我记住了",state,"先写的一句",kind=ChatToolActivity.WRITE,tool=tool,reasoningAt=12,reasoningKnown=true,operation="op-$id",memoryId=memoryId)
    private fun json(vararg rows:ChatToolActivity)=Gson().toJson(rows.toList())
    private fun rejected(raw:String,memoryIds:Set<String> = setOf("memory-a"))=
        assertTrue(raw,runCatching{ChatToolJournal.validateBackup(raw,memoryIds)}.isFailure)

    @Test fun exportSettlesUnfinishedReceiptsAndDropsLinksOutsideTheExport(){
        val raw=json(row("ok","success","memory-a"),row("gone","success","memory-deleted"),row("run","running"),row("stage","staged"))
        val out=ChatToolJournal.forBackup(raw,setOf("memory-a"))
        val rows=JsonParser.parseString(out).asJsonArray.map{it.asJsonObject}
        assertEquals(listOf("success","success","unknown","failed"),rows.map{it["state"].asString})
        assertEquals("memory-a",rows[0]["memoryId"].asString)
        assertEquals(ChatToolJournal.DELETED_MEMORY,rows[1]["memoryId"].asString)
        assertEquals("先写的一句",rows[0]["before"].asString);assertEquals(12,rows[0]["reasoningAt"].asInt);assertTrue(rows[0]["reasoningKnown"].asBoolean)
        ChatToolJournal.validateBackup(out,setOf("memory-a"))
    }
    @Test fun emptyAndOrdinaryReceiptsPass(){
        ChatToolJournal.validateBackup("[]",emptySet())
        ChatToolJournal.validateBackup(json(row("a","failed"),row("b","unknown",tool=RelationshipRecall.NAME)),emptySet())
        ChatToolJournal.validateBackup("""[{"id":"x","attempt":2,"title":"让我想一想","state":"success"}]""",emptySet())
    }
    @Test fun legacyOversizedJournalKeepsRecentWritesAndFitsTheArchive(){
        val items=(1..211).map{row("r$it","success")}
        val saved=ChatToolJournal.forBackup(Gson().toJson(items),emptySet())
        ChatToolJournal.validateBackup(saved,emptySet())
        assertEquals((12..211).map{"r$it"},ChatToolJournal.rows(saved).map{it.id})
    }
    @Test fun malformedReceiptsAreRejected(){
        rejected("{}");rejected("not json");rejected("[1]")
        rejected("""[{"id":"x","attempt":1,"title":"t","state":"success","extra":1}]""")
        rejected("""[{"id":"x","attempt":1,"title":"t","state":"running"}]""")
        rejected("""[{"attempt":1,"title":"t","state":"success"}]""")
        rejected("""[{"id":" ","attempt":1,"title":"t","state":"success"}]""")
        rejected("""[{"id":"x","attempt":"1","title":"t","state":"success"}]""")
        rejected("""[{"id":"x","attempt":1.5,"title":"t","state":"success"}]""")
        rejected("""[{"id":"x","attempt":-1,"title":"t","state":"success"}]""")
        rejected("""[{"id":"x","attempt":1,"title":"t","state":"success","kind":"delete"}]""")
        rejected("""[{"id":"x","attempt":1,"title":"t","state":"success","tool":"bad tool"}]""")
        rejected("""[{"id":"x","attempt":1,"title":"t","state":"success","reasoningKnown":"yes"}]""")
        rejected("""[{"id":"x","attempt":1,"title":"t","state":"success","before":"${"长".repeat(16001)}"}]""")
        rejected(json(row("x","success"),row("x","failed")))
        rejected(json(row("x","success","memory-other")))
        rejected(Gson().toJson((1..201).map{row("r$it","failed")}),emptySet())
    }
    @Test fun appointmentOperationOnlyAcceptsFourLegalActionsAndBackupCleansHistory() {
        for (legal in listOf("set", "list", "update", "cancel")) {
            val started = ChatToolJournal.start(
                ChatToolCall("id-$legal", AppointmentTool.NAME, """{"action":"$legal"}"""), 1, "",
            )
            assertEquals("legal action must be kept", legal, started.operation)
        }
        val invalid = ChatToolJournal.start(ChatToolCall("id-bad", AppointmentTool.NAME, """{"action":"delete"}"""), 1, "")
        assertNull("invalid appointment action must be null", invalid.operation)
        val oversized = ChatToolJournal.start(ChatToolCall("id-long", AppointmentTool.NAME, """{"action":"${"x".repeat(300)}"}"""), 1, "")
        assertNull("oversized appointment action must be null", oversized.operation)
        val nulled = ChatToolJournal.result(invalid, mapOf("success" to true, "action" to "evil"))
        assertNull("invalid result action must not be written to operation", nulled.operation)
        val legalResult = ChatToolJournal.result(invalid, mapOf("success" to true, "action" to "cancel"))
        assertEquals("cancel", legalResult.operation)

        // Historical stored values may be invalid/long; forBackup must clean them so validateBackup accepts.
        val legacy = Gson().toJson(listOf(
            ChatToolActivity("a", 1, "安排联系", "success", tool = AppointmentTool.NAME, operation = "bogus"),
            ChatToolActivity("b", 1, "安排联系", "success", tool = AppointmentTool.NAME, operation = "z".repeat(300)),
            ChatToolActivity("c", 1, "记住", "success", tool = "agent_memory_update", operation = "y".repeat(201)),
            ChatToolActivity("d", 1, "记住", "success", tool = "agent_memory_update", operation = "legal-op"),
            ChatToolActivity("e", 1, "取消预约", "success", tool = AppointmentTool.NAME, operation = "cancel"),
        ))
        val cleaned = ChatToolJournal.forBackup(legacy, emptySet())
        val rows = JsonParser.parseString(cleaned).asJsonArray.map { it.asJsonObject }
        assertFalse(rows[0].has("operation"))
        assertFalse(rows[1].has("operation"))
        assertFalse(rows[2].has("operation"))
        assertEquals("legal-op", rows[3]["operation"].asString)
        assertEquals("cancel", rows[4]["operation"].asString)
        ChatToolJournal.validateBackup(cleaned, emptySet())
    }

    @Test fun restoreFollowsTheNewMemoryIdsAndDropsLinksWithoutARow(){
        val raw=json(row("a","success","memory-a"),row("b","success","memory-b"),row("c","failed"))
        val out=JsonParser.parseString(ChatToolJournal.remapBackup(raw,mapOf("memory-a" to "new-a"))).asJsonArray.map{it.asJsonObject}
        assertEquals("new-a",out[0]["memoryId"].asString);assertFalse(out[1].has("memoryId"));assertFalse(out[2].has("memoryId"))
        assertEquals(listOf("a","b","c"),out.map{it["id"].asString});assertEquals("op-a",out[0]["operation"].asString)
    }
    @Test fun retractedDetailIsClearedInBackupAndRetractedOnlyRecallPassesValidation(){
        val retracted=ChatToolActivity(
            "ret",1,"正在撤掉这条",ChatToolActivity.RETRACTED,detail="绝不该进备份的已删记忆正文",
            kind=ChatToolActivity.WRITE,tool="agent_memory_update",operation="d-ret",retracts=true,
        )
        val recall=ChatToolActivity(
            "rec",1,"让我想一想","success",before="先想一下",
            kind=ChatToolActivity.READ,tool="agent_recall_search",operation=ChatToolActivity.RETRACTED_ONLY_RECALL,recallRefs=null,
        )
        val raw=json(retracted,recall)
        val out=ChatToolJournal.forBackup(raw,emptySet())
        assertFalse("backup must scrub deleted-memory detail",out.contains("绝不该进备份"))
        ChatToolJournal.validateBackup(out,emptySet())
        val remapped=ChatToolJournal.remapBackup(out,emptyMap())
        ChatToolJournal.validateBackup(remapped,emptySet())
        val rows=ChatToolJournal.rows(remapped)
        assertEquals("",rows[0].detail)
        assertEquals(ChatToolActivity.RETRACTED,rows[0].state)
        assertEquals(ChatToolActivity.RETRACTED_ONLY_RECALL,rows[1].operation)
        assertEquals("先想一下",rows[1].before)
        val receipt=ReplyReceipt(emptyList(),listOf(rows[0]),emptyList(),emptyList())
        assertTrue("retracted receipt with blank detail must still open sheet",receipt.hasDetails)
    }
}
