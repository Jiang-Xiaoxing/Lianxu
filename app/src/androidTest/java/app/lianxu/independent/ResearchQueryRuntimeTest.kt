package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色自己挑话题查资料：这轮真正发生的事由程序记下（真实检索词、是否新查、读到原文还是复用、
 * 空结果或断网），材料原样交给角色，最终那句由模型自己写、原样交付。
 *
 * 走真实链路（工具 → 搜索 → 整理 → 终答 → 交付），替身模型只回两种不同的句子与「资料够了」，
 * 不再有程序直出的固定台词。
 */
class ResearchQueryRuntimeTest {

    /** 一次完整链路跑完后手上能核对的东西。 */
    private data class Run(
        val state: String?,
        val answer: String?,
        val messageBody: String?,
        val evidence: List<ResearchEvidence>,
        val searches: List<String>,
        val guides: List<String>,
        val requests: List<TextChatRequest> = emptyList(),
    )

    /** 合成搜索结果：五条都是搜索本身出问题时会看到的文章，标题各不相同。 */
    private fun faultArticles(): List<ResearchEvidence> = listOf(
        "联网搜索失败怎么排查",
        "搜索服务报错自查清单",
        "联网功能突然不能用是什么原因",
        "搜索接口超时的常见原因",
        "手机联网搜索无结果的解决步骤",
    ).mapIndexed { index, title ->
        ResearchEvidence(
            title,
            "https://search.example/p${index + 1}",
            "摘要：$title，先看网络，再看服务状态。",
            body = "正文：$title，先看网络，再看服务状态。",
            layer = "搜索结果",
        )
    }

    /** 一条只有检索摘要的候选：正文没读到，卡片和摘要仍是真的。 */
    private fun summaryOnly(title: String, excerpt: String, url: String) =
        ResearchEvidence(title, url, "搜索结果：$excerpt", layer = "搜索结果")

