package app.lianxu.independent

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class AdaptiveContextTest {
    private val friend=Friend("a","合成角色","合成设定")
    private fun rounds(n:Int,length:Int=4)=(1..n).flatMap{listOf(Message(it*2L,"a","甲".repeat(length),true,0),Message(it*2L+1,"a","乙".repeat(length),false,1))}
    private fun source(n:Long)=SourceRef("a",n,1)

    @Test fun summaryShrinkFindsTheLongestPrefixWithLogarithmicCostChecks(){
        for(limit in listOf(0,1,326,4095,4096)){
            var checks=0
            assertEquals(limit.coerceAtLeast(1),fittingPrefix(4096){size->checks++;size<=limit})
            assertTrue("cost checks=$checks",checks<=13)
        }
    }

    @Test fun shortHistoryCanExceedFortyWithoutDroppingAnyMessage(){
        val history=rounds(70)
        val result=CompanionPrompt.build(friend,RolePrompts(),history,"今天好吗",adaptive=true) as PromptBuild.Ready
        assertEquals(history.map{it.text},result.request.messages.filter{it.sourceMessageId.isNotBlank()}.map{it.content.substring(it.sourcePrefix)})
        // Fixed-round mode no longer blocks past the limit either; it only waits on a real token overflow.
        assertTrue(CompanionPrompt.build(friend,RolePrompts(),history,"今天好吗") is PromptBuild.Ready)
    }
    @Test fun longHistorySummarizesBeforeFortyAndLeavesMandatoryInputsWhole(){
        val result=CompanionPrompt.build(friend,RolePrompts(),rounds(11,400),"当前原话",capacity=16000,outputLimit=2048,adaptive=true)
        assertEquals(ChatFailure.CONTEXT_NEEDS_MEMORY,(result as PromptBuild.Blocked).reason)
        val huge=listOf(PromptReference("锁定核心","甲".repeat(12000),true))
        assertEquals(ChatFailure.CONTEXT_CAPACITY,(CompanionPrompt.build(friend,RolePrompts(),emptyList(),"当前原话",huge,capacity=16000,adaptive=true) as PromptBuild.Blocked).reason)
    }
    @Test fun optionalSelectionHonorsFifteenCapAndTokenBudget(){
        val refs=(1..24).map{PromptReference("记忆$it","garden "+"x".repeat(250),memoryId="m$it",related=true,priority=0.8)}
        val small=CompanionPrompt.build(friend,RolePrompts(),emptyList(),"garden",refs,capacity=4096,outputLimit=1024,adaptive=true) as PromptBuild.Ready
        assertTrue(small.selectedReferences.isNotEmpty());assertTrue(small.selectedReferences.size<15)
        assertTrue(small.estimatedInputTokens<=AdaptiveContext.inputLimit(4096,1024))
        val large=CompanionPrompt.build(friend,RolePrompts(),emptyList(),"garden",refs,capacity=32000,adaptive=true) as PromptBuild.Ready
        assertEquals(AdaptiveContext.MAX_AUTO_REFERENCES,large.selectedReferences.size)
    }
    @Test fun exactDuplicateSourcesDeduplicateButSeparateEventsAndSeparateFactsSurvive(){
        val first=PromptReference("旧记忆","周五面试",memoryId="m1",sources=setOf(source(1)),priority=1.0)
        val duplicate=first.copy(label="新经历",memoryId="e1")
        val anotherEvent=first.copy(label="另一场面试",memoryId="m2",sources=setOf(source(3)))
        val anotherFact=first.copy(label="同轮另一事实",memoryId="m3",text="准备简历")
        val selected=AdaptiveContext.references("面试",listOf(first,duplicate,anotherEvent,anotherFact),4000)
        assertEquals(3,selected.size);assertTrue(selected.any{it.memoryId=="m2"});assertTrue(selected.any{it.memoryId=="m3"})
    }
    @Test fun weakVectorOnlyCandidatesAreNotPaddedToFifteen(){
        val refs=(1..15).map{PromptReference("记忆$it","完全不同的话题",memoryId="m$it",priority=0.01)}
        assertTrue(AdaptiveContext.references("面试",refs,4000).isEmpty())
        val boundary=PromptReference("用户边界","不要谈住址",true)
        assertEquals(listOf(boundary),AdaptiveContext.references("面试",refs+boundary,4000))
    }
    @Test fun hugeWindowTrimsOptionalReferencesAndKeepsCoreAndForegroundUsable() {
        val refs = (1..40).map { PromptReference("记忆$it", "garden " + "x".repeat(200), memoryId = "m$it", related = true, priority = 0.9) } +
            PromptReference("核心记忆", "核心事实：住在海边。", mandatory = true, memoryId = "core1")
        val history = (1..70).flatMap { n ->
            listOf(Message(n * 2L, "a", "甲".repeat(300), true, n * 120_000L), Message(n * 2L + 1, "a", "乙".repeat(300), false, n * 120_000L + 60_000))
        }
        val result = CompanionPrompt.build(friend, RolePrompts(), history, "garden", refs,
            capacity = 307200, outputLimit = 4096, adaptive = true) as PromptBuild.Ready
        val optional = result.selectedReferences.filter { !it.mandatory }
        assertTrue(optional.size <= AdaptiveContext.MAX_AUTO_REFERENCES)
        assertTrue(optional.sumOf { AdaptiveContext.cost(it) } <= AdaptiveContext.MAX_AUTO_REFERENCE_TOKENS)
        assertTrue(result.selectedReferences.any { it.memoryId == "core1" })
        // 70 轮已超软阈值也不拦前台：物理空间还够就直接 Ready，瘦身留给后台。
        assertTrue(result.estimatedInputTokens <= AdaptiveContext.inputLimit(307200, 4096))
        val costs = history.filter { it.mine }.map { ConservativeTokens.tokens(it.text) * 2 }
        val budget = AdaptiveContext.inputLimit(307200, 4096)
        assertTrue(AdaptiveContext.needsSummary(costs.sum(), budget, 70))
        // 轮数超了但 token 还够：只追到 48 轮（轮数条件绑定）。
        assertEquals(70 - AdaptiveContext.TARGET_ROUNDS, AdaptiveContext.summaryCount(List(70) { 50 }, budget))
        // token 也超了：追到 60% H 以内且不超过 48 轮（token 条件绑定）。
        val big = AdaptiveContext.summaryCount(costs, budget)
        assertTrue(big in 50..69)
        assertTrue(costs.drop(big).sum() <= (AdaptiveContext.historyCap(budget) * AdaptiveContext.TARGET).toLong())
        assertTrue(costs.size - big <= AdaptiveContext.TARGET_ROUNDS)
    }
    @Test fun unansweredTailIsNeverRetirableAndNewestAnsweredRoundIsKept(){
        assertEquals(0,AdaptiveContext.unansweredTailStart(emptyList()))
        assertEquals(3,AdaptiveContext.unansweredTailStart(listOf(true,true,true)))
        assertEquals(0,AdaptiveContext.unansweredTailStart(listOf(false,false)))
        assertEquals(1,AdaptiveContext.unansweredTailStart(listOf(true,false,false)))
        assertEquals(2,AdaptiveContext.retirableCount(listOf(true,true,true)))
        assertEquals(0,AdaptiveContext.retirableCount(listOf(true)))
        assertEquals(0,AdaptiveContext.retirableCount(listOf(true,false,false)))
        assertEquals(1,AdaptiveContext.retirableCount(listOf(true,true,false)))
        assertEquals(2,AdaptiveContext.retirableCount(listOf(true,true),allowLastAnswered=true))
        assertEquals(1,AdaptiveContext.retirableCount(listOf(true,false),allowLastAnswered=true))
        assertEquals(0,AdaptiveContext.retirableCount(listOf(false,false),allowLastAnswered=true))
    }
    @Test fun protectedUnansweredTailReportsCapacityWhileRetirableReportsNeedsMemory(){
        val big="甲".repeat(1500)
        val shielded=listOf(Message(1,"a",big,true,0),Message(2,"a",big,true,1000),Message(3,"a",big,true,2000))
        val shieldedResult=CompanionPrompt.build(friend,RolePrompts(),shielded,"新问",capacity=8192,outputLimit=2048,adaptive=true)
        assertEquals(ChatFailure.CONTEXT_CAPACITY,(shieldedResult as PromptBuild.Blocked).reason)
        val open=listOf(Message(1,"a",big,true,0),Message(2,"a","答",false,1000),Message(3,"a",big,true,2000),
            Message(4,"a","答",false,3000),Message(5,"a",big,true,4000))
        val openResult=CompanionPrompt.build(friend,RolePrompts(),open,"新问",capacity=8192,outputLimit=2048,adaptive=true)
        assertEquals(ChatFailure.CONTEXT_NEEDS_MEMORY,(openResult as PromptBuild.Blocked).reason)
    }
    @Test fun toolSchemaAndOutputReserveReduceAvailableSpace(){
        val refs=(1..20).map{PromptReference("记忆$it","garden "+"x".repeat(200),memoryId="m$it",priority=1.0)}
        fun build(reserve:Int)=CompanionPrompt.build(friend,RolePrompts(),emptyList(),"garden",refs,capacity=8000,adaptive=true,toolReserve=reserve) as PromptBuild.Ready
        val without=build(0);val with=build(3000)
        assertTrue(with.selectedReferences.size<without.selectedReferences.size)
        assertTrue(with.estimatedInputTokens+3000+2048<8000)
    }
    @Test fun completePrefixUsesVolumeAndKeepsNewestRound(){
        assertEquals(0,AdaptiveContext.summaryCount(listOf(100),20))
        assertEquals(2,AdaptiveContext.summaryCount(listOf(400,400,100,100),500))
        assertEquals(1,AdaptiveContext.summaryCount(listOf(850,50,50,50),500))
        assertEquals(3,AdaptiveContext.summaryCount(listOf(100,100,100,900),200))
        assertFalse(AdaptiveContext.needsSummary(100,100000,4))
        assertTrue(AdaptiveContext.needsSummary(700,1000,70))
        assertTrue(AdaptiveContext.needsSummary(800,1000,4))
    }
    @Test fun summaryBatchPrefixCapsRoundsAndTokens(){
        assertEquals(16,AdaptiveContext.batchPrefixCount(List(70){50},70))
        assertEquals(6,AdaptiveContext.batchPrefixCount(List(70){1000},70))
        assertEquals(2,AdaptiveContext.batchPrefixCount(List(10){2500},10))
        assertEquals(10,AdaptiveContext.batchPrefixCount(List(10){100},10))
        assertEquals(1,AdaptiveContext.batchPrefixCount(listOf(7000,10,10),3))
        assertEquals(0,AdaptiveContext.batchPrefixCount(emptyList(),70))
        assertEquals(0,AdaptiveContext.batchPrefixCount(List(5){10},0))
    }
    @Test fun historicalRoleStateIsBoundedWithoutChangingAuthoritativeState(){
        val facts=(1..300).map{CompanionExperience(source(it.toLong()),if(it==1)"周五面试，需要准备简历"else"无关旅行记录 "+"合成".repeat(70),"合成原句")}
        val learning=listOf(RoleLearningState("habit","habit","面试","先倾听", "paused",source(300),version=3))
        val full=RoleContext("a",source(301),(1..301).associate{it.toLong() to source(it.toLong())},emptyList(),emptyList(),learning,facts)
        val selected=AdaptiveContext.roleView(full,"面试",1200)
        assertTrue(ConservativeTokens.tokens(Gson().toJson(selected))<=1200)
        assertTrue(selected.facts.any{it.source==source(1)});assertEquals("paused",selected.learning.single().state)
        assertEquals(300,full.facts.size);assertEquals(301,full.knownSources.size)
    }

    @Test fun customMaxReferencesRaisesAdaptiveRelatedCapAndBudget() {
        val refs = (1..20).map {
            PromptReference("记忆$it", "garden " + "x".repeat(220), memoryId = "m$it", related = true, priority = 0.85)
        }
        val selected = AdaptiveContext.references("garden", refs, 12000, maxReferences = 20)
        assertEquals(20, selected.size)
        val built = CompanionPrompt.build(friend, RolePrompts(), emptyList(), "garden", refs, capacity = 32000, adaptive = true, relatedLimit = 20) as PromptBuild.Ready
        assertEquals(20, built.selectedReferences.size)
    }

    @Test fun allPinnedLearningItemsStayAheadOfOrdinaryLearningWithoutFiveCap() {
        val days = setOf("2026-12-20", "2026-12-21")
        val pinned = (1..7).map { i ->
            RoleLearningState("pin-$i", "habit", "日常", "常驻偏好$i", "active", source(i.toLong()), pinned = true, evidenceDays = days)
        }
        val normal = (1..5).map { i ->
            RoleLearningState("norm-$i", "interest", "花园", "花园兴趣$i" + "很长".repeat(25), "active", source((10 + i).toLong()), pinned = false, evidenceDays = days)
        }
        val full = RoleContext("a", source(30), (1..30).associate { it.toLong() to source(it.toLong()) }, emptyList(), emptyList(), normal + pinned, emptyList())
        val selected = AdaptiveContext.roleView(full, "花园", 4000, includeActions = false, includeEntries = false)
        val selectedIds = selected.learning.map { it.id }.toSet()
        for (i in 1..7) assertTrue("Expected pin-$i kept in roleView", "pin-$i" in selectedIds)

        // Tight budget (exact size of 7 pinned items) keeps all 7 pinned ahead of higher-relevance unpinned learning.
        val pinnedOnlyBudget = ConservativeTokens.tokens(
            Gson().toJson(AdaptiveContext.roleView(full.copy(learning = pinned), "花园", 10000, includeActions = false, includeEntries = false)),
        )
        val tight = AdaptiveContext.roleView(full, "花园", pinnedOnlyBudget, includeActions = false, includeEntries = false)
        assertEquals(7, tight.learning.count { it.pinned })
        assertTrue(tight.learning.none { !it.pinned })

        // adaptive=false RoleContext.prompt also sorts pinned items before unpinned items.
        val promptText = full.prompt()
        val firstPinIdx = promptText.indexOf("常驻偏好7")
        val firstNormIdx = promptText.indexOf("花园兴趣")
        assertTrue(firstPinIdx in 0 until firstNormIdx)
    }
}
