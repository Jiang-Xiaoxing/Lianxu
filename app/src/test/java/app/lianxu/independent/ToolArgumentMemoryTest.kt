package app.lianxu.independent
import com.google.gson.JsonParser
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
class ToolArgumentMemoryTest {
    @Test fun realMissingCategoryFailsStageEnumCheck(){
        val rows=JsonParser.parseReader(javaClass.getResourceAsStream("/tool-argument-failures.json")!!.reader(Charsets.UTF_8)).asJsonArray
        val row=rows.first{it.asJsonObject["tool"].asString=="agent_memory_update"}.asJsonObject
        val args=JSONObject(row["arguments"].asString)
        // The exact MemoryTools.stage valueOf validation, before any write or digest construction.
        val error=runCatching{MemoryCategory.valueOf(args.optString("category").ifBlank{""})}.exceptionOrNull()!!
        val p=ToolArgumentDiagnosis.diagnoseMemoryUpdate(args,"我下周三要去杭州出差。",emptySet())
        assertEquals(setOf("category","about"),p.map{it.field}.toSet())
        assertTrue(p.all{it.actual=="缺失"&&it.expected.startsWith("为")})
        val result=ToolArgumentDiagnosis.writeFailure("agent_memory_update",args.toString(),"我下周三要去杭州出差。",emptySet(),mapOf("success" to false,"error" to "invalid_arguments"),error as Exception)
        println("BEFORE "+row["result"].asString+" AFTER "+com.google.gson.Gson().toJson(result))
        assertEquals("invalid_arguments",result["error"])
    }
    @Test fun reportsMultipleFailuresWithoutRejectingOptionalUpdateFields(){
        val p=ToolArgumentDiagnosis.diagnoseMemoryUpdate(JSONObject("""{"op":"add","category":{},"evidence":"S1"}"""),"",emptySet())
        assertTrue(p.any{it.field=="category"&&it.actual=="对象"})
        assertTrue(p.any{it.field=="evidence"&&"字符串" in it.actual&&"数组" in it.expected})
        assertTrue(p.size>=4)
        assertTrue(ToolArgumentDiagnosis.diagnoseMemoryUpdate(JSONObject("""{"op":"update","target":"M1","evidence":["S1"]}"""),"",setOf("M1")).isEmpty())
    }

