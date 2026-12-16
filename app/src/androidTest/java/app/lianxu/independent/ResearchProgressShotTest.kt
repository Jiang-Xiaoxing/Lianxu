package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 用真实组件渲染进度浮层的几个状态并存成图片，报告里贴的就是这几张。
 * 事件与运行时写下的进度记录同形：检索一条、读原文一行、整理只出现在标题里。
 */
class ResearchProgressShotTest {

    @get:Rule val ui = createComposeRule()

    private fun task(state: String, steps: Int, progress: ResearchProgress) = ResearchTask(
        "task-1", "reader", "turn-1", 1L, 1L, 1, "search", "南岸美术馆 周六夜场 追光", "stamp", state, steps,
        state == "working", "[]", "", 0L, 2L, progress.encode(),
    )

    private val searched = ResearchAction(ResearchStage.SEARCH, "南岸美术馆 周六夜场", 5, 1L)
    private val readOne = ResearchAction(ResearchStage.READ, "周六夜场公告", 1, 3L, "nanan.example")
    private val readTwo = ResearchAction(ResearchStage.READ, "夜场购票须知", 2, 4L, "ticket.example")
    private val reading = ResearchProgress(
        listOf(searched, readOne), ResearchAction(ResearchStage.READ, "周六夜场公告", 2, 5L, "nanan.example"), tries = 2,
    )
    private val reviewing = ResearchProgress(
        listOf(searched, readOne, readTwo), ResearchAction(ResearchStage.REVIEW, "", 0, 6L), tries = 2,
    )
    private val rescuing = ResearchProgress(
        listOf(searched, readOne), ResearchAction(ResearchStage.RESCUE, "追光展 周六夜场 时间", 0, 5L), tries = 2,
    )

    /** 记录超过四条：初次展开只露前四行，第四行要完整。 */
    private val manyRecords = ResearchProgress(
        listOf(
            searched,
            readOne,
            readTwo,
            ResearchAction(ResearchStage.RESCUE, "追光展 周六夜场", 3, 6L),
            ResearchAction(ResearchStage.READ, "交通与停车", 3, 7L, "park.example"),
            ResearchAction(ResearchStage.READ, "展览介绍", 4, 8L, "nanan.example"),
        ),
        ResearchAction(ResearchStage.READ, "夜场常见问题", 5, 9L, "faq.example"),
        tries = 5,
    )

    private fun shoot(name: String, task: ResearchTask, expanded: Boolean, dark: Boolean = false, records: Boolean = false) {
        ui.setContent { ResearchProgressPreview(task, expanded, dark, records) }
        ui.waitForIdle()
        val bitmap: Bitmap = ui.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(
            InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),
            "research-progress",
        ).apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(bitmap.width > 0 && bitmap.height > 0)
    }

    // 一枚胶囊：正在读第二篇。
    @Test fun capsuleRunning() {
        shoot("1-capsule-running", task("working", 3, reading), expanded = false)
        ui.onNodeWithTag("research-capsule").assertTextContains("正在读《周六夜场公告》", substring = true)
    }

    // 点开后原地变成卡片：标题是此刻在做什么，小字是来源和进度。
    @Test fun cardRunning() {
        shoot("2-card-running", task("working", 3, reading), expanded = true)
        ui.onNodeWithTag("research-headline").assertTextEquals("正在读《周六夜场公告》")
        ui.onNodeWithTag("research-subtitle").assertTextEquals("nanan.example · 第 2 篇原文")
        ui.onNodeWithTag("research-records-toggle").assertTextContains("检索 1 次 · 已读 1 篇", substring = true)
    }

    // 记录展开：按实际发生的先后一行一行排，超出四条时第四行完整露出来。
    @Test fun cardRecords() {
        shoot("3-card-records", task("working", 5, manyRecords), expanded = true, records = true)
        ui.onNodeWithTag("research-history-0").assertTextContains("5 条结果", substring = true)
        ui.onNodeWithTag("research-history-1").assertTextContains("nanan.example", substring = true)
        ui.onNodeWithTag("research-history-3").assertExists()
    }

    // 深色主题下同一层：补搜中。
    @Test fun cardDark() {
        shoot("4-card-dark", task("working", 4, rescuing), expanded = true, dark = true)
        ui.onNodeWithTag("research-headline").assertTextEquals("正在补搜「追光展 周六夜场 时间」")
    }

    // 整理这一步只出现在标题里，历史里不重复计数。
    @Test fun cardReviewing() {
        shoot("5-card-reviewing", task("working", 5, reviewing), expanded = true, records = true)
        ui.onNodeWithTag("research-headline").assertTextEquals("正在整理回复")
        ui.onNodeWithTag("research-records-toggle").assertTextContains("检索 1 次 · 已读 2 篇", substring = true)
    }
}
