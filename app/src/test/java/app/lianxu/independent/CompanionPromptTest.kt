package app.lianxu.independent

import org.junit.Test
import org.junit.Assert.*
import java.time.Instant
import java.time.ZoneId

class CompanionPromptTest {
    private val f=Friend("a","合成甲","仅供测试的人设","角色固定要求")
    @Test fun sharedProfileUsesTheCharacterNameAndKeepsAuthoredWords(){
        val p=RolePrompts(characterDefinition="用户原设定：我是 AI 研究员",extra="附加要求",expression="轻声说话")
        val profile=CompanionPrompt.profile(f,p,UserPersona())
        assertTrue(profile.contains("你就是合成甲，正在和"))
        assertFalse(profile.contains("AI 伴侣角色"))
        assertTrue(profile.contains("用户原设定：我是 AI 研究员"))
        assertTrue(profile.contains("附加要求"));assertTrue(profile.contains("轻声说话"))
        val head=(CompanionPrompt.build(f,p,emptyList(),"你好") as PromptBuild.Ready).request.messages.first().content
        assertFalse(head.contains("当前程序"));assertFalse(head.contains("没法上网"))
        assertFalse(head.contains("目前没有可用的网页搜索或浏览工具"));assertFalse(head.contains("不能假称查过网页"))
        assertTrue(head.contains("行动以本轮授权为准"))
        assertFalse(head.contains("只有对方开启主动联系后"));assertFalse(head.contains("不能保证准时联系或一定送到"))
    }
    @Test fun orderedLayersRawUserAndTimeFooter(){
        val p=RolePrompts(expression="自定义表达 {{character}}",extra="附加要求",examples=listOf(DialogueExample("示例用户","示例回复")),examplesEnabled=true)
        val history=listOf(Message(1,"a","近期原话",true,0),Message(2,"a","近期回复",false,1))
        val result=CompanionPrompt.build(f,p,history,"当前\n用户原文",listOf(PromptReference("记忆","有效事实",true,"M1")),listOf("待确认"),Instant.parse("2026-10-25T12:00:00Z"),ZoneId.of("Asia/Shanghai")) as PromptBuild.Ready
        val m=result.request.messages
        assertTrue(m[0].content.contains("角色固定要求"));assertTrue(m[0].content.contains("自定义表达 合成甲"))
        assertFalse(m.any{"语气示例" in it.content||it.content in setOf("示例用户","示例回复")})
        assertEquals("近期原话",m[2].content);assertEquals("近期回复",m[3].content);assertEquals(0,m[2].sourcePrefix);assertTrue(m[1].historyNote);assertEquals("[1970年1月1日 星期四 08:00]",m[1].content)
        assertTrue(m[4].turnContext && m[4].content.contains("有效事实"));assertTrue(m[5].turnContext && m[5].content.contains("待确认"))
        assertTrue(m[6].tailSlot)
        assertTrue(m[7].role=="system" && m[7].historyNote && m[7].turnContext && m[7].content.startsWith("[当前时间] 2026年10月25日 星期日 20:00") && m[7].content.contains("距上条消息约"))
        assertEquals("当前\n用户原文",m[8].content);assertEquals(0,m[8].sourcePrefix)
        assertTrue(m[0].content.contains("[内心独白]"));assertEquals(1,m.count{it.turnContext&&it.tailSlot});assertTrue(m.none{it.thinkingContext});assertFalse(m.any{"内部判断提示" in it.content})
        assertEquals(1,m.count{it.content.contains("[当前时间]")});assertEquals(1,m.count{it.role=="user"&&it.content.substring(it.sourcePrefix)=="当前\n用户原文"});assertEquals(1,m.count{it.content.contains("[内心独白]")});assertEquals("自定义表达 {{character}}",p.expression)
    }
    /** 「内部判断提示」已整套删掉：角色以前写过、开过的也不再拼进去，末尾只留程序时间参考。 */
    @Test fun oldInternalPromptIsIgnoredAndTailKeepsOnlyTime(){
        val old=RolePromptStore.decode("""{"expression":"","extra":"","internalPrompt":"旧的内部规则","internalEnabled":true,"thinkingNone":false}""")
        assertFalse("internalPrompt" in RolePromptStore.encode(old));assertFalse("thinkingNone" in RolePromptStore.encode(old))
        for(p in listOf(RolePrompts(),old)){
            val m=(CompanionPrompt.build(f,p,emptyList(),"hi") as PromptBuild.Ready).request.messages
            assertFalse(m.any{"内部判断提示" in it.content||"旧的内部规则" in it.content});val user=m.last{it.role=="user"};val clock=m[m.indexOf(user)-1];assertTrue(clock.role=="system"&&clock.historyNote&&clock.turnContext&&clock.content.startsWith("[当前时间] "));assertEquals("hi",user.content);assertEquals(0,user.sourcePrefix)
            assertEquals(1,m.count{it.content.contains("[内心独白]")});assertTrue(m.first().content.contains("[内心独白]"))
        }
    }
    @Test fun noSilentHistoryOrCoreTrimming(){
        val over=(1..41).flatMap{listOf(Message(it*2L,"a","用户",true,0),Message(it*2L+1,"a","回复",false,1))}
        // Over the round limit is no longer a block; every round still goes in (no silent trimming).
        assertEquals(82,(CompanionPrompt.build(f,RolePrompts(),over,"hi") as PromptBuild.Ready).request.messages.count{it.sourceMessageId.isNotBlank()})
        val core=listOf(PromptReference("core","x".repeat(10000),true))
        assertEquals(ChatFailure.CONTEXT_CAPACITY,(CompanionPrompt.build(f,RolePrompts(),emptyList(),"hi",core,capacity=4096,outputLimit=1024) as PromptBuild.Blocked).reason)
    }
    @Test(expected=IllegalArgumentException::class) fun crossRoleHistoryRejected(){CompanionPrompt.build(f,RolePrompts(),listOf(Message(1,"b","other",true,0)),"hi")}
    @Test fun retiredEnabledExamplesStaySavedButNeverEnterPrompt(){
        val p=RolePrompts(examples=listOf(DialogueExample("saved-example","saved-reply")),examplesEnabled=true,examplesClosed=false)
        val m=(CompanionPrompt.build(f,p,emptyList(),"hi",pending=listOf("one","two","three","four")) as PromptBuild.Ready).request.messages
        assertFalse(m.any{it.content=="saved-example"||it.content=="saved-reply"});assertFalse(m.any{it.content.contains("four")});assertEquals(1,p.examples.size)
    }
    @Test fun replyRoundDropsTheTemplateToneReference(){
        val tone=PromptReference(CompanionPrompt.TONE_LABEL,RelationTemplate.STEADY.prompt(),true)
        val summary=PromptReference(RelationshipPrompt.LABEL,"信任=0.3，亲近=0.2",true)
        val kept=CompanionPrompt.replyReferences(listOf(tone,summary))
        assertEquals(listOf(summary),kept)
        assertFalse(kept.any{"主动交流语气" in it.text||"不催促、不施压" in it.text})
        // The original bundle keeps the tone for control interpretation; reply/proactive filter it.
        assertTrue(listOf(tone,summary).any{it.label==CompanionPrompt.TONE_LABEL})
    }
    @Test fun duplicateGuidanceInUserTextIsNotMistakenForTheProgramSpan(){
        val copy=CompanionPrompt.RECALL_HINT
        val ready=CompanionPrompt.build(f,RolePrompts(extra="自填要求里引用了一段：\n$copy"),emptyList(),"哎") as PromptBuild.Ready
        val first=ready.request.messages.first().content
        assertTrue("the user's own copy stays verbatim",first.contains(copy))
        assertEquals(2,first.split(copy).size-1)
        val withoutTools=CompanionPrompt.forSend(ready.request,emptyList()).messages.first().content
        assertEquals(1,withoutTools.split(copy).size-1)
        assertTrue(withoutTools.contains("自填要求里引用了一段：\n$copy"))
        val sent=CompanionPrompt.forSend(ready.request,listOf(mapOf<String,Any>("type" to "function","function" to mapOf<String,Any>("name" to "agent_history_search"))))
        assertEquals(2,sent.messages.first().content.split(copy).size-1)
        assertTrue("the user's copy is untouched by the tool hint toggle",sent.messages.first().content.contains(copy))
    }
    @Test fun aReferenceThatCarriesExperiencesCountsAsRemembering(){
        val blob=PromptReference("可撤回的经历与状态","[手机保存的经历]来源12v1（昨天）: 她说还得加班",true,remembers=true)
        val messages=(CompanionPrompt.build(f,RolePrompts(),emptyList(),"哎",listOf(blob)) as PromptBuild.Ready).request.messages
        assertTrue(messages.any{blob.text in it.content})
        assertFalse(messages.any{CompanionPrompt.REMEMBERING_EMPTY in it.content})
    }
    @Test fun nonMemoryReferencesPrecedeTheTurnSpecificEmptyNote(){
        val role=PromptReference("关系","合成关系资料",mandatory=true)
        val ready=CompanionPrompt.build(f,RolePrompts(),emptyList(),"哎",listOf(role)) as PromptBuild.Ready
        val messages=ready.request.messages
        assertFalse(CompanionPrompt.REMEMBERING_EMPTY in messages.first().content)
        assertTrue("[你记得的相关往事]" in messages[1].content)
        assertTrue(role.text in messages[1].content)
        assertFalse(messages.any{CompanionPrompt.REMEMBERING_EMPTY in it.content})
        assertTrue(messages[2].tailSlot)
        assertTrue(messages[3].role=="system"&&messages[3].historyNote&&messages[3].turnContext&&messages[3].content.startsWith("[当前时间] "))
        val user=messages[4];assertEquals("user",user.role);assertEquals("哎",user.content);assertEquals(0,user.sourcePrefix)
    }
    @Test fun memorySelectionAndCapacityChargeOnlyTheEmittedMessages(){
        val ref=PromptReference("事实","短记忆",mandatory=true,memoryId="M1")
        for(adaptive in listOf(false,true))for(refs in listOf(emptyList(),listOf(ref))){
            fun build(cap:Int)=CompanionPrompt.build(f,RolePrompts(),emptyList(),"你好",refs,capacity=cap,
                adaptive=adaptive,outputLimit=256,now=Instant.EPOCH,zone=ZoneId.of("UTC"))
            val ready=build(8192) as PromptBuild.Ready
            val cost=ready.request.messages.sumOf{ConservativeTokens.tokens(it.content)+8}
            assertEquals(cost,ready.estimatedInputTokens)
            val capacity=(cost..8192).first{(if(adaptive)AdaptiveContext.inputLimit(it,256) else it-256)>=cost}
            assertTrue(build(capacity) is PromptBuild.Ready)
            assertEquals(ChatFailure.CONTEXT_CAPACITY,(build(capacity-1) as PromptBuild.Blocked).reason)
        }
    }
    @Test fun adaptiveReferencesCanSpendTheEmptyNoteBudgetOnlyIfAMemoryReplacesIt(){
        fun build(cap:Int,refs:List<PromptReference>)=CompanionPrompt.build(f,RolePrompts(),emptyList(),"你好",refs,
            adaptive=true,capacity=cap,outputLimit=512,now=Instant.EPOCH,zone=ZoneId.of("UTC")) as PromptBuild.Ready
        val baseCost=build(8192,emptyList()).estimatedInputTokens
        val fact=PromptReference("事实","短记忆",memoryId="M1",priority=1.0)
        val headerAndFactCost=build(8192,listOf(fact)).estimatedInputTokens
        // Without emptyRecall credit, a tight budget must actually fit the emitted memory block plus AdaptiveContext headroom.
        val tight=(baseCost..8192).first{AdaptiveContext.inputLimit(it,512)>=headerAndFactCost+32}
        val recalled=build(tight,listOf(fact))
        assertEquals(listOf(fact),recalled.selectedReferences)
        assertFalse(recalled.request.messages.any{CompanionPrompt.REMEMBERING_EMPTY in it.content})

        val tooTight=(baseCost..8192).first{AdaptiveContext.inputLimit(it,512) in baseCost until headerAndFactCost}
        val skipped=build(tooTight,listOf(fact))
        assertTrue(skipped.selectedReferences.isEmpty())
        assertEquals(baseCost,skipped.estimatedInputTokens)
    }
    @Test fun roughRecencyOnlyNamesHowLongAgoItWas(){
        val day=86_400_000L
        val now=1_700_000_000_000L
        assertEquals("今天",MemoryDates.relative(now,now))
        assertEquals("昨天",MemoryDates.relative(now-day,now))
        assertEquals("前天",MemoryDates.relative(now-2*day,now))
        assertEquals("5天前",MemoryDates.relative(now-5*day,now))
        assertEquals("10天前",MemoryDates.relative(now-10*day,now))
        assertTrue(MemoryDates.relative(now-60*day,now).let{it.endsWith("日")})
    }
    @Test fun cancelLeaseRejectsLateCommit(){val l=ChatAttemptLease();l.cancel();var wrote=false;assertFalse(l.commit{wrote=true;true});assertFalse(wrote)}
    @Test fun successfulLeaseCommitsOnce(){val l=ChatAttemptLease();var writes=0;assertTrue(l.commit{writes++;true});assertFalse(l.commit{writes++;true});assertEquals(1,writes)}
    @Test fun naturalMemoryRulesApplyWithCustomExpressionAndKeepEvidenceSeparate(){
        val raw="你还记得我之前说过什么吗？";val p=RolePrompts(expression="自定义语气",extra="保留附加要求")
        val m=(CompanionPrompt.build(f,p,emptyList(),raw,listOf(PromptReference("已确认","当前事实",true,"M1")),listOf("未确认建议")) as PromptBuild.Ready).request.messages
        val fixed=m.first().content
        assertTrue(fixed.contains(CompanionPrompt.FOREGROUND_GUIDELINE))
        assertTrue(fixed.contains(CompanionPrompt.RECALL_HINT))
        assertTrue(fixed.contains("自定义语气"));assertTrue(fixed.contains("保留附加要求"))
        val user=m.single{it.role=="user"};assertEquals(raw,user.content);assertEquals(0,user.sourcePrefix);assertTrue(m[m.indexOf(user)-1].let{it.role=="system"&&it.historyNote&&it.turnContext&&it.content.startsWith("[当前时间] ")});assertTrue(fixed.contains("[内心独白]"));assertEquals(1,m.count{it.turnContext&&it.tailSlot})
        assertTrue(m.any{"[隐约有点印象的事" in it.content&&"未确认建议" in it.content})
    }
    @Test fun proactiveRecallGuidanceStaysPositiveAndOnlyShowsWithSearchTools(){
        val guidance=CompanionPrompt.REMEMBERING_GUIDANCE
        for(phrase in listOf("具体的过往","由来","细节","换关键词","翻记忆","查清脉络","记忆里没写细","当时原话","翻聊天记录","确认后再回应"))assertTrue("positive guidance should include '$phrase'",guidance.contains(phrase))
        for(negative in listOf("别编","不要编","不能编","瞎编","胡编","乱编","别瞎"))assertFalse("positive guidance must not include '$negative'",guidance.contains(negative))
        assertTrue(CompanionPrompt.REMEMBERING_EMPTY.contains("以前的事"))
        val ready=(CompanionPrompt.build(f,RolePrompts(),emptyList(),"聊聊以前") as PromptBuild.Ready).request
        assertTrue(ready.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
        fun tool(name:String)=mapOf<String,Any>("type" to "function","function" to mapOf("name" to name))
        val recall=CompanionPrompt.withCapabilities(ready,listOf(tool("agent_recall_search")))
        val history=CompanionPrompt.withCapabilities(ready,listOf(tool("agent_history_search")))
        val none=CompanionPrompt.withCapabilities(ready,emptyList())
        val writeOnly=CompanionPrompt.withCapabilities(ready,listOf(tool("agent_memory_update")))
        val historyRead=CompanionPrompt.withCapabilities(ready,listOf(tool("agent_history_read")))
        assertTrue(recall.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
        assertTrue(history.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
        assertFalse(none.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
        assertFalse(writeOnly.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
        assertFalse(historyRead.messages.first().content.contains(CompanionPrompt.RECALL_HINT))
        assertTrue(recall.messages.first().content.contains(CompanionPrompt.FOREGROUND_GUIDELINE))
        assertTrue(history.messages.first().content.contains(CompanionPrompt.FOREGROUND_GUIDELINE))
    }
    @Test fun overhauledPromptsDropCustomerServiceToneAndBackendStateJargon(){
        val planner=RolePlanner(object:TextChatClient{override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest)=TextChatResult.Failure(ChatFailure.NETWORK)})
        val config=ModelConfig("m","m","custom","https://example.invalid","m",64000,2048)
        val persona=UserPersona(address="小星")
        val now=1_700_000_000_000L
        val current=SourceRef(f.id,1L,1)
        val roleContext=RoleContext(f.id,current,mapOf(1L to current),emptyList(),emptyList(),listOf(RoleLearningState("learning-1","habit","聊天方式","先听再问","active",current)),emptyList())
        val formalPrompts=RolePrompts(characterDefinition="克制稳重的博物馆修复师，说话正式有分寸。",expression="用词正式、言简意赅，想清楚再回答。")
        val possessivePrompts=RolePrompts(characterDefinition="黏人爱吃醋的青梅竹马。",expression="短句直来直去，爱耍小性子。")
        for(prompts in listOf(RolePrompts(),formalPrompts,possessivePrompts)){
            val base=CompanionPrompt.build(f,prompts,emptyList(),"你好",persona=persona) as PromptBuild.Ready
            val prepared=planner.prepareReply(base,config,"你好",ExperienceProposal(),roleContext,now,readAllowed=false,semantic=emptyMap(),toolReserve=0,recordEnabled=false,persona=persona) as PromptBuild.Ready
            val systemText=prepared.request.messages.filter{it.role=="system"}.joinToString("\n"){it.content}
            assertFalse("普通聊天关闭记账时不含 [companion.reply.v1]",systemText.contains("[companion.reply.v1]"))
            assertTrue(systemText.contains("先听再问"))
            assertFalse(systemText.contains("已经确定"))
            assertTrue(systemText.contains("[活人感]"))
            assertTrue(systemText.contains("小星"))
            assertFalse("frontstage growth rule carries no old exclusion negative wording","不诱导排他依赖" in systemText)
            if(prompts.expression.isNotBlank())assertTrue(systemText.contains(prompts.expression))
            for(banned in listOf("适度关心","温和表达不同意见","脱口而出","别端着","viewpoint","interest","habit","candidate","developing","active","paused","人设与成长共同规则",
                "目前没有可用的网页搜索或浏览工具","查不到新东西就坦白说不确定","拿不准就直接说不确定","不是你亲眼看到的","但须忠于依据并说明不确定","别把任一条说成定论")){
                assertFalse("prepared foreground system prompts should not contain '$banned'",banned in systemText)
            }
            val head=prepared.request.messages.first().content
            assertTrue(head.contains("[内心独白]"))
            assertTrue(head.contains("心里想事情全程用简体中文"))
            assertTrue(head.contains("用「我」的第一人称"))
            assertTrue(head.contains("直接发给小星"))
            assertTrue(prepared.request.messages.none{it.content.contains("{{user}}")&&"[内心独白]" in it.content})
        }
        val polish=RolePolishProtocol.request(RoleCreationText("合成名","话少毒舌。","","短句","",""),config)
        assertTrue(polish.messages.first().content.contains("保留原文的口语感、性格棱角和个人味道"))
        assertTrue(polish.messages.first().content.contains("不补写空白字段"))
        @Suppress("UNCHECKED_CAST") val voiceDesc=(OrderedChatReply.definition["function"] as Map<String,Any>)["description"] as String
        assertTrue(voiceDesc.contains("自然口语化"))
    }
    @Test fun blankExpressionOmitsSectionAndCustomExpressionPassesVerbatimInBothModes(){
        val dailyBlank=(CompanionPrompt.build(f,RolePrompts(expression="   ",cardStyleMode=""),emptyList(),"你好") as PromptBuild.Ready).request.messages.first().content
        assertFalse(dailyBlank.contains("[表达方式]"))
        assertFalse(dailyBlank.contains("像真人在手机上聊天一样"))
        val cardBlank=(CompanionPrompt.build(f,RolePrompts(expression="",cardStyleMode="card",cardSystemPrompt="原卡引导"),emptyList(),"你好") as PromptBuild.Ready).request.messages.first().content
        assertFalse(cardBlank.contains("[表达方式]"))
        assertTrue(cardBlank.contains("[原卡系统引导]"))
        val custom="说话短句利落，不爱用感叹号。"
        val dailyCustom=(CompanionPrompt.build(f,RolePrompts(expression=custom,cardStyleMode=""),emptyList(),"你好") as PromptBuild.Ready).request.messages.first().content
        assertTrue(dailyCustom.contains("[表达方式]\n$custom\n"))
        val cardCustom=(CompanionPrompt.build(f,RolePrompts(expression=custom,cardStyleMode="card",cardSystemPrompt="原卡引导"),emptyList(),"你好") as PromptBuild.Ready).request.messages.first().content
        assertTrue(cardCustom.contains("[表达方式]\n$custom\n"))
    }
}
