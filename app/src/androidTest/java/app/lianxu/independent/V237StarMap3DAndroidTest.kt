package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class V237StarMap3DAndroidTest {
    @get:Rule(order = 0) val fixture = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-237-shots").apply { mkdirs() }
    private val role = "seed-lin"
    private lateinit var vm: AppState

    @After fun restoreMotion() {
        StarMapMotionConfig.forceStaticForTest = false
        StarMapMotionConfig.forceMotionForTest = false
        ui.mainClock.autoAdvance = true
    }

    private fun app(): AppState {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20_000) { vm.ready }
        return vm
    }

    private fun pumpFrames(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(16L, left)
            ui.mainClock.advanceTimeBy(step)
            left -= step
            SystemClock.sleep(2)
        }
    }

    private fun pumpUntil(timeoutMs: Long, label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (!condition()) {
            if (SystemClock.uptimeMillis() > deadline) throw AssertionError("Timed out waiting for $label")
            ui.mainClock.advanceTimeByFrame()
            SystemClock.sleep(4)
        }
        ui.mainClock.advanceTimeByFrame()
    }

    private fun shot(name: String) {
        SystemClock.sleep(260)
        val inst = InstrumentationRegistry.getInstrumentation()
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun sphereStarPage(pageIdx: Int, title: String, count: Int, bridge: StarMapBridge?): Pair<StarMapPage, List<StoredMemory>> {
        val golden = PI * (3.0 - sqrt(5.0))
        val cats = listOf(
            MemoryCategory.EXPERIENCE_MEMORY,
            MemoryCategory.PREFERENCE_BOUNDARY,
            MemoryCategory.STATE_FACT,
            MemoryCategory.COMMITMENT_OPEN,
        )
        val samples = listOf(
            "傍晚散步回来，说晚风刚好吹散了白天的疲惫。",
            "聊到喜欢喝热美式不加糖，冬天捧在手里暖呼呼的。",
            "搬新家那天收拾纸箱时特意把窗纱检查了两遍。",
            "约好下次放假一起去海边看一次日落，不赶行程。",
            "下雨天窝在沙发听雨声，顺口讲了一段小时候的趣事。",
        )
        val memories = (0 until count).map { i ->
            val id = "m$pageIdx-$i"
            StoredMemory(
                id = id,
                friendId = role,
                category = cats[(pageIdx + i) % cats.size],
                text = if (pageIdx == 0 && i == 0) {
                    "7月4日傍晚一起去北街买热美式，回来路上聊到搬新家要换纱窗。"
                } else if (pageIdx == 3 && i == 0) {
                    "搬新家那天收拾纸箱时特意把窗纱检查了两遍，屋里一下有了烟火气。"
                } else {
                    "第 ${pageIdx + 1} 页星芒 $i：${samples[(pageIdx + i) % samples.size]}"
                },
                manual = true,
                core = i == 0 || i == 5,
                about = MemoryAbout.USER,
                tags = listOf(title),
                createdAt = 1_850_000_000_000L + pageIdx * 1000L + i,
            )
        }
        val coords = (0 until count).map { i ->
            val y = 1.0 - (i.toDouble() / (count - 1).coerceAtLeast(1)) * 2.0
            val rShell = sqrt((1.0 - y * y).coerceAtLeast(0.0))
            val theta = golden * i + pageIdx * 0.6
            val radial = 0.56 + (i % 4) * 0.11
            var sx = (cos(theta) * rShell * radial).toFloat()
            var sy = (y * radial).toFloat()
            var sz = (sin(theta) * rShell * radial).toFloat()
            if (i == 0) { sx = -0.10f; sy = 0.08f; sz = -0.66f }
            if (i == 1) { sx = -0.54f; sy = 0.24f; sz = -0.40f }
            if (i == 2) { sx = 0.44f; sy = 0.30f; sz = -0.32f }
            if (i == 3) { sx = -0.32f; sy = -0.42f; sz = 0.36f }
            if (i == 4) { sx = 0.48f; sy = -0.22f; sz = 0.46f }
            Triple(memories[i].id, sx * 0.5f + 0.5f, sy * 0.5f + 0.5f) to sz
        }
        val stars = coords.mapIndexed { idx, (xy, z) ->
            val (id, x, y) = xy
            val nbs = coords.filter { it.first.first != id }
                .sortedBy {
                    val dx = it.first.second - x
                    val dy = it.first.third - y
                    val dz = (it.second - z) * 0.5f
                    dx * dx + dy * dy + dz * dz
                }
                .take(4)
                .map { it.first.first }
            StarMapStar(
                memoryId = id,
                x = x,
                y = y,
                neighborIds = nbs,
                z = z,
                bridge = if (idx == 0) bridge else null,
            )
        }
        return StarMapPage(pageIdx, title, stars) to memories
    }

    @Test fun real3DSphereRotationPortalBridgeAndSeamlessFlightScreenshots() {
        app()
        val friend = vm.friends.first { it.id == role }
        val titles = listOf("早期往事", "夜航随笔", "海边约定", "搬家纪念", "美食日常", "雨天书店")
        val built = titles.mapIndexed { idx, title ->
            val br = when (idx) {
                0 -> StarMapBridge(targetPageIndex = 3, targetMemoryId = "m3-0", targetTitle = "搬家纪念")
                3 -> StarMapBridge(targetPageIndex = 0, targetMemoryId = "m0-0", targetTitle = "早期往事")
                else -> null
            }
            sphereStarPage(idx, title, count = 24, bridge = br)
        }
        val book = StarMapBook(role, built.map { it.first })
        val memories = built.flatMap { it.second }
        val state = StarMapUiState(role = role, loading = false, configured = true, book = book, indexedCount = memories.size, indexableCount = memories.size)
        var pageIndex by mutableIntStateOf(0)
        var selectedId by mutableStateOf<String?>("m0-0")

        ui.mainClock.autoAdvance = false
        StarMapMotionConfig.forceStaticForTest = false
        StarMapMotionConfig.forceMotionForTest = true
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                LianxuTheme {
                    Box(Modifier.fillMaxSize().background(Color(0xFF030610)).safeDrawingPadding()) {
                        MemoryStarMapScreen(
                            vm = vm,
                            friend = friend,
                            memories = memories,
                            state = state,
                            pageIndex = pageIndex,
                            onPageChange = { pageIndex = it; selectedId = null },
                            onLocatePage = { pageIndex = it },
                            selectedId = selectedId,
                            onSelectedIdChange = { selectedId = it },
                            directoryOpen = false,
                            onDirectoryOpenChange = {},
                            onOpenDetail = {},
                            onGotoVectors = {},
                            onGotoConfig = {},
                            onBack = {},
                        )
                    }
                }
            }
        }
        pumpUntil(10_000, "canvas and bridge portal") {
            ui.onAllNodesWithTag("starmap-bridge-portal").fetchSemanticsNodes().isNotEmpty()
        }
        pumpFrames(900)
        ui.onNodeWithTag("starmap-bridge-portal").assertIsDisplayed()
        assertTrue("底部铭文不应再出现 光丝延伸至", ui.onAllNodesWithText("光丝延伸至", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue("不应出现旧副文 点此飞过去", ui.onAllNodesWithText("点此飞过去", substring = true).fetchSemanticsNodes().isEmpty())
        shot("starmap-3d-home")

        // Large diagonal + vertical 3D drag: no gimbal lock, stays on page 0, star projection visibly moves.
        val beforePos = ui.onNodeWithTag("starmap-star-m0-0").fetchSemanticsNode().boundsInRoot.center
        ui.onNodeWithTag("starmap-star-canvas").performTouchInput {
            swipe(Offset(width * 0.62f, height * 0.80f), Offset(width * 0.20f, height * 0.14f), 260)
        }
        pumpFrames(120)
        ui.onNodeWithTag("starmap-star-canvas").performTouchInput {
            swipe(Offset(width * 0.50f, height * 0.82f), Offset(width * 0.50f, height * 0.12f), 240)
        }
        pumpFrames(240)
        assertEquals("3D 拖动不应误翻页", 0, pageIndex)
        val afterPos = ui.onNodeWithTag("starmap-star-m0-0").fetchSemanticsNode().boundsInRoot.center
        assertTrue("3D 旋转后星点坐标应显著位移: $beforePos -> $afterPos", (afterPos - beforePos).getDistance() > 20f)
        shot("starmap-3d-rotated")

        // Click cyan bridge portal capsule -> seamless flight -> arrive on page 3 with target memory selected!
        ui.onNodeWithTag("starmap-bridge-portal").performClick()
        pumpFrames(300)
        assertTrue("飞行中应显示正在飞往提示", ui.onAllNodesWithText("正在飞往", substring = true).fetchSemanticsNodes().isNotEmpty())
        pumpUntil(5_000, "arrived at bridged page") {
            pageIndex == 3 && selectedId == "m3-0" &&
                ui.onAllNodesWithTag("starmap-preview-card").fetchSemanticsNodes().isNotEmpty()
        }
        pumpFrames(850)
        assertTrue(ui.onAllNodesWithText("搬新家那天收拾纸箱时特意把窗纱检查了两遍", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(ui.onAllNodesWithText("第 4 / 6 页").fetchSemanticsNodes().isNotEmpty())
        shot("starmap-3d-bridge-arrival")
    }

    @Test fun companionOrbitHorizontalPagerTracksMotionSmoothly() {
        app()
        val hits = listOf(
            SimilarMemoryHit(StoredMemory("co-1", role, MemoryCategory.EXPERIENCE_MEMORY, "伴星文案一：晚风里的热美式。", manual = true, about = MemoryAbout.USER, createdAt = 1_850_000_000_001L), 0.91),
            SimilarMemoryHit(StoredMemory("co-2", role, MemoryCategory.STATE_FACT, "伴星文案二：窗纱检查了两遍。", manual = true, about = MemoryAbout.USER, createdAt = 1_850_000_000_002L), 0.84),
            SimilarMemoryHit(StoredMemory("co-3", role, MemoryCategory.COMMITMENT_OPEN, "伴星文案三：下次去海边看日落。", manual = true, about = MemoryAbout.USER, createdAt = 1_850_000_000_003L), 0.78),
        )
        var selected by mutableIntStateOf(0)
        ui.mainClock.autoAdvance = false
        StarMapMotionConfig.forceStaticForTest = false
        StarMapMotionConfig.forceMotionForTest = true
        ui.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                LianxuTheme {
                    Box(Modifier.fillMaxSize().background(Color(0xFF030610)).safeDrawingPadding()) {
                        StarMapCompanionOrbit(
                            memoryId = "hero-1",
                            hits = hits,
                            selectedIndex = selected,
                            ambientPhase = 0.2f,
                            motion = true,
                            onSelect = { selected = it },
                            onOpen = {},
                        )
                    }
                }
            }
        }
        pumpUntil(5_000, "companion orbit ready") {
            ui.onAllNodesWithTag("starmap-companion-whisper").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("伴星文案一", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(ui.onAllNodesWithText("伴星文案二", substring = true).fetchSemanticsNodes().isEmpty())

        // Swipe left smoothly to companion 2 and verify only companion 2 remains after settling.
        ui.onNodeWithTag("starmap-companion-whisper").performTouchInput {
            swipe(Offset(width * 0.85f, height * 0.5f), Offset(width * 0.15f, height * 0.5f), 260)
        }
        pumpFrames(600)
        pumpUntil(5_000, "settled on companion 2") {
            selected == 1 &&
                ui.onAllNodesWithText("伴星文案二", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("伴星文案一", substring = true).fetchSemanticsNodes().isEmpty() &&
                ui.onAllNodesWithText("伴星文案三", substring = true).fetchSemanticsNodes().isEmpty()
        }

        // Click arc star 3 and verify smooth animated scroll settles cleanly on companion 3.
        ui.onNodeWithTag("starmap-companion-co-3").performClick()
        pumpFrames(500)
        pumpUntil(5_000, "settled on companion 3") {
            selected == 2 &&
                ui.onAllNodesWithText("伴星文案三", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("伴星文案二", substring = true).fetchSemanticsNodes().isEmpty()
        }
    }
}
