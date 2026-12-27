package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecallPaginationTest {
    private open class Reader:AgentRecallReader {
        var available=true;var recallCalls=0;var historyCalls=0
        override suspend fun isAvailable(sessionId:String)=available&&sessionId=="a"
        override suspend fun searchRecall(sessionId:String,terms:List<String>,limit:Int):List<AgentRecallCandidate>{
            recallCalls++;return (1..65).map{AgentRecallCandidate("m$it","companion_memory","面试","面试 $it",sourceSessionId="a")}.take(limit)
        }
        override suspend fun searchHistory(sessionId:String,terms:List<String>,limit:Int):List<AgentHistoryMessage>{
            historyCalls++;return (1..65).map{AgentHistoryMessage("$it","user","面试 $it","2026-11-02")}.take(limit)
        }
        override suspend fun readHistory(sessionId:String,anchorMessageId:String,before:Int,after:Int)=emptyList<AgentHistoryMessage>()
    }
    @Test fun allSixtyFiveResultsCanBeVisitedWithoutRepeatingFirstPage()=runBlocking {
        for(tool in listOf("agent_recall_search","agent_history_search")){
            val reader=Reader();val handler=AgentRecallToolHandler("a",reader,true);var offset=0;val ids=mutableListOf<String>()
            do {
                val page=handler.execute(tool,mapOf("query" to "面试","limit" to 8,"offset" to offset))
                val rows=page["results"] as List<*>
                ids+=rows.map{r->val m=r as Map<*,*>;(m["id"]?:m["message_id"]).toString()}
                val next=(page["next_offset"] as Number).toInt();assertTrue(next>offset);offset=next
            }while(page["more_candidates"]==true)
            assertEquals(65,ids.size);assertEquals(65,ids.distinct().size);assertEquals(1,reader.recallCalls+reader.historyCalls)
        }
    }
    @Test fun pagePermissionIsRecheckedEvenForCachedRows()=runBlocking {
        val reader=Reader();val handler=AgentRecallToolHandler("a",reader,true)
        assertEquals(true,handler.execute("agent_recall_search",mapOf("query" to "面试"))["success"])
        reader.available=false
        assertEquals(false,handler.execute("agent_recall_search",mapOf("query" to "面试","offset" to 5))["success"])
    }
    @Test fun searchTermsKeepCoreRunsAheadOfNoise(){
        val sentence="星期六约好带着那本设计笔记去城西逛书店顺路喝一杯热燕麦拿铁"
        val terms=recallSearchTerms("我们 $sentence 木棉书店 这个")
        assertTrue("我们" !in terms && "这个" !in terms)
        assertTrue(terms.indexOf("木棉书店") in 1 until terms.indexOf("星期"))
        assertTrue("星期" in recallSearchTerms(sentence))
        assertTrue(recallSearchTerms("我们 这个").isNotEmpty())
    }
    @Test fun onlyFirstPageOfATrueMissShowsNote()=runBlocking{
        val reader=object:Reader(){
            override suspend fun searchHistory(sessionId:String,terms:List<String>,limit:Int):List<AgentHistoryMessage>{
                historyCalls++
                val text="面试"+"<".repeat(300)
                return if(terms.any{text.contains(it)}) listOf(AgentHistoryMessage("1","user",text,"2026-12-08")) else emptyList()
            }
        }
        val handler=AgentRecallToolHandler("a",reader,true){600}
        suspend fun page(query:String,offset:Int=0)=handler.execute("agent_history_search",mapOf("query" to query,"offset" to offset))
        val miss=page("我们 木棉书店")
        assertTrue((miss["results"] as List<*>).isEmpty())
        assertTrue(miss["note"].toString().contains("不要据此断定"))
        assertFalse(page("我们 木棉书店",1).containsKey("note"))
        assertEquals(1,reader.historyCalls)
        val blocked=page("面试")
        assertEquals(true,blocked["page_blocked_by_capacity"])
        assertFalse(blocked.containsKey("note"))
    }
    @Test fun endOfSearchDoesNotClaimMoreCandidates()=runBlocking {
        val handler=AgentRecallToolHandler("a",Reader(),true)
        val page=handler.execute("agent_history_search",mapOf("query" to "面试","offset" to 65))
        assertEquals(false,page["more_candidates"]);assertTrue((page["results"] as List<*>).isEmpty())
    }
    @Test fun chatStopwordsAndIsolatedSingleCharFiltering(){
        val eatWhere=recallSearchTerms("在哪吃饭")
        assertTrue("在哪" !in eatWhere && "吃饭" in eatWhere)
        val dinnerHome=recallSearchTerms("晚饭 在家")
        assertTrue("在家" !in dinnerHome && "晚饭" in dinnerHome)
        val grandparents=recallSearchTerms("爷爷奶奶 饭")
        assertTrue("爷爷奶奶" in grandparents && "饭" !in grandparents)
        assertTrue("猫" in recallSearchTerms("猫"))
    }
}
