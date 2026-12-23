package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class CompanionThinkingLanguageTest {
    @Test fun defaultOrBlankUsesTheApprovedBodyOnceInTheOpening() {
        val expected = "心里想事情全程用简体中文，始终以「我」的第一人称直接从此刻的念头起笔，带着你自己的性格、情绪和当下心境，像意识流一样顺着思绪整段自然涌动；心里念到{{user}}时，直接用平时习惯的称呼或名字。念头落定后自然收住思绪，紧接着一定把真正想说的话开口说给{{user}}听。"
        assertEquals(expected,CompanionPrompt.DEFAULT_THINKING_BODY)
        for (raw in listOf("", " \n\t")) {
            val sent = assemble(raw)
            assertEquals(expected.replace("{{user}}","小星"),thinkingBody(sent))
            assertEquals("你好",sent.messages.single { it.role=="user" }.content.substring(sent.messages.single { it.role=="user" }.sourcePrefix))
            assertTrue(sent.messages.first().content.contains("[思考语言]"))
            assertFalse("默认思考段不留未展开的占位符",thinkingBody(sent).contains("{{"))
        }
    }

    @Test fun customReplacesDefaultInTheOpeningAndKeepsEvidenceAndBoundaries() {
        val custom = "按 {{char}} 的习惯想，称呼 {{user}}。"
        val sent = assemble(custom)
        assertEquals("按 林间 的习惯想，称呼 小星。",thinkingBody(sent))
        assertFalse(sent.messages.any{CompanionPrompt.DEFAULT_THINKING_BODY in it.content})
        val user=sent.messages.single { it.role=="user" }
        assertEquals("你好",user.content.substring(user.sourcePrefix))
        assertTrue(sent.messages.first().content.contains(CompanionPrompt.NO_MEMORY_TOOLS))
        val proof = MemoryEvidence(SourceRef("test",7,1),"user","你好","你好",0,"UTC")
        assertTrue(ImmediateMemoryEvidence.visible(proof,sent.messages,true))
        assertTrue(ImmediateMemoryEvidence.visible(proof,assemble("").messages,true))
        val next = CompanionPrompt.forSend(sent.copy(messages=sent.messages+WireMessage("assistant","继续")),emptyList())
        val nextUser=next.messages.single { it.role=="user" }
        assertEquals("你好",nextUser.content.substring(nextUser.sourcePrefix))
        assertEquals(sent.messages.first(),next.messages.first())
        assertEquals(thinkingBody(sent),thinkingBody(next))
        assertEquals(custom,RolePromptStore.decode(RolePromptStore.encode(RolePrompts(thinkingPrompt=custom))).thinkingPrompt)
    }

    @Test fun toolContinuationKeepsTheOpeningThinkingAndTheUserTimeHead() {
        val original=assemble("")
        val user=original.messages.single{it.role=="user"}
        val call=ChatToolCall("synthetic-call","agent_history_search","{}")
        val continued=original.copy(messages=original.messages+listOf(
            WireMessage("assistant","",listOf(call)),
            WireMessage("tool","纯虚构结果",toolCallId=call.id,name=call.name)
        ))
        val sent=CompanionPrompt.forSend(continued,emptyList())
        assertEquals(original.messages.first(),sent.messages.first())
        assertEquals(user,sent.messages.single{it.role=="user"})
        assertTrue(user.content.startsWith("[当前时间] "))
        assertEquals("你好",user.content.substring(user.sourcePrefix))
        assertEquals(1,sent.messages.sumOf{m->Regex.fromLiteral("[思考语言]").findAll(m.content).count()})
        assertTrue(sent.messages.first().content.contains(CompanionPrompt.thinkingLanguage("林间","小星")))
        assertEquals(sent.messages.indexOfFirst{it.role=="assistant"}+1,sent.messages.indexOfFirst{it.role=="tool"})
        assertEquals("纯虚构结果",sent.messages.single{it.role=="tool"}.content)
        assertEquals("tool",sent.messages.last().role)
    }

    @Test fun internalRequestWithoutTurnContextIsNotInjected() {
        val request=TextChatRequest(listOf(WireMessage("system","内部任务"),WireMessage("user","内部输入")))
        val sent=CompanionPrompt.forSend(request,emptyList())
        assertEquals(request.messages,sent.messages)
        assertFalse(sent.messages.any{it.content.contains("[思考语言]")||it.content.endsWith(CompanionPrompt.THINKING_REMINDER)})
    }

    private fun assemble(value:String):TextChatRequest {
        val ready = CompanionPrompt.build(Friend("test","林间","合成角色"),RolePrompts(thinkingPrompt=value),
            emptyList(),"你好",persona=UserPersona(address="小星"),currentMessageId=7) as PromptBuild.Ready
        return CompanionPrompt.forSend(ready.request,emptyList())
    }
    private fun thinkingBody(request:TextChatRequest):String {
        val messages=request.messages
        assertEquals("system",messages.first().role)
        assertEquals(1,messages.sumOf{Regex.fromLiteral("[思考语言]").findAll(it.content).count()})
        assertTrue(messages.none{it.thinkingContext||it.turnContext})
        return messages.first().content.substringAfter("[思考语言]\n","").substringBefore('\n')
    }

    @Test fun languageAndMemoryRangesRemainValid() {
        for(remembered in listOf(false,true)) {
            val refs=if(remembered)listOf(PromptReference("记忆","合成记忆",true,"M1"))else emptyList()
            val request=(CompanionPrompt.build(Friend("cn","林间","合成角色"),
                RolePrompts(),emptyList(),"你好",refs) as PromptBuild.Ready).request
            val header=request.messages.first().content
            val language=CompanionPrompt.thinkingLanguage("林间","旅人")
            assertTrue(header.contains(language))
            assertTrue(request.messages.last().role=="user")
            assertTrue(request.messages.none{it.turnContext||it.thinkingContext})
            assertFalse(language.contains('【'));assertFalse(language.contains('】'))
            val memory=CompanionPrompt.REMEMBERING_GUIDANCE
            assertEquals(!remembered,request.messages.drop(1).any{CompanionPrompt.REMEMBERING_EMPTY in it.content})
            assertTrue(memory.contains(CompanionPrompt.RECALL_HINT))
            assertTrue(memory.contains("手头记得的旧事可以自然带进聊天里"));assertFalse(memory.contains("agent_"))
            assertTrue(header.contains(memory.replace("{{user}}","旅人")))
            val tool=mapOf<String,Any>("type" to "function","function" to mapOf("name" to "agent_memory_update"))
            val sent=CompanionPrompt.forSend(request,listOf(tool))
            val expected=header.replace(CompanionPrompt.NO_MEMORY_TOOLS,"本次仅提供记忆写入工具，不能调用记忆回查工具；记下之前仍要核对来源和版本，并遵守保护要求。")
                .removeSuffix("\n").removeSuffix(request.messages.first().toolInstructions.single().text)+"\n"
            assertEquals(expected,sent.messages.first().content)
            assertFalse(sent.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
            val recallTool=mapOf<String,Any>("type" to "function","function" to mapOf("name" to "agent_recall_search"))
            val recallSent=CompanionPrompt.forSend(request,listOf(recallTool))
            assertTrue(recallSent.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
            assertEquals(CompanionPrompt.DEFAULT_THINKING_BODY.replace("{{user}}","旅人"),thinkingBody(sent))
        }
    }
}
