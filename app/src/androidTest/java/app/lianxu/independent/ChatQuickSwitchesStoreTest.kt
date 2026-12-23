package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 验证快捷布局持久化、独立开关及关闭前的在途任务计数。 */
class ChatQuickSwitchesStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = Store(context, "chat-quick-" + System.nanoTime() + ".db")
    private val first = Friend("wanxing", "晚星", "合成测试角色")
    private val second = Friend("linjian", "林间", "合成测试角色")

    @Before fun setup() = runBlocking { store.add(listOf(first, second), false); Unit }

    @After fun cleanup() {
        store.close()
        context.deleteDatabase(store.databaseName)
    }

    private suspend fun queued(role: String, backend: String): String {
        val ledger = ChatLedger(store)
        val turn = ledger.begin(role, "$backend 这一轮", "fixture")
        val id = ResearchTasks(store).submit(turn, "帮我确认一下", backend, "stamp") { true }
        ledger.finish(turn.id, turn.attempt, "我去查一下。")
        return id
    }

    private suspend fun enabledTools() = ToolRegistry(store).apply {
        configure("bocha", "synthetic-key-0123456789")
        setSwitch("search", true)
        setSwitch("read", true)
        setSwitch("browser", true)
    }

    @Test fun layoutSurvivesColdStartAndLeavesTheatreAndToolboxOrderAlone() = runBlocking {
        assertEquals(ChatQuickSwitches.defaultLayout, ChatQuickSwitches.load(store))
        val order = ToolboxPreferences.loadOrder(store)
        store.savePreference(ToolboxPreferences.THEATER_KEY, "1")
        val trimmed = ChatQuickSwitches.remove(ChatQuickSwitches.defaultLayout, ChatQuickSwitches.THEATER)
        assertTrue(ChatQuickSwitches.save(store, trimmed))

        val reopened = Store(context, store.databaseName)
        try {
            assertEquals(trimmed, ChatQuickSwitches.load(reopened))
        } finally {
            reopened.close()
        }
        // 移除入口保留剧场开关和扩展包排序。
        assertTrue(ToolboxPreferences.theaterEnabled(store))
        assertEquals(order, ToolboxPreferences.loadOrder(store))
    }

    @Test fun emptyLayoutIsRememberedAsEmptyInsteadOfFallingBackToTheDefault() = runBlocking {
        val emptied = ChatQuickSwitches.all.fold(ChatQuickSwitches.defaultLayout) { ids, item -> ChatQuickSwitches.remove(ids, item.id) }
        assertTrue(ChatQuickSwitches.save(store, emptied))
        assertTrue(ChatQuickSwitches.load(store).isEmpty())
        assertEquals(ChatQuickSwitches.all.size, ChatQuickSwitches.available(ChatQuickSwitches.load(store)).size)
    }

    @Test fun quickEditsAndImmediateReopenSeeTheLastLayout() = runBlocking {
        val edits = listOf(listOf("search"),listOf("read"),emptyList(),listOf("voice","recall"))
        val writes = List(32) { index ->
            async(start = CoroutineStart.UNDISPATCHED) {
                ChatQuickSwitches.save(store, edits[index % edits.size])
            }
        }
        assertEquals(edits.last(), ChatQuickSwitches.load(store))
        assertTrue(writes.awaitAll().all { it })
        assertEquals(edits.last(), ChatQuickSwitches.load(store))
    }

    @Test fun turningSearchOffKeepsReadAndBrowserAndCancelsOnlyPendingSearches() = runBlocking {
        val registry = enabledTools()
        val search = queued(first.id, "search")
        val read = queued(second.id, "read")
        val browser = queued(first.id, "browser")

        val backends = ChatQuickSwitches.revokedBackends(setOf(ChatQuickSwitches.SEARCH), readEnabled = true, searchEnabled = true)
        assertEquals(setOf("search"), backends)
        assertEquals(1, ChatQuickSwitches.impactRows(store.readableDatabase, backends).sumOf { it.second })
        assertEquals(1, ChatQuickSwitches.affectedRoles(store.readableDatabase, backends))

        registry.setSwitch("search", false)
        val after = registry.snapshot()
        assertFalse(after.search)
        assertTrue(after.read)
        assertTrue(after.browser)
        assertEquals("cancelled", ResearchTasks(store).one(search)?.state)
        assertEquals("queued", ResearchTasks(store).one(read)?.state)
        assertEquals("queued", ResearchTasks(store).one(browser)?.state)
    }

    @Test fun turningReadOffCancelsSearchesTooBecauseTheSearchTargetCarriesItsRevision() = runBlocking {
        val registry = enabledTools()
        val search = queued(first.id, "search")
        val read = queued(second.id, "read")
        val backends = ChatQuickSwitches.revokedBackends(setOf(ChatQuickSwitches.READ), readEnabled = true, searchEnabled = true)
        assertEquals(setOf("read", "search"), backends)
        assertEquals(2, ChatQuickSwitches.impactRows(store.readableDatabase, backends).sumOf { it.second })
        assertEquals(2, ChatQuickSwitches.affectedRoles(store.readableDatabase, backends))

        registry.setSwitch("read", false)
        assertEquals("cancelled", ResearchTasks(store).one(read)?.state)
        assertEquals("cancelled", ResearchTasks(store).one(search)?.state)
        assertTrue(registry.snapshot().search)
    }

    @Test fun impactCountsOnlyUndeliveredWork() = runBlocking {
        enabledTools()
        val live = queued(first.id, "browser")
        val delivered = queued(second.id, "browser")
        // 已送达聊天的任务不受开关影响。
        store.writableDatabase.execSQL(
            "UPDATE research_tasks SET state='ready',message_id=1 WHERE id=?",
            arrayOf<Any>(delivered),
        )
        val impact = ChatQuickSwitches.impactRows(store.readableDatabase, setOf("browser"))
        assertEquals(1, impact.sumOf { it.second })
        assertEquals(1, ChatQuickSwitches.affectedRoles(store.readableDatabase, setOf("browser")))
        assertEquals("queued", ResearchTasks(store).one(live)?.state)
    }

    @Test fun theTwoMemorySwitchesKeepEachOthersValue() = runBlocking {
        val processing = ProcessingRepository(store)
        processing.saveMemoryTools(true, true)
        val rules = processing.memoryRules().first
        processing.saveMemoryTools(false, rules.immediateWrite)
        val after = processing.memoryRules().first
        assertFalse(after.proactiveRecall)
        assertTrue(after.immediateWrite)
    }
}
