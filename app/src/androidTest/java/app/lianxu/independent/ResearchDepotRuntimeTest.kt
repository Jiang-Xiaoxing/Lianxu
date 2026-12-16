package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 同一话题内的追问在 Android 15 上跑通：第一轮取到正文后留在临时资料夹里，
 * 第二轮直接本地翻回来回答，搜索与网页抓取都是 0 次；换主体或关掉来源时不再套用。
 */
class ResearchDepotRuntimeTest {
    private val article = buildString {
        append("河边书店周末开放公告\n\n")
        append("入场须知：周六晚上营业到二十一点，二十一点闭馆。\n\n")
        append("检票安排：周六晚上停止检票的时间是二十点三十分。\n\n")
        repeat(60) { append("补充说明 ").append(it).append("：馆内请保持安静，二楼旧书区照常开放。\n\n") }
        append("摄影规定：馆内可以拍照，不能使用三脚架，也不能开闪光灯。")
    }

    @After fun tearDown() {
        ResearchDepot.clock = { System.currentTimeMillis() }
        ResearchDepot.purge()
    }

    private class Fixture(
        val reads: AtomicInteger = AtomicInteger(),
        val guides: MutableList<String> = mutableListOf(),
    )

    @Test fun followUpInTheSameTopicNeedsNoSecondSearchOrPageFetch(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "research-depot-" + System.nanoTime()
        val store = Store(context, namespace + ".db")
        val vault = ModelVault(context, namespace, store)
        val previous = AppServices.researchSource
        val priorClient = AppServices.createTextClient
        val fixture = Fixture()
        ResearchDepot.purge()
        try {
            store.add(listOf(Friend("reader", "读者", bio = "合成角色", prompt = "")), false)
            val config = ModelConfig("model", "资料", "custom", "https://example.invalid/v1", "fixture")
            vault.save(config, "synthetic-one")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            AppServices.createTextClient = { object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    fixture.guides += request.messages.joinToString("\n") { it.content }
                    val review = request.messages.first().content.startsWith("[research.review]")
                    return TextChatResult.Success(if (review) "周六营业到二十一点。" else "查到啦，馆里能拍照，别带三脚架。")
                }
            } }
            AppServices.researchSource = object : ResearchSource {
                override val id = "reuse-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> {
                    fixture.reads.incrementAndGet()
                    return listOf(
                        ResearchEvidence(
                            "河边书店公告", "https://example.invalid/notice",
                            "网页正文：" + article.take(600), body = article, layer = "网页正文",
                        )
                    )
                }
            }
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val stamp = requireNotNull(ModelAccess(vault).researchCredential()).stamp

            val first = ledger.begin("reader", "周六晚上能入场吗", "model")
            val firstId = tasks.submit(first, "周六晚上能入场吗", "reuse-source", stamp) { true }
            ledger.finish(first.id, 1, "我去查一下。")
            assertTrue(ResearchRuntime.run(store, vault, firstId))
            val firstTask = tasks.one(firstId)
            assertTrue(
                "state=${firstTask?.state} detail=${firstTask?.answer} steps=${firstTask?.steps}",
                firstTask?.state in setOf("ready", "done"),
            )
            // 第一轮一共三步：取资料、整理、最终回复，始终给最终回复留一步。
            assertEquals("steps=${firstTask?.steps}", 3, firstTask?.steps ?: 99)
            assertEquals(1, fixture.reads.get())
            assertTrue(ResearchDepot.materials(store.databaseName, "reader").isNotEmpty())

            val second = ledger.begin("reader", "那馆里能拍照吗", "model")
            val secondId = tasks.submit(second, "那馆里能拍照吗", "reuse-source", stamp) { true }
            ledger.finish(second.id, 1, "我再看看。")
            // 复用的三个条件先单独成立：同一来源许可、来源已启用、原提问仍在且没被改写。
            val kept = ResearchDepot.materials(store.databaseName, "reader").single()
            assertEquals("stamp port=${kept.stamp} task=$stamp", stamp, kept.stamp)
            assertTrue(ResearchTasks.enabled(store.readableDatabase, "reuse-source"))
            assertTrue(ResearchTasks.materialValid(store.readableDatabase, "reader", kept.sourceId, kept.revision))
            assertEquals(1, ResearchDepot.reuse(store.databaseName, "reader", "那馆里能拍照吗", "reuse-source").size)
            assertTrue(ResearchRuntime.run(store, vault, secondId))

            // 第二轮没有任何搜索或抓取，主模型仍然拿到了原文里后段才出现的摄影规定。
            assertEquals(1, fixture.reads.get())
            val secondGuide = fixture.guides.last()
            assertTrue(secondGuide.contains(ResearchReply.POINTS))
            assertTrue("guide=$secondGuide", secondGuide.contains("三脚架"))
            assertTrue(secondGuide.contains("可以拍照"))
            val secondTask = tasks.one(secondId)
            assertTrue("state=${secondTask?.state} detail=${secondTask?.answer}", secondTask?.state in setOf("ready", "done"))
            // 复用这一轮只在最终回复上花一步：没有搜索、没有抓取、没有额外的整理步。
            assertEquals("steps=${secondTask?.steps}", 1, secondTask?.steps ?: 99)

            // 换了主体再问：不再套用旧材料，重新查一次。
            val third = ledger.begin("reader", "换成另一家书店周五几点关门", "model")
            val thirdId = tasks.submit(third, "换成另一家书店周五几点关门", "reuse-source", stamp) { true }
            ledger.finish(third.id, 1, "好。")
            assertTrue(ResearchRuntime.run(store, vault, thirdId))
            assertEquals(2, fixture.reads.get())

            // 关掉来源权限，临时资料夹里的材料立刻不可用。
            ResearchRuntime.setEnabled(store, vault, "reuse-source", false)
            assertTrue(ResearchDepot.materials(store.databaseName, "reader").isEmpty())
        } finally {
            AppServices.researchSource = previous
            AppServices.createTextClient = priorClient
            ResearchDepot.purge()
            vault.delete("model")
            store.close()
            context.deleteDatabase(namespace + ".db")
        }
    }

    @Test fun deletedSourceMessageDropsTheRetainedMaterial(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "research-depot-drop-" + System.nanoTime()
        val store = Store(context, namespace + ".db")
        val vault = ModelVault(context, namespace, store)
        val previous = AppServices.researchSource
        val priorClient = AppServices.createTextClient
        ResearchDepot.purge()
        try {
            store.add(listOf(Friend("reader", "读者", bio = "合成角色", prompt = "")), false)
            val config = ModelConfig("model", "资料", "custom", "https://example.invalid/v1", "fixture")
            vault.save(config, "synthetic-one")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            AppServices.createTextClient = { object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    TextChatResult.Success("好。")
            } }
            AppServices.researchSource = object : ResearchSource {
                override val id = "drop-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> =
                    listOf(ResearchEvidence("公告", "https://example.invalid/notice", "网页正文：" + article.take(600), body = article, layer = "网页正文"))
            }
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            val stamp = requireNotNull(ModelAccess(vault).researchCredential()).stamp
            val turn = ledger.begin("reader", "周六晚上能入场吗", "model")
            val id = tasks.submit(turn, "周六晚上能入场吗", "drop-source", stamp) { true }
            ledger.finish(turn.id, 1, "我去查一下。")
            assertTrue(ResearchRuntime.run(store, vault, id))
            assertEquals(1, ResearchDepot.materials(store.databaseName, "reader").size)

            // 原提问被删除后，这份材料不能再被复用。
            val task = requireNotNull(tasks.one(id))
            store.readableDatabase.execSQL(
                "INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,1,1)",
                arrayOf<Any>(task.source),
            )
            assertFalse(ResearchTasks.materialValid(store.readableDatabase, "reader", task.source, task.revision))
            assertTrue(ResearchDepot.reuse(store.databaseName, "reader", "那馆里能拍照吗", "drop-source") {
                ResearchTasks.materialValid(store.readableDatabase, "reader", it.sourceId, it.revision)
            }.isEmpty())
        } finally {
            AppServices.researchSource = previous
            AppServices.createTextClient = priorClient
            ResearchDepot.purge()
            vault.delete("model")
            store.close()
            context.deleteDatabase(namespace + ".db")
        }
    }
}
