package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** v2.0.6 offline memory star map: 0 network, paging/cache invalidation, navigation and real-device screenshots. */
class V206MemoryStarMapAndroidTest {
    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val role = "seed-lin"
    private lateinit var vm: AppState
    private val embedding = ModelConfig("v206-embed", "合成向量", "qianfan", "https://qianfan.baidubce.com/v2", "embedding-v1", 64000, 2048, embedding = true)
    private val evidence get() = File(context.getExternalFilesDir(null), "evidence-v206").apply { mkdirs() }

    private class ForbiddenEmbedding : MemoryEmbeddingClient {
        val calls = CopyOnWriteArrayList<List<String>>()
        override suspend fun embed(credential: ModelCredential, texts: List<String>, timeout: Int): List<DoubleArray> {
            calls += texts
            throw AssertionError("memory star map must stay completely offline")
        }
    }

    @Before fun staticMotion() {
        StarMapMotionConfig.forceStaticForTest = true
        StarMapMotionConfig.fixedPhaseMs = 900L
    }

    @After fun restoreMotion() {
        StarMapMotionConfig.forceStaticForTest = false
        StarMapMotionConfig.fixedPhaseMs = 900L
    }

    private fun app(): AppState {
        lateinit var value: AppState
        ui.activityRule.scenario.onActivity { value = ViewModelProvider(it)[AppState::class.java] }
        vm = value
        ui.waitUntil(20_000) { vm.ready }
        return vm
    }

    private fun configure(config: ModelConfig = embedding) {
        val vault = ModelVault(context, fixture.namespace)
        vault.save(config, "synthetic-only")
        vault.setPurpose(ModelPurpose.EMBEDDING, config.id)
    }

    private fun waitTag(tag: String, timeout: Long = 12_000) = ui.waitUntil(timeout) {
        runCatching { ui.onNodeWithTag(tag).assertExists(); true }.getOrDefault(false)
    }

    private fun seedAndCache(rows: List<StoredMemory>, vectors: Map<String, DoubleArray>) = runBlocking {
        vm.processing.tx { db -> rows.forEach { vm.processing.saveMemory(db, it) } }
        val credential = requireNotNull(vm.modelAccess.credential(ModelPurpose.EMBEDDING))
        val index = MemoryVectorIndex(vm.processing, vm.modelAccess)
        vm.processing.tx { db ->
            rows.forEach { memory ->
                MemoryVectorStore.put(db, role, memory.id, credential.stamp, index.fingerprint(memory), vectors.getValue(memory.id))
            }
        }
        vm.refreshProcessing()
    }

    private fun openVectorPage() {
        ui.runOnIdle { vm.openMaintenance(role) }
        waitTag("memory-manage")
        ui.waitUntil(10_000) { vm.vectorBackfillStates.value[role]?.let { it.configured && it.indexed > 0 } == true }
        ui.onNodeWithTag("memory-vector-entry").performClick()
        waitTag("memory-vector-page")
        ui.onNodeWithTag("memory-starmap-entry").performScrollTo().assertIsDisplayed()
    }

