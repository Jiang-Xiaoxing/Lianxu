package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置网页的多轮查资料：离线样例走真实链路（工具 → 整理 → 读原文 → 补搜 → 最终回复），
 * 断言进度记录、检索与读页上限、候选是否真的交给整理模型，以及原文是否真的进了最终请求。
 */
class ResearchProgressRuntimeTest {

    private class Fixture(
        val reviews: MutableList<String> = mutableListOf(),
        var pages: Map<String, String> = emptyMap(),
        val redirects: Map<String, String> = emptyMap(),
        var broken: Set<String> = emptySet(),
        var candidates: List<ResearchEvidence> = listOf(
            ResearchEvidence("河边书店公告", "https://a.example/notice", "公告：本周末开放时间有变。", body = "公告：本周末开放时间有变。"),
            ResearchEvidence("社区公告栏", "https://b.example/board", "公告栏：夜间活动通知。", body = "公告栏：夜间活动通知。"),
            ResearchEvidence("书店公众号", "https://c.example/post", "推文：周五延长营业。", body = "推文：周五延长营业。"),
        ),
        /** 补搜时依次返回的下一批候选；用完就沿用 [candidates]。 */
        val rescues: MutableList<List<ResearchEvidence>> = mutableListOf(),
        /** 第几次真正取页时抓一份当时落库的进度。 */
        var snapshotOnRead: Int = 0,
        val failReply: Boolean = false,
        val stickerReply: Boolean = false,
        val question: String = "周六晚上能入场吗",
        val contextTokens: Int = 64_000,
        val onSearch: suspend (Store, String) -> Unit = { _, _ -> },
        val onReply: suspend (Store, ModelVault) -> Unit = { _, _ -> },
    ) {
        val searches: MutableList<String> = mutableListOf()
        val opened: MutableList<String> = mutableListOf()
        val guides: MutableList<String> = mutableListOf()
        val reviewInputs: MutableList<String> = mutableListOf()
        val outputs: MutableList<String> = mutableListOf()
        val snapshots: MutableList<ResearchProgress> = mutableListOf()
        val reads = AtomicInteger()
        var store: Store? = null
        var taskId: String? = null

        private fun capture() {
            val db = store?.readableDatabase ?: return
            val id = taskId ?: return
            ResearchJournal.read(db, id)?.let { snapshots += it }
        }

        suspend fun read(question: String): List<ResearchEvidence> {
            reads.incrementAndGet()
            if (question.startsWith("https://")) {
                opened += question
                if (snapshotOnRead > 0 && opened.size == snapshotOnRead) capture()
                if (question in broken) throw java.io.IOException("打不开这个网页")
                val body = pages[question] ?: "正文：$question"
                return listOf(
                    ResearchEvidence(
                        candidates.firstOrNull { it.url == question }?.title ?: question.substringAfter("https://"),
                        redirects[question] ?: question,
                        ("网页正文：" + body).ifBlank { "网页正文" }.take(200), body = body,
                    )
                )
            }
            searches += question
            onSearch(requireNotNull(store), question)
            if (searches.size > 1 && reviews.firstOrNull() == "NO_NETWORK") throw java.io.IOException("补搜失败")
            if (searches.size > 1 && rescues.isNotEmpty()) return rescues.removeAt(0)
            return candidates
        }

        /** 最终回复那一次的请求正文，用来核对原文真的交给了主模型。 */
        val replyRequest get() = guides.lastOrNull().orEmpty()
        val reviewRequest get() = reviewInputs.lastOrNull().orEmpty()
    }

    /** 替身只看真正收到的候选：从请求正文里抽出网址，模型挑哪一篇完全由运行时的输入决定。 */
    private fun pickUrls(text: String): List<String> =
        Regex("""https://[^\s，。；、「」]+""").findAll(text).map { it.value }.distinct().toList()