    @Test fun parameterErrorWriteFilterCoversAllArgumentValidationCodesAndKeepsHardBoundaries(){
        val problems=listOf(mapOf("field" to "category","expected" to "有效分类","actual" to "缺失"))
        for(code in listOf("invalid_arguments","FORMAT","EVIDENCE","USER_EVIDENCE","UNKNOWN_TARGET")){
            assertTrue(code,isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",false,
                mapOf("success" to false,"error" to code,"problems" to problems)))
            assertTrue("update $code",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"update","target":"M1"}""",false,
                mapOf("success" to false,"error" to code,"problems" to problems)))
        }
        assertTrue("DATE_EVIDENCE early return carries detail without problems",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",false,
            mapOf("success" to false,"error" to "DATE_EVIDENCE","detail" to "这次调用没有通过检查。日期证据不成立。")))
        assertFalse("DATE_EVIDENCE blank detail is not a field diagnosis",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",false,
            mapOf("success" to false,"error" to "DATE_EVIDENCE","detail" to " ")))
        assertFalse("non-DATE codes still need non-empty problems",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",false,
            mapOf("success" to false,"error" to "FORMAT","detail" to "detail only","problems" to emptyList<Any>())))
        for(op in listOf("cancel","complete","retract")){
            assertFalse("op $op must stay visible",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"$op"}""",false,
                mapOf("success" to false,"error" to "FORMAT","problems" to problems)))
        }
        assertFalse("retracting activity never gets hidden",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",true,
            mapOf("success" to false,"error" to "FORMAT","problems" to problems)))
        assertFalse("other tools untouched",isMemoryParameterErrorWrite("agent_recall_search","""{"op":"add"}""",false,
            mapOf("success" to false,"error" to "FORMAT","problems" to problems)))
        for(error in listOf("SOURCE_CHANGED","TOOL_LIMIT","TOOLS_DISABLED","STALE")){
            assertFalse("$error stays visible",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",false,
                mapOf("success" to false,"error" to error,"problems" to problems)))
        }
        assertFalse("success true is not a parameter failure",isMemoryParameterErrorWrite("agent_memory_update","""{"op":"add"}""",false,
            mapOf("success" to true,"error" to "FORMAT","problems" to problems)))
        assertFalse("broken arguments cannot prove add/update",isMemoryParameterErrorWrite("agent_memory_update","{broken",false,
            mapOf("success" to false,"error" to "FORMAT","problems" to problems)))
    }
    @Test fun stateAndReadFailuresDoNotReceiveArgumentProblems(){
        val base=mapOf<String,Any>("success" to false,"error" to "SOURCE_CHANGED")
        assertEquals(base,ToolArgumentDiagnosis.writeFailure("agent_history_read","{}","",emptySet(),base,Exception()))
        val result=ToolArgumentDiagnosis.writeFailure("agent_memory_update","{}","",emptySet(),base,Exception())
        assertFalse(result.containsKey("problems"));assertEquals(base["error"],result["error"])
        assertEquals(base,ToolArgumentDiagnosis.failure(base,Exception()){throw IllegalStateException()})
    }
    @Suppress("UNCHECKED_CAST")
    @Test fun writeDefinitionRecallHintAndChineseCategoryDescriptions(){
        val long=memoryWriteToolDefinition(true)
        val short=memoryWriteToolDefinition(false)
        @Suppress("UNCHECKED_CAST")
        val longFn=long["function"] as Map<String,Any>
        @Suppress("UNCHECKED_CAST")
        val shortFn=short["function"] as Map<String,Any>
        val base="依据可见的用户原话写记忆，随回复提交，保留锁定或核心记忆保护。先对照已有记忆，相同就跳过，新增事实用 add；修改、删除或改状态时，在 target_text 里填写本轮能看到的那条记忆正文或大意；仅当返回多条重名候选时，按候选提供的临时 target 重试。发现旧记忆明确错误、过期作废，或两条记忆冲突重复需删掉多余旧条时，用 retract 删除（可与 update 同轮配合解决两条冲突记忆；锁定或核心记忆会转为待确认，不直接改删）。"
        val hint="拿不准是否记过，先查记忆。"
        val tail="把要记住的用户原话逐字填进 quote（当前句或前面可见的用户原话均可），系统会自动匹配来源并按该句发送时间与时区计算相对日期。"
        assertEquals("agent_memory_update",longFn["name"])
        assertEquals(base+hint+tail,longFn["description"])
        assertEquals(base+tail,shortFn["description"])
        assertTrue(hint !in shortFn["description"].toString())
        assertTrue("M1" !in longFn["description"].toString())
        assertTrue("M1" !in shortFn["description"].toString())
        @Suppress("UNCHECKED_CAST")
        val props=(longFn["parameters"] as Map<String,Any>)["properties"] as Map<String,Any>
        val targetDesc=((props["target"] as Map<String,Any>)["description"]).toString()
        assertEquals("仅在返回多条重名候选时，填写候选里的临时定位键；平时用 target_text，add 不填",targetDesc)
        assertTrue("M1" !in targetDesc)
        @Suppress("UNCHECKED_CAST")
        val category=props["category"] as Map<String,Any>
        assertEquals("STATE_FACT：现状事实与日常习惯；PREFERENCE_BOUNDARY：偏好与边界；EXPERIENCE_MEMORY：经历与回忆；COMMITMENT_OPEN：约定与未竟事项",category["description"])
        assertEquals(listOf("STATE_FACT","PREFERENCE_BOUNDARY","EXPERIENCE_MEMORY","COMMITMENT_OPEN"),category["enum"])
        assertEquals(category,((shortFn["parameters"] as Map<String,Any>)["properties"] as Map<String,Any>)["category"])
    }
}
