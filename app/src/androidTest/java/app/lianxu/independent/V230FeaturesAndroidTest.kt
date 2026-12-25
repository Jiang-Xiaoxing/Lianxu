package app.lianxu.independent

import android.graphics.Bitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class V230FeaturesAndroidTest {
    @get:Rule(order = 0) val mock = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()

    private fun app(): AppState {
        lateinit var v: AppState
        ui.activityRule.scenario.onActivity { v = ViewModelProvider(it)[AppState::class.java] }
        return v
    }

    private fun shot(name: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val out = File(inst.targetContext.getExternalFilesDir(null), "research-230").apply { mkdirs() }
        ui.waitForIdle()
        inst.uiAutomation.waitForIdle(400, 4000)
        android.os.SystemClock.sleep(1200)
        val image = inst.uiAutomation.takeScreenshot()
        try {
            File(out, "$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            image.recycle()
        }
    }

    @Test fun worldBookBackupRoleDeleteAndAddRemapWorkEndToEnd() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-wb-${System.nanoTime()}.db"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, "v230-wb-${System.nanoTime()}", store)
        try {
            val r1 = Friend("r1", "晚星", "测试一")
            val r2 = Friend("r2", "林间", "测试二")
            store.add(listOf(r1, r2), demoGreeting = false)
            val wbRepo = WorldBookRepository(store)
            val shared = wbRepo.saveBook(
                WorldBook(
                    id = "shared-book",
                    name = "共享设定",
                    entries = listOf(WorldBookEntry("e1", "钟楼", keys = listOf("钟楼"), content = "{{char}}听见钟声。")),
                ),
            )
            wbRepo.saveLinks("r1", listOf(shared.id))
            wbRepo.saveLinks("r2", listOf(shared.id))
            val orphan = wbRepo.saveBook(WorldBook(id = "orphan-book", name = "未绑定书", entries = emptyList()))

            // Full backup contains both shared and orphan books.
            val backup = BackupRepository(store, vault)
            val fullExport = backup.export()
            assertTrue(fullExport.root.has("worldBooks"))
            val fullBytes = java.io.ByteArrayOutputStream().also { BackupArchive.write(fullExport.root, fullExport.files, it) }.toByteArray()
            val fullPack = BackupArchive.read(java.io.ByteArrayInputStream(fullBytes))
            fullExport.close()

            // Role deletion removes only r1's link; shared book stays intact for r2.
            val delPlan = backup.previewRoleDeletion("r1")
            backup.deleteRole(delPlan, confirmed = true)
            assertNotNull(wbRepo.get(shared.id))
            assertEquals(listOf(shared.id), wbRepo.linkIds("r2"))
            assertTrue(wbRepo.linkIds("r1").isEmpty())

            // Full REPLACE restores all books including orphan, and remaps links to restored role UUIDs.
            val replacePlan = backup.preview(fullPack, "REPLACE")
            val restoredRoles = backup.commit(replacePlan, confirmed = true)
            assertEquals(2, restoredRoles.size)
            assertNotNull(wbRepo.get(shared.id))
            assertNotNull(wbRepo.get(orphan.id))
            assertEquals(listOf(shared.id), wbRepo.linkIds(restoredRoles[0]))
            assertEquals(listOf(shared.id), wbRepo.linkIds(restoredRoles[1]))

            // ADD remaps UUIDs once and preserves sharing between the two newly added roles.
            val addPlan = backup.preview(fullPack, "ADD")
            val addedRoles = backup.commit(addPlan, confirmed = true)
            assertEquals(2, addedRoles.size)
            val linksA = wbRepo.linkIds(addedRoles[0])
            val linksB = wbRepo.linkIds(addedRoles[1])
            assertEquals(1, linksA.size)
            assertEquals(linksA, linksB)
            assertNotEquals(shared.id, linksA.single())
            fullPack.close()

            // Old backup without worldBooks restores cleanly (REPLACE clears old books).
            val oldExport = backup.export()
            val strippedRoot = oldExport.root.deepCopy().apply { remove("worldBooks") }
            val oldBytes = java.io.ByteArrayOutputStream().also { BackupArchive.write(strippedRoot, oldExport.files, it) }.toByteArray()
            val oldPack = BackupArchive.read(java.io.ByteArrayInputStream(oldBytes))
            oldExport.close()
            val oldReplace = backup.preview(oldPack, "REPLACE")
            backup.commit(oldReplace, confirmed = true)
            assertTrue(wbRepo.list().isEmpty())
            oldPack.close()

            // Deleting a book clears links from all roles.
            val r2Now = store.readableDatabase.rawQuery("SELECT id FROM friends LIMIT 1", null).use {
                assertTrue(it.moveToFirst()); it.getString(0)
            }
            val b2 = wbRepo.createAndLink("待删书", r2Now)
            wbRepo.saveLinks(r2Now, listOf(b2.id))
            wbRepo.deleteBook(b2.id)
            assertTrue(wbRepo.linkIds(r2Now).isEmpty())
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun characterCardImportSingleTxAndBackgroundAlertsExcludedFromBackup() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "v230-card-${System.nanoTime()}.db"
        val store = Store(ctx, dbName)
        val vault = ModelVault(ctx, "v230-card-${System.nanoTime()}", store)
        try {
            val avatar = CharacterCardAvatars.placeholderPng("晚星")
            val book = WorldBook(
                id = "card-book",
                name = "旧城档案",
                entries = listOf(WorldBookEntry("ce1", "茶馆", keys = listOf("茶"), content = "{{char}}递给{{user}}一杯乌龙。")),
            )
            val created = store.importCharacterCard(
                Friend("c1", "晚星", "简介"),
                RolePrompts(characterDefinition = "{{char}}住在旧城", opening = "{{user}}来了", cardStyleMode = "card", cardSystemPrompt = "轻声细语"),
                tags = listOf("温柔"),
                avatarPng = avatar,
                worldBook = book,
            )
            assertEquals("晚星", created.name)
            assertEquals(1, WorldBookRepository(store).linkIds("c1").size)
            val savedAvatar = RoleAssets(ProcessingRepository(store)).avatar("c1")
            assertNotNull(savedAvatar)

            // Record alert and confirm it stays out of backup export.
            BackgroundModelAlerts.record(store, ModelPurpose.MEMORY, "cfg-x", ChatFailure.RATE_LIMIT)
            assertNotNull(BackgroundModelAlerts.forPurpose(store, ModelPurpose.MEMORY))
            val export = BackupRepository(store, vault).export()
            assertFalse(export.root["preferences"].asJsonObject.keySet().any { it.startsWith(BackgroundModelAlerts.PREFIX) })
            export.close()
            BackgroundModelAlerts.clearPurpose(store, ModelPurpose.MEMORY)
            assertNull(BackgroundModelAlerts.forPurpose(store, ModelPurpose.MEMORY))
        } finally {
            store.close()
            ctx.deleteDatabase(dbName)
        }
    }

    @Test fun captureAllFiveV230Screens() {
        ui.waitUntil(15000) { app().ready }
        val vm = app()
        val role = vm.friends.first().id
        val createdBook = runBlocking {
            val b = vm.worldBooks.saveBook(
                WorldBook(
                    id = "demo-wb-1",
                    name = "旧城档案馆",
                    enabled = true,
                    entries = listOf(
                        WorldBookEntry("e1", "档案馆位置", keys = listOf("档案", "北街"), content = "{{char}}在北街旧钟楼二层值班。", order = 1),
                        WorldBookEntry("e2", "时代基调", constant = true, content = "蒸汽灯刚亮起的秋夜。", order = 0),
                    ),
                ),
            )
            vm.worldBooks.saveLinks(role, listOf(b.id))
            vm.worldBooks.saveBook(WorldBook("demo-wb-2", "海边小站", enabled = false, entries = emptyList()))
            b
        }
        ui.runOnIdle { vm.bumpWorldBookRevision(); vm.open("worldbook-list") }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("wb-list-page").fetchSemanticsNodes().isNotEmpty() }
        shot("wb-list")

        ui.runOnIdle { vm.openWorldBookEntry(createdBook.id, createdBook.entries.first()) }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("wb-entry-edit-page").fetchSemanticsNodes().isNotEmpty() }
        shot("wb-entry-edit")

        ui.runOnIdle {
            vm.pendingCardImport = ParsedCharacterCard(
                name = "苏晚晴",
                characterDefinition = "住在旧书阁窗边的观察者，喜欢桂花乌龙和老式黑胶唱片。",
                opening = "下雨了，进来避会儿雨吧？",
                cardSystemPrompt = "保持克制温柔的叙述语气。",
                book = createdBook,
                avatarPngBytes = CharacterCardAvatars.placeholderPng("苏"),
            )
            vm.open("card-import")
        }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("card-import-page").fetchSemanticsNodes().isNotEmpty() }
        shot("card-import-preview")

        ui.runOnIdle { vm.open("card-export", role) }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("card-export-books").fetchSemanticsNodes().isNotEmpty() }
        shot("card-export-preview")

        runBlocking {
            BackgroundModelAlerts.record(vm.processing.store, ModelPurpose.MEMORY, "cfg-demo", ChatFailure.RATE_LIMIT)
            BackgroundModelAlerts.record(vm.processing.store, ModelPurpose.EMBEDDING, "cfg-demo", ChatFailure.RATE_LIMIT)
        }
        ui.runOnIdle { vm.open("chat", role) }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-bg-quota-alert").fetchSemanticsNodes().isNotEmpty() }
        shot("bg-quota-alert")
    }
}
