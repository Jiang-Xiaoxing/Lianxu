package app.lianxu.independent

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class NaturalReceiptTextTest {
    @Test fun compactRecordKeepsStagingAndPartialOutcomeWithoutChangingToolData(){
        for(note in listOf(CompanionRecord.stagedNote,CompanionRecord.partialStagedNote))for(partial in listOf(false,true)){
            val output=mapOf<String,Any>("success" to true,"recorded" to true,"status" to "staged_until_reply_commit","note" to note)+(if(partial)mapOf("relation" to RelationReceipt.GIVEN_UP)else emptyMap())
            val before=Gson().toJson(output);val compact=CompanionRecord.receiptNote(output)
            assertTrue(compact.contains("已暂存，尚未正式保存"));assertTrue(compact.contains("回复失败或取消"))
            assertEquals(partial,compact.contains(RelationReceipt.GIVEN_UP));assertTrue(compact.contains(note))
            assertEquals(before,Gson().toJson(output));assertFalse(compact.contains("继续按人设自然回话"))
        }
    }
    @Test fun rejectedAndUndiagnosedCallsCannotBecomeSuccess(){
        val base=mapOf<String,Any>("success" to false,"error" to "invalid_arguments","hint" to "原修复提示")
        val missing=listOf(ToolArgumentDiagnosis.Problem("targets[0]","为可用来源编号","数字 999"))
        for(problems in listOf(emptyList(),missing)){
            val result=ToolArgumentDiagnosis.failure(base,IllegalArgumentException()){problems}
            base.forEach{(key,value)->assertEquals(value,result[key])}
            assertEquals(problems.map{mapOf("field" to it.field,"expected" to it.expected,"actual" to it.actual)},result["problems"])
            val detail=result["detail"] as String
            assertTrue(detail.contains(if(problems.isEmpty())"还不能确认已经完成" else "没有通过检查"))
        }
        assertNull(ControlPresentation.reference(null))
        assertEquals(ControlPresentation.NOT_COMPLETED,ControlPresentation.reference(ExperienceProposal(controlChecked=true))!!.text)
    }
}
