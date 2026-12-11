package app.lianxu.independent

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class ToolRetryExhaustedTest {
    private val names=listOf(CompanionRecord.NAME,AppointmentTool.NAME)
    @Test fun firstTwoFailuresAreIdentical(){
        for(name in names)for(attempt in 1..2){
            val base=mapOf<String,Any>("success" to false,"error" to "invalid_arguments","detail" to "原说明")
            val result=ToolArgumentDiagnosis.retryExhausted(name,attempt,base)
            assertSame(base,result)
            assertEquals(Gson().toJson(base),Gson().toJson(result))
        }
    }
    @Test fun thirdFailureOnlyAppendsDetail(){
        for(name in names){
            val base=mapOf<String,Any>("success" to false,"error" to "invalid_arguments","detail" to "原说明","hint" to "原提示","problems" to listOf("原问题"))
            val result=ToolArgumentDiagnosis.retryExhausted(name,3,base)
            assertEquals(base-"detail",result-"detail")
            val notice=if(name==CompanionRecord.NAME)
                "本轮 companion_record 已失败 3 次，下一步不再提供这个工具；不要再调用它，直接按人设自然回话。"
            else "本轮 contact_appointment 已尝试 3 次，不要再调用，按实际结果自然回复。"
            assertEquals("原说明\n$notice",result["detail"])
            assertEquals("原说明",base["detail"])
        }
    }
    @Test fun successIsUnchanged(){
        for(name in names)for(attempt in 1..4){
            val base=mapOf<String,Any>("success" to true,"detail" to "已完成")
            assertSame(base,ToolArgumentDiagnosis.retryExhausted(name,attempt,base))
        }
    }
    @Test fun missingDetailAndLaterAttempts(){
        for(name in names)for(detail in listOf(null,"")){
            val base=mapOf<String,Any>("success" to false)+if(detail==null)emptyMap()else mapOf("detail" to detail)
            val notice=ToolArgumentDiagnosis.retryExhausted(name,3,mapOf("success" to false))["detail"] as String
            assertTrue(notice.startsWith("本轮 $name "))
            for(attempt in 3..4)assertEquals(notice,ToolArgumentDiagnosis.retryExhausted(name,attempt,base)["detail"])
        }
    }
    @Test fun appointmentRejectionsExplainHowToCorrectTheCall(){
        fun detail(block:()->Unit):String {
            val error=assertThrows(ProcessingRejected::class.java,block)
            assertEquals("INVALID_APPOINTMENT",error.code)
            return ToolArgumentDiagnosis.writeFailure(AppointmentTool.NAME,"{}","",emptySet(),mapOf("success" to false),error)["detail"].toString()
        }
        assertTrue(detail{AppointmentTool.validateMode("say","daily",false)}.contains("remind"))
        assertTrue(detail{AppointmentTool.validateMode("say","none",true)}.contains("memory_id"))
        assertTrue(detail{AppointmentTool.parseTime("2000-01-01 00:00",1800000000000)}.contains("早于"))
        assertTrue(detail{AppointmentTool.resolveMemory("M99"){null}}.contains("M 编号"))
    }
    @Test fun otherToolsAreUnchanged(){
        val base=mapOf<String,Any>("success" to false)
        assertSame(base,ToolArgumentDiagnosis.retryExhausted("agent_memory_update",3,base))
    }
}