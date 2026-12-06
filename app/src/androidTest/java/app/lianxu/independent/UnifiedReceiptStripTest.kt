package app.lianxu.independent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class UnifiedReceiptStripTest {
    @get:Rule val ui=createComposeRule()
    @Test fun threeKindsStackWithDetailsUnderTheSelectedChip() {
        val evidence=listOf(ResearchEvidence("河边书店 · 营业时间","https://example.invalid/a","周日十点开门"),
            ResearchEvidence("周末公告","https://notice.invalid/b","周一休息"))
        val done=ResearchTask("r","role","turn",1,1,1,"public","几点开门","stamp","done",3,false,
            JSONArray(evidence.map{it.json()}).toString(),"十点",2,1)
        val read=ChatToolActivity("read",1,"回想","success",tool="agent_memory_read")
        val writeActivity=ChatToolActivity("write",1,"记忆","unknown",tool="agent_memory_update")
        ui.setContent { LianxuTheme(false){Box(Modifier.width(360.dp)){
            ChatReceiptStrip(listOf(read,writeActivity),done,emptyList(),{listOf(RecallContentPart.Deleted)},{null},{MemoryPillDetails.Unavailable})
        }} }
        val recall=ui.onNodeWithTag("recall-toggle-read")
        val write=ui.onNodeWithTag("tool-receipt-toggle-write")
        val web=ui.onNodeWithText("河边书店等 2 处来源")
        fun assertStack(vararg nodes: SemanticsNodeInteraction) {
            val expectedGap=with(ui.density){6.dp.roundToPx().toFloat()}
            nodes.map{it.fetchSemanticsNode().boundsInRoot}.zipWithNext { above, below ->
                assertEquals("回执左缘",above.left,below.left,1f)
                assertEquals("相邻回执间距",expectedGap,below.top-above.bottom,1f)
            }
        }
        assertStack(recall,write,web)
        write.assertHasNoClickAction()
        recall.performClick()
        ui.onNodeWithText("内容已删除").assertIsDisplayed()
        assertStack(recall,ui.onNodeWithTag("receipt-detail-recall-toggle-read"),write,web)
        web.performClick()
        ui.onNodeWithTag("recall-results-read").assertDoesNotExist()
        assertStack(recall,write,web,ui.onNodeWithTag("receipt-detail-research-receipt-done"))
        ui.onNodeWithText("example.invalid ↗").assertIsDisplayed()
        ui.onNodeWithText("notice.invalid ↗").assertIsDisplayed()
        ui.onNodeWithText("几点开门",substring=true).assertDoesNotExist()
        web.performClick()
        ui.onNodeWithTag("research-sources").assertDoesNotExist()
        assertStack(recall,write,web)
    }
}