    private fun waitStarReady(timeout: Long = 12_000) {
        ui.waitUntil(timeout) {
            val state = vm.starMapState.value
            state.role == role && !state.loading && state.configured && state.book != null
        }
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(350)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try {
            File(evidence, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun zeroNetworkStarMapNavigationDirectoryDetailAndScreenshots() {
        app(); configure()
        val fake = ForbiddenEmbedding()
        ui.runOnIdle { vm.vectorEmbeddingClient = fake; vm.vectorNetworkMetered = { false } }
        val categories = listOf(MemoryCategory.EXPERIENCE_MEMORY, MemoryCategory.PREFERENCE_BOUNDARY, MemoryCategory.STATE_FACT, MemoryCategory.COMMITMENT_OPEN)
        val rows = (0 until 34).map { i ->
            val angle = (i - 17) * 1.4 * PI / 180
            StoredMemory(
                id = "star-${i.toString().padStart(2, '0')}", friendId = role,
                category = categories[i % categories.size],
                text = when (i % 5) {
                    0 -> "合成星图回忆 $i：海边的风很轻，落日刚好落在我们肩上。"
                    1 -> "合成星图回忆 $i：夜里留着一盏小灯，等你回来慢慢讲今天。"
                    2 -> "合成星图回忆 $i：周末去公园散步，顺手买了两杯温热的茶。"
                    3 -> "合成星图回忆 $i：约好下次一起看星星，把没说完的话接着聊完。"
                    else -> "合成星图回忆 $i：雨天听见屋檐滴水，想起你撑伞走来的样子。"
                },
                manual = true, core = i in setOf(5, 20), about = MemoryAbout.USER,
                tags = if (i < 17) listOf("夜航") else listOf("海边"),
                createdAt = 1_800_000_000_000L + i
            ) to doubleArrayOf(cos(angle), sin(angle), .04 * (i % 5))
        }
        val memories = rows.map { it.first }
        val vectors = rows.associate { it.first.id to it.second }
        seedAndCache(memories, vectors)

        openVectorPage()
        ui.waitUntil(10_000) { vm.vectorBackfillStates.value[role]?.let { it.configured && it.indexed == rows.size && it.indexable == rows.size } == true }
        ui.onNodeWithTag("memory-starmap-entry").assert(hasText("离线将 ${rows.size} 条回忆绘成多页星穹，点亮相似回忆连线", substring = true))
        shot("01-vector-entry.png")

        ui.onNodeWithTag("memory-starmap-entry").performClick()
        waitTag("memory-starmap")
        waitStarReady()
        waitTag("starmap-page-title")
        val book = requireNotNull(vm.starMapState.value.book)
        assertTrue(book.pages.size >= 2)
        assertTrue(book.pages.all { it.stars.size <= STAR_MAP_MAX_STARS })
        ui.onNodeWithText("第 1 / ${book.pages.size} 页").assertExists()
        val chosen = book.pages[0].stars.firstOrNull { it.neighborIds.isNotEmpty() }
            ?: error("synthetic nearby stars should have neighbours")
        val chosenMemory = memories.first { it.id == chosen.memoryId }
        ui.onNodeWithTag("starmap-star-${chosen.memoryId}").performClick()
        waitTag("starmap-preview-card")
        ui.onNodeWithText(chosenMemory.text).assertExists()
        ui.onNodeWithText("✦ 已唤醒本页 ${chosen.neighborIds.size} 颗近邻星芒").assertExists()
        ui.onNodeWithTag("starmap-open-detail").assertExists()
        shot("02-starmap-active.png")

        ui.onNodeWithTag("starmap-directory-toggle").performClick()
        waitTag("starmap-directory-overlay")
        waitTag("starmap-directory-page-1")
        ui.onNodeWithText("星域目录").assertExists()
        shot("03-starmap-directory.png")
        ui.onNodeWithTag("starmap-directory-page-1").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithTag("starmap-directory-overlay").fetchSemanticsNodes().isEmpty() }
        ui.waitUntil(6000) { ui.onAllNodesWithText("第 2 / ${book.pages.size} 页").fetchSemanticsNodes().isNotEmpty() }

        val secondPage = book.pages[1]
        val secondStar = secondPage.stars.firstOrNull { it.neighborIds.isNotEmpty() } ?: secondPage.stars.first()
        val secondMemory = memories.first { it.id == secondStar.memoryId }
        ui.onNodeWithTag("starmap-star-${secondStar.memoryId}").performClick()
        waitTag("starmap-preview-card")
        ui.onNodeWithText(secondMemory.text).assertExists()
        ui.onNodeWithTag("starmap-open-detail").performClick()
        ui.waitUntil(8000) { ui.onAllNodesWithTag("memory-edit").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText(secondMemory.text).assertExists()
        ui.onNodeWithTag("back").performClick()
        waitTag("memory-starmap")
        waitTag("starmap-preview-card")
        ui.onNodeWithText("第 2 / ${book.pages.size} 页").assertExists()
        ui.onNodeWithText(secondMemory.text).assertExists()

        // System back while directory is open collapses directory first, then back returns to vector page.
        ui.onNodeWithTag("starmap-directory-toggle").performClick()
        waitTag("starmap-directory-overlay")
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitForIdle()
        ui.waitUntil(6000) { ui.onAllNodesWithTag("starmap-directory-overlay").fetchSemanticsNodes().isEmpty() }
        waitTag("memory-starmap")
        // Horizontal swipes flip pages and clear stale selection, synced with the pager controls.
        ui.onNodeWithTag("starmap-star-canvas").performTouchInput { swipeRight() }
        ui.waitUntil(6000) { ui.onAllNodesWithText("第 1 / ${book.pages.size} 页").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("starmap-preview-card").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("starmap-star-canvas").performTouchInput { swipeLeft() }
        ui.waitUntil(6000) { ui.onAllNodesWithText("第 2 / ${book.pages.size} 页").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("starmap-prev").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("第 1 / ${book.pages.size} 页").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("starmap-next").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("第 2 / ${book.pages.size} 页").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("starmap-prev").performClick()
        ui.waitUntil(6000) { ui.onAllNodesWithText("第 1 / ${book.pages.size} 页").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("starmap-preview-card").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("back").performClick()
        waitTag("memory-vector-page")

        assertTrue("star map must never call embedding client: ${fake.calls}", fake.calls.isEmpty())
        listOf("01-vector-entry.png", "02-starmap-active.png", "03-starmap-directory.png").forEach {
            assertTrue("screenshot $it missing", File(evidence, it).length() > 0)
        }
    }

    @Test fun filteredVectorPagesStillAdvanceAndEditDeleteInvalidateCache() {
        app(); configure()
        val fake = ForbiddenEmbedding()
        ui.runOnIdle { vm.vectorEmbeddingClient = fake; vm.vectorNetworkMetered = { false } }
        val rows = listOf(
            StoredMemory("zzz-star-0", role, MemoryCategory.STATE_FACT, "将被编辑的星图回忆", manual = true, about = MemoryAbout.USER, tags = listOf("测试")),
            StoredMemory("zzz-star-1", role, MemoryCategory.EXPERIENCE_MEMORY, "被删除的星图回忆", manual = true, about = MemoryAbout.USER, tags = listOf("测试")),
            StoredMemory("zzz-star-2", role, MemoryCategory.PREFERENCE_BOUNDARY, "留下的星图回忆", manual = true, about = MemoryAbout.USER, tags = listOf("测试"))
        )
        val vectors = mapOf(
            "zzz-star-0" to doubleArrayOf(1.0, 0.0, 0.1),
            "zzz-star-1" to doubleArrayOf(0.9, 0.3, 0.1),
            "zzz-star-2" to doubleArrayOf(0.8, 0.5, 0.1)
        )
        seedAndCache(rows, vectors)
        runBlocking {
            val credential = requireNotNull(vm.modelAccess.credential(ModelPurpose.EMBEDDING))
            vm.processing.tx { db ->
                // 32 stale rows sort before the valid ids: page 1 returns zero filtered rows with nextAfter != null.
                repeat(32) { i ->
                    MemoryVectorStore.put(db, role, "000-stale-${i.toString().padStart(2, '0')}", credential.stamp, "stale-fingerprint", doubleArrayOf(1.0, 0.0))
                }
            }
        }
        val built = runBlocking { vm.vectorIndex().buildStarMap(role) }
        assertTrue("expected Ready after advancing empty filtered page but was $built", built is StarMapLoadResult.Ready)
        val builtBook = (built as StarMapLoadResult.Ready).book
        assertEquals(3, builtBook.pages.sumOf { it.stars.size })
        assertEquals(setOf("zzz-star-0", "zzz-star-1", "zzz-star-2"), builtBook.pages.flatMap { p -> p.stars.map { it.memoryId } }.toSet())
        assertTrue(fake.calls.isEmpty())

        openVectorPage()
        ui.waitUntil(10_000) { vm.vectorBackfillStates.value[role]?.let { it.configured && it.indexed == 3 } == true }
        ui.onNodeWithTag("memory-starmap-entry").performClick()
        waitStarReady()
        val beforeEdit = requireNotNull(vm.starMapCachedBook(role))
        assertEquals(3, beforeEdit.pages.sumOf { it.stars.size })

        val edited = rows[0]
        runBlocking {
            vm.processing.manualSave(role, MemoryEditTarget(edited), "编辑后的星图正文", edited.category, false, true, MemoryAbout.USER)
            vm.refreshProcessing()
        }
        ui.waitUntil(12_000) {
            val state = vm.starMapState.value
            state.role == role && !state.loading && state.book == null && state.indexedCount == 2
        }
        assertNull(vm.starMapCachedBook(role))
        assertTrue("edited text must replace stale star content", runBlocking { vm.processing.memories(role).any { it.text == "编辑后的星图正文" } })

        val victim = rows[1]
        runBlocking {
            vm.processing.deleteMemory(role, victim.id)
            vm.refreshProcessing()
        }
        ui.waitForIdle()
        assertNull(vm.starMapCachedBook(role))
        assertTrue(runBlocking { vm.processing.memories(role).none { it.id == victim.id } })
        ui.waitUntil(6000) { ui.onAllNodesWithTag("starmap-insufficient").fetchSemanticsNodes().isNotEmpty() }
        assertTrue("deleted memory text must not remain on the star map", ui.onAllNodesWithText(victim.text).fetchSemanticsNodes().isEmpty())
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun modelSwitchReplaceRestoreAndRoleDeletionInvalidateCache() {
        app(); configure()
        val fake = ForbiddenEmbedding()
        ui.runOnIdle { vm.vectorEmbeddingClient = fake; vm.vectorNetworkMetered = { false } }
        val rows = (0 until 5).map { i ->
            val angle = i * 8.0 * PI / 180
            StoredMemory(
                "cache-$i", role, listOf(MemoryCategory.STATE_FACT, MemoryCategory.EXPERIENCE_MEMORY)[i % 2],
                "可恢复的星图记忆 $i", manual = true, core = i == 0, about = MemoryAbout.USER,
                tags = listOf("记忆"), createdAt = 1_820_000_000_000L + i
            ) to doubleArrayOf(cos(angle), sin(angle), .1)
        }
        val memories = rows.map { it.first }
        val initialVectors = rows.associate { it.first.id to it.second }
        seedAndCache(memories, initialVectors)
        val pack = runBlocking {
            vm.exportBackup(role, false).use { exported ->
                val out = ByteArrayOutputStream()
                BackupArchive.write(exported.root, exported.files, out)
                BackupArchive.read(out.toByteArray().inputStream())
            }
        }
        try {
            openVectorPage()
            ui.waitUntil(10_000) { vm.vectorBackfillStates.value[role]?.let { it.configured && it.indexed == 5 } == true }
            ui.onNodeWithTag("memory-starmap-entry").performClick()
            waitStarReady()
            assertEquals(5, vm.starMapCachedBook(role)!!.pages.sumOf { it.stars.size })

            val vault = ModelVault(context, fixture.namespace)
            val second = embedding.copy(id = "v206-embed-2", name = "合成向量二")
            ui.runOnIdle {
                vault.save(second, "synthetic-only")
                vault.setPurpose(ModelPurpose.EMBEDDING, second.id)
            }
            ui.waitUntil(12_000) {
                val state = vm.starMapState.value
                state.role == role && !state.loading && state.configured && state.book == null && state.indexedCount == 0
            }
            assertNull(vm.starMapCachedBook(role))
            ui.waitUntil(6000) { ui.onAllNodesWithTag("starmap-insufficient").fetchSemanticsNodes().isNotEmpty() }

            ui.runOnIdle { vault.setPurpose(ModelPurpose.EMBEDDING, embedding.id) }
            ui.waitUntil(10_000) {
                val state = vm.starMapState.value
                state.role == role && !state.loading && state.book == null && vm.starMapCachedBook(role) == null
            }
            // Switching purpose rerolls the model stamp, so old vectors are intentionally unusable; recache under the new stamp and rebuild.
            val restoredCredential = runBlocking { requireNotNull(vm.modelAccess.credential(ModelPurpose.EMBEDDING)) }
            runBlocking {
                val index = MemoryVectorIndex(vm.processing, vm.modelAccess)
                vm.processing.tx { db ->
                    memories.forEach { memory ->
                        MemoryVectorStore.put(db, role, memory.id, restoredCredential.stamp, index.fingerprint(memory), initialVectors.getValue(memory.id))
                    }
                }
            }
            ui.runOnIdle { vm.ensureStarMap(role) }
            ui.waitUntil(12_000) { vm.starMapState.value.role == role && !vm.starMapState.value.loading && vm.starMapCachedBook(role) != null }
            assertEquals(5, vm.starMapCachedBook(role)!!.pages.sumOf { it.stars.size })

            val plan = runBlocking { vm.backup.preview(pack, "REPLACE", role) }
            runBlocking { vm.importBackup(plan, true, ChatAttemptLease()) }
            ui.waitUntil(12_000) {
                val state = vm.starMapState.value
                state.role == role && !state.loading && vm.starMapCachedBook(role) == null
            }
            assertEquals(5, runBlocking { vm.processing.memories(role).size })
            ui.waitUntil(6000) { ui.onAllNodesWithTag("starmap-insufficient").fetchSemanticsNodes().isNotEmpty() }
            assertTrue("stale stars must not remain rendered after replace restore", ui.onAllNodesWithTag("starmap-star-canvas").fetchSemanticsNodes().isEmpty())
            assertNull(vm.starMapCachedBook(role))

            val deletion = runBlocking { vm.previewRoleDeletion(role) }
            runBlocking { vm.deleteRole(deletion, true) }
            assertNull(vm.starMapCachedBook(role))
            assertNull(vm.starMapState.value.book)
            assertEquals("home", vm.page)
            assertTrue(runBlocking { vm.processing.memories(role).isEmpty() })
            assertTrue(fake.calls.isEmpty())
        } finally {
            pack.close()
        }
    }

    @Test fun fourthCachedVectorChangesSignatureAndRebuildsWithoutWriteCallback() {
        app(); configure()
        val fake = ForbiddenEmbedding()
        ui.runOnIdle { vm.vectorEmbeddingClient = fake; vm.vectorNetworkMetered = { false } }
        val rows = (0 until 4).map { i ->
            val angle = i * 10.0 * PI / 180
            StoredMemory(
                "sig-$i", role, MemoryCategory.STATE_FACT, "签名测试星图记忆 $i",
                manual = true, core = i == 0, about = MemoryAbout.USER, tags = listOf("补建星"),
                createdAt = 1_830_000_000_000L + i
            ) to doubleArrayOf(cos(angle), sin(angle), .1)
        }
        val memories = rows.map { it.first }
        val vectors = rows.associate { it.first.id to it.second }
        val beforeInfo = runBlocking {
            vm.processing.tx { db -> memories.forEach { vm.processing.saveMemory(db, it) } }
            val credential = requireNotNull(vm.modelAccess.credential(ModelPurpose.EMBEDDING))
            val index = MemoryVectorIndex(vm.processing, vm.modelAccess)
            vm.processing.tx { db ->
                rows.take(3).forEach { (memory, vector) ->
                    MemoryVectorStore.put(db, role, memory.id, credential.stamp, index.fingerprint(memory), vector)
                }
            }
            vm.refreshProcessing()
            requireNotNull(index.starMapSignatureInfo(role))
        }
        assertEquals(4, beforeInfo.indexableCount)
        assertEquals(3, beforeInfo.indexedCount)
        ui.runOnIdle { vm.ensureStarMap(role, force = true) }
        ui.waitUntil(12_000) {
            val state = vm.starMapState.value
            state.role == role && !state.loading && state.book?.pages?.sumOf { it.stars.size } == 3
        }
        assertEquals(3, vm.starMapCachedBook(role)!!.pages.sumOf { it.stars.size })
        assertEquals(4, vm.starMapState.value.indexableCount)
        assertEquals(3, vm.starMapState.value.indexedCount)

        // Add the fourth cached vector directly, deliberately skipping the write callback/invalidation.
        val afterInfo = runBlocking {
            val credential = requireNotNull(vm.modelAccess.credential(ModelPurpose.EMBEDDING))
            val index = MemoryVectorIndex(vm.processing, vm.modelAccess)
            vm.processing.tx { db ->
                val (memory, vector) = rows[3]
                MemoryVectorStore.put(db, role, memory.id, credential.stamp, index.fingerprint(memory), vector)
            }
            requireNotNull(index.starMapSignatureInfo(role))
        }
        assertEquals(4, afterInfo.indexedCount)
        assertEquals(4, afterInfo.indexableCount)
        assertNotEquals("signature must include the actually matched cached vector set", beforeInfo.signature, afterInfo.signature)
        // Cache is still the old 3-star book until a normal ensure revalidates the changed signature.
        assertEquals(3, vm.starMapCachedBook(role)!!.pages.sumOf { it.stars.size })

        ui.runOnIdle { vm.ensureStarMap(role, force = false) }
        ui.waitUntil(12_000) {
            val state = vm.starMapState.value
            state.role == role && !state.loading && state.book?.pages?.sumOf { it.stars.size } == 4
        }
        assertEquals(4, vm.starMapCachedBook(role)!!.pages.sumOf { it.stars.size })
        assertEquals(4, vm.starMapState.value.indexedCount)
        assertEquals(4, vm.starMapState.value.indexableCount)
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun repeatedStarMapErrorsKeepEpochStableAndOnlyExplicitInvalidateAdvancesIt() {
        app(); configure()
        val fake = ForbiddenEmbedding()
        ui.runOnIdle { vm.vectorEmbeddingClient = fake; vm.vectorNetworkMetered = { false } }
        val rows = (0 until 3).map { i ->
            val angle = i * 20.0 * PI / 180
            StoredMemory(
                "err-$i", role, MemoryCategory.STATE_FACT, "错误态星图记忆 $i",
                manual = true, about = MemoryAbout.USER, tags = listOf("错误态")
            ) to doubleArrayOf(cos(angle), sin(angle), .1)
        }
        seedAndCache(rows.map { it.first }, rows.associate { it.first.id to it.second })
        // Corrupt only the vector store so every load fails deterministically in starMapSignatureInfo.
        runBlocking { vm.processing.tx { db -> db.execSQL("DROP TABLE memory_vectors") } }
        val startEpoch = vm.starMapState.value.epoch
        fun waitError() = ui.waitUntil(12_000) {
            val state = vm.starMapState.value
            state.role == role && !state.loading && state.error.isNotEmpty()
        }
        ui.runOnIdle { vm.ensureStarMap(role, force = true) }
        waitError()
        assertEquals("first error must preserve the loading epoch", startEpoch, vm.starMapState.value.epoch)
        assertNull(vm.starMapState.value.book)
        repeat(3) { round ->
            ui.runOnIdle { vm.ensureStarMap(role, force = true) }
            waitError()
            assertEquals("error round $round must not increment epoch", startEpoch, vm.starMapState.value.epoch)
        }
        // External invalidation is the only thing allowed to advance the epoch.
        ui.runOnIdle { vm.invalidateStarMap(role) }
        ui.waitUntil(3_000) { vm.starMapState.value.epoch == startEpoch + 1 }
        ui.runOnIdle { vm.ensureStarMap(role, force = true) }
        waitError()
        assertEquals("failure after invalidation keeps the new epoch", startEpoch + 1, vm.starMapState.value.epoch)
        repeat(2) { round ->
            ui.runOnIdle { vm.ensureStarMap(role, force = true) }
            waitError()
            assertEquals("post-invalidation error round $round stays stable", startEpoch + 1, vm.starMapState.value.epoch)
        }
        assertTrue(fake.calls.isEmpty())
    }
}
