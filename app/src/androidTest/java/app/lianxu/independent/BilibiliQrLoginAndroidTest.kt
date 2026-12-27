package app.lianxu.independent

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BilibiliQrLoginAndroidTest {
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private lateinit var vm: AppState
    private lateinit var store: Store
    private lateinit var registry: ToolRegistry
    private lateinit var fake: FakeQrClient
    private lateinit var previousAdapter: BilibiliApi
    private lateinit var previousFactory: () -> BilibiliQrClient
    private val secret = "SESSDATA_SYNTH_0123456789%2Csecret%2Aabc"
    private val imgKey = "7cd084941338484aae1ad9425b84077c"
    private val subKey = "4932caff0ff746eab6f01bf08b70ac45"

    @get:Rule(order = 0)
    val fixture = MockChatFixture(wrapFinalReply = false)

    @get:Rule(order = 1)
    val ui = createAndroidComposeRule<MainActivity>()

    @Before fun prepare() {
        previousAdapter = ToolRegistry.bilibili
        previousFactory = BilibiliQrClient.factory
        ToolRegistry.bilibili = object : BilibiliApi {
            override suspend fun probe() = Unit
            override suspend fun query(tool: String, question: String): List<ResearchEvidence> = emptyList()
        }
        fake = FakeQrClient(secret, imgKey, subKey)
        BilibiliQrClient.factory = { fake }
        ui.runOnUiThread {
            vm = ViewModelProvider(ui.activity)[AppState::class.java]
        }
        ui.waitUntil(30000) { vm.ready }
        store = vm.processing.store
        registry = ToolRegistry(store)
        runBlocking { registry.addBilibili() }
    }

    @After fun cleanup() {
        BilibiliQrClient.factory = previousFactory
        ToolRegistry.bilibili = previousAdapter
        runCatching { BilibiliAuthVault.deleteAllForStore(store.databaseName) }
        BilibiliWbiCache.clear()
    }

    private fun openBiliPage() {
        ui.runOnIdle { vm.open("toolbox-plugin", ToolRegistry.BILIBILI) }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("bilibili-auth-row").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(15000) { ui.onAllNodesWithText("已连上 ·", substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(550)
        ui.waitForIdle()
        val bitmap = instrument.uiAutomation.takeScreenshot()
        val dir = File(context.getExternalFilesDir(null), "research-216/screens").apply { mkdirs() }
        File(dir, name).outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun pluginRow(): JSONObject {
        val raw = store.readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(ToolRegistry.PREF)).use {
            check(it.moveToFirst()); it.getString(0)
        }
        val array = JSONObject(raw).getJSONArray("plugins")
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i)
            if (row?.optString("id") == ToolRegistry.BILIBILI) return row
        }
        error("bilibili plugin row missing")
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun pack(export: BackupRepository.Export): BackupArchive.Package {
        val bytes = ByteArrayOutputStream().also { out -> export.use { BackupArchive.write(it.root, it.files, out) } }.toByteArray()
        return BackupArchive.read(bytes.inputStream())
    }

    @Test fun minimalPageQrFlowStoresEncryptedCredentialAndShowsLoggedInMinimalPage() {
        openBiliPage()
        ui.waitUntil(15000) { ui.onAllNodesWithText("已连上 · 匿名访问").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("允许她查 B 站").assertIsDisplayed()
        ui.onNodeWithText("小号扫码登录").assertIsDisplayed()
        ui.onNodeWithText("解锁需要登录的 B 站字幕").assertIsDisplayed()
        ui.onNodeWithText("重新检测连接").assertIsDisplayed()
        ui.onNodeWithText("仅只读查询，绝不点赞、评论或改号；建议用 B 站小号扫码，登录凭据只在本机加密保存、不进备份，读到的字幕会随对话发给所选模型。")
            .assertIsDisplayed()
        ui.onAllNodesWithText("手机直连适配器").assertCountEquals(0)
        shot("bilibili-minimal-anon.png")

        ui.onNodeWithTag("bilibili-qr-open").performClick()
        ui.waitUntil(15000) { ui.onAllNodesWithTag("bilibili-qr-image").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(15000) { ui.onAllNodesWithText("用 B 站扫一扫 · 同手机可截屏相册扫码").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, fake.generateCalls.get())
        shot("bilibili-qr-sheet.png")

        fake.allowScan = true
        ui.waitUntil(15000) { ui.onAllNodesWithText("已扫码，请在 B 站 App 上点确认").fetchSemanticsNodes().isNotEmpty() }
        fake.allowSuccess = true
        ui.waitUntil(15000) { ui.onAllNodesWithTag("bilibili-qr-image").fetchSemanticsNodes().isEmpty() }
        ui.waitUntil(15000) { ui.onAllNodesWithText("合成小号").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("已解锁字幕 · 仅只读").assertIsDisplayed()
        ui.onAllNodesWithText("已连上 · 只读已登录").assertCountEquals(1)
        assertEquals(1, fake.navCalls.get())
        shot("bilibili-minimal-logged.png")

        // Stored only SESSDATA encrypted under a fresh Keystore generation; never plaintext or extra cookies.
        val row = pluginRow()
        assertEquals("active", row.getString("auth_state"))
        assertTrue(row.getString("auth_cipher").isNotBlank())
        assertEquals("合成小号", row.getString("auth_name"))
        assertTrue(row.getString("auth_gen").isNotBlank())
        val keyGen = row.getString("auth_key_gen")
        assertTrue(keyGen.isNotBlank())
        val rawPref = store.readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(ToolRegistry.PREF)).use {
            it.moveToFirst(); it.getString(0)
        }
        assertFalse(rawPref.contains(secret))
        assertFalse(rawPref.contains("bili_jct"))
        assertFalse(rawPref.contains("DedeUserID"))
        val alias = BilibiliAuthVault.alias(store.databaseName, keyGen)
        assertTrue(keyStore().containsAlias(alias))
        assertEquals(secret, runBlocking { registry.bilibiliAuth().sessdata })
        assertTrue(Diagnostics.redact("token " + secret + " end").contains("token") &&
            !Diagnostics.redact("token " + secret + " end").contains(secret))

        // Whole backup carries usage state only, no credentials or nickname.
        val bytes = ByteArrayOutputStream().also { out ->
            runBlocking { vm.backup.export() }.use { BackupArchive.write(it.root, it.files, out) }
        }.toByteArray()
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse(text.contains(secret))
        assertFalse(text.contains("合成小号"))
        val before = runBlocking { vm.backup.export() }
        try {
            val prefs = before.root["preferences"].asJsonObject
            assertFalse(prefs.has(ToolRegistry.PREF))
            assertEquals("enabled", prefs.get(ToolRegistry.BILIBILI_BACKUP).asString)
        } finally {
            before.close()
        }

        // Logout clears ciphertext/name/state, rotates rev, cancels and deletes the KeyStore alias.
        ui.onNodeWithTag("bilibili-logout").performClick()
        ui.waitUntil(15000) { ui.onAllNodesWithText("小号扫码登录").fetchSemanticsNodes().isNotEmpty() }
        val loggedOut = pluginRow()
        assertFalse(loggedOut.has("auth_cipher"))
        assertFalse(loggedOut.has("auth_name"))
        assertEquals("none", loggedOut.optString("auth_state", "none"))
        assertFalse(keyStore().containsAlias(alias))
        assertNull(runBlocking { registry.bilibiliAuth().sessdata })
        ui.onAllNodesWithText("已连上 · 匿名访问").assertCountEquals(1)
    }

    @Test fun expiredQrRefreshesCancelsOldPollAndCloseStopsPolling() {
        openBiliPage()
        fake.expireOnce = true
        ui.onNodeWithTag("bilibili-qr-open").performClick()
        ui.waitUntil(15000) { ui.onAllNodesWithText("二维码已过期").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("bilibili-qr-refresh").assertIsDisplayed()
        val oldKey = fake.pollKeys.first()
        assertEquals("QRKEY_1", oldKey)
        ui.onNodeWithTag("bilibili-qr-refresh").performClick()
        ui.waitUntil(15000) { fake.generateCalls.get() == 2 }
        ui.waitUntil(15000) { ui.onAllNodesWithText("用 B 站扫一扫 · 同手机可截屏相册扫码").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(15000) { fake.pollKeys.any { it == "QRKEY_2" } }
        val firstNew = fake.pollKeys.indexOf("QRKEY_2")
        val pollsAfterRefresh = fake.pollKeys.drop(firstNew)
        assertTrue("old generation polls must stop", pollsAfterRefresh.all { it == "QRKEY_2" })
        // Closing the sheet cancels the active poll generation.
        ui.onNodeWithTag("bilibili-qr-close").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("bilibili-qr-image").fetchSemanticsNodes().isEmpty() }
        val afterClose = fake.pollCalls.get()
        SystemClock.sleep(180)
        assertEquals("no polling after close", afterClose, fake.pollCalls.get())
    }

    @Test fun disableAndRemoveClearCiphertextAndKeyStoreAliases() {
        openBiliPage()
        val snapshot = runBlocking { registry.bilibiliAuth() }
        assertTrue(runBlocking { registry.saveBilibiliLogin(snapshot.rev, secret, "合成小号") })
        val row = pluginRow()
        val alias = BilibiliAuthVault.alias(store.databaseName, row.getString("auth_key_gen"))
        assertTrue(keyStore().containsAlias(alias))
        // Re-open the page so it reads the fresh credential snapshot.
        ui.runOnIdle { vm.open("toolbox") }
        openBiliPage()
        ui.waitUntil(15000) { ui.onAllNodesWithText("合成小号").fetchSemanticsNodes().isNotEmpty() }

        // Disable built-in plugin from the switch row.
        ui.onNodeWithTag("external-enabled").performScrollTo().performClick()
        ui.waitUntil(15000) { registry.snapshot().plugins.single().status == "disabled" }
        ui.waitUntil(15000) { ui.onAllNodesWithText("未启用").fetchSemanticsNodes().isNotEmpty() }
        val disabled = pluginRow()
        assertEquals("disabled", disabled.getString("status"))
        assertFalse(disabled.has("auth_cipher"))
        assertFalse(disabled.has("auth_name"))
        assertEquals("none", disabled.optString("auth_state", "none"))
        assertFalse("disable deletes old Keystore alias", keyStore().containsAlias(alias))
        assertNull(runBlocking { registry.bilibiliAuth().sessdata })

        // Re-enable, then log in again and remove via UI confirmation dialog.
        ui.onNodeWithTag("external-enabled").performScrollTo().performClick()
        ui.waitUntil(15000) { registry.snapshot().plugins.single().status == "connected" }
        val fresh = runBlocking { registry.bilibiliAuth() }
        assertTrue(runBlocking { registry.saveBilibiliLogin(fresh.rev, secret, "合成小号") })
        val alias2 = BilibiliAuthVault.alias(store.databaseName, pluginRow().getString("auth_key_gen"))
        assertTrue(keyStore().containsAlias(alias2))
        ui.onNodeWithText("移除").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("external-confirm-remove").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("external-confirm-remove").performClick()
        ui.waitUntil(15000) { registry.snapshot().plugins.none { it.builtIn } }
        assertFalse("remove deletes Keystore alias", keyStore().containsAlias(alias2))
        val raw = store.readableDatabase.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(ToolRegistry.PREF)).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }
        assertFalse(raw.contains(secret))
        assertFalse(raw.contains("auth_cipher"))
    }

    @Test fun restorePurgesOldSessionAliasesRevAndCancelsBilibiliTasks() {
        val snapshot = runBlocking { registry.bilibiliAuth() }
        assertTrue(runBlocking { registry.saveBilibiliLogin(snapshot.rev, secret, "合成小号") })
        val before = pluginRow()
        val oldAlias = BilibiliAuthVault.alias(store.databaseName, before.getString("auth_key_gen"))
        assertTrue(keyStore().containsAlias(oldAlias))
        val export = runBlocking { vm.backup.export() }
        val restoredPack = pack(export)
        runBlocking {
            val plan = vm.backup.preview(restoredPack, "REPLACE")
            vm.backup.commit(plan, true)
        }
        val restoredRow = pluginRow()
        assertEquals("unverified", restoredRow.getString("status"))
        assertFalse(restoredRow.has("auth_cipher"))
        assertFalse(restoredRow.has("auth_name"))
        assertEquals("none", restoredRow.optString("auth_state", "none"))
        assertNotEquals(before.getString("rev"), restoredRow.getString("rev"))
        assertFalse("old Keystore alias deleted after restore", keyStore().containsAlias(oldAlias))
        assertNull(runBlocking { ToolRegistry(store).bilibiliAuth().sessdata })

        // A later in-flight bilibili task is cancelled by the standalone purge hook as well.
        val rawSlug = "bilibili_get_video_info"
        val restoredFriendId = runBlocking { store.friends().first().id }
        val seededTurn = runBlocking { ChatLedger(store).begin(restoredFriendId, "查一下这个视频", "fixture") }
        store.writableDatabase.execSQL(
            """INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,stamp,state,updated)
               VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
            arrayOf<Any>(
                "synthetic-bili-task", seededTurn.friendId, seededTurn.id, seededTurn.userMessageId,
                1, 1, ToolRegistry.BILIBILI + "." + rawSlug, "BV1KNNSeHEwb", "stamp", "working", System.currentTimeMillis(),
            ),
        )
        runBlocking { ToolRegistry.purgeBilibiliAuthKeysAfterRestore(store) }
        val taskState = store.readableDatabase.rawQuery("SELECT state FROM research_tasks WHERE id=?", arrayOf("synthetic-bili-task")).use {
            if (it.moveToFirst()) it.getString(0) else "missing"
        }
        assertEquals("cancelled", taskState)
    }

    @Test fun loginTokenRaceAgainstSqliteLockAndLateCancelKeepsCommittedKey() {
        // 1) Hold the SQLite write lock so save waits; revoke while waiting -> transaction must abort.
        val snapshot = runBlocking { registry.bilibiliAuth() }
        val cancelledToken = BilibiliLoginToken()
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val pending = CoroutineScope(Dispatchers.IO).async {
                registry.saveBilibiliLogin(snapshot.rev, secret, "合成小号", cancelledToken)
            }
            Thread.sleep(250)
            assertTrue("cancel token must revoke while save waits on DB lock", cancelledToken.revoke())
            db.endTransaction()
            assertFalse("revoked login must not commit", runBlocking { pending.await() })
        } finally {
            if (db.inTransaction()) db.endTransaction()
        }
        assertNull(runBlocking { registry.bilibiliAuth().sessdata })
        assertFalse(pluginRow().has("auth_cipher"))
        val prefix = "lianxu.bilibili.${stableDigest(store.databaseName)}."
        assertTrue(keyStore().aliases().toList().none { it.startsWith(prefix) })

        // 2) Commit one login, then commit another; only the replaced old key may be deleted,
        // and a late cancel/ON_STOP after commit must never delete the newly committed key.
        val firstSnap = runBlocking { registry.bilibiliAuth() }
        assertTrue(runBlocking { registry.saveBilibiliLogin(firstSnap.rev, secret, "合成小号", BilibiliLoginToken()) })
        val oldAlias = BilibiliAuthVault.alias(store.databaseName, pluginRow().getString("auth_key_gen"))
        assertTrue(keyStore().containsAlias(oldAlias))
        val secondSnap = runBlocking { registry.bilibiliAuth() }
        val committedToken = BilibiliLoginToken()
        assertTrue(runBlocking { registry.saveBilibiliLogin(secondSnap.rev, secret, "合成小号", committedToken) })
        val newAlias = BilibiliAuthVault.alias(store.databaseName, pluginRow().getString("auth_key_gen"))
        assertNotEquals(oldAlias, newAlias)
        assertFalse("replaced old key is cleaned after commit", keyStore().containsAlias(oldAlias))
        assertTrue(keyStore().containsAlias(newAlias))
        assertFalse("late cancel after commit loses the race", committedToken.revoke())
        assertTrue("late cancel must not delete committed new key", keyStore().containsAlias(newAlias))
        assertEquals(secret, runBlocking { registry.bilibiliAuth().sessdata })
    }

    @Test fun backgroundPauseResumesImmediatelyWithoutPollingOrExpiring() {
        val clock = AtomicLong(10_000L)
        val loggedIn = AtomicBoolean(false)
        val allowSuccess = AtomicBoolean(false)
        val pollCalls = AtomicInteger()
        val navCalls = AtomicInteger()
        val client = ControllableQrClient(
            pollIntervalMs = 5_000L,
            maxPolls = 10,
            onPoll = {
                pollCalls.incrementAndGet()
                if (allowSuccess.get()) BilibiliQrPollResult.Success(secret) else BilibiliQrPollResult.Waiting
            },
            onNav = {
                navCalls.incrementAndGet()
                BilibiliNavResult.Ok("合成小号", imgKey, subKey)
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = BilibiliQrSheetController(store, scope, client, nowMs = { clock.get() }) { loggedIn.set(true) }
            controller.onForeground()
            ui.waitUntil(5_000) { controller.phase == BilibiliQrPhase.Waiting }
            assertEquals(0, pollCalls.get())

            // Simulate switching to Bilibili app (ON_STOP): stays Waiting, zero background polls.
            controller.onBackground()
            clock.addAndGet(3_000L)
            SystemClock.sleep(220)
            assertEquals("ON_STOP must not expire QR", BilibiliQrPhase.Waiting, controller.phase)
            assertEquals("background must not poll", 0, pollCalls.get())

            // User confirms in Bilibili while we are in background, then returns (ON_START): polls immediately (< 5s).
            allowSuccess.set(true)
            val resumedAt = SystemClock.uptimeMillis()
            controller.onForeground()
            ui.waitUntil(1_500) { controller.phase == BilibiliQrPhase.Success && loggedIn.get() }
            val elapsed = SystemClock.uptimeMillis() - resumedAt
            assertTrue("expected immediate resume poll (<1500ms), took ${elapsed}ms", elapsed < 1_500L)
            assertEquals(1, pollCalls.get())
            assertEquals(1, navCalls.get())
            assertEquals(secret, runBlocking { registry.bilibiliAuth().sessdata })
            controller.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test fun backgroundPausePastWallClockTtlExpiresOnReturn() {
        val clock = AtomicLong(20_000L)
        val pollCalls = AtomicInteger()
        val client = ControllableQrClient(
            pollIntervalMs = 5_000L,
            maxPolls = 4, // ttlMs = 20_000L (prevents premature poll before ON_STOP)
            onPoll = {
                pollCalls.incrementAndGet()
                BilibiliQrPollResult.Waiting
            },
            onNav = { BilibiliNavResult.Ok("合成小号", imgKey, subKey) },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = BilibiliQrSheetController(store, scope, client, nowMs = { clock.get() }) {}
            controller.onForeground()
            ui.waitUntil(5_000) { controller.phase == BilibiliQrPhase.Waiting }
            controller.onBackground()
            val pollsAtBg = pollCalls.get()
            clock.addAndGet(20_050L) // past 20_000ms wall-clock TTL
            controller.onForeground()
            ui.waitUntil(5_000) { controller.phase == BilibiliQrPhase.Expired }
            assertEquals("expired QR must not issue another poll on return", pollsAtBg, pollCalls.get())
            controller.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test fun inFlightPollSuccessWaitsForForegroundBeforeNavAndVerifyingSurvivesOnStopButCancelRevokes() {
        // Sub-case A: in-flight poll returns Success while backgrounded -> waits for ON_START before nav;
        // once Verifying starts, ON_STOP still lets the single commit finish.
        val pollEnteredA = CompletableDeferred<Unit>()
        val pollReleaseA = CompletableDeferred<Unit>()
        val navEnteredA = CompletableDeferred<Unit>()
        val navReleaseA = CompletableDeferred<Unit>()
        val navCallsA = AtomicInteger()
        val loggedInA = AtomicBoolean(false)
        val clientA = ControllableQrClient(
            pollIntervalMs = 10L,
            maxPolls = 10,
            onPoll = {
                pollEnteredA.complete(Unit)
                pollReleaseA.await()
                BilibiliQrPollResult.Success(secret)
            },
            onNav = {
                navCallsA.incrementAndGet()
                navEnteredA.complete(Unit)
                navReleaseA.await()
                BilibiliNavResult.Ok("合成小号", imgKey, subKey)
            },
        )
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = BilibiliQrSheetController(store, scopeA, clientA) { loggedInA.set(true) }
            controller.onForeground()
            runBlocking { pollEnteredA.await() }
            // Enter background while poll is in flight, then let poll return Success.
            controller.onBackground()
            pollReleaseA.complete(Unit)
            SystemClock.sleep(180)
            assertEquals("nav must wait for foreground after background poll success", 0, navCallsA.get())
            assertNotEquals(BilibiliQrPhase.Verifying, controller.phase)

            // Return to foreground -> enters Verifying and calls nav.
            controller.onForeground()
            runBlocking { navEnteredA.await() }
            ui.waitUntil(3_000) { controller.phase == BilibiliQrPhase.Verifying }

            // Another ON_STOP during Verifying must NOT abort the single commit.
            controller.onBackground()
            navReleaseA.complete(Unit)
            ui.waitUntil(5_000) { controller.phase == BilibiliQrPhase.Success && loggedInA.get() }
            assertEquals(secret, runBlocking { registry.bilibiliAuth().sessdata })
            controller.cancel()
        } finally {
            scopeA.cancel()
        }

        // Sub-case B: explicit cancel while Verifying revokes token and prevents committing login.
        runBlocking { registry.logoutBilibili() }
        val navEnteredB = CompletableDeferred<Unit>()
        val navReleaseB = CompletableDeferred<Unit>()
        val loggedInB = AtomicBoolean(false)
        val clientB = ControllableQrClient(
            pollIntervalMs = 10L,
            maxPolls = 10,
            onPoll = { BilibiliQrPollResult.Success(secret) },
            onNav = {
                navEnteredB.complete(Unit)
                navReleaseB.await()
                BilibiliNavResult.Ok("合成小号", imgKey, subKey)
            },
        )
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = BilibiliQrSheetController(store, scopeB, clientB) { loggedInB.set(true) }
            controller.onForeground()
            runBlocking { navEnteredB.await() }
            ui.waitUntil(3_000) { controller.phase == BilibiliQrPhase.Verifying }
            controller.cancel()
            navReleaseB.complete(Unit)
            SystemClock.sleep(150)
            assertFalse("explicit cancel must prevent login callback", loggedInB.get())
            assertNull("explicit cancel must prevent storing credential", runBlocking { registry.bilibiliAuth().sessdata })
        } finally {
            scopeB.cancel()
        }
    }

    private class ControllableQrClient(
        pollIntervalMs: Long,
        maxPolls: Int,
        private val onPoll: suspend () -> BilibiliQrPollResult,
        private val onNav: suspend () -> BilibiliNavResult,
    ) : BilibiliQrClient(pollIntervalMs = pollIntervalMs, maxPolls = maxPolls) {
        val generateCalls = AtomicInteger()

        override suspend fun generate(): BilibiliQrCode {
            val n = generateCalls.incrementAndGet()
            val url = "https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&callback=close&qrcode_key=CTRL_$n" +
                "&from=main-fe-header&share_source=copy_web&share_medium=android&timestamp=1700000000"
            return BilibiliQrCode(url, "CTRL_$n")
        }

        override suspend fun poll(qrcodeKey: String): BilibiliQrPollResult = onPoll()

        override suspend fun nav(sessdata: String): BilibiliNavResult = onNav()
    }

    private class FakeQrClient(
        private val secret: String,
        private val imgKey: String,
        private val subKey: String,
    ) : BilibiliQrClient(pollIntervalMs = 25, maxPolls = 200) {
        @Volatile var allowScan = false
        @Volatile var allowSuccess = false
        @Volatile var expireOnce = false
        val generateCalls = AtomicInteger()
        val pollCalls = AtomicInteger()
        val navCalls = AtomicInteger()
        val pollKeys = CopyOnWriteArrayList<String>()

        override suspend fun generate(): BilibiliQrCode {
            val n = generateCalls.incrementAndGet()
            if (n < 0) throw IOException("synthetic")
            val url = "https://account.bilibili.com/h5/account-h5/auth/scan-web?navhide=1&callback=close&qrcode_key=QRKEY_$n" +
                "&from=main-fe-header&share_source=copy_web&share_medium=android&timestamp=1700000000"
            return BilibiliQrCode(url, "QRKEY_$n")
        }

        override suspend fun poll(qrcodeKey: String): BilibiliQrPollResult {
            pollCalls.incrementAndGet()
            pollKeys += qrcodeKey
            if (expireOnce) {
                expireOnce = false
                return BilibiliQrPollResult.Expired
            }
            return when {
                !allowScan -> BilibiliQrPollResult.Waiting
                !allowSuccess -> BilibiliQrPollResult.Scanned
                else -> BilibiliQrPollResult.Success(secret)
            }
        }

        override suspend fun nav(sessdata: String): BilibiliNavResult {
            navCalls.incrementAndGet()
            return BilibiliNavResult.Ok("合成小号", imgKey, subKey)
        }
    }
}
