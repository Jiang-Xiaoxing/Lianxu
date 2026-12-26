package app.lianxu.independent

import android.app.UiModeManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class V237CardStyleDiffAndThinkingFixAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-237-shots").apply { mkdirs() }

    @get:Rule(order = 0) val fixture = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun app(): AppState {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        return vm
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(800)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertNoBannedLabels() {
        for (banned in listOf("覆盖为", "已屏蔽", "生效", "已关闭")) {
            assertTrue(
                "不应出现文字徽标：$banned",
                ui.onAllNodesWithText(banned, substring = true).fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    @Test fun cardImportFiveCardsMultiOpeningBookTrimHomePlusAndScreenshots() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }

            // Capture home borderless fine-line plus icon
            ui.waitUntil(10000) { ui.onAllNodesWithTag("add-menu").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("add-menu").assertIsDisplayed()
            shot("v237p5-home-plus")

            val sysPrompt = "你在扮演同人角色卡中的{{char}}。平时用轻松自然的短句说话，偶尔用括号补一句小吐槽，情绪跟着话题起伏走。"
            val mesExample = "<START>\n{{user}}: 今天起风了，有点冷。\n{{char}}: 快把外套拉上，别嘴硬说不冷了（顺手把桌上的热茶推过去）\n你要是再忘带围巾，下次见面我就先收你一杯热牛奶。"
            val postHistory = "保持{{char}}的口吻：短句、口语、有小脾气，不要写成客服腔或大道理。"
            val bigEntries = (1..1005).map { i ->
                WorldBookEntry(
                    id = "e$i",
                    title = if (i == 1) "花店位置" else "花语记录 $i",
                    keys = listOf("花$i"),
                    content = "北街花店的第 $i 条档案记录。",
                    constant = i == 1,
                    enabled = true,
                    order = i,
                )
            }
            val book = WorldBook(id = "v237-wb", name = "北街花店档案", entries = bigEntries)

            val syntheticCard = ParsedCharacterCard(
                name = "明前奶绿",
                characterDefinition = "{{char}}是在北街小花店打工的 19 岁店员，喜欢的花是百合，闲着爱在藤椅上晒太阳。",
                initialRelationship = "常来买花的熟客，偶尔会留一杯热茶。",
                opening = "刚开门你就来了？先坐一会儿，水快烧好了。",
                alternateGreetings = listOf("雨下这么大，伞先靠门边吧。", "今天的百合刚拆封，要不要带一束？"),
                cardSystemPrompt = sysPrompt,
                cardMesExample = mesExample,
                cardPostHistory = postHistory,
                book = book,
                avatarPngBytes = CharacterCardAvatars.placeholderPng("奶"),
            )

            ui.runOnIdle {
                vm.pendingCardImport = syntheticCard
                vm.open("card-import")
            }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }

            // 1. Card 0 (1 / 5 · 名片与风格): default mode = 原卡风格
            ui.onNodeWithText("1 / 5 · 名片与风格", substring = false).assertIsDisplayed()
            ui.onNodeWithTag("card-style-card").assertIsSelected()
            ui.onNodeWithTag("card-style-daily").assertIsNotSelected()
            val cardTopSys = ui.onNodeWithTag("card-diff-row-system").fetchSemanticsNode().boundsInRoot.top
            val cardTopEx = ui.onNodeWithTag("card-diff-row-example").fetchSemanticsNode().boundsInRoot.top
            val cardTopPost = ui.onNodeWithTag("card-diff-row-post").fetchSemanticsNode().boundsInRoot.top
            assertTrue("原卡风格行序错误", cardTopSys < cardTopEx && cardTopEx < cardTopPost)
            assertTrue("不应再展示内置默认表达行", ui.onAllNodesWithTag("card-diff-row-daily").fetchSemanticsNodes().isEmpty())
            assertNoBannedLabels()

            // Switch to 恋叙日常风: no daily row, original card rows stay present & collapsed
            ui.onNodeWithTag("card-style-daily").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("card-diff-row-daily").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            ui.onNodeWithTag("card-diff-row-system").assertIsDisplayed()
            ui.onNodeWithTag("card-diff-row-example").assertIsDisplayed()
            ui.onNodeWithTag("card-diff-row-post").assertIsDisplayed()

            // 2. Card 1 (2 / 5 · 角色设定)
            ui.onNodeWithTag("card-import-dot-1").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("2 / 5 · 角色设定", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-def").assertIsDisplayed()

            // 3. Card 2 (3 / 5 · 初始关系)
            ui.onNodeWithTag("card-import-dot-2").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("3 / 5 · 初始关系", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-rel").assertIsDisplayed()

            // 4. Card 3 (4 / 5 · 开场白) with multi-greeting chips + independent edit buffers
            ui.onNodeWithTag("card-import-dot-3").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("4 / 5 · 开场白", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-opening-tab-0").assertIsDisplayed()
            ui.onNodeWithTag("card-import-opening-tab-1").assertIsDisplayed()
            ui.onNodeWithTag("card-import-opening-tab-2").assertIsDisplayed()
            shot("v237p5-import-opening-multi")

            ui.onNodeWithTag("card-import-opening-tab-1").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("雨下这么大，伞先靠门边吧。", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-opening").performTextClearance()
            ui.onNodeWithTag("card-import-opening").performTextInput("改过的备选二开场。")
            ui.onNodeWithTag("card-import-opening-tab-0").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("刚开门你就来了？先坐一会儿，水快烧好了。", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-opening-tab-1").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("改过的备选二开场。", substring = false).fetchSemanticsNodes().isNotEmpty() }

            // 5. Card 4 (5 / 5 · 附带世界书): 1005 > 1000 triggers amber overflow banner & 一键精简
            ui.onNodeWithTag("card-import-dot-4").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithText("5 / 5 · 附带世界书", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-import-wb-overflow").assertIsDisplayed()
            ui.onNodeWithText("已超过 1000 条或 2 MB 上限", substring = true).assertIsDisplayed()
            ui.onNodeWithTag("card-import-wb-trim").assertIsDisplayed()
            shot("v237p6-worldbook-1005-trim")
            ui.onNodeWithTag("card-import-wb-trim").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("card-import-wb-overflow").fetchSemanticsNodes().isEmpty() }
            ui.waitUntil(5000) { ui.onAllNodesWithText("已选 1000 / 1005 条", substring = true).fetchSemanticsNodes().isNotEmpty() }

            // Import role directly from sticky bottom button
            ui.onNodeWithTag("card-import-confirm").performClick()
            ui.waitUntil(15000) { vm.page == "detail" && vm.friends.any { it.name == "明前奶绿" } }
            val imported = vm.friends.single { it.name == "明前奶绿" }
            val savedPrompts = runBlocking { vm.rolePrompts(imported.id) }
            assertEquals("改过的备选二开场。", savedPrompts.opening)
            assertEquals("", savedPrompts.cardStyleMode)
            assertEquals(sysPrompt, savedPrompts.cardSystemPrompt)
            val linkedBook = runBlocking { vm.processing.read { db -> WorldBookStore.linkedBooks(db, imported.id).singleOrNull() } }
            assertEquals(1000, linkedBook?.entries?.size)

            // Verify LazyColumn detail screen renders and scrolls cleanly across 1000 entries
            ui.runOnIdle { vm.open("worldbook-detail", linkedBook!!.id) }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("wb-detail-list").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("wb-detail-list").performScrollToIndex(999)
            ui.onNodeWithText("花语记录 1000", substring = false).assertIsDisplayed()

            // 6. Verify RolePromptsScreen tab 1 still shows style diff card and persists card/daily
            ui.runOnIdle { vm.open("role-prompts", imported.id) }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-daily").assertIsSelected()
            ui.onNodeWithTag("card-style-card").performClick()
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000) { !vm.busy && vm.page == "detail" }
            assertEquals("card", runBlocking { vm.rolePrompts(imported.id) }.cardStyleMode)

            // 7. Plain hand-built role hides CardStyleDiffCard
            ui.runOnIdle { vm.open("role-prompts", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-expression").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isEmpty())

            // 7b. Plain character card without 3 card fields hides empty CardStyleDiffCard
            ui.runOnIdle {
                vm.pendingCardImport = ParsedCharacterCard(
                    name = "无原卡三项测试",
                    characterDefinition = "普通角色设定",
                    initialRelationship = "",
                    opening = "",
                    cardSystemPrompt = "",
                    cardMesExample = "",
                    cardPostHistory = "",
                    avatarPngBytes = CharacterCardAvatars.placeholderPng("普"),
                )
                vm.open("card-import")
            }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-import-name").fetchSemanticsNodes().isNotEmpty() }
            assertTrue("无原卡三项导入页不应显示空对比卡", ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isEmpty())

            // 7c. Legacy role with cardStyleMode="card" and empty 3 card fields can open editor and switch back to daily
            runBlocking {
                vm.processing.store.saveConfigured("seed-lin", "林") { old ->
                    old.copy(
                        characterDefinition = old.characterDefinition.ifBlank { "林，喜欢听雨喝茶的温柔角色。" },
                        cardStyleMode = "card",
                        cardSystemPrompt = "",
                        cardMesExample = "",
                        cardPostHistory = "",
                    )
                }
            }
            ui.runOnIdle { vm.open("role-prompts", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-tab-1").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-tab-1").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("card-style-diff").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("card-style-card").assertIsSelected()
            assertTrue(ui.onAllNodesWithTag("card-diff-row-daily").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("card-diff-row-system").fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("card-style-daily").performClick()
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000) { !vm.busy && vm.page != "role-prompts" }
            assertEquals("", runBlocking { vm.rolePrompts("seed-lin") }.cardStyleMode)

            // 8. Seed a real updated-memory receipt in chat and screenshot chip + drawer badge
            val role = "seed-lin"
            runBlocking {
                val repo = vm.processing
                val updatedMem = repo.manualSave(role, null, "现在更喜欢热乌龙茶。", MemoryCategory.PREFERENCE_BOUNDARY, false, false, MemoryAbout.USER)
                val ledger = ChatLedger(repo.store)
                val turn = ledger.begin(role, "以后我都喝热乌龙茶啦", "cfg")
                assertTrue(ledger.finish(turn.id, turn.attempt, "好呀，记着你改成喝热乌龙茶了。"))
                val call = ChatToolCall("upd-1", "agent_memory_update", """{"op":"update","target_text":"热乌龙"}""")
                val activity = ChatToolJournal.start(call, turn.attempt, "").copy(
                    state = "success",
                    memoryId = updatedMem.id,
                    operation = "d-upd-1",
                )
                repo.tx { db -> ChatToolJournal.put(db, turn.id, activity) }
                vm.refreshChat()
            }
            ui.runOnIdle { vm.open("chat", role) }
            ui.waitUntil(15000) { ui.onAllNodesWithText("更新了 1 条记忆", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("更新了 1 条记忆", substring = false).performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithText("已更新旧记忆", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("现在更喜欢热乌龙茶。", substring = false).assertIsDisplayed()
            shot("v237p5-memory-update-sheet")
        } finally {
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
        }
    }

    @Test fun linkMemoryCorrectsCandidateAddAndSameFactUpdateTitles() = runBlocking {
        val dbName = "v237p5-link-${System.nanoTime()}.db"
        val store = Store(context, dbName)
        try {
            store.add(listOf(Friend("r", "甲", "合成")), false)
            val db = store.writableDatabase
            val addRow = ChatToolJournal.start(ChatToolCall("c1", "agent_memory_update", """{"op":"add"}"""), 1, "")
                .copy(state = "staged", operation = "d-add")
            val updRow = ChatToolJournal.start(ChatToolCall("c2", "agent_memory_update", """{"op":"update"}"""), 1, "")
                .copy(state = "staged", operation = "d-upd")
            val mergeRow = ChatToolJournal.start(ChatToolCall("c3", "agent_memory_update", """{"op":"add"}"""), 1, "")
                .copy(state = "staged", operation = "d-merge")
            ChatToolJournal.put(db, "t1", addRow)
            ChatToolJournal.put(db, "t1", updRow)
            ChatToolJournal.put(db, "t1", mergeRow)
            // d-add stays added, d-upd stays updated, d-merge (started as add) is corrected to updated because old != null.
            ChatToolJournal.linkMemory(
                db = db,
                turn = "t1",
                attempt = 1,
                written = mapOf("d-add" to "m1", "d-upd" to "m2", "d-merge" to "m3"),
                updatedDigests = setOf("d-upd", "d-merge"),
                addedDigests = setOf("d-add"),
            )
            val after = ChatToolJournal.read(db, "t1").associateBy { it.id }
            assertEquals("正在记住", after.getValue(addRow.id).title)
            assertEquals(ChatToolActivity.UPDATING_MEMORY, after.getValue(updRow.id).title)
            assertEquals(ChatToolActivity.UPDATING_MEMORY, after.getValue(mergeRow.id).title)
            val settled = ChatToolJournal.settleRows(after.values.toList(), 1, true, false, true).associateBy { it.id }
            assertEquals("我记住了", settled.getValue(addRow.id).label())
            assertEquals("已更新记忆", settled.getValue(updRow.id).label())
            assertEquals("已更新记忆", settled.getValue(mergeRow.id).label())
        } finally {
            store.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test fun modelThinkingAndReplyModeToggleCleanly() {
        app()
        val vault = ModelVault(context, fixture.namespace)
        vault.save(
            ModelConfig(
                id = "v237-think",
                name = "合成推理",
                providerId = "opendesign-go",
                baseUrl = ProviderPresets.get("opendesign-go").base,
                modelId = "minimax-m4",
                contextTokens = 128000,
                outputTokens = 8192,
                thinkingMode = "default",
            ),
            "synthetic-key-only",
        )
        lateinit var modelState: ModelConfigState
        ui.activityRule.scenario.onActivity { modelState = ViewModelProvider(it)[ModelConfigState::class.java] }
        ui.runOnIdle {
            modelState.refresh()
            vm.open("models")
        }
        ui.waitUntil(10000) { modelState.configs.any { it.id == "v237-think" } }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("config-overview").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("config-overview").performScrollToNode(hasTestTag("config-edit-v237-think"))
        ui.onNodeWithTag("config-edit-v237-think").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("thinking-default").fetchSemanticsNodes().isNotEmpty() }

        ui.onNodeWithTag("thinking-default").performScrollTo().assertIsSelected()
        ui.onNodeWithTag("thinking-high").performClick()
        ui.onNodeWithTag("thinking-high").assertIsSelected()
        ui.onNodeWithTag("thinking-default").assertIsNotSelected()
        ui.onNodeWithTag("thinking-default").performClick()
        ui.onNodeWithTag("thinking-default").assertIsSelected()

        ui.onNodeWithTag("reply-mode-complete").performScrollTo().performClick()
        ui.onNodeWithTag("reply-mode-complete").assertIsSelected()
        ui.onNodeWithTag("reply-mode-stream").performClick()
        ui.onNodeWithTag("reply-mode-stream").assertIsSelected()
    }

    @Test fun worldBook300DirectImportChunkedBackupAndConcurrentToggle() = runBlocking {
        app()
        val entries300 = (1..300).map { i ->
            WorldBookEntry(
                id = "d$i",
                title = "港湾记录 $i",
                keys = listOf("港湾$i"),
                content = "海边书屋第 $i 条档案。",
                order = i,
            )
        }
        val card300 = ParsedCharacterCard(
            name = "青柠海盐",
            characterDefinition = "住在海边旧书店的店主。",
            opening = "今天的潮汐刚刚好。",
            book = WorldBook(id = "v237-wb-300", name = "海边书屋三百条", entries = entries300),
            avatarPngBytes = CharacterCardAvatars.placeholderPng("青"),
        )
        ui.runOnIdle {
            vm.pendingCardImport = card300
            vm.open("card-import")
        }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("card-import-dot-3").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("card-import-dot-3").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("附带世界书", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(ui.onAllNodesWithTag("card-import-wb-overflow").fetchSemanticsNodes().isEmpty())
        ui.onNodeWithTag("card-import-confirm").performClick()
        ui.waitUntil(15000) { vm.page == "detail" && vm.friends.any { it.name == "青柠海盐" } }
        val imported = vm.friends.single { it.name == "青柠海盐" }
        val saved300 = vm.processing.read { db -> WorldBookStore.linkedBooks(db, imported.id).singleOrNull() }
        assertEquals(300, saved300?.entries?.size)

        ui.runOnIdle { vm.open("worldbook-detail", saved300!!.id) }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("wb-detail-list").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("wb-detail-list").performScrollToIndex(299)
        ui.onNodeWithText("港湾记录 300", substring = false).assertIsDisplayed()

        // Verify > 256 KiB chunked preferenceText read, backup export/restore round-trip, and concurrent toggleEntry
        val stamp = System.nanoTime()
        val srcDb = "v237p6-src-$stamp.db"
        val dstDb = "v237p6-dst-$stamp.db"
        val tmpDir = File(context.cacheDir, "v237p6-backup-$stamp").apply { mkdirs() }
        val srcStore = Store(context, srcDb)
        val dstStore = Store(context, dstDb)
        val srcVault = ModelVault(context, "v237p6-src-vault-$stamp", srcStore)
        val dstVault = ModelVault(context, "v237p6-dst-vault-$stamp", dstStore)
        try {
            srcStore.add(listOf(Friend("r-big", "归档角色", "合成")), false)
            val wbRepo = WorldBookRepository(srcStore)
            val chunkedEntries = (1..24).map { i ->
                WorldBookEntry(id = "e$i", title = "长篇$i", keys = listOf("长$i"), content = "中".repeat(5000), enabled = true, order = i)
            }
            val savedBig = wbRepo.saveBook(WorldBook(id = "wb-chunked", name = "超分块档案", entries = chunkedEntries))
            wbRepo.saveLinks("r-big", listOf(savedBig.id))
            val encodedBytes = WorldBookStore.encodeBook(savedBig).toByteArray(Charsets.UTF_8).size
            assertTrue("expected > 256 KiB book, got $encodedBytes", encodedBytes > 256 * 1024)
            assertEquals(24, wbRepo.get(savedBig.id)?.entries?.size)
            assertEquals(24, wbRepo.list().single { it.id == savedBig.id }.entries.size)

            val archiveBytes = ByteArrayOutputStream().also { out ->
                BackupRepository(srcStore, srcVault).export().use { exported ->
                    BackupArchive.write(exported.root, exported.files, out)
                }
            }.toByteArray()
            val pack = BackupArchive.read(ByteArrayInputStream(archiveBytes), tmpDir)
            try {
                val targetBackup = BackupRepository(dstStore, dstVault)
                val plan = targetBackup.preview(pack, "REPLACE")
                targetBackup.commit(plan, confirmed = true)
            } finally {
                pack.close()
            }
            val restoredRepo = WorldBookRepository(dstStore)
            val restoredBook = restoredRepo.get(savedBig.id)
            assertEquals(24, restoredBook?.entries?.size)
            assertEquals(savedBig.entries, restoredBook?.entries)

            coroutineScope {
                (1..12).map { i ->
                    launch(Dispatchers.IO) {
                        wbRepo.toggleEntry(savedBig.id, "e$i", false)
                    }
                }.joinAll()
            }
            val afterToggle = wbRepo.get(savedBig.id)!!
            for (i in 1..12) assertFalse("e$i should be disabled", afterToggle.entries.single { it.id == "e$i" }.enabled)
            for (i in 13..24) assertTrue("e$i should stay enabled", afterToggle.entries.single { it.id == "e$i" }.enabled)
        } finally {
            srcStore.close()
            dstStore.close()
            context.deleteDatabase(srcDb)
            context.deleteDatabase(dstDb)
            tmpDir.deleteRecursively()
        }
    }

    @Test fun orderedReplyLongPressShowsCleanBubbleWithoutGrayRing() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        try {
            manager.setApplicationNightMode(UiModeManager.MODE_NIGHT_NO)
            app()
            ui.waitUntil(20000) { !context.resources.configuration.isNightModeActive }
            runBlocking {
                val ledger = ChatLedger(vm.processing.store)
                val parts = listOf(
                    ReplyPart("外面起风啦，先喝口热茶。", false),
                    ReplyPart("顺便把门窗也带上。", false),
                )
                val body = OrderedChatReply.body(parts)
                val layout = OrderedChatReply.encode(parts)
                val turn = ledger.begin("seed-lin", "今天风好大呀", "fixture")
                assertTrue(
                    ledger.finishWithMemory(
                        turn.id,
                        turn.attempt,
                        body,
                        onCompleted = { db -> OrderedChatReply.save(db, turn.id, layout) },
                        displayReasoning = "",
                        layout = layout,
                    ) { true },
                )
                vm.refreshChat()
            }
            ui.runOnIdle { vm.open("chat", "seed-lin") }
            ui.waitUntil(15000) { ui.onAllNodesWithTag("reply-part-0", true).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("reply-part-0", true).performScrollTo().performTouchInput { longClick() }
            ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-message-menu").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("chat-menu-copy").assertIsDisplayed()
            shot("v237p6-ordered-longpress-clean")
            ui.onNodeWithTag("chat-menu-dismiss").performClick()
        } finally {
            manager.setApplicationNightMode(
                if (initialNight) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO,
            )
        }
    }
}
