package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 真实应用里的离线完整流程：同一个假来源和假模型把运行时跑一遍，抓下每一步落库的进度，
 * 再用聊天里那枚胶囊和那张卡片点开、展开记录、收起、接着读、跑到完成，逐步留下全屏截图。
 * 断言的是看得见的标题、统计、历史文案和可见边界，不是"图有尺寸"。
 */
class ResearchProgressFlowTest {

    @get:Rule val ui = createComposeRule()

    private class Events(val during: List<ResearchProgress>, val done: ResearchTask)

    private fun task(progress: ResearchProgress, state: String, updated: Long, evidence: String = "[]") = ResearchTask(
        "task-flow", "reader", "turn-flow", 1L, 1L, 1, "search", "周六晚上还能进馆吗",
        "stamp", state, 4, state == "working", evidence, "", 0L, updated, progress.encode(),
    )

    /** 离线跑一遍真实链路：检索五条候选、点开三篇原文、整理、最终回复。 */
    private fun offlineRun(): Events = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "research-flow-" + System.nanoTime()
        val store = Store(context, namespace + ".db")
        val vault = ModelVault(context, namespace, store)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        ResearchDepot.purge()
        val snapshots = mutableListOf<ResearchProgress>()
        val reviews = mutableListOf(
            (1..3).joinToString("\n") { "读原文：https://p$it.example/a" },
        )
        val candidates = (1..5).map {
            ResearchEvidence("候选 $it", "https://p$it.example/a", "第 $it 条的摘要。")
        }
        val bodies = mapOf(
            "https://p1.example/a" to ("周六夜场公告：" + "夜场开放到二十一点，二十点三十分停止检票。".repeat(6)),
            "https://p2.example/a" to ("夜场购票须知：" + "会员卡现场核验后入场，儿童需成人陪同。".repeat(6)),
            "https://p3.example/a" to ("交通与停车：" + "地铁四号口出站步行八分钟，停车位先到先得。".repeat(6)),
        )
        try {
            store.add(listOf(Friend("reader", "读者", bio = "合成角色", prompt = "")), false)
            val config = ModelConfig("model", "资料", "custom", "https://example.invalid/v1", "fixture")
            vault.save(config, "synthetic-one")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            ToolRegistry(store).setSwitch("read", true)
            var taskId: String? = null
            AppServices.createTextClient = { object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    val guide = request.messages.first().content
                    val answer = if (guide.startsWith("[research.review]")) {
                        reviews.removeFirstOrNull() ?: "资料够了，照实说。"
                    } else "查到了，周六夜场二十一点结束，地铁四号口最近。"
                    return TextChatResult.Success(answer)
                }
            } }
            AppServices.researchSource = object : ResearchSource {
                override val id = "search"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> {
                    if (!question.startsWith("https://")) return candidates
                    // 每开始读一篇，就把此刻落库的进度抄一份：截图用的就是运行时写下的同一份事件。
                    taskId?.let { id -> ResearchJournal.read(store.readableDatabase, id)?.let { snapshots += it } }
                    val body = bodies[question] ?: ""
                    return listOf(
                        ResearchEvidence(question.substringAfter("https://").substringBefore('/'), question, "网页正文：$body".take(600), body = body)
                    )
                }
            }
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val stamp = requireNotNull(ModelAccess(vault).researchCredential()).stamp
            val turn = ledger.begin("reader", "周六晚上还能进馆吗", "model")
            val id = tasks.submit(turn, "周六晚上还能进馆吗", "search", stamp) { true }
            taskId = id
            ledger.finish(turn.id, turn.attempt, "我去查一下。")
            assertTrue(ResearchRuntime.run(store, vault, id))
            val done = requireNotNull(tasks.one(id))
            assertEquals("done", done.state)
            Events(snapshots, done)
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
            ResearchDepot.purge()
            vault.delete("model")
            store.close()
            context.deleteDatabase(namespace + ".db")
        }
    }

    private fun shoot(name: String) {
        val bitmap: Bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(
            InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),
            "research-progress",
        ).apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
    }

    @Test fun capsuleCardHistoryContinueAndDone() {
        val events = offlineRun()
        assertEquals(3, events.during.size)
        val current = mutableStateOf(task(events.during[1], "working", 1L))
        ui.setContent { ResearchFlowPreview(current.value) }

        // 1. 胶囊：一句话写着此刻在读第几篇的手上这一篇。
        ui.onNodeWithTag("research-capsule").assertTextContains("正在读《候选 2》", substring = true)
        shoot("flow-1-capsule")

        // 2. 点开：原地变成同一张卡片，标题、来源小字、底部统计各就各位。
        ui.onNodeWithTag("research-capsule").performClick()
        ui.onNodeWithTag("research-headline").assertTextEquals("正在读《候选 2》")
        ui.onNodeWithTag("research-subtitle").assertTextEquals("p2.example · 第 2 篇原文")
        ui.onNodeWithTag("research-records-toggle").assertTextContains("检索 1 次 · 已读 1 篇", substring = true)
        shoot("flow-2-card")

        // 3. 展开记录：真实的先后动作，右边是结果数或站点；四条记录整行露出来。
        ui.onNodeWithTag("research-records-toggle").performClick()
        ui.onNodeWithTag("research-history-0").assertExists()
        ui.onNodeWithTag("research-history-1").assertExists()
        val area = ui.onNodeWithTag("research-records").getBoundsInRoot()
        val first = ui.onNodeWithTag("research-history-0").getBoundsInRoot()
        val second = ui.onNodeWithTag("research-history-1").getBoundsInRoot()
        assertTrue("第一条记录被切掉了", first.top >= area.top - 1.dp)
        assertTrue("第二条记录没露全", second.bottom <= area.bottom + 1.dp)
        assertEquals(
            "每行高度一致，底部只露整行",
            (second.top - first.top).value.toDouble(), (first.bottom - first.top).value.toDouble(), 0.5,
        )
        shoot("flow-3-history")

        // 4. 收起记录，再收起整张卡：回到同一枚胶囊。
        ui.onNodeWithTag("research-records-toggle").performClick()
        assertTrue(ui.onAllNodes(hasTestTag("research-records")).fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("research-collapse").performClick()
        ui.onNodeWithTag("research-capsule").assertExists()
        shoot("flow-4-collapsed")

        // 5. 接着读第三篇：卡片上的标题、小字、已读篇数一起往前走。
        current.value = task(events.during[2], "working", 2L)
        ui.waitForIdle()
        ui.onNodeWithTag("research-capsule").performClick()
        ui.onNodeWithTag("research-headline").assertTextEquals("正在读《候选 3》")
        ui.onNodeWithTag("research-subtitle").assertTextEquals("p3.example · 第 3 篇原文")
        ui.onNodeWithTag("research-records-toggle").assertTextContains("检索 1 次 · 已读 2 篇", substring = true)
        shoot("flow-5-continue")

        // 6. 完成：卡片收束成"查好了 · 几条来源"，任务里带着两条以上来源回到聊天。
        current.value = events.done
        ui.waitForIdle()
        ui.onNodeWithTag("research-headline").assertTextEquals("查好了 · 3 条来源")
        val sources = ResearchEvidence.decode(events.done.evidence)
        assertEquals(3, sources.size)
        assertTrue(sources.all { it.title.isNotBlank() && it.url.startsWith("https://") })
        shoot("flow-6-done")
    }
}
