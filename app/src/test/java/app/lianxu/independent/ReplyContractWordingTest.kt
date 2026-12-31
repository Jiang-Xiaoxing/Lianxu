package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

/**
 * 回话主提示词去说教精简版：只保留协议头、正文对象、可选记账与查旧事工具句，最后一行固定为关系变化编号提示
 * （保证 ToolInstruction 的尾随换行偏移不被 trimEnd 裁掉）；正向非排他边界留在 [人设与成长] 里，不出现负面坏词。
 */
class ReplyContractWordingTest {
    private val source=SourceRef("a",2,1)
    private val context=RoleContext("a",source,mapOf(2L to source),emptyList(),emptyList(),emptyList(),emptyList())
    private val config=ModelConfig("test","test","custom","https://example.invalid","test",64000,2048)
    private val client=object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult=error("Prompt preparation must not call a model")}

    private fun prepared(persona:UserPersona=UserPersona(),readAllowed:Boolean=false,recordEnabled:Boolean=true):PromptBuild.Ready{
        val base=CompanionPrompt.build(Friend("a","合成角色","成年"),RolePrompts(),emptyList(),"问候",emptyList(),capacity=64000,outputLimit=2048,persona=persona) as PromptBuild.Ready
        return RolePlanner(client).prepareReply(base,config,"问候",ExperienceProposal(),context,0,readAllowed,emptyMap(),0,recordEnabled,persona=persona) as PromptBuild.Ready
    }

    private fun replySystem(persona:UserPersona=UserPersona(),readAllowed:Boolean=false,recordEnabled:Boolean=true):String{
        val ready=prepared(persona,readAllowed,recordEnabled)
        return ready.request.messages.first().content.let{
            assertTrue("回话规矩要和人设放在开头",it.contains("[companion.reply.v1]"))
            "[companion.reply.v1]"+it.substringAfter("[companion.reply.v1]")
        }
    }

    @Test fun addressedSentencesAndPersonaPlaceholderExpansion() {
        for((persona,name) in listOf(UserPersona(name="名字",address="小星") to "小星",UserPersona(name="名字") to "名字",UserPersona() to "对方")) {
            val who=UserPersona.expand("{{user}}","角色",persona)
            val system=replySystem(persona)
            assertTrue(system.contains("直接回复给${name}看的正文"))
            val base=CompanionPrompt.build(Friend("a","角色","{{user}}"),RolePrompts(),emptyList(),"你好",persona=persona) as PromptBuild.Ready
            val text=base.request.messages.first().content
            assertTrue(text.contains("你就是角色，正在和${name}一对一聊天。"))
            assertTrue(text.contains("[活人感]"))
            assertTrue(text.contains("[微信口吻]"))
            assertTrue(text.contains(CompanionPrompt.FOREGROUND_GUIDELINE))
            assertTrue("思考段在开头固定系统区展开称呼",text.contains("心里想事情全程用简体中文"))
            assertTrue(text.contains("直接发给${who}"))
            assertTrue(text.contains("[内心独白]"))
            val user=base.request.messages.last{it.role=="user"}
            assertEquals("你好",user.content);assertEquals(0,user.sourcePrefix)
            assertTrue(base.request.messages[base.request.messages.indexOf(user)-1].let{it.role=="system"&&it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")})
            for(systemText in listOf(text,replySystem(persona).substringBefore("{\""))) {
                assertFalse(systemText.contains("{{"));assertFalse(systemText.contains("}}"))
            }
        }
    }

    @Test fun contractIsShortPositiveAndDropsTheOldPreachyLines(){
        val system=replySystem()
        // 旧版说教、负面坏词与重复段已移除。
        for(bad in listOf("别像 AI 助手列提纲","套客服模板","不要输出 JSON","事件→","对自身目标的意义","判断→感受",
            "不用强行附和或跟着","不用每次都说自己有什么感受","的心情是","温和地说出来","分不分、发几条全由你决定",
            "对话中间偶尔出现的间隔提示","工具结果也不能编","不编编号","不用在正文里念出来","别把任一条说成定论")){
            assertFalse("精简后不应再出现：$bad",bad in system)
        }
        assertTrue(system.contains("直接回复给对方看的正文，以你们真实聊过和手头有效资料为准。"))
        val recordOn=replySystem(recordEnabled=true)
        assertTrue(recordOn.contains("笔记中最近关系变化旁的消息编号可以直接用。"))
        // 开启记账时最后一行固定为编号提示，避免末行 conditional 指令被 trimEnd 破坏偏移。
        val contractTail=recordOn.trimEnd().lines().last()
        assertEquals("笔记中最近关系变化旁的消息编号可以直接用。",contractTail)
        assertFalse(recordOn.trimEnd().endsWith("需要核对旧事时可以先顺手查一下，查到再自然接话。"))
        val offHead=prepared(recordEnabled=false).request.messages.first().content
        assertFalse("普通聊天关闭记账时整段清空 [companion.reply.v1]","[companion.reply.v1]" in offHead)
        assertFalse("普通聊天不再出现 relation_event_search 合同句","relation_event_search" in offHead)
    }

    @Test fun nonExclusiveBoundaryIsPositiveInTheFixedHeader(){
        val text=(CompanionPrompt.build(Friend("a","合成角色","成年"),RolePrompts(),emptyList(),"你好",persona=UserPersona(address="小星")) as PromptBuild.Ready).request.messages.first().content
        assertTrue(text.contains("[活人感]"))
        assertTrue(text.contains("你是有独立心性的鲜活个体"))
        assertTrue(text.contains("[微信口吻]"))
        assertFalse("不用负面坏词","不诱导排他依赖" in text)
        assertFalse("不再出现粉红大象句","不要自行给正文加时间标签" in text)
        assertTrue(text.contains(CompanionPrompt.FOREGROUND_GUIDELINE))
    }

    @Test fun toolInstructionsStayAlignedWithTheRenderedWording(){
        for(readAllowed in listOf(false,true)){
            val ready=prepared(UserPersona(address="小星"),readAllowed,recordEnabled=true)
            val head=ready.request.messages.first()
            val content=head.content
            for(part in head.toolInstructions){
                val slice=content.substring(part.start,part.start+part.text.length)
                assertEquals(part.text,slice)
                assertTrue(part.shown)
            }
            val relation=head.toolInstructions.single{RelationshipRecall.NAME in it.tools}
            assertTrue(relation.text.startsWith("要翻更早的旧事、解释或弥补时，先用 relation_event_search 按线索查；查到编号再引用。"))
            val recall=head.toolInstructions.singleOrNull{it.tools==CompanionRecallBudget.readNames}
            if(readAllowed){assertNotNull(recall);assertTrue(recall!!.shown);assertTrue(content.contains("需要核对旧事时可以先顺手查一下，查到再自然接话。"))}
            else{assertFalse(content.contains("需要核对旧事时可以先顺手查一下"));assertTrue(content.contains("本轮未提供旧资料回查工具，直接顺着当前对话自然聊就好。"))}
            val record=head.toolInstructions.singleOrNull{it.tools==setOf(CompanionRecord.NAME)}
            assertNotNull(record);assertTrue(record!!.shown);assertTrue(content.contains("顺手记下来"))

            // recordEnabled=false omits the entire [companion.reply.v1] block and its tool instructions.
            val offReady=prepared(UserPersona(address="小星"),readAllowed,recordEnabled=false)
            val offHead=offReady.request.messages.first()
            assertFalse("[companion.reply.v1]" in offHead.content)
            assertTrue(offHead.toolInstructions.none{RelationshipRecall.NAME in it.tools || CompanionRecord.NAME in it.tools})
        }
    }

    @Test fun recordEnabledToggleStillWorks(){
        val on=prepared(UserPersona(),false,true)
        assertTrue("开启记账时保留提示","顺手记下来" in on.request.messages.first().content)
        val off=prepared(UserPersona(),false,false)
        val system=off.request.messages.first().content
        assertFalse("关掉记账时整段清空 [companion.reply.v1]","[companion.reply.v1]" in system)
        assertTrue("关掉记账且无内容时省略空白笔记消息",off.request.messages.none{it.content.startsWith("[这一轮的笔记")})
        assertFalse("关掉记账时不再提示记下来","顺手记下来" in system)
        assertFalse("关掉记账时不再注入旧版记账工具句","记账" in system)
        assertFalse("关掉记账时不再提消息编号","消息编号" in system)
        assertFalse("关掉记账时不再提 relation_event_search","relation_event_search" in system)
    }
}