    private fun withRuntime(
        fixture: Fixture,
        reply: String = "查到了，周五到二十一点，周末照常。",
        body: suspend (Store, ModelVault, ResearchTasks, String, String, Fixture) -> Unit,
    ): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "research-progress-" + System.nanoTime()
        val store = Store(context, namespace + ".db")
        val vault = ModelVault(context, namespace, store)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        ResearchDepot.purge()
        try {
            store.add(listOf(Friend("reader", "读者", bio = "合成角色", prompt = "")), false)
            val config = ModelConfig("model", "资料", "custom", "https://example.invalid/v1", "fixture",
                contextTokens = fixture.contextTokens, outputTokens = 4096)
            vault.save(config, "synthetic-one")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            ToolRegistry(store).setSwitch("read", true)
            if (fixture.stickerReply) {
                val bytes = StickerFixtures.png("🐱", "找到啦", 0xfff6debd.toInt())
                assertTrue(Stickers.add(store, bytes.inputStream()))
                val entry = Stickers.list(store.readableDatabase).single()
                assertTrue(Stickers.update(store.writableDatabase, entry, "找到啦"))
            }
            AppServices.createTextClient = { object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    val guide = request.messages.first().content
                    val input = request.messages.joinToString("\n") { it.content }
                    fixture.guides += input
                    if (guide.startsWith("[research.review]")) {
                        fixture.reviewInputs += request.messages.last().content
                        val scripted = fixture.reviews.removeFirstOrNull() ?: "资料够了，照实说。"
                        val answer = when {
                            scripted == "THROW" -> throw IllegalStateException("整理没做成")
                            scripted == "TRUNCATED" -> return TextChatResult.Failure(ChatFailure.TRUNCATED, 200)
                            scripted == "PICK_LAST" -> pickUrls(input).lastOrNull()?.let { "读原文：$it" } ?: "资料够了，照实说。"
                            scripted == "PICK_FIRST" -> pickUrls(input).firstOrNull()?.let { "读原文：$it" } ?: "资料够了，照实说。"
                            else -> scripted
                        }
                        fixture.outputs += answer
                        return TextChatResult.Success(answer)
                    }
                    fixture.onReply(store, vault)
                    if (fixture.failReply) error("最终请求中断")
                    fixture.outputs += reply
                    if (fixture.stickerReply) {
                        assertTrue(request.tools.any { toolNameOf(it) == SendSticker.NAME })
                        assertTrue("找到啦" in input)
                        return TextChatResult.Success("", listOf(ChatToolCall("result", SendSticker.NAME,
                            """{"segments":[{"type":"sticker","label":"找到啦"},{"type":"text","text":"周五到九点。"}]}""")))
                    }
                    return TextChatResult.Success(reply)
                }
            } }
            AppServices.researchSource = object : ResearchSource {
                override val id = "search"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String) = fixture.read(question)
            }
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val stamp = requireNotNull(ModelAccess(vault).researchCredential()).stamp
            val turn = ledger.begin("reader", fixture.question, "model")
            val id = tasks.submit(turn, fixture.question, "search", stamp) { true }
            ledger.finish(turn.id, turn.attempt, "我去查一下。")
            fixture.store = store
            fixture.taskId = id
            assertTrue(ResearchRuntime.run(store, vault, id))
            body(store, vault, tasks, id, stamp, fixture)
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
            ResearchDepot.purge()
            vault.delete("model")
            if (fixture.stickerReply) Stickers.directory(store).deleteRecursively()
            store.close()
            context.deleteDatabase(namespace + ".db")
        }
    }

    private fun ResearchTasks.progressOf(id: String): ResearchProgress =
        requireNotNull(ResearchJournal.read(store.readableDatabase, id)) { "任务没有进度记录" }

    @Test fun newChatIsOnlyReadOnceAtFinalRequestTime() {
        lateinit var pending: ChatTurn
        val fixture = Fixture(
            reviews = mutableListOf("追查：周六夜场入场规则", "读原文：https://a.example/notice"),
            onSearch = { store, query ->
                if (query == "周六晚上能入场吗") {
                    val ledger = ChatLedger(store)
                    val fresh = ledger.begin("reader", "我十七点二十才到南门", "model")
                    check(ledger.finish(fresh.id, fresh.attempt, "我记住南门了"))
                    store.add(listOf(Friend("other", "邻居", bio = "合成角色", prompt = "")), false)
                    val other = ledger.begin("other", "另一个角色的秘密", "model")
                    check(ledger.finish(other.id, other.attempt, "只在隔壁聊过"))
                    pending = ledger.begin("reader", "这句仍在等回复", "model")
                }
            },
            onReply = { store, _ ->
                // 回答已经组装好，普通消息此时才完成。发布可以等它，已发送的请求不会改变。
                check(ChatLedger(store).finish(pending.id, pending.attempt, "这句在请求发出后才说"))
            },
        )
        withRuntime(fixture) { _, _, tasks, id, _, f ->
            assertEquals("done", tasks.one(id)?.state)
            assertEquals(listOf(f.question, "周六夜场入场规则"), f.searches)
            assertEquals(2, f.reviewInputs.size)
            assertTrue(f.guides.dropLast(1).all { "南门" !in it && "仍在等回复" !in it && "隔壁" !in it })
            val sent = f.replyRequest
            assertTrue(sent, "我十七点二十才到南门" in sent && "我记住南门了" in sent)
            assertEquals(1, Regex(f.question).findAll(sent).count())
            for (absent in listOf("我去查一下", "另一个角色的秘密", "只在隔壁聊过", "仍在等回复", "请求发出后才说")) {
                assertFalse(absent, absent in sent)
            }
        }
    }

    @Test fun jointAndStagedMuseumSearchesDeliverTheSameTwoOriginals() {
        val a = "https://science.example/visit"
        val b = "https://history.example/visit"
        val qa = "site:science.example last entry"
        val qb = "site:history.example last entry"
        val pages = mapOf(
            a to "科学馆最晚入场 17:15，闭馆 18:00。",
            b to "自然馆最晚入场 17:30，闭馆 17:50。",
        )
        fun results(tag: String, official: String? = null) = (1..5).map { i ->
            val url = if (i == 5 && official != null) official else "https://$tag.example/p$i"
            ResearchEvidence("$tag 第 $i 条", url, "周六开放。".repeat(220)+"末尾条款-$tag-$i")
        }
        val broad = results("all")
        val science = results("science", a)
        val history = results("history", b)
        val batch = mutableListOf(
            "追查：$qa\n追查: SITE:science.example   last entry\n追查：$qb\n追查：超出额度",
            "读原文：$a\n读原文：$b\n追查：无剩余次数",
        )
        val staged = mutableListOf("追查：$qa", "读原文：$a\n追查：$qb", "读原文：$b")
        for ((rounds, plan) in listOf(3 to staged, 2 to batch)) {
            val fixture = Fixture(
                question = "周六 17:20 到，两家博物馆哪家还能进？对比两家官网。",
                contextTokens = 64_000, reviews = plan, pages = pages, candidates = broad,
                rescues = mutableListOf(science, history),
            )
            withRuntime(fixture) { _, _, tasks, id, _, f ->
                assertEquals("done", tasks.one(id)?.state)
                assertEquals(listOf(f.question, qa, qb), f.searches)
                assertEquals(listOf(a,b), f.opened)
                assertEquals(rounds, f.reviewInputs.size)
                assertEquals(3 + rounds + 2 + 1, tasks.one(id)?.steps)
                assertEquals(3, tasks.progressOf(id).searches)
                assertEquals(2, tasks.progressOf(id).pages)
                assertTrue(f.guides.first().contains("每方一行"))
                assertFalse(f.guides[1].contains("每方一行"))
                for (item in broad + science + history) {
                    assertTrue(item.url, item.url in f.reviewRequest)
                    assertTrue(item.title, item.excerpt.takeLast(10) in f.reviewRequest)
                }
                for ((url, body) in pages) {
                    assertTrue(url, url in f.replyRequest)
                    assertTrue(body, body in f.replyRequest)
                }
            }
        }
    }

    @Test fun limitedContextKeepsOneSupplementPerReview(): Unit = withRuntime(
        Fixture(
            contextTokens = 16_384,
            reviews = mutableListOf("追查：甲馆\n追查：过早的猜测", "追查：乙馆", "资料够了"),
        ),
    ) { _, _, _, _, _, f ->
        assertEquals(listOf(f.question, "甲馆", "乙馆"), f.searches)
        assertEquals(3, f.reviewInputs.size)
        assertFalse(f.guides.first().contains("每方一行"))
    }

    @Test fun longAddressesPreserveAnIntermediateReviewForLateConditions(): Unit = withRuntime(
        Fixture(
            contextTokens = 64_000,
            reviews = mutableListOf("追查：甲馆\n追查：乙馆", "读原文：https://a.example/v5", "资料够了"),
            candidates = (1..5).map { ResearchEvidence("总览$it", "https://all.example/v$it", "总览") },
            rescues = mutableListOf(
                (1..5).map { ResearchEvidence("甲$it", "https://a.example/v$it", "甲".repeat(1190)+"迟到例外$it") },
                (1..5).map { ResearchEvidence("乙$it", "https://b.example/v$it?x="+"x".repeat(1700), "乙馆简介$it") },
            ),
        ),
    ) { _, _, _, _, _, f ->
        assertEquals(3, f.reviewInputs.size)
        assertTrue("迟到例外5" in f.reviewInputs[1])
        assertTrue("乙馆简介5" in f.reviewInputs[2])
        assertEquals(listOf("https://a.example/v5"), f.opened)
    }

    @Test fun oneFailureInAPairRetainsTheOtherAndSpendsTheAttempt() {
        for (failure in listOf("甲馆", "乙馆")) {
            val fixture = Fixture(
                reviews = mutableListOf("追查：甲馆\n追查：乙馆", "读原文：https://ok.example/visit\n追查：额外查询"),
                rescues = mutableListOf(listOf(ResearchEvidence("官网","https://ok.example/visit","参观时间"))),
                pages = mapOf("https://ok.example/visit" to "最后入场 17:30"),
                onSearch = { _, query -> if (query==failure) throw java.io.IOException("补搜失败") },
            )
            withRuntime(fixture) { _, _, tasks, id, _, f ->
                assertEquals("done", tasks.one(id)?.state)
                assertEquals(listOf(f.question, "甲馆", "乙馆"), f.searches)
                assertEquals(2, tasks.progressOf(id).searches)
                assertEquals(0, tasks.progressOf(id).remainingSearches)
                assertTrue("最后入场 17:30" in f.replyRequest)
            }
        }
    }

    @Test fun interruptedReviewUsesAvailableEvidenceAndPreservesLastStep(): Unit = withRuntime(
        Fixture(reviews = mutableListOf("TRUNCATED"))
    ) { _, _, tasks, id, _, fixture ->
        val task = requireNotNull(tasks.one(id))
        assertEquals("done", task.state)
        assertEquals(3, task.steps)
        assertEquals(0, tasks.progressOf(id).pages)
        assertTrue("本周末开放时间有变" in fixture.replyRequest)
    }

    @Test fun finalAnswerCanLeadWithAnOfferedStickerAndStillHasSources(): Unit =
        withRuntime(Fixture(stickerReply = true)) { store, _, tasks, id, _, fixture ->
            val task = requireNotNull(tasks.one(id))
            assertEquals("done", task.state)
            assertEquals(3, task.steps)
            assertTrue(task.evidence != "[]")
            assertEquals(1, fixture.searches.size)
            val message = requireNotNull(store.message(task.message))
            assertEquals("找到啦", message.sticker?.label)
            assertEquals(0, message.stickerPosition)
            assertEquals("周五到九点。", message.text)
            val parts = requireNotNull(OrderedChatReply.forMessage(message, task.layout))
            assertEquals(listOf(true, false), parts.map { it.sticker })
        }

    @Test fun oneSearchIsOftenEnoughAndStopsThere(): Unit = withRuntime(Fixture()) { _, _, tasks, id, _, fixture ->
        assertEquals(1, Regex("周六晚上能入场吗").findAll(fixture.replyRequest).count())
        assertFalse("我去查一下。" in fixture.replyRequest)
        val task = requireNotNull(tasks.one(id))
        val progress = tasks.progressOf(id)
        assertEquals("done", task.state)
        // 一次检索、一次整理、一次最终回复，没有为了凑步骤再搜一遍。
        assertEquals(3, task.steps)
        assertEquals(1, progress.searches)
        assertEquals(0, progress.pages)
        assertEquals(3, progress.candidates)
        assertEquals(listOf(ResearchStage.SEARCH, ResearchStage.REVIEW), progress.actions.map { it.stage })
        assertEquals("检索 1 次 · 已读 0 篇", progress.tally())
    }

    @Test fun supplementalFailureKeepsEvidenceWithoutClaimingAnotherSuccessfulSearch(): Unit = withRuntime(
        Fixture(reviews=mutableListOf("追查：河边书店周末时间", "NO_NETWORK"))
    ) { _, _, tasks, id, _, fixture ->
        assertEquals("done", requireNotNull(tasks.one(id)).state)
        assertEquals(1, tasks.progressOf(id).searches)
        assertEquals(0, tasks.progressOf(id).pages)
        assertTrue("本周末开放时间有变" in fixture.replyRequest)
    }

    @Test fun allFiveLateConditionsReachTheReviewerEvenWhenCardsOnlyShowThree(): Unit = withRuntime(
        Fixture(candidates=(1..5).map { i ->
            ResearchEvidence("馆方公告 $i", "https://m$i.example/visit", "背景资料".repeat(160)+"条件 $i：三脚架须先取得场馆许可")
        })
    ) { _, _, _, _, _, fixture ->
        for (i in 1..5) assertTrue("条件 $i：三脚架须先取得场馆许可" in fixture.reviewRequest)
    }

    @Test fun secondSearchOnlyWhenTheReviewAsksForOne(): Unit = withRuntime(
        Fixture(reviews = mutableListOf("追查：河边书店 周五几点关门", "资料够了，照实说。")),
    ) { _, _, tasks, id, _, fixture ->
        val task = requireNotNull(tasks.one(id))
        val progress = tasks.progressOf(id)
        assertEquals("done", task.state)
        // 检索、整理、补搜、整理、回复。
        assertEquals(5, task.steps)
        assertEquals(2, progress.searches)
        assertEquals(2, fixture.searches.size)
        assertEquals(
            listOf(ResearchStage.SEARCH, ResearchStage.REVIEW, ResearchStage.RESCUE, ResearchStage.REVIEW),
            progress.actions.map { it.stage },
        )
        // 记录里只有真实发生的外部动作：补搜那一行带实际的检索词和结果数。
        val rows = progress.records()
        assertEquals(2, rows.size)
        assertTrue(rows[1], "补搜" in rows[1])
        assertTrue(rows[1], "3 条" in rows[1])
    }

    @Test fun everyCandidateReachesTheReviewModelAndTheFifthCanBeRead(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("PICK_LAST", "资料够了，照实说。"),
            candidates = (1..5).map {
                ResearchEvidence(
                    "候选 $it", "https://p$it.example/a", "第 $it 条的摘要。",
                    body = if (it == 5) "" else "第 $it 条的片段。",
                )
            },
            pages = mapOf("https://p5.example/a" to "唯一正确内容：周五二十二点停止入场。"),
        ),
    ) { _, _, tasks, id, _, fixture ->
        val progress = tasks.progressOf(id)
        // 五条候选都真的进了整理请求：卡里只放得下三条，供模型挑选的候选是五条。
        val review = fixture.reviewRequest
        (1..5).forEach { assertTrue("第 $it 条候选没交给整理模型：$review", "https://p$it.example/a" in review) }
        assertEquals(5, pickUrls(review).size)
        assertTrue("候选" in review)
        // 替身只从收到的候选里挑网址，挑中的正是第 5 条；正文与出处一起进了最终请求。
        assertEquals("https://p5.example/a", fixture.opened.single())
        val request = fixture.replyRequest
        assertTrue(request, "周五二十二点停止入场" in request)
        assertTrue(request, "https://p5.example/a" in request)
        assertEquals(1, progress.pages)
        assertEquals(1, progress.tries)
    }

    @Test fun rescueKeepsTheEarlierBatchSelectable(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("追查：河边书店 周五 夜场", "读原文：https://p3.example/a", "资料够了，照实说。"),
            candidates = (1..5).map { ResearchEvidence("首批 $it", "https://p$it.example/a", "首批第 $it 条的摘要。") },
            rescues = mutableListOf(
                listOf(
                    ResearchEvidence("补搜甲", "https://n1.example/a", "补搜甲摘要。"),
                    ResearchEvidence("补搜乙", "https://n2.example/a", "补搜乙摘要。"),
                )
            ),
            pages = mapOf("https://p3.example/a" to "首批第三篇的正文：夜场二十点停止检票。"),
        ),
    ) { _, _, tasks, id, _, fixture ->
        val progress = tasks.progressOf(id)
        // 补搜之后，前一批的候选仍然可以选：整理请求里两批网址都在。
        val second = fixture.reviewInputs[1]
        assertTrue("https://n1.example/a" in second)
        assertTrue("https://p3.example/a" in second)
        // 挑中的是第一轮的第三篇，正文和出处对得上，也真的读成了一篇。
        assertEquals("https://p3.example/a", fixture.opened.single())
        assertTrue(fixture.replyRequest, "夜场二十点停止检票" in fixture.replyRequest)
        assertEquals(1, progress.pages)
        assertEquals(2, progress.searches)
        assertEquals(listOf(ResearchStage.SEARCH, ResearchStage.REVIEW, ResearchStage.RESCUE, ResearchStage.REVIEW, ResearchStage.READ), progress.actions.map { it.stage })
    }

    @Test fun successfulOfficialPageReplacesItsSnippetAndFailedMirrorOnRedirect(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("读原文：https://www.example.org/notice/\n读原文：https://m.example.org/notice"),
            candidates = listOf(
                requireNotNull(publicEvidence("本馆官网", "https://www.example.org/notice/", "旧摘要里写周五闭馆", "搜索结果")),
                requireNotNull(publicEvidence("手机版", "https://m.example.org/notice", "手机站未核对的内容", "搜索结果")),
                requireNotNull(publicEvidence("本馆官网", "https://www.example.org/notice", "重复的旧摘要", "搜索结果")),
            ),
            pages = mapOf("https://www.example.org/notice/" to "原文确认周一闭馆，节假日例外。"),
            redirects = mapOf("https://www.example.org/notice/" to "https://www.example.org/notice"),
            broken = setOf("https://m.example.org/notice"),
        ),
    ) { _, _, tasks, id, _, fixture ->
        val sources = ResearchEvidence.decode(requireNotNull(tasks.one(id)).evidence)
        assertEquals(listOf("https://www.example.org/notice"), sources.map { it.url })
        assertTrue(sources.single().excerpt.contains("原文确认周一闭馆"))
        assertTrue(fixture.replyRequest.contains("原文确认周一闭馆"))
        assertFalse("手机站未核对" in fixture.replyRequest || "m.example.org" in fixture.replyRequest || "旧摘要" in fixture.replyRequest)
        assertEquals(1, fixture.reviewInputs.size)
        assertEquals(1, tasks.progressOf(id).pages)
        assertEquals(2, tasks.progressOf(id).tries)
    }

    @Test fun failedOnlyArticleCanBeReplacedOnceWithAnotherCandidate(): Unit = withRuntime(
        Fixture(
            question = "核对故宫官网开放时间",
            reviews = mutableListOf("读原文：https://a.example/notice", "读原文：https://b.example/board"),
            broken = setOf("https://a.example/notice"),
            pages = mapOf("https://b.example/board" to "替代来源有完整公告。"),
        ),
    ) { _, _, tasks, id, _, fixture ->
        assertEquals(listOf("https://a.example/notice", "https://b.example/board"), fixture.opened)
        assertEquals(2, fixture.reviewInputs.size)
        assertFalse("https://a.example/notice" in fixture.reviewInputs.last())
        assertEquals(1, fixture.searches.size)
        assertTrue("替代来源有完整公告" in fixture.replyRequest)
        assertEquals(1, tasks.progressOf(id).pages)
        assertEquals(2, tasks.progressOf(id).tries)
    }

    @Test fun summariesAreNotReadPagesUntilTheBodyArrives(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("读原文：https://p2.example/a\n读原文：https://p4.example/a"),
            candidates = (1..5).map { ResearchEvidence("候选 $it", "https://p$it.example/a", "第 $it 条的摘要。") },
            pages = mapOf(
                "https://p2.example/a" to "第二篇正文：周五夜场加开到二十一点。",
                "https://p4.example/a" to "第四篇正文：停车位先到先得。",
            ),
            snapshotOnRead = 2,
        ),
    ) { _, _, tasks, id, _, fixture ->
        // 读第二篇的过程中：第一条已经读成（已读 1），第二条正在进行，摘要一条都没算成已读。
        val during = fixture.snapshots.single()
        assertEquals(1, during.pages)
        assertEquals(2, during.tries)
        assertEquals(ResearchStage.READ, during.running?.stage)
        assertEquals("候选 4", during.running?.detail)
        assertEquals("p4.example", during.running?.source)
        assertEquals("正在读《候选 4》", during.headline())
        assertEquals("p4.example · 第 2 篇原文", during.subtitle())
        assertEquals("检索 1 次 · 已读 1 篇", during.tally())

        // 跑完之后：已读两篇，历史与底部统计一致，整理步不拿候选条数冒充读过几篇。
        val progress = tasks.progressOf(id)
        assertEquals(2, progress.pages)
        assertEquals("检索 1 次 · 已读 2 篇", progress.tally())
        assertEquals(
            listOf(
                "周六晚上能入场吗 · 5 条结果",
                "候选 2 · p2.example",
                "候选 4 · p4.example",
            ),
            progress.records(),
        )
        assertTrue(progress.history().none { it.stage == ResearchStage.REVIEW })
    }

    @Test fun severalOriginalsReachTheFinalModelTogether(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("读原文：https://a.example/notice\n读原文：https://c.example/post", "资料够了，照实说。"),
            pages = mapOf(
                "https://a.example/notice" to "周五延长到二十一点，入口在北门。",
                "https://c.example/post" to "周五活动期间出示会员卡免费入场。",
            ),
        ),
    ) { _, _, tasks, id, _, fixture ->
        val task = requireNotNull(tasks.one(id))
        val progress = tasks.progressOf(id)
        val request = fixture.replyRequest
        assertEquals("done", task.state)
        assertEquals(2, progress.pages)
        assertEquals(2, progress.tries)
        assertEquals(
            listOf(ResearchStage.SEARCH, ResearchStage.REVIEW, ResearchStage.READ, ResearchStage.READ),
            progress.actions.map { it.stage },
        )
        // 两篇原文都进了最终请求，出处和正文对得上。
        assertTrue(request, "周五延长到二十一点" in request)
        assertTrue(request, "会员卡免费入场" in request)
        assertTrue(request, "https://a.example/notice" in request)
        assertTrue(request, "https://c.example/post" in request)
    }

    @Test fun conflictingPagesBothReachTheModel(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("读原文：https://a.example/notice\n读原文：https://b.example/board"),
            pages = mapOf(
                "https://a.example/notice" to "闭馆时间二十一点整。",
                "https://b.example/board" to "闭馆时间二十二点整。",
            ),
        ),
    ) { _, _, _, _, _, fixture ->
        val request = fixture.replyRequest
        assertTrue(request, "二十一点整" in request)
        assertTrue(request, "二十二点整" in request)
    }

    @Test fun pageLimitStopsAtFiveOriginals(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf((1..6).joinToString("\n") { "读原文：https://p$it.example/a" }, "资料够了，照实说。"),
            candidates = (1..6).map {
                ResearchEvidence("资料 $it", "https://p$it.example/a", "第 $it 篇的摘要。", body = "第 $it 篇的正文。")
            },
        ),
    ) { _, _, tasks, id, _, fixture ->
        val progress = tasks.progressOf(id)
        assertEquals(1, progress.searches)
        assertEquals(5, progress.pages)
        assertEquals(5, progress.tries)
        assertFalse(progress.canRead)
        assertEquals(5, fixture.opened.size)
        // 检索、整理、五篇原文、回复。
        assertEquals(8, requireNotNull(tasks.one(id)).steps)
    }

    @Test fun brokenAndEmptyPagesAreNotCountedWhileTheRestRuns(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf(
                "读原文：https://a.example/notice\n读原文：https://b.example/board\n读原文：https://c.example/post",
                "资料够了，照实说。",
            ),
            pages = mapOf("https://b.example/board" to ""),
            broken = setOf("https://a.example/notice"),
        ),
    ) { _, _, tasks, id, _, fixture ->
        val progress = tasks.progressOf(id)
        val targets = ToolRegistry(tasks.store).targets().map { it.id }
        // 打不开的那篇和一个字都没有的都不算读过，剩下那篇照读不误。
        assertEquals(
            "actions=${progress.actions} opened=${fixture.opened} targets=$targets outputs=${fixture.outputs}",
            1, progress.pages,
        )
        // 三次尝试都真的发出去了，失败的两次也占尝试预算。
        assertEquals(3, progress.tries)
        assertEquals(listOf("https://a.example/notice", "https://b.example/board", "https://c.example/post"), fixture.opened)
        assertEquals("done", requireNotNull(tasks.one(id)).state)
    }

    @Test fun retryKeepsTheSearchesAlreadySpent(): Unit = withRuntime(Fixture(reviews = mutableListOf("THROW"))) { _, _, tasks, id, stamp, _ ->
        val failed = requireNotNull(tasks.one(id))
        assertEquals("failed", failed.state)
        val next = requireNotNull(tasks.retry(id, stamp))
        val carried = tasks.progressOf(next)
        // 重试接着花剩下的预算：第一次检索和已经花的步骤都带过来。
        assertEquals(1, carried.searches)
        assertEquals(0, carried.pages)
        assertEquals(failed.steps, requireNotNull(tasks.one(next)).steps)
        assertNull(carried.running)
    }

    @Test fun retryKeepsTheFailedReadAttempts(): Unit = withRuntime(
        Fixture(
            reviews = mutableListOf("读原文：https://a.example/notice"),
            failReply = true,
            broken = setOf("https://a.example/notice"),
        ),
    ) { _, _, tasks, id, stamp, _ ->
        val failed = requireNotNull(tasks.one(id))
        assertEquals("failed", failed.state)
        val carried = tasks.progressOf(id)
        // 打不开的那一篇已经发出去过：尝试次数留下，已读仍是零。
        assertEquals(1, carried.tries)
        assertEquals(0, carried.pages)
        val next = requireNotNull(tasks.retry(id, stamp))
        val after = tasks.progressOf(next)
        assertEquals(1, after.tries)
        assertEquals(0, after.pages)
        assertEquals(carried.actions, after.actions)
    }

    @Test fun interruptedProcessKeepsTheProgressForTheReceipt(): Unit = withRuntime(Fixture()) { store, _, tasks, id, stamp, _ ->
        val db = store.readableDatabase
        val task = requireNotNull(tasks.one(id))
        // 换一个进程接手：原来那道 working 的查询按中断处理，进度照旧读得回来。
        ResearchJournal.put(db, id, ResearchProgress(
            listOf(ResearchAction(ResearchStage.SEARCH, "周六晚上", 5, 1L), ResearchAction(ResearchStage.READ, "公告", 1, 2L, "a.example")),
            running = ResearchAction(ResearchStage.READ, "公告二", 2, 3L, "b.example"),
            tries = 3,
        ))
        db.execSQL("UPDATE research_tasks SET state='working',owner=? WHERE id=?", arrayOf<Any>("other-process", id))
        tasks.recover("this-process")
        val recovered = requireNotNull(tasks.one(id))
        assertEquals("failed", recovered.state)
        val progress = requireNotNull(tasks.one(id)?.progress?.let(ResearchProgress::decode))
        assertEquals(1, progress.pages)
        assertEquals(3, progress.tries)
        assertEquals(listOf("周六晚上 · 5 条结果", "公告 · a.example"), progress.records())
        // 恢复后标题照旧写着刚才在读哪一篇。
        assertEquals("正在读《公告二》", progress.headline())
        assertNotEquals(task.state, recovered.state)
        // 手动重试接着用已经花掉的预算，不从零开始。
        val next = requireNotNull(tasks.retry(id, stamp))
        assertEquals(3, tasks.progressOf(next).tries)
    }

    @Test fun retainedMaterialShowsAsBrowsingWithoutSearch(): Unit = withRuntime(Fixture()) { _, vault, tasks, id, stamp, fixture ->
        fixture.reviews += "够用"
        val store = tasks.store
        val ledger = ChatLedger(store)
        val second = ledger.begin("reader", "周六晚上入场要预约吗", "model")
        val secondId = tasks.submit(second, "周六晚上入场要预约吗", "search", stamp) { true }
        ledger.finish(second.id, second.attempt, "我再看看。")
        assertTrue(ResearchRuntime.run(store, vault, secondId))
        val progress = tasks.progressOf(secondId)
        assertEquals(1, progress.actions.count { it.stage == ResearchStage.REUSE })
        assertEquals(0, progress.searches)
        assertEquals(0, progress.pages)
    }

    private suspend fun ResearchTasks.follow(
        vault: ModelVault, stamp: String, question: String, searchTerm: String = question,
    ): ResearchTask {
        val ledger = ChatLedger(store)
        val turn = ledger.begin("reader", question, "model")
        val id = submit(turn, searchTerm, "search", stamp) { true }
        ledger.finish(turn.id, turn.attempt, "我再看看。")
        assertTrue(ResearchRuntime.run(store, vault, id))
        return requireNotNull(one(id)).also {
            assertEquals("done", it.state)
            assertTrue(it.message > 0)
        }
    }

    private fun ResearchTasks.assertFresh(result: ResearchTask, url: String) {
        val progress = progressOf(result.id)
        assertEquals(1, progress.searches)
        assertFalse(progress.actions.any { it.stage == ResearchStage.REUSE })
        assertEquals(listOf(url), ResearchEvidence.decode(result.evidence).map { it.url })
    }

    @Test fun inFlightArticleStaysInItsOwnTask() {
        var nested = false
        var nestedResult: ResearchTask? = null
        val first = "https://a.example/hours"
        val second = "https://b.example/fees"
        lateinit var fixture: Fixture
        fixture = Fixture(
            question = "故宫周一开放时间",
            candidates = listOf(ResearchEvidence("故宫", first, "故宫公告", body = "故宫周一闭馆，门票分两季。")),
            onReply = { store, vault ->
                if (!nested) {
                    nested = true
                    val tasks = ResearchTasks(store)
                    val prior = requireNotNull(tasks.one(requireNotNull(fixture.taskId)))
                    assertEquals("working", prior.state)
                    assertTrue(ResearchDepot.materials(store.databaseName, "reader").any { it.url == first })
                    fixture.candidates = listOf(ResearchEvidence("故宫票务", second, "票务信息", body = "本月票价以公告为准。"))
                    nestedResult = tasks.follow(vault, prior.stamp, "故宫门票多少钱")
                }
            },
        )
        withRuntime(fixture) { _, _, tasks, id, _, f ->
            assertTrue(nested)
            tasks.assertFresh(requireNotNull(nestedResult), second)
            assertEquals(2, f.searches.size)
            assertEquals(listOf(first), ResearchEvidence.decode(requireNotNull(tasks.one(id)).evidence).map { it.url })
        }
    }

    @Test fun originalSourceAndShortDetailsUseReviewedPagesWithoutSearchingAgain(): Unit = withRuntime(
        Fixture(question = "海边展馆参观安排", candidates = listOf(
            ResearchEvidence("海边展馆官网", "https://hall.example/info", "公告",
                body = "本馆允许带狗入内，17时停止入馆。学生票优惠见下表，馆内有餐厅。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        for (question in listOf("那官网上写几点停止入馆？","请问一下馆里现在能带狗吗",
            "那学生票有优惠吗？","那里面有餐厅吗？","海边展馆有学生票优惠吗？")) {
            f.reviews += "够用"
            val result = tasks.follow(vault,stamp,question)
            val progress = tasks.progressOf(result.id)
            assertTrue(question,progress.reused)
            assertEquals(0,progress.searches)
            assertTrue(f.reviewInputs.any { question in it && "https://hall.example/info" in it })
            assertTrue("允许带狗入内" in f.replyRequest)
        }
        assertEquals(listOf(f.question), f.searches)
    }

    @Test fun askingForOfficialSourceCanReplaceAnUnofficialPage(): Unit = withRuntime(
        Fixture(question = "海边展馆参观安排", candidates = listOf(
            ResearchEvidence("游记", "https://tour.example/blog", "游记", body = "16时停止入馆。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        val url = "https://hall.example/info"
        f.candidates = listOf(ResearchEvidence("海边展馆官网", url, "公告", body = "17时停止入馆。"))
        f.reviews += "追查：海边展馆官网停止入馆时间"
        val result = tasks.follow(vault,stamp,"那官网上写几点停止入馆？")
        assertTrue(f.reviewInputs.any { "https://tour.example/blog" in it && "官网上写" in it })
        val progress = tasks.progressOf(result.id)
        assertTrue(progress.reused)
        assertEquals(1,progress.searches)
        assertEquals(listOf(url), ResearchEvidence.decode(result.evidence).map { it.url })
        assertEquals(listOf(f.question,"海边展馆官网停止入馆时间"),f.searches)
    }

    @Test fun aKeywordAloneDoesNotAnswerThePriceQuestion(): Unit = withRuntime(
        Fixture(question = "故宫开放时间", candidates = listOf(
            ResearchEvidence("故宫公告", "https://palace.example/hours", "公告", body = "故宫八点半开门，门票提前七天预约。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        val price = "https://palace.example/prices"
        f.candidates = listOf(ResearchEvidence("票价表", price, "成人票四十元", body = "成人票四十元。"))
        f.reviews += "追查：故宫门票价格"
        val result = tasks.follow(vault, stamp, "那门票多少钱")
        assertTrue(f.reviewInputs.any { "门票提前七天预约" in it && "门票多少钱" in it })
        assertEquals(listOf("故宫开放时间","故宫门票价格"), f.searches)
        assertEquals(1, tasks.progressOf(result.id).searches)
        assertEquals(listOf(price), ResearchEvidence.decode(result.evidence).map { it.url })
        assertTrue("成人票四十元" in f.replyRequest)
    }

    @Test fun reviewCutShortCannotSettleAnUnprovenDetail(): Unit = withRuntime(
        Fixture(question = "故宫开放时间", candidates = listOf(
            ResearchEvidence("故宫公告", "https://palace.example/time", "公告", body = "故宫门票提前七天预约。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        f.reviews += "TRUNCATED"
        f.candidates = listOf(ResearchEvidence("故宫票务", "https://palace.example/new", "门票四十元"))
        val result = tasks.follow(vault, stamp, "故宫门票多少钱")
        assertEquals(listOf("故宫开放时间","故宫门票多少钱"), f.searches)
        assertEquals(1, tasks.progressOf(result.id).searches)
        assertTrue("门票四十元" in f.replyRequest)
    }

    @Test fun enoughLocalFactsAvoidAnotherSearchAndTheSameQuestionNeedsNoReview(): Unit = withRuntime(
        Fixture(question = "故宫博物院 开放时间", candidates = listOf(
            ResearchEvidence("故宫博物院公告", "https://palace.example/notice", "公告",
                body = "故宫博物院淡季八点半开门，下午三点半停止入馆。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        val before = f.reviewInputs.size
        val repeated = tasks.follow(vault, stamp, "故宫博物院 开放时间", "故宫博物院开放时间")
        assertTrue(tasks.progressOf(repeated.id).reused)
        assertEquals(before, f.reviewInputs.size)
        f.reviews += "够用"
        val detail = tasks.follow(vault, stamp, "故宫博物院淡季几点停止入馆")
        assertEquals(before + 1, f.reviewInputs.size)
        assertTrue(tasks.progressOf(detail.id).reused)
        assertEquals(0, tasks.progressOf(detail.id).searches)
        assertEquals(1, f.searches.size)
        assertTrue("三点半停止入馆" in f.replyRequest)
    }

    @Test fun expandedQueryUsesTheNamedMuseumAndItsVerifiedPagesInsteadOfOldSnippets(): Unit = withRuntime(
        Fixture(
            question = "北京故宫博物院开放时间 参观公告 淡季开门时间",
            candidates = (1..5).map { n -> requireNotNull(publicEvidence(
                "候选$n", "https://palace.example/page$n", "检索摘要$n", "搜索结果")) },
            reviews = mutableListOf("读原文：https://palace.example/page4\n读原文：https://palace.example/page5"),
            pages = mapOf("https://palace.example/page4" to "淡季八点半开门，下午三点半停止入馆。",
                          "https://palace.example/page5" to "故宫博物院淡季参观公告，下午三点半停止入馆。"),
        ),
    ) { _, vault, tasks, id, stamp, f ->
        val urls = listOf("https://palace.example/page4", "https://palace.example/page5")
        assertEquals(urls, ResearchEvidence.decode(requireNotNull(tasks.one(id)).evidence).map { it.url })
        assertFalse("检索摘要1" in f.replyRequest)
        f.reviews += "够用"
        val detail = tasks.follow(vault, stamp, "请查一下故宫博物院淡季几点停止入馆？",
            "故宫博物院参观公告淡季停止入馆时间 开放时间")
        assertTrue(tasks.progressOf(detail.id).reused)
        assertEquals(0, tasks.progressOf(detail.id).searches)
        assertEquals(1, f.searches.size)
        assertTrue("三点半停止入馆" in f.replyRequest)
    }

    @Test fun sameWeekdayInTwoDifferentMuseumsNeedsANewSource(): Unit = withRuntime(
        Fixture(question = "北京故宫博物院周一开放时间", candidates = listOf(
            ResearchEvidence("故宫公告", "https://palace.example/hours", "故宫开放时间", body = "故宫周一闭馆，开放时间见公告。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        val other = "https://museum.example/hours"
        f.candidates = listOf(ResearchEvidence("中国国家博物馆", other, "国博公告", body = "国博周一闭馆。"))
        val result = tasks.follow(vault, stamp, "中国国家博物馆周一是否闭馆", "中国国家博物馆 周一闭馆 开放时间")
        tasks.assertFresh(result, other)
        assertEquals(2, f.searches.size)
    }

    @Test fun userNamingAnotherMuseumWinsOverGenericModelSearchTerms(): Unit = withRuntime(
        Fixture(question = "故宫周一开放时间", candidates = listOf(
            ResearchEvidence("故宫公告", "https://palace.example/hours", "故宫开放时间", body = "周一闭馆，周末开放时间见公告。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        val other = "https://museum.example/saturday"
        f.candidates = listOf(ResearchEvidence("中国国家博物馆", other, "国博公告", body = "国博周六开放。"))
        tasks.assertFresh(tasks.follow(vault, stamp, "中国国家博物馆周末开放吗", "周末开放时间"), other)
        assertEquals(2, f.searches.size)
    }

    @Test fun refreshInUserTextSurvivesRewrittenSearchTerms(): Unit = withRuntime(
        Fixture(question = "故宫周一开放时间", candidates = listOf(
            ResearchEvidence("故宫公告", "https://palace.example/hours", "故宫开放时间", body = "故宫周一闭馆。"),
        )),
    ) { _, vault, tasks, _, stamp, f ->
        val updated = "https://palace.example/update"
        f.candidates = listOf(ResearchEvidence("故宫新公告", updated, "新公告", body = "临时延长开放。"))
        tasks.assertFresh(tasks.follow(vault, stamp, "再查一下故宫周一开放时间", f.question), updated)
    }

    @Test fun implicitQuestionsCanContinueTheSameArticleUntilAChangeOfSubject(): Unit = withRuntime(
        Fixture(question = "河边书店周末开放时间", candidates = listOf(
            ResearchEvidence("河边书店", "https://shop.example/page", "书店公告", body = "周末开放，馆内能拍照，入场要预约。"),
        )),
    ) { store, vault, tasks, _, stamp, f ->
        for (follow in listOf("那能拍照吗", "入场要预约吗")) {
            f.reviews += "够用"
            val progress = tasks.progressOf(tasks.follow(vault, stamp, follow).id)
            assertEquals(0, progress.searches)
            assertEquals(1, progress.actions.count { it.stage == ResearchStage.REUSE })
        }
        val ledger = ChatLedger(store)
        val turn = ledger.begin("reader", "朋友说山顶书店风景也很好。", "model")
        ledger.finish(turn.id, turn.attempt, "可以去看看。")
        val other = "https://hill.example/open"
        f.candidates = listOf(ResearchEvidence("山顶书店", other, "山顶公告", body = "周末开放半天。"))
        tasks.assertFresh(tasks.follow(vault, stamp, "那周末开吗"), other)
        assertEquals(2, f.searches.size)
    }

    @Test fun anotherTopicsMaterialNeverLeaksIntoThisAnswer(): Unit = withRuntime(
        Fixture(
            candidates = listOf(
                ResearchEvidence(
                    "南岸美术馆公告", "https://museum.example/notice",
                    "展览公告：夜场开放到二十一点。", body = "A 展馆唯一标记：周六夜场加开到二十一点。",
                )
            ),
            reviews = mutableListOf("资料够了，照实说。", "读原文：https://book.example/page", "资料够了，照实说。"),
            pages = mapOf("https://book.example/page" to "书店正文：周五二十一点关门，周六照常。"),
        ),
    ) { store, vault, tasks, _, stamp, fixture ->
        val ledger = ChatLedger(store)
        // 第二问换了主题：书店，和展馆的原文没有任何交集。
        val second = ledger.begin("reader", "河边书店周五几点关门", "model")
        val secondId = tasks.submit(second, "河边书店周五几点关门", "search", stamp) { true }
        ledger.finish(second.id, second.attempt, "我去查书店。")
        fixture.taskId = secondId
        fixture.candidates = listOf(
            ResearchEvidence("河边书店公告", "https://book.example/page", "书店公告：周五营业到二十一点。")
        )
        assertTrue(ResearchRuntime.run(store, vault, secondId))

        val request = fixture.replyRequest
        // 上一问的正文还在临时资料夹里，但这一问的最终请求只带本问的资料。
        assertTrue(ResearchDepot.materials(store.databaseName, "reader").any { it.question == "周六晚上能入场吗" })
        assertFalse("A 展馆的正文混进了第二问：$request", "A 展馆唯一标记" in request)
        assertTrue(request, "书店正文：周五二十一点关门" in request)
        val progress = tasks.progressOf(secondId)
        assertEquals(1, progress.searches)
        assertEquals(1, progress.pages)
    }
}