    /**
     * @param spoken 对方真的发出去的那句话（原话）
     * @param query 角色自己填的检索词
     * @param results 这轮真实搜回来的候选
     * @param fresh 角色在工具参数里要求一份真正的新查询
     * @param readTool 是否同时开了读原文工具（关掉就是只开了检索）
     * @param prepare 在提问前布置旧资料之类的现场
     */
    private fun runChain(
        spoken: String,
        query: String,
        results: List<ResearchEvidence>,
        fresh: Boolean = false,
        failSearch: Boolean = false,
        readTool: Boolean = true,
        contextTokens: Int = 64_000,
        reply: String = "查到了，先放这儿。",
        prepare: suspend (Store, String) -> Unit = { _, _ -> },
    ): Run = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "research-query-" + System.nanoTime()
        val store = Store(context, namespace + ".db")
        val vault = ModelVault(context, namespace, store)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        val searches = mutableListOf<String>()
        val guides = mutableListOf<String>()
        val requests = mutableListOf<TextChatRequest>()
        ResearchDepot.purge()
        try {
            store.add(listOf(Friend("reader", "读者", bio = "合成角色", prompt = "")), false)
            val config = ModelConfig(
                "model", "资料", "custom", "https://example.invalid/v1", "fixture",
                contextTokens = contextTokens, outputTokens = 4096,
            )
            vault.save(config, "synthetic-one")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            if (readTool) ToolRegistry(store).setSwitch("read", true)
            AppServices.createTextClient = {
                object : TextChatClient {
                    override suspend fun complete(
                        config: ModelConfig, key: String, request: TextChatRequest,
                    ): TextChatResult {
                        requests += request
                        guides += request.messages.joinToString("\n") { it.content }
                        val reviewing = request.messages.first().content.startsWith("[research.review]")
                        return TextChatResult.Success(if (reviewing) "资料够了，照实说。" else reply)
                    }
                }
            }
            AppServices.researchSource = object : ResearchSource {
                override val id = "search"
                override suspend fun read(
                    question: String, observeImage: suspend (WireImage) -> String,
                ): List<ResearchEvidence> {
                    searches += question
                    if (failSearch) throw ResearchTransportFailure("合成断网")
                    return results
                }
            }
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val stamp = requireNotNull(ModelAccess(vault).researchCredential()).stamp
            prepare(store, stamp)
            val turn = ledger.begin("reader", spoken, "model")
            val id = tasks.submit(turn, query, "search", stamp) { true }
            // 工具参数里的读法经同一条内存记录交给运行时。
            if (fresh) ResearchRuntime.remember(id, ResearchReadPlan(fresh = true))
            check(ledger.finish(turn.id, turn.attempt, "我挑了点东西去查。"))
            assertTrue(ResearchRuntime.run(store, vault, id))
            val task = requireNotNull(tasks.one(id)) { "任务没有落库" }
            val body = store.readableDatabase.rawQuery(
                "SELECT body FROM messages WHERE id=?", arrayOf(task.message.toString()),
            ).use { if (it.moveToFirst()) it.getString(0) else null }
            Run(
                task.state, task.answer, body, ResearchEvidence.decode(task.evidence),
                searches.toList(), guides.toList(), requests.toList(),
            )
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
            ResearchDepot.purge()
            vault.delete("model")
            store.close()
            context.deleteDatabase(namespace + ".db")
        }
    }

    /** 角色自己挑的话题各带自己的检索词，最终交付的是它这次写的那句。 */
    @Test fun characterChosenTopicsBecomeItsOwnQueriesAndItsOwnAnswer() {
        val cases = listOf(
            Triple(
                "你自己找个话题陪我说说", "海边退潮时间表",
                "我挑了个潮汐表看了看，周六下午五点半退潮。",
            ),
            Triple(
                "你也看看网上有什么新鲜事", "城市观鸟活动 本周",
                "网上说这周六湖边有观鸟活动，想去吗？",
            ),
        )
        for ((spoken, query, reply) in cases) {
            val run = runChain(
                spoken, query,
                listOf(summaryOnly("本周公开活动公告", "周六湖边有观鸟活动，下午两点集合。", "https://out.example/notice")),
                reply = reply,
            )
            assertEquals(spoken, "done", run.state)
            // 角色自己填的检索词原样发出去，这轮只查这一次。
            assertEquals(spoken, listOf(query), run.searches)
            val text = run.requests.last().messages.joinToString("\n") { it.content }
            // 这轮的真实检索词和状态一起交到场上，模型据此自己说话。
            assertTrue(text, "这轮真的新搜过，检索词：$query" in text)
            assertTrue(text, ResearchReply.QUERY in text)
            // 一行真实状态跟人设在指令区，材料区仍在这句话之前。
            assertEquals("这次查资料：网上有返回。", run.statusLine())
            assertTrue(run.topSystem(), run.statusLine() in run.topSystem())
            assertTrue(run.blockBeforeInput())
            // 交付的就是模型这次写的原话。
            assertEquals(reply, run.messageBody)
            assertEquals(reply, run.answer)
            assertThisStepsToolsOnly(run.requests.last())
        }
    }

    /** 真实返回里就有讲「搜索出问题」的文章：它只是检索到的一篇，不成为本机这轮的状态。 */
    @Test fun faultArticlesDoNotBecomeThisRunsOwnState() {
        val reply = "我翻了翻，网上多是些排查帖，我这边这次是真拿到了东西。"
        val run = runChain("你自己找点东西聊聊", "深海鱼为什么发光", faultArticles(), reply = reply)
        assertEquals("done", run.state)
        assertEquals(listOf("深海鱼为什么发光"), run.searches)
        val text = run.requests.last().messages.joinToString("\n") { it.content }
        assertTrue(text, "这轮真的新搜过，检索词：深海鱼为什么发光" in text)
        for (wrong in listOf("不能用了", "没有联网", "搜索有故障")) {
            assertFalse("$wrong 不该被当成这轮的状态", wrong in text)
        }
        assertFalse(ResearchReply.MISS in text)
        // 那几篇讲搜索故障的文章仍然作为真实摘要交到场上。
        assertTrue(text, "联网搜索失败怎么排查" in text)
        // 交付的是模型自己写的回答，不是程序直出的固定台词。
        assertEquals(reply, run.messageBody)
        assertNotEquals("搜到了，这次联网搜索是通的。", run.messageBody)
        assertEquals(3, run.evidence.size)
        // 网页里讲的故障不影响这一行真实状态。
        assertEquals("这次查资料：网上有返回。", run.statusLine())
    }

    /** 同一个题目下模型给出两种不同的回答，两次都原样交付。 */
    @Test fun twoDifferentModelAnswersAreDeliveredExactlyAsWritten() {
        val results = listOf(summaryOnly("本周公开活动公告", "周六湖边有观鸟活动，下午两点集合。", "https://out.example/notice"))
        val first = "我把潮汐表翻了一遍，周六下午五点半退潮。"
        val second = "网上说这周末湖边有观鸟活动，下午两点集合，想去吗？"
        val a = runChain("你自己找个话题说说", "海边退潮时间表", results, reply = first)
        val b = runChain("你自己找个话题说说", "海边退潮时间表", results, reply = second)
        assertEquals("done", a.state)
        assertEquals("done", b.state)
        assertEquals(first, a.messageBody)
        assertEquals(first, a.answer)
        assertEquals(second, b.messageBody)
        assertEquals(second, b.answer)
        assertNotEquals(a.messageBody, b.messageBody)
    }

    /** 角色要求真实新查时，不拿手上留着的旧正文顶替。 */
    @Test fun freshAsksForARealNewQueryInsteadOfTheOldBody() {
        val run = runChain(
            "你自己找个话题再说说", "海边退潮时间表",
            listOf(summaryOnly("今日潮汐表", "周六十七点三十分退潮。", "https://tide.example/today")),
            fresh = true,
            reply = "这回我另找了一份潮汐表，周六十七点三十分退潮。",
        ) { store, stamp ->
            // 上一条提问留下的正文还在临时资料夹里，普通追问会直接翻它。
            val ledger = ChatLedger(store)
            val old = ledger.begin("reader", "海边退潮的事再说说", "model")
            check(ledger.finish(old.id, old.attempt, "上次已经说过一遍了。"))
            ResearchDepot.register(
                store.databaseName, "reader", "search", old.userMessageId, 1L, "海边退潮的事再说说",
                listOf(
                    ResearchEvidence(
                        "旧潮汐表", "https://old.example/tide",
                        "网页正文：旧的退潮时间是傍晚六点。",
                        body = "网页正文：旧的退潮时间是傍晚六点。",
                        layer = "网页正文",
                    )
                ),
                stamp = stamp, taskId = "old-task",
            )
            assertTrue(ResearchDepot.materials(store.databaseName, "reader", "search").isNotEmpty())
        }
        assertEquals("done", run.state)
        assertEquals(listOf("海边退潮时间表"), run.searches)
        val text = run.requests.last().messages.joinToString("\n") { it.content }
        assertTrue(text, "这轮真的新搜过，检索词：海边退潮时间表" in text)
        // 旧正文没有顶替这一轮，也没有被说成复用。
        assertFalse(text, "傍晚六点" in text)
        assertFalse(text, "这轮没有重新搜" in text)
        assertEquals("这回我另找了一份潮汐表，周六十七点三十分退潮。", run.messageBody)
        assertEquals("这次查资料：网上有返回。", run.statusLine())
    }

    /** 普通追问没有要新查时，接着用刚才留在手上的原文，不再搜也不再取网页。 */
    @Test fun ordinaryFollowUpReusesWhatIsAlreadyOnHand() {
        val left = "网页正文：河边书店周六晚上能入场，最晚入场时间是二十点三十分。"
        val spoken = "河边书店周六晚上能入场吗"
        val run = runChain(
            spoken, "河边书店 周六晚上能入场吗",
            emptyList(),
            reply = "接着刚才那份公告说，最晚二十点三十分入场。",
        ) { store, stamp ->
            // 上一问真的查成了：任务已完成、回执消息在，正文留在临时资料夹里。
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val old = ledger.begin("reader", spoken, "model")
            val oldTask = tasks.submit(old, spoken, "search", stamp) { true }
            assertTrue(tasks.claim(oldTask, "prepare"))
            check(ledger.finish(old.id, old.attempt, "我查过一份公告。"))
            assertTrue(tasks.finish(oldTask, "ready", "上次查到的公告"))
            requireNotNull(tasks.deliver(oldTask) { true })
            ResearchDepot.register(
                store.databaseName, "reader", "search", old.userMessageId, 1L, spoken,
                listOf(
                    ResearchEvidence(
                        "河边书店公告", "https://example.invalid/notice",
                        "网页正文：河边书店周六晚上能入场。", body = left, layer = "网页正文",
                    )
                ),
                stamp = stamp, taskId = oldTask,
            )
        }
        assertEquals("done", run.state)
        // 没有新的检索，也没有新的取页。
        assertTrue("不该再搜：" + run.searches, run.searches.isEmpty())
        val text = run.requests.last().messages.joinToString("\n") { it.content }
        assertTrue(text, "这轮没有重新搜，用的是刚才留下的《河边书店公告》" in text)
        assertFalse(text, "这轮真的新搜过" in text)
        // 原文真的到了场上，角色据此回答。
        assertTrue(text, "二十点三十分" in text)
        assertEquals("接着刚才那份公告说，最晚二十点三十分入场。", run.messageBody)
        assertEquals("这次查资料：用的是刚才留下的资料。", run.statusLine())
        assertTrue(run.blockBeforeInput())
    }

    /** 对方要多家对照时，不拿手上某一家的旧材料顶上，照实重新去查。 */
    @Test fun contrastAcrossPlacesForcesARealSearchInsteadOfTheOldMaterial() {
        val old = "河边书店周六晚上能入场吗"
        val spoken = "河边书店 对比附近另一家的闭馆时间，两家都说说"
        val query = "河边书店 另一家书店 闭馆时间 对比"
        val run = runChain(
            spoken, query,
            listOf(summaryOnly("两家书店公告", "河边书店二十点半闭馆，另一家二十一点。", "https://two.example/a")),
            reply = "河边书店二十点半闭馆，另一家二十一点。",
        ) { store, stamp ->
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val oldTurn = ledger.begin("reader", old, "model")
            val oldTask = tasks.submit(oldTurn, old, "search", stamp) { true }
            assertTrue(tasks.claim(oldTask, "prepare"))
            check(ledger.finish(oldTurn.id, oldTurn.attempt, "我查过一份公告。"))
            assertTrue(tasks.finish(oldTask, "ready", "上次查到的公告"))
            requireNotNull(tasks.deliver(oldTask) { true })
            ResearchDepot.register(
                store.databaseName, "reader", "search", oldTurn.userMessageId, 1L, old,
                listOf(
                    ResearchEvidence(
                        "河边书店公告", "https://example.invalid/notice",
                        "网页正文：河边书店周六晚上能入场，二十点半闭馆。",
                        body = "网页正文：河边书店周六晚上能入场，二十点半闭馆。", layer = "网页正文",
                    )
                ),
                stamp = stamp, taskId = oldTask,
            )
        }
        assertEquals("done", run.state)
        // 手上只有一家的旧材料，对照这一问必须真的再查一次。
        assertEquals(listOf(query), run.searches)
        val text = run.requests.last().messages.joinToString("\n") { it.content }
        assertTrue(text, "这轮真的新搜过，检索词：$query" in text)
        assertFalse(text, "这轮没有重新搜" in text)
        assertEquals("这次查资料：网上有返回。", run.statusLine())
    }

    @Test fun emptyResultKeepsTheNothingFoundReply() {
        val run = runChain(
            "你自己找点东西聊聊", "夜场魔术巡演", emptyList(),
            reply = "这次没搜到对得上的东西，回头再给你找找。",
        )
        assertEquals("done", run.state)
        assertEquals(listOf("夜场魔术巡演"), run.searches)
        assertEquals("这次没搜到对得上的东西，回头再给你找找。", run.messageBody)
        assertEquals(1, run.guides.size)
        val text = run.guides.single()
        assertTrue(text, ResearchReply.EMPTY in text)
        // 零条不冒充成功：状态里写清这次检索没有结果。
        assertTrue(text, "这轮检索没有返回任何结果" in text)
        assertTrue(text, "夜场魔术巡演" in text)
        assertFalse(text, ResearchReply.POINTS in text)
        assertTrue(run.evidence.isEmpty())
        assertEquals("这次查资料：网上没有返回结果。", run.statusLine())
    }

    @Test fun offlineSearchKeepsTheOfflineReplyAndTheTermsTried() {
        val run = runChain(
            "你自己找点东西聊聊", "夜场魔术巡演", faultArticles(),
            failSearch = true,
            reply = "这会儿网好像不太行，等会儿再给你找。",
        )
        assertTrue(run.state.orEmpty(), run.state in setOf("tool_offline", "offline"))
        assertEquals("这会儿网好像不太行，等会儿再给你找。", run.messageBody)
        assertTrue(run.searches.isNotEmpty())
        val text = run.guides.single()
        assertTrue(text, ResearchReply.MISS in text)
        // 连不上时如实带出这轮试过的检索词。
        assertTrue(text, "这轮试的检索词：夜场魔术巡演" in text)
        assertFalse(text, "这轮检索没有返回任何结果" in text)
        assertEquals("这次查资料：没连上，网上没取到东西。", run.statusLine())
    }

    @Test fun disabledSourceIsRefusedBeforeAnythingStarts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "research-query-switch-" + System.nanoTime()
        val store = Store(context, namespace + ".db")
        val vault = ModelVault(context, namespace, store)
        val previousSource = AppServices.researchSource
        try {
            store.add(listOf(Friend("reader", "读者", bio = "合成角色", prompt = "")), false)
            val config = ModelConfig("model", "资料", "custom", "https://example.invalid/v1", "fixture")
            vault.save(config, "synthetic-one")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            AppServices.researchSource = object : ResearchSource {
                override val id = "search"
                override suspend fun read(
                    question: String, observeImage: suspend (WireImage) -> String,
                ): List<ResearchEvidence> = emptyList()
            }
            ResearchRuntime.setEnabled(store, vault, "search", false)
            val turn = ChatLedger(store).begin("reader", "你自己找点东西聊聊", "model")
            val target = ResearchTarget("search", "公开资料", "")
            assertFalse(
                ResearchRuntime.submit(store, vault, turn, "海边退潮时间表", target) { true },
            )
            assertTrue(ResearchRuntime.targets(store).none { it.id == "search" })
        } finally {
            AppServices.researchSource = previousSource
            vault.delete("model")
            store.close()
            context.deleteDatabase(namespace + ".db")
        }
    }

    /** 普通问题照原来的整理加回复两步走，交付的仍是模型原话。 */
    @Test fun ordinaryQuestionStillGoesThroughReviewAndReply() {
        val run = runChain(
            "帮我看看海边这周六几点退潮", "海边退潮时间表",
            listOf(
                summaryOnly("今日潮汐表", "周六十七点三十分退潮。", "https://tide.example/today"),
                summaryOnly("海边潮汐月表", "本周末的退潮都在傍晚。", "https://tide.example/month"),
                summaryOnly("观潮提醒", "退潮前半小时到堤上最稳妥。", "https://tide.example/tips"),
            ),
            reply = "这周六十七点三十分退潮，提前半小时到堤上就行。",
        )
        assertEquals("done", run.state)
        assertEquals(listOf("海边退潮时间表"), run.searches)
        assertEquals(2, run.guides.size)
        assertTrue(run.guides.first(), run.guides.first().startsWith("[research.review]"))
        assertEquals("这周六十七点三十分退潮，提前半小时到堤上就行。", run.messageBody)
        assertEquals(3, run.evidence.size)
        assertThisStepsToolsOnly(run.requests.last())
        assertEquals("这次查资料：网上有返回。", run.statusLine())
    }

    /** 上下文很紧时，这轮的实际状态和一条真实短事实仍然在场。 */
    @Test fun tightContextStillCarriesTheStateAndOneRealExcerpt() {
        val long = "周六十七点三十分退潮。" + "海边提醒内容".repeat(180)
        val run = runChain(
            "你自己找个话题说说", "海边退潮时间表",
            listOf(summaryOnly("今日潮汐表", long, "https://tide.example/today")),
            contextTokens = 16_384,
            reply = "周六十七点三十分退潮。",
        )
        assertEquals("done", run.state)
        val text = run.requests.last().messages.joinToString("\n") { it.content }
        assertTrue(text, ResearchReply.QUERY in text)
        assertTrue(text, "这轮真的新搜过，检索词：海边退潮时间表" in text)
        assertTrue(text, "十七点三十分退潮" in text)
        assertEquals("周六十七点三十分退潮。", run.messageBody)
    }

    /** 工具说明只做一处正向引导：角色自己挑话题、自己写检索词，真要新查时才填 fresh。 */
    @Test fun toolDefinitionGuidesTheCharacterToPickItsOwnTopic() {
        val definition = requireNotNull(ResearchRuntime.definition(listOf(ResearchTarget("search", "公开资料", ""))))
        val function = definition["function"] as Map<*, *>
        val description = function["description"] as String
        for (hint in listOf(
            "自己找点东西聊聊", "自己写成具体检索词", "私人信息留在聊天里",
            "直接调用就行", "先不先说由你按当下的心情和语境决定", "查到的结果会在下一次回复里专门交付",
        )) {
            assertTrue(hint, hint in description)
        }
        for (negative in listOf("不要", "别像", "不许", "不能提")) {
            assertFalse("$negative 不该出现在工具说明里：$description", negative in description)
        }
        assertFalse("搜到了，这次联网搜索是通的。" in description)
        val parameters = function["parameters"] as Map<*, *>
        assertEquals(listOf("source", "question"), parameters["required"])
        assertEquals(false, parameters["additionalProperties"])
        val fresh = (parameters["properties"] as Map<*, *>)["fresh"] as Map<*, *>
        assertEquals("boolean", fresh["type"])
        val hint = fresh["description"] as String
        assertTrue(hint, "新查询" in hint)
        assertFalse(hint, "不要" in hint)
        // 没有可用来源时整件工具都不出现。
        assertNull(ResearchRuntime.definition(emptyList()))
    }

    /** 异步交付这一轮不伪造工具结果：请求里没有 tool 消息，也没有 tool_call。 */
    @Test fun asyncDeliveryNeverFakesAToolResult() {
        val run = runChain(
            "你自己找个话题说说", "海边退潮时间表",
            listOf(summaryOnly("今日潮汐表", "周六十七点三十分退潮。", "https://tide.example/today")),
        )
        val request = run.requests.last()
        assertTrue(request.messages.none { it.role == "tool" })
        assertTrue(request.messages.none { it.toolCalls.isNotEmpty() || it.toolCallId.isNotBlank() })
        // 这一行状态只在开头那条 system 里出现一次，材料区不重复。
        val status = run.statusLine()
        assertTrue(status, status.isNotEmpty())
        assertEquals(1, request.messages.count { status in it.content })
        assertTrue(run.topSystem(), status in run.topSystem())
        assertTrue(run.blockBeforeInput())
    }

    /** 终答请求的第一条 system 就是人设那条，这一行真实状态接在它后面。 */
    private fun Run.topSystem(): String =
        requests.lastOrNull()?.messages?.firstOrNull { it.role == "system" }?.content.orEmpty()

    private fun Run.statusLine(): String =
        topSystem().lines().lastOrNull { it.trim().startsWith("这次查资料：") }.orEmpty()

    /** 材料区仍在最后一句对方的话之前，跟原来一样。 */
    private fun Run.blockBeforeInput(): Boolean {
        val messages = requests.lastOrNull()?.messages.orEmpty()
        val blockAt = messages.indexOfFirst { ResearchReply.POINTS in it.content }
        val userAt = messages.indexOfLast { it.role == "user" }
        return blockAt >= 0 && userAt > blockAt
    }

    /** 终答这一轮挂在请求上的工具只有表达方式，而且没有任何没提供的回查提示。 */
    private fun assertThisStepsToolsOnly(request: TextChatRequest) {
        val text = request.messages.joinToString("\n") { it.content }
        assertFalse("翻一翻之前的聊天记录" in text)
        assertFalse("agent_history" in text)
        assertFalse("agent_recall" in text)
        assertFalse("agent_memory" in text)
        assertTrue(text, CompanionPrompt.NO_MEMORY_TOOLS in text)
        val names = request.tools.mapNotNull { tool ->
            (tool["function"] as? Map<*, *>)?.get("name") as? String
        }
        assertEquals(names.size, names.distinct().size)
        assertFalse(ResearchRuntime.TOOL in names)
        assertFalse(ResearchRuntime.TOOL in text)
    }
}
