package app.lianxu.independent

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

class V250Beta6AndroidTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-250-beta6").apply { mkdirs() }
    private val role = "seed-lin"
    private val originalClock = AppServices.companionClock
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.now(zone)

    @get:Rule(order = 0) val fixture = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    @Before fun setup() {
        AppServices.companionClock = { today.atTime(19, 30).atZone(zone).toInstant().toEpochMilli() }
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20_000L) { vm.ready }
    }

    @After fun teardown() {
        AppServices.companionClock = originalClock
        setNightMode(false)
    }

    private fun setNightMode(dark: Boolean) {
        runCatching {
            inst.uiAutomation.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}").close()
        }
        SystemClock.sleep(500)
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(450)
        inst.uiAutomation.waitForIdle(300, 3000)
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, name).outputStream().use {
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun waitTag(tag: String, timeout: Long = 10_000L) {
        ui.waitUntil(timeout) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun item1_multiSourceMergeDeleteAPreservesBSourceAndSingleBump() = runBlocking {
        val store = vm.processing.store
        val repo = vm.processing
        val ledger = ChatLedger(store)
        val changes = SourceChanges(repo)

        val tA = ledger.begin(role, "周三想去植物园拍光影", "fixture")
        assertTrue(ledger.finish(tA.id, tA.attempt, "好呀，一起看光线。"))
        val tB = ledger.begin(role, "也想顺便去旁边书店坐坐", "fixture")
        assertTrue(ledger.finish(tB.id, tB.attempt, "可以带本小画册。"))

        val sources = repo.sources(role).associateBy { it.source.turnId }
        val sA = sources.getValue(tA.userMessageId)
        val sB = sources.getValue(tB.userMessageId)

        val proposalA = Gson().toJson(ExperienceProposal(quote = sA.user.text, memory = "想去植物园", emotion = "happy", valence = 1))
        val proposalB = Gson().toJson(ExperienceProposal(quote = sB.user.text, memory = "想去书店", emotion = "calm", valence = 1))
        repo.tx { db ->
            listOf(sA to proposalA, sB to proposalB).forEach { (s, p) ->
                db.insertOrThrow(
                    "companion_sources",
                    null,
                    ContentValues().apply {
                        put("role", role)
                        put("source_id", s.source.turnId)
                        put("revision", s.source.version)
                        put("created", s.user.created)
                        put("proposal", p)
                        put("committed", 1)
                    },
                )
            }
            val merged = StoredMemory(
                id = "mem-ab-merged",
                friendId = role,
                category = MemoryCategory.COMMITMENT_OPEN,
                text = "想去植物园并顺路逛书店",
                about = MemoryAbout.USER,
                evidence = listOf(
                    MemoryEvidence(sA.source, "user", sA.user.text, sA.user.text, sA.user.created, sA.zone),
                    MemoryEvidence(sB.source, "user", sB.user.text, sB.user.text, sB.user.created, sB.zone),
                ),
            )
            repo.saveMemory(db, merged)
            CompanionRepository.bump(db, role, sourceOnly = true)
        }
        val epochBefore = store.readableDatabase.rawQuery(
            "SELECT epoch FROM companion_state WHERE role=?", arrayOf(role),
        ).use { it.moveToFirst(); it.getLong(0) }

        val plan = changes.previewChatDeletion(role, setOf(tA.userMessageId))
        assertEquals(listOf("mem-ab-merged"), plan.memories.map { it.id })
        changes.confirmChatDeletion(plan, deleteMemories = true)

        assertTrue(repo.memories(role).none { it.id == "mem-ab-merged" })
        val bProposalAfter = store.readableDatabase.rawQuery(
            "SELECT proposal FROM companion_sources WHERE role=? AND source_id=? AND revision=?",
            arrayOf(role, sB.source.turnId.toString(), sB.source.version.toString()),
        ).use { if (it.moveToFirst()) it.getString(0) else "" }
        assertTrue("Source B experience must remain intact: $bProposalAfter", bProposalAfter.contains("想去书店"))
        val epochAfter = store.readableDatabase.rawQuery(
            "SELECT epoch FROM companion_state WHERE role=?", arrayOf(role),
        ).use { it.moveToFirst(); it.getLong(0) }
        assertEquals("Outer transaction must bump epoch exactly once", epochBefore + 1L, epochAfter)
    }

    @Test fun item1_uncommittedPartialBatchInvalidatedAndRebuildsCleanly() = runBlocking {
        val store = vm.processing.store
        val repo = vm.processing
        val batches = MemoryBatchRepository(repo)
        val ledger = ChatLedger(store)
        val changes = SourceChanges(repo)

        val t1 = ledger.begin(role, "喜欢雨后闻到的松木香", "fixture")
        assertTrue(ledger.finish(t1.id, t1.attempt, "我记下来了。"))
        val t2 = ledger.begin(role, "周末早起冲手冲咖啡", "fixture")
        assertTrue(ledger.finish(t2.id, t2.attempt, "很惬意的早晨。"))
        val srcs = repo.sources(role).associateBy { it.source.turnId }
        val s1 = srcs.getValue(t1.userMessageId)
        val s2 = srcs.getValue(t2.userMessageId)

        val m1 = StoredMemory(
            "mem-batch-del", role, MemoryCategory.PREFERENCE_BOUNDARY, "喜欢松木香",
            about = MemoryAbout.USER,
            evidence = listOf(MemoryEvidence(s1.source, "user", s1.user.text, s1.user.text, s1.user.created, s1.zone)),
        )
        repo.tx { db -> repo.saveMemory(db, m1) }

        val work = batches.prepare(role, listOf(s2), "cfg-stamp")
        repo.tx { db ->
            db.insertOrThrow(
                "memory_operations",
                null,
                ContentValues().apply {
                    put("batch_id", work.id)
                    put("op_key", "op-1")
                    put("json", JSONObject().put("op", "UPDATE").put("target", "M1").toString())
                    put("digest", "dig-1")
                    put("result_id", m1.id)
                    put("result_version", m1.version)
                    put("saved", 1)
                },
            )
            db.insertOrThrow(
                "memory_batch_reviews",
                null,
                ContentValues().apply {
                    put("batch_id", work.id)
                    put("memory_id", m1.id)
                    put("version", m1.version)
                    put("digest", "dig-1")
                    put("decision", "KEEP_CURRENT")
                    put("created", System.currentTimeMillis())
                },
            )
            // Seed a COMMITTED batch referencing the same memory to confirm it stays countable as deleted:<uuid>.
            db.insertOrThrow(
                "memory_batches",
                null,
                ContentValues().apply {
                    put("id", "batch-committed-hist")
                    put("friend_id", role)
                    put("json", "{}")
                    put("state", "COMMITTED")
                    put("attempt", 1)
                    put("config_stamp", "cfg-stamp")
                },
            )
            db.insertOrThrow(
                "memory_operations",
                null,
                ContentValues().apply {
                    put("batch_id", "batch-committed-hist")
                    put("op_key", "op-hist")
                    put("json", JSONObject().put("op", "ADD").put("text", "秘密原话").toString())
                    put("digest", "dig-h")
                    put("result_id", m1.id)
                    put("result_version", 1)
                    put("saved", 1)
                },
            )
        }

        val plan = changes.previewChatDeletion(role, setOf(t1.userMessageId))
        changes.confirmChatDeletion(plan, deleteMemories = true)

        assertTrue(repo.memories(role).none { it.id == m1.id })
        val pendingState = store.readableDatabase.rawQuery(
            "SELECT state FROM memory_batches WHERE id=?", arrayOf(work.id),
        ).use { it.moveToFirst(); it.getString(0) }
        assertEquals("INVALIDATED", pendingState)
        assertEquals(0, store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM memory_operations WHERE batch_id=?", arrayOf(work.id),
        ).use { it.moveToFirst(); it.getInt(0) })
        assertEquals(0, store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM memory_batch_reviews WHERE batch_id=?", arrayOf(work.id),
        ).use { it.moveToFirst(); it.getInt(0) })

        val histRow = store.readableDatabase.rawQuery(
            "SELECT result_id, json FROM memory_operations WHERE batch_id='batch-committed-hist'", null,
        ).use { it.moveToFirst(); it.getString(0) to it.getString(1) }
        assertTrue(histRow.first.startsWith("deleted:"))
        assertFalse(histRow.second.contains("秘密原话"))

        // Rebuilding the invalidated batch succeeds cleanly with fresh attempt budget.
        val rebuilt = batches.prepare(role, listOf(s2), "cfg-stamp")
        assertEquals(work.id, rebuilt.id)
        val rebuiltState = store.readableDatabase.rawQuery(
            "SELECT state, attempt FROM memory_batches WHERE id=?", arrayOf(rebuilt.id),
        ).use { it.moveToFirst(); it.getString(0) to it.getInt(1) }
        assertEquals("PENDING" to 0, rebuiltState)
    }

    @Test fun item1_legacyRetractedHiddenInUiWhileKeepRemainsAndBackupRoundTrips() = runBlocking {
        val store = vm.processing.store
        val repo = vm.processing
        val ledger = ChatLedger(store)
        val t1 = ledger.begin(role, "记录一条日常", "fixture")
        assertTrue(ledger.finish(t1.id, t1.attempt, "好的。"))
        val s1 = repo.sources(role).last()
        val ev = listOf(MemoryEvidence(s1.source, "user", s1.user.text, s1.user.text, s1.user.created, s1.zone))
        repo.tx { db ->
            repo.saveMemory(db, StoredMemory("mem-live", role, MemoryCategory.STATE_FACT, "活着的记忆", about = MemoryAbout.USER, evidence = ev))
            repo.saveMemory(db, StoredMemory("mem-keep", role, MemoryCategory.STATE_FACT, "保留的旧档", about = MemoryAbout.USER, valid = false, life = MemoryLife.ACTIVE, evidence = ev))
            repo.saveMemory(db, StoredMemory("mem-ghost", role, MemoryCategory.STATE_FACT, "老幽灵撤回项", about = MemoryAbout.USER, valid = false, life = MemoryLife.RETRACTED, evidence = ev))
        }
        val visible = repo.memories(role).filter { it.visibleInMemoryUi() }
        assertEquals(setOf("mem-live", "mem-keep"), visible.mapTo(hashSetOf()) { it.id })

        // Verify UI directory count hides mem-ghost (shows 2 条, not 3 条).
        vm.refreshProcessing()
        ui.runOnIdle { vm.open("settings-memory-hub") }
        waitTag("settings-memory-hub-page")
        ui.waitUntil(8_000L) {
            ui.onAllNodesWithText("2", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.runOnIdle { vm.open("processing-role", role) }
        ui.waitUntil(8_000L) { ui.onAllNodesWithText("活着的记忆").fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithText("老幽灵撤回项").assertCountEquals(0)
        ui.onNodeWithText("保留的旧档").assertExists()

        // Delete live memory then verify backup ADD and REPLACE roundtrip by text and visible count.
        val plan = SourceChanges(repo).previewChatDeletion(role, setOf(t1.userMessageId))
        SourceChanges(repo).confirmChatDeletion(plan, deleteMemories = true)
        assertTrue(repo.memories(role).none { it.text == "活着的记忆" })
        val expectedTexts = repo.memories(role).mapTo(hashSetOf()) { it.text }
        val expectedVisibleTexts = repo.memories(role).filter { it.visibleInMemoryUi() }.mapTo(hashSetOf()) { it.text }

        val namespace = "b6-backup-${System.nanoTime()}"
        val backup = BackupRepository(store, ModelVault(context, namespace))
        val bytes = backup.export(role).use { exported ->
            ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
        }
        val restoreDb = "b6-restore-${System.nanoTime()}.db"
        Store(context, restoreDb).use { target ->
            val importer = BackupRepository(target, ModelVault(context, "$namespace-r"))
            BackupArchive.read(bytes.inputStream()).use { pack ->
                val addedRole = importer.commit(importer.preview(pack, "ADD")).single()
                assertNotNull(addedRole)
                val replacedRole = importer.commit(importer.preview(pack, "REPLACE", target = addedRole), confirmed = true).single()
                assertEquals(addedRole, replacedRole)
                val restored = ProcessingRepository(target).memories(replacedRole)
                assertEquals(expectedTexts.size, restored.size)
                assertEquals(expectedTexts, restored.mapTo(hashSetOf()) { it.text })
                assertTrue(restored.none { it.text == "活着的记忆" })
                assertEquals(expectedVisibleTexts, restored.filter { it.visibleInMemoryUi() }.mapTo(hashSetOf()) { it.text })
            }
        }
        context.deleteDatabase(restoreDb)
        Unit
    }

    @Test fun item1_archivedBatchDanglingOpCleanedOnTrueDeleteAndReexportsCleanly() = runBlocking {
        val store = vm.processing.store
        val repo = vm.processing
        val batches = MemoryBatchRepository(repo)
        val ledger = ChatLedger(store)

        val t1 = ledger.begin(role, "喜欢傍晚散步看晚霞", "fixture")
        assertTrue(ledger.finish(t1.id, t1.attempt, "一起看晚霞很舒服。"))
        val s1 = repo.sources(role).single { it.source.turnId == t1.userMessageId }
        val memText = "喜欢傍晚散步看晚霞"
        val m1 = StoredMemory(
            "mem-arch-add",
            role,
            MemoryCategory.PREFERENCE_BOUNDARY,
            memText,
            about = MemoryAbout.USER,
            evidence = listOf(MemoryEvidence(s1.source, "user", s1.user.text, s1.user.text, s1.user.created, s1.zone)),
        )
        repo.tx { db -> repo.saveMemory(db, m1) }

        val work = batches.prepare(role, listOf(s1), "cfg-stamp-arch")
        repo.tx { db ->
            db.insertOrThrow(
                "memory_operations",
                null,
                ContentValues().apply {
                    put("batch_id", work.id)
                    put("op_key", "op-add-1")
                    put("json", JSONObject().put("op", "ADD").put("text", memText).toString())
                    put("digest", "dig-add-1")
                    put("result_id", m1.id)
                    put("result_version", m1.version)
                    put("saved", 1)
                },
            )
            db.insertOrThrow(
                "memory_batch_reviews",
                null,
                ContentValues().apply {
                    put("batch_id", work.id)
                    put("memory_id", m1.id)
                    put("version", m1.version)
                    put("digest", "dig-add-1")
                    put("decision", "KEEP_CURRENT")
                    put("created", System.currentTimeMillis())
                },
            )
        }

        val initialNamespace = "b6-arch-src-${System.nanoTime()}"
        val sourceBackup = BackupRepository(store, ModelVault(context, initialNamespace))
        val initialBytes = sourceBackup.export(role).use { exported ->
            ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
        }

        suspend fun verifyMode(mode: String, useReplace: Boolean) {
            val restoreDb = "b6-arch-$mode-${System.nanoTime()}.db"
            val readbackDb = "b6-arch-rb-$mode-${System.nanoTime()}.db"
            try {
                Store(context, restoreDb).use { target ->
                    val targetRepo = ProcessingRepository(target)
                    val importer = BackupRepository(target, ModelVault(context, "$initialNamespace-$mode"))
                    val activeRole = BackupArchive.read(initialBytes.inputStream()).use { pack ->
                        val added = importer.commit(importer.preview(pack, "ADD")).single()
                        if (useReplace) {
                            importer.commit(importer.preview(pack, "REPLACE", target = added), confirmed = true).single()
                        } else {
                            added
                        }
                    }

                    val restoredMem = targetRepo.memories(activeRole).single { it.text == memText }
                    val batchRow = target.readableDatabase.rawQuery(
                        """SELECT b.id, b.state FROM memory_operations o
                           JOIN memory_batches b ON b.id = o.batch_id
                           WHERE o.result_id = ? AND b.friend_id = ?""",
                        arrayOf(restoredMem.id, activeRole),
                    ).use { c ->
                        assertTrue("$mode must retain archived batch op before delete", c.moveToFirst())
                        c.getString(0) to c.getString(1)
                    }
                    assertEquals("ARCHIVED", batchRow.second)

                    val userMsgId = restoredMem.evidence.first().source.turnId
                    val changes = SourceChanges(targetRepo)
                    val plan = changes.previewChatDeletion(activeRole, setOf(userMsgId))
                    assertEquals(listOf(memText), plan.memories.map { it.text })
                    changes.confirmChatDeletion(plan, deleteMemories = true)

                    assertTrue(targetRepo.memories(activeRole).none { it.text == memText })
                    assertEquals(0, target.readableDatabase.rawQuery(
                        "SELECT COUNT(*) FROM memory_operations WHERE batch_id=?", arrayOf(batchRow.first),
                    ).use { it.moveToFirst(); it.getInt(0) })
                    assertEquals(0, target.readableDatabase.rawQuery(
                        "SELECT COUNT(*) FROM memory_batch_reviews WHERE batch_id=?", arrayOf(batchRow.first),
                    ).use { it.moveToFirst(); it.getInt(0) })
                    val batchAfter = target.readableDatabase.rawQuery(
                        "SELECT state, error, next_retry FROM memory_batches WHERE id=?", arrayOf(batchRow.first),
                    ).use { c ->
                        assertTrue(c.moveToFirst())
                        Triple(c.getString(0), if (c.isNull(1)) null else c.getString(1), c.getLong(2))
                    }
                    assertEquals(Triple("ARCHIVED", null, 0L), batchAfter)

                    // Whole backup, single-role backup, and role archive exports must all succeed with zero dangling refs.
                    val reexportedWhole = importer.export().use { exported ->
                        ByteArrayOutputStream().also { BackupArchive.write(exported.root, exported.files, it) }.toByteArray()
                    }
                    importer.export(activeRole).use { exported ->
                        assertTrue(exported.root.has("roles"))
                    }
                    val roleArchive = RoleArchiveRepository(target).export(activeRole, records = true)
                    assertEquals("records", roleArchive["scope"].asString)

                    // Re-import the whole backup and confirm no deleted memory or dangling op remains.
                    Store(context, readbackDb).use { readback ->
                        val readbackImporter = BackupRepository(readback, ModelVault(context, "$initialNamespace-rb-$mode"))
                        BackupArchive.read(reexportedWhole.inputStream()).use { pack ->
                            val rbRoles = readbackImporter.commit(readbackImporter.preview(pack, "ADD"))
                            assertTrue(rbRoles.isNotEmpty())
                            rbRoles.forEach { rbRole ->
                                assertTrue(ProcessingRepository(readback).memories(rbRole).none { it.text == memText })
                            }
                            assertEquals(0, readback.readableDatabase.rawQuery(
                                "SELECT COUNT(*) FROM memory_operations WHERE batch_id IN (SELECT id FROM memory_batches WHERE state='ARCHIVED')",
                                null,
                            ).use { it.moveToFirst(); it.getInt(0) })
                        }
                    }
                }
            } finally {
                context.deleteDatabase(restoreDb)
                context.deleteDatabase(readbackDb)
            }
        }

        verifyMode("add", useReplace = false)
        verifyMode("replace", useReplace = true)
    }

    @Test fun item2_skillTopSlotReceiptSheetUnbrokenThinkingAndSupersededFallback() = runBlocking {
        val store = vm.processing.store
        val ledger = ChatLedger(store)

        // Completed reply with older ResearchTask + plugin skill read + unbroken reasoning.
        val t0 = ledger.begin(role, "帮我查一下附近书展", "fixture")
        assertTrue(ledger.finish(t0.id, t0.attempt, "书展周六开放。"))
        val t0Msg = requireNotNull(ledger.all().single { it.id == t0.id }.assistantMessageId)
        val doneResearch = ResearchTask(
            "res-old", role, t0.id, t0.userMessageId, 1L, 1, "public",
            "书展时间", "stamp", "done", 2, false, "[]", "周六开放", t0Msg, System.currentTimeMillis(),
        )
        store.writableDatabase.insertOrThrow(
            "research_tasks",
            null,
            ContentValues().apply {
                put("id", doneResearch.id); put("friend_id", role); put("turn_id", doneResearch.turn)
                put("source_id", doneResearch.source); put("revision", doneResearch.revision)
                put("attempt", doneResearch.attempt); put("backend", doneResearch.backend)
                put("question", doneResearch.question); put("stamp", doneResearch.stamp)
                put("state", doneResearch.state); put("steps", doneResearch.steps)
                put("followed", 0); put("evidence", "[]"); put("answer", doneResearch.answer)
                put("message_id", doneResearch.message); put("updated", doneResearch.updated)
            },
        )

        val t1 = ledger.begin(role, "今晚雨夜想画水彩，给我点灵感", "fixture")
        val skillDone = ChatToolActivity(
            id = "sk-done-1",
            attempt = 1,
            title = "已查阅技能",
            state = "success",
            detail = "已查阅「水彩分镜指南」",
            kind = ChatToolActivity.READ,
            tool = PluginHopDispatcher.READ_SKILL_TOOL,
            reasoningAt = 8,
            reasoningKnown = true,
        )
        ChatToolJournal.put(store.writableDatabase, t1.id, skillDone)
        assertTrue(ledger.finishWithMemory(
            t1.id, t1.attempt, "先在窗角点一盏暖黄小灯，让雨帘带一点青灰过渡。",
            onCompleted = {},
            displayReasoning = "先翻阅水彩分镜指南，再顺着雨夜窗景给出一句温和的建议。",
        ))
        val a1Id = requireNotNull(ledger.all().single { it.id == t1.id }.assistantMessageId)

        // SUPERSEDED turn with empty partialReasoning and plugin receipt must still display via TurnFallbackContent.
        val tSup = ledger.begin(role, "中间插一句查便签", "fixture")
        ChatToolJournal.put(
            store.writableDatabase,
            tSup.id,
            ChatToolActivity("sk-sup", 1, "已调用 · 共享便签本", "success", detail = "读取 2 条", kind = ChatToolActivity.READ, tool = "lx_p_a1b2c3d4_list_notes"),
        )
        store.writableDatabase.execSQL("UPDATE chat_turns SET state='SUPERSEDED' WHERE id=?", arrayOf(tSup.id))

        // Open chat and capture 05/06 receipt sheet screenshots first (before adding pending turn).
        vm.refreshChat()
        ui.runOnIdle { vm.open("chat", role) }
        waitTag("reply-receipt-$a1Id", 15_000L)
        ui.onNodeWithTag("turn-receipt-${tSup.id}").assertExists()
        ui.onNodeWithTag("reply-receipt-$a1Id").performClick()
        waitTag("receipt-sheet")
        ui.onNodeWithText("这条回复的扩展记录").assertIsDisplayed()
        ui.onNodeWithText("已查阅「水彩分镜指南」").assertIsDisplayed()
        ui.onAllNodesWithTag("receipt-tab-plugin").assertCountEquals(0)
        setNightMode(false)
        shot("05-skill-receipt-sheet-light.png")
        ui.onNodeWithTag("receipt-close").performClick()
        ui.waitUntil(5_000L) { ui.onAllNodesWithTag("receipt-sheet").fetchSemanticsNodes().isEmpty() }

        setNightMode(true)
        waitTag("reply-receipt-$a1Id", 15_000L)
        ui.onNodeWithTag("reply-receipt-$a1Id").performClick()
        waitTag("receipt-sheet")
        shot("06-skill-receipt-sheet-dark.png")
        ui.onNodeWithTag("receipt-close").performClick()
        ui.waitUntil(5_000L) { ui.onAllNodesWithTag("receipt-sheet").fetchSemanticsNodes().isEmpty() }
        setNightMode(false)

        // Now start a live PENDING turn with running skill read (must NOT be shadowed by old done research task).
        val tLive = ledger.begin(role, "帮我看看构图怎么收尾", "fixture")
        ChatToolJournal.put(
            store.writableDatabase,
            tLive.id,
            ChatToolActivity("sk-live", 1, "正在查阅技能", "running", detail = "水彩分镜指南", kind = ChatToolActivity.READ, tool = PluginHopDispatcher.READ_SKILL_TOOL),
        )
        store.writableDatabase.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", ChatLedger.PARTIAL_REASONING_PREFIX + tLive.id)
                put("value", "正在整理光影层次与构图收尾。")
            },
        )
        vm.refreshChat()
        waitTag("top-slot-capsule", 10_000L)
        ui.onAllNodesWithTag("turn-receipt-${tSup.id}").assertCountEquals(0)
        ui.onNodeWithText("正在查阅技能").assertIsDisplayed()
        shot("03-skill-top-slot-light.png")
        setNightMode(true)
        waitTag("top-slot-capsule", 10_000L)
        ui.onNodeWithText("正在查阅技能").assertIsDisplayed()
        shot("04-skill-top-slot-dark.png")
        setNightMode(false)
        waitTag("top-slot-capsule", 10_000L)

        // Tap capsule to confirm expansion shows skill step label & 进行中.
        ui.onNodeWithTag("top-slot-capsule").performClick()
        waitTag("top-slot-card")
        ui.onNodeWithText("查阅技能").assertIsDisplayed()
        ui.onNodeWithText("进行中").assertIsDisplayed()
        ui.onNodeWithTag("top-slot-collapse").performClick()
        Unit
    }

    @Test fun item3_roleDetailSlimPlanANavigationOverflowAndScreenshots() = runBlocking {
        val store = vm.processing.store
        store.saveRoleCard(
            role,
            RoleCard(
                identity = "雨夜画水彩的陪伴者",
                tags = listOf("温柔", "细心", "爱画画"),
                summary = "总爱在窗边留一盏暖灯，听你聊白天的小事，也擅长用水彩记下情绪。",
            ),
        )
        val wb = WorldBook(
            id = "wb-b6",
            name = "画室设定集",
            entries = listOf(WorldBookEntry(id = "e1", title = "暖灯", content = "窗台常备一盏暖黄台灯。")),
        )
        vm.worldBooks.saveBook(wb)
        vm.worldBooks.saveLinks(role, listOf(wb.id))
        BreezeVoiceAccount(context).enable(role, true)
        val (imgSvc, _) = vm.imageGenAccount.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-b6", verified = true)
        vm.imageGenAccount.setSelectedService(imgSvc.id)
        vm.imageGenAccount.setRoleEnabled(role, true)
        vm.companion.setPolicy(role, true, "test")
        vm.processing.tx { db ->
            ContactSchedule.add(
                db, role, "say", today.atTime(21, 30).atZone(zone).toInstant().toEpochMilli(),
                "晚上聊聊今天", ContactSchedule.allocate(db, role),
            )
        }

        vm.refreshProcessing()
        ui.runOnIdle { vm.open("detail", role) }
        waitTag("role-companion-open")
        ui.waitUntil(8_000L) {
            ui.onAllNodesWithText("1 本").fetchSemanticsNodes().isNotEmpty() &&
                ui.onAllNodesWithText("今天 21:30").fetchSemanticsNodes().isNotEmpty()
        }

        // Verify 3 companion tiles & 5 clean rows without subtitles.
        ui.onNodeWithText("内心世界").assertIsDisplayed()
        ui.onNodeWithText("记忆星图").assertIsDisplayed()
        ui.onNodeWithText("纪念册").assertIsDisplayed()
        ui.onNodeWithText("角色设定").assertIsDisplayed()
        ui.onNodeWithText("世界书").assertIsDisplayed()
        ui.onNodeWithText("语音").assertIsDisplayed()
        ui.onNodeWithText("画图").assertIsDisplayed()
        ui.onNodeWithText("主动联系").assertIsDisplayed()
        ui.onAllNodesWithText("名字、角色设定与自定义提示词").assertCountEquals(0)
        ui.onAllNodesWithText("允许发语音、音色与语气导演").assertCountEquals(0)
        ui.onAllNodesWithText("心情日记与跨日学习").assertCountEquals(0)

        setNightMode(false)
        shot("01-role-detail-light.png")
        setNightMode(true)
        shot("02-role-detail-dark.png")
        setNightMode(false)

        // Verify all 3 companion tiles navigate & return to detail.
        ui.onNodeWithTag("role-inner-world-open").performClick()
        ui.waitUntil(8_000L) { vm.page == "role-relationship" }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000L) { vm.page == "detail" }

        ui.onNodeWithTag("role-memory-open").performClick()
        ui.waitUntil(8_000L) { vm.page == "processing-role" }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000L) { vm.page == "detail" }

        ui.onNodeWithTag("role-keepsake-open").performClick()
        ui.waitUntil(8_000L) { vm.page == "role-keepsake" }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000L) { vm.page == "detail" }

        // Verify top-right ··· overflow menu opens Export Role Card and returns cleanly.
        ui.onNodeWithTag("role-detail-more").performClick()
        waitTag("role-card-export-open")
        ui.onNodeWithTag("role-card-export-open").performClick()
        ui.waitUntil(8_000L) { vm.page == "card-export" }
        ui.onNodeWithTag("back").performClick()
        ui.waitUntil(8_000L) { vm.page == "detail" }
        Unit
    }
}
