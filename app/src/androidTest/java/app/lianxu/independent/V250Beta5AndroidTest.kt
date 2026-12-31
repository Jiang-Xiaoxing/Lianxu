package app.lianxu.independent

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

class V250Beta5AndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as Application
    private val shots get() = File(context.getExternalFilesDir(null), "research-250-beta5").apply { mkdirs() }

    private lateinit var prevImageFactory: HttpsConnectionFactory
    private lateinit var prevUrlFactory: HttpsConnectionFactory
    private lateinit var prevDns: (String) -> List<java.net.InetAddress>

    @get:Rule(order = 0) val isolated = MockChatFixture(wrapFinalReply = false, seedLegacyRoles = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    @Before fun setup() {
        prevImageFactory = AppServices.imageGenConnections
        prevUrlFactory = AppServices.imageGenUrlConnections
        prevDns = AppServices.imageGenDns
        val store = Store(context, isolated.database)
        try {
            runBlocking {
                store.addConfigured(
                    Friend("wanxing", "晚星", "喜欢在雨夜画水彩的陪聊伙伴"),
                    RolePrompts(characterDefinition = "温柔爱画画的晚星"),
                )
            }
        } finally {
            store.close()
        }
    }

    @After fun teardown() {
        val store = Store(context, isolated.database)
        try {
            runCatching { ImageGenAccount(context, store).clearAll() }
            ImageGenRefFiles.clearAll(context)
        } finally {
            store.close()
        }
        AppServices.imageGenConnections = prevImageFactory
        AppServices.imageGenUrlConnections = prevUrlFactory
        AppServices.imageGenDns = prevDns
    }

    private fun syntheticPng(bg: Int, accent: Int): ByteArray {
        val bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(bg)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = accent
        c.drawCircle(120f, 108f, 52f, p)
        p.color = Color.rgb(255, 242, 220)
        c.drawRoundRect(56f, 168f, 184f, 212f, 20f, 20f, p)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun saveSyntheticRef(friendId: String, bg: Int, accent: Int): String {
        val bytes = syntheticPng(bg, accent)
        return ImageGenRefFiles.saveFromStream(context, friendId) { ByteArrayInputStream(bytes) }
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(800)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use {
                assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bmp.recycle()
        }
    }

    private class FakeHttps(
        url: URL,
        private val code: Int,
        private val body: ByteArray,
        private val onCall: (String, String, String) -> Unit = { _, _, _ -> },
    ) : HttpsURLConnection(url) {
        private var verb = "GET"
        val headers = mutableMapOf<String, String>()
        private val written = ByteArrayOutputStream()
        override fun setRequestMethod(m: String?) { super.setRequestMethod(m); verb = m ?: "GET" }
        override fun setRequestProperty(key: String?, value: String?) { if (key != null && value != null) headers[key] = value }
        override fun getOutputStream(): OutputStream = written
        override fun getResponseCode(): Int {
            onCall(verb, url.toString(), String(written.toByteArray(), Charsets.UTF_8))
            return code
        }
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(body)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = emptyArray<Certificate>()
    }

    private fun captureServiceEditor(dark: Boolean, fileName: String) {
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(
                id = null,
                name = "星绘工坊",
                baseUrl = "https://api.example.com/v1",
                modelId = "dream-v3",
                enteredKey = "sk-synth-editor-key",
                verified = true,
                refMode = ImageGenService.REF_MODE_AUTO,
                keyAction = ImageGenKeyAction.REPLACE,
            )
            ui.setContent {
                LianxuTheme(dark = dark) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        ImageGenServiceEditorScreen(
                            existing = svc,
                            account = account,
                            onCancelRunningForService = {},
                            onDone = {},
                        )
                    }
                }
            }
            ui.onNodeWithText("编辑画图服务").assertIsDisplayed()
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("已保存密钥，留空保持不变").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("已保存密钥，留空保持不变").assertIsDisplayed()
            ui.onNodeWithTag("image-gen-ref-mode-auto").assertIsDisplayed()
            shot(fileName)
        } finally {
            store.close()
        }
    }

    private fun captureRoleSettings(dark: Boolean, fileName: String) {
        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("beta5-role", it) }
        try {
            ui.waitUntil(15_000L) { vm.ready }
            val (svc, _) = vm.imageGenAccount.saveService(
                null, "星绘工坊", "https://api.example.com/v1", "dream-v3", "sk-synth-role", verified = true,
            )
            vm.imageGenAccount.setSelectedService(svc.id)
            val r1 = saveSyntheticRef("wanxing", Color.rgb(42, 62, 92), Color.rgb(245, 198, 128))
            val r2 = saveSyntheticRef("wanxing", Color.rgb(78, 56, 68), Color.rgb(232, 168, 146))
            vm.imageGenAccount.updateRoleSettings(
                friendId = "wanxing",
                enabled = true,
                size = "768x1024",
                count = 2,
                refImageIds = listOf(r1, r2),
            )
            ui.runOnIdle { vm.open("role-image-gen", "wanxing") }
            ui.setContent {
                LianxuTheme(dark = dark) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        RoleImageGenSettingsScreen(vm)
                    }
                }
            }
            ui.onNodeWithText("画图设置").assertIsDisplayed()
            ui.onNodeWithText("2 / 3").assertIsDisplayed()
            shot(fileName)
        } finally {
            vmStore.clear()
        }
    }

    private fun captureChatConfirmDialog(dark: Boolean, fileName: String) {
        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("beta5-chat", it) }
        try {
            ui.waitUntil(15_000L) { vm.ready }
            val (svc, _) = vm.imageGenAccount.saveService(
                null, "星绘工坊", "https://api.example.com/v1", "dream-v3", "sk-synth-chat", verified = true,
            )
            vm.imageGenAccount.setSelectedService(svc.id)
            val r1 = saveSyntheticRef("wanxing", Color.rgb(38, 52, 74), Color.rgb(242, 195, 120))
            val r2 = saveSyntheticRef("wanxing", Color.rgb(54, 72, 64), Color.rgb(198, 222, 168))
            vm.imageGenAccount.updateRoleSettings(
                friendId = "wanxing",
                enabled = true,
                size = "768x1024",
                count = 2,
                refImageIds = listOf(r1, r2),
            )
            val store = Store(context, isolated.database)
            try {
                runBlocking {
                    val ledger = ChatLedger(store)
                    val t0 = ledger.begin("wanxing", "帮我画一张雨夜窗台橘猫吧", "fixture")
                    ledger.finish(t0.id, t0.attempt, "好呀，我拟好了画面草稿，你看看合不合适。")
                    val resolved = vm.imageGenAccount.resolveForRole("wanxing")!!
                    ImageGenJobs.enqueueAwaitingConfirmInTx(
                        store.writableDatabase, t0, 1L, resolved,
                        ImageGenIntent("call-shot", "雨夜窗台窝着一只橘猫，玻璃挂着细雨珠，旁边亮着暖黄小台灯，水彩柔光质感。", "portrait"),
                    )
                }
            } finally {
                store.close()
            }
            vm.imageGenRuntime.refresh()
            ui.runOnIdle { vm.open("chat", "wanxing") }
            ui.setContent {
                LianxuTheme(dark = dark) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        Lianxu(vm)
                    }
                }
            }
            ui.waitUntil(15_000L) { vm.page == "chat" && vm.activeId == "wanxing" }
            ui.onNodeWithTag("image-gen-confirm-dialog").assertIsDisplayed()
            ui.onNodeWithText("晚星想画一张图").assertIsDisplayed()
            shot(fileName)
        } finally {
            vmStore.clear()
        }
    }

    @Test fun capture01ImageServiceLight() = captureServiceEditor(false, "01-image-service-light")
    @Test fun capture02ImageServiceDark() = captureServiceEditor(true, "02-image-service-dark")
    @Test fun capture03RoleImageGenLight() = captureRoleSettings(false, "03-role-image-gen-light")
    @Test fun capture04RoleImageGenDark() = captureRoleSettings(true, "04-role-image-gen-dark")
    @Test fun capture05ChatConfirmDialogLight() = captureChatConfirmDialog(false, "05-chat-confirm-dialog-light")
    @Test fun capture06ChatConfirmDialogDark() = captureChatConfirmDialog(true, "06-chat-confirm-dialog-dark")

    @Test fun explicitKeySemanticsCrossOriginBanDecryptFailAndSlotRotation() {
        val store = Store(context, isolated.database)
        try {
            val secrets = mutableMapOf<String, String>()
            val failRead = AtomicBoolean(false)
            val deletedSlots = mutableListOf<String>()
            val account = ImageGenAccount(
                context, store,
                secretReader = { id ->
                    if (failRead.get()) error("keystore corrupted")
                    secrets[id] ?: error("missing")
                },
                secretWriter = { cfg, k -> secrets[cfg.id] = k },
                secretDeleter = { id -> deletedSlots += id; secrets.remove(id) },
            )
            // 1. Keyless service saves and resolves without Authorization.
            val (keyless, _) = account.saveService(
                null, "本机画图", "http://127.0.0.1:8188/v1", "local-sd", "",
                keyAction = ImageGenKeyAction.NONE,
            )
            assertFalse(keyless.hasKey)
            account.setSelectedService(keyless.id)
            account.setRoleEnabled("wanxing", true)
            assertEquals(ImageGenSecretState.Keyless, account.secretState(keyless))
            assertEquals("", account.resolveForRole("wanxing")!!.secret)

            // 2. Replace key writes into a brand new slot.
            val (keyed, changed1) = account.saveService(
                keyless.id, "云端画图", "https://api.example.com/v1", "draw-v1", "sk-first-111",
                keyAction = ImageGenKeyAction.REPLACE,
            )
            assertTrue(changed1)
            assertTrue(keyed.hasKey)
            assertTrue(keyed.keySlot.isNotBlank())
            val slot1 = keyed.keySlot
            assertEquals("sk-first-111", secrets[slot1])

            // 3. Cross-origin edit with KEEP MUST be rejected (never reuse old key on new origin).
            val crossFail = runCatching {
                account.saveService(
                    keyed.id, "换域名", "https://other.example.com/v1", "draw-v1", "",
                    keyAction = ImageGenKeyAction.KEEP,
                )
            }
            assertTrue(crossFail.isFailure)

            // 4. Key rotation uses new slot and deletes old slot after commit.
            val (rotated, _) = account.saveService(
                keyed.id, "云端画图", "https://api.example.com/v1", "draw-v1", "sk-second-222",
                keyAction = ImageGenKeyAction.REPLACE,
            )
            assertNotEquals(slot1, rotated.keySlot)
            assertEquals("sk-second-222", secrets[rotated.keySlot])
            assertTrue(slot1 in deletedSlots)

            // 5. Decrypt failure on keyed service MUST NOT degrade to anonymous request.
            failRead.set(true)
            assertEquals(ImageGenSecretState.Unavailable, account.secretState(rotated))
            assertFalse(account.isServiceReady(rotated))
            assertNull(account.resolveForRole("wanxing"))
            assertTrue(runCatching {
                account.saveService(rotated.id, "改名", "https://api.example.com/v1", "draw-v1", "", keyAction = ImageGenKeyAction.KEEP)
            }.isFailure)

            // 6. Explicit CLEAR recovers cleanly to keyless.
            val (cleared, _) = account.saveService(
                rotated.id, "改无密", "https://api.example.com/v1", "draw-v1", "",
                keyAction = ImageGenKeyAction.CLEAR,
            )
            failRead.set(false)
            assertFalse(cleared.hasKey)
            assertEquals("", account.resolveForRole("wanxing")!!.secret)
        } finally {
            store.close()
        }
    }

    @Test fun awaitingConfirmRecoverDoubleTapAndOriginalPromptIsolation() = runBlocking {
        val png = syntheticPng(Color.rgb(40, 60, 80), Color.rgb(240, 200, 130))
        val b64 = Base64.getEncoder().encodeToString(png)
        val postCount = AtomicInteger(0)
        var lastBody = ""
        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            FakeHttps(url, 200, """{"data":[{"b64_json":"$b64"}]}""".toByteArray()) { verb, _, body ->
                if (verb == "POST") { postCount.incrementAndGet(); lastBody = body }
            }
        }
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-1", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", true)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画窗台猫", "fixture")
            ledger.finish(t0.id, t0.attempt, "拟好了")
            val resolved = account.resolveForRole("wanxing")!!
            val validJob = ImageGenJobs.enqueueAwaitingConfirmInTx(
                store.writableDatabase, t0, 1L, resolved, ImageGenIntent("c1", "原始模型描述词", "portrait"),
            )
            val staleJob = validJob.copy(jobId = "stale-await", sourceTurnId = "missing-turn")
            ImageGenJobs.write(store.writableDatabase, staleJob)

            val rt = ImageGenRuntime(store, account, client = ImageGenClient(pollIntervalMs = 0L))
            try {
                // Cold recovery keeps valid awaiting_confirm and drops invalid one.
                ImageGenJobs.recoverInterrupted(store.writableDatabase) { db, j -> j.jobId == validJob.jobId }
                assertNotNull(ImageGenJobs.read(store.readableDatabase, validJob.jobId))
                assertEquals(ImageGenJob.STATE_AWAITING_CONFIRM, ImageGenJobs.read(store.readableDatabase, validJob.jobId)!!.state)
                assertNull(ImageGenJobs.read(store.readableDatabase, staleJob.jobId))
                assertEquals(0, postCount.get())

                // Double-tap confirmAndStart fires exactly 1 HTTP POST and isolates user-edited prompt from writeDesc.
                rt.confirmAndStart(validJob.jobId, "用户改写的私密画图提示词", "1024x1024", 1, emptyList())
                rt.confirmAndStart(validJob.jobId, "第二次双击", "1024x1024", 1, emptyList())
                ui.waitUntil(10_000L) {
                    store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) } == 1
                }
                assertEquals(1, postCount.get())
                assertTrue(lastBody.contains("用户改写的私密画图提示词"))
                val imgMsg = store.messagesFor("wanxing").first { !it.mine && it.image != null }
                val storedDesc = ImageGenPrefs.readDesc(store.readableDatabase, imgMsg.id)
                assertEquals("原始模型描述词", storedDesc)
                assertFalse(storedDesc.contains("用户改写的私密画图提示词"))
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun fourImageBatchRollsBackAtomicallyOnThirdImageLowSpace() = runBlocking {
        val png = syntheticPng(Color.rgb(30, 40, 60), Color.rgb(220, 180, 120))
        val b64 = Base64.getEncoder().encodeToString(png)
        val fourPayload = JSONObject().put(
            "data",
            org.json.JSONArray((1..4).map { JSONObject().put("b64_json", b64) }),
        ).toString().toByteArray()
        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            FakeHttps(url, 200, fourPayload)
        }
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-4", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", true)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画四宫格", "fixture")
            ledger.finish(t0.id, t0.attempt, "来四张")
            val beforeMsgs = store.messagesFor("wanxing").size

            val failOnThird = AtomicBoolean(true)
            val putCounter = AtomicInteger(0)
            val rt = ImageGenRuntime(
                store = store,
                account = account,
                client = ImageGenClient(pollIntervalMs = 0L),
                putImage = { db, f, m, img ->
                    if (failOnThird.get() && putCounter.incrementAndGet() == 3) {
                        throw android.database.sqlite.SQLiteFullException("存储空间不足")
                    }
                    ChatImages.put(db, f, m, img)
                },
            )
            try {
                val job = ImageGenJobs.enqueueAwaitingConfirmInTx(
                    store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                    ImageGenIntent("c4", "四张四季风景", "portrait"),
                ).copy(count = 4)
                ImageGenJobs.write(store.writableDatabase, job)
                rt.confirmAndStart(job.jobId, "四张四季风景", "", 4, emptyList())
                ui.waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == job.jobId && it.state == ImageGenJob.STATE_FAILED }
                }
                assertEquals(beforeMsgs, store.messagesFor("wanxing").size)
                assertEquals(0, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) })

                // Free space, retry returns to awaiting_confirm, confirm commits all 4 atomically.
                failOnThird.set(false)
                rt.retry(job.jobId)
                ui.waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == job.jobId && it.state == ImageGenJob.STATE_AWAITING_CONFIRM }
                }
                rt.confirmAndStart(job.jobId, "四张四季风景", "", 4, emptyList())
                ui.waitUntil(10_000L) {
                    store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) } == 4
                }
                assertEquals(beforeMsgs + 4, store.messagesFor("wanxing").size)
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun personaOverwritePreservesSourceAndBackupAddKeepsWhileReplaceClears() = runBlocking {
        val store = Store(context, isolated.database)
        val vault = ModelVault(context, isolated.namespace, store)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-bkp", verified = true)
            account.setSelectedService(svc.id)
            val refId = saveSyntheticRef("wanxing", Color.rgb(60, 80, 100), Color.rgb(240, 210, 160))
            account.updateRoleSettings("wanxing", enabled = true, size = "1024x1024", count = 2, refImageIds = listOf(refId))
            val refFile = ImageGenRefFiles.fileFor(context, "wanxing", refId)!!
            assertTrue(refFile.isFile)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "hi", "fixture")
            ledger.finish(t0.id, t0.attempt, "hello")
            val msgId = store.readableDatabase.rawQuery(
                "SELECT assistant_message_id FROM chat_turns WHERE id=?",
                arrayOf(t0.id),
            ).use { check(it.moveToFirst() && !it.isNull(0)); it.getLong(0) }
            ImageGenPrefs.writeSource(store.writableDatabase, msgId, t0.userMessageId, 1L)
            ImageGenJobs.enqueueAwaitingConfirmInTx(
                store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                ImageGenIntent("c-ov", "湖光", "portrait"),
            )

            // 1. Pure persona overwrite clears binding/jobs/refs while preserving message source link.
            val archiveRepo = RoleArchiveRepository(store)
            val exportedRole = archiveRepo.export("wanxing", records = false)
            val previewOverwrite = archiveRepo.preview(RoleArchive.validateRoot(exportedRole), target = "wanxing")
            archiveRepo.commit(previewOverwrite, confirmOverwrite = true)
            assertFalse(account.roleBinding("wanxing").enabled)
            assertTrue(account.roleBinding("wanxing").refImageIds.isEmpty())
            assertFalse(refFile.exists())
            assertTrue(ImageGenJobs.listAll(store.readableDatabase).isEmpty())
            assertNotNull("Message source link must remain intact after pure persona overwrite", ImageGenPrefs.readSource(store.readableDatabase, msgId))

            // Re-seed settings + ref for backup ADD vs REPLACE checks.
            val ref2 = saveSyntheticRef("wanxing", Color.rgb(40, 90, 70), Color.rgb(255, 220, 170))
            account.updateRoleSettings("wanxing", enabled = true, size = "2K", count = 4, refImageIds = listOf(ref2))
            val refFile2 = ImageGenRefFiles.fileFor(context, "wanxing", ref2)!!
            assertTrue(refFile2.isFile)

            val backupRepo = BackupRepository(store, vault)
            val fullExport = backupRepo.export("wanxing", includeKeys = false)
            BackupArchive.Package(fullExport.root, fullExport.files, "digest-beta5").use { pack ->
                try {
                    // 2. ADD keeps existing local role settings & ref files.
                    val addPlan = backupRepo.preview(pack, mode = "ADD")
                    backupRepo.commit(addPlan, confirmed = false)
                    assertTrue(account.roleBinding("wanxing").enabled)
                    assertEquals("2K", account.roleBinding("wanxing").size)
                    assertTrue(refFile2.isFile)

                    // 3. Single-role REPLACE clears target role settings & ref files.
                    val repPlan = backupRepo.preview(pack, mode = "REPLACE", target = "wanxing")
                    backupRepo.commit(repPlan, confirmed = true)
                    assertFalse(account.roleBinding("wanxing").enabled)
                    assertTrue(account.roleBinding("wanxing").refImageIds.isEmpty())
                    assertFalse(refFile2.exists())
                } finally {
                    fullExport.close()
                }
            }
        } finally {
            store.close()
        }
    }

    @Test fun p0_realVaultQueryHttpsLoopbackHttpAndLegacyEndpointCompat() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val queryUrl = "https://img.example.test/openai/deployments/img?api-version=2025-01-01"
            val loopbackUrl = "http://127.0.0.1:8188/v1"
            val (svcQuery, _) = account.saveService(null, "Query服", queryUrl, "gpt-img", "sk-query-123", verified = true)
            val (svcLoop, _) = account.saveService(null, "本机服", loopbackUrl, "local-img", "sk-loop-456", verified = true)
            assertEquals("sk-query-123", account.secret(svcQuery.id))
            assertEquals("sk-loop-456", account.secret(svcLoop.id))
            assertFalse(svcQuery.legacyEndpoint)
            assertFalse(svcLoop.legacyEndpoint)

            // Old JSON record without legacyEndpoint key must deserialize as legacyEndpoint = true.
            val legacyJson = org.json.JSONArray()
                .put(
                    JSONObject()
                        .put("id", "legacy-1")
                        .put("name", "旧前缀服")
                        .put("baseUrl", "https://legacy.example.test/proxy")
                        .put("modelId", "old-model")
                        .put("verified", true)
                        .put("revision", "rev-old")
                        .put("keyGen", "kg-old")
                        .put("hasKey", false),
                )
                .toString()
            store.writableDatabase.replaceOrThrow(
                "preferences",
                null,
                android.content.ContentValues().apply {
                    put("key", ImageGenPrefs.SERVICES_KEY)
                    put("value", legacyJson)
                },
            )
            val loadedLegacy = ImageGenPrefs.readServices(store.readableDatabase).single()
            assertTrue(loadedLegacy.legacyEndpoint)
            assertEquals(
                "https://legacy.example.test/proxy/v1/images/generations",
                ImageGenClient.generationEndpoint(loadedLegacy.baseUrl, loadedLegacy.legacyEndpoint),
            )
            // Seed an awaiting job on the legacy /proxy service.
            account.setSelectedService(loadedLegacy.id)
            account.setRoleEnabled("wanxing", true)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画灯塔", "fixture")
            ledger.finish(t0.id, t0.attempt, "好")
            val legacyJob = ImageGenJobs.enqueueAwaitingConfirmInTx(
                store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                ImageGenIntent("c-leg", "灯塔", "portrait"),
            )

            // Rename only: keeps legacyEndpoint = true, revision unchanged, probe hits /proxy/v1/models, job stays awaiting.
            val (renamed, _) = account.saveService(
                loadedLegacy.id,
                "旧前缀服改名",
                loadedLegacy.baseUrl,
                loadedLegacy.modelId,
                "",
                verified = true,
            )
            assertTrue(renamed.legacyEndpoint)
            assertEquals(loadedLegacy.revision, renamed.revision)
            assertEquals(ImageGenJob.STATE_AWAITING_CONFIRM, ImageGenJobs.read(store.readableDatabase, legacyJob.jobId)?.state)
            assertEquals(
                "https://legacy.example.test/proxy/v1/images/generations",
                ImageGenClient.generationEndpoint(renamed.baseUrl, renamed.legacyEndpoint),
            )
            val seenProbeUrls = mutableListOf<String>()
            val probeClient = ImageGenClient(
                factory = HttpsConnectionFactory { url ->
                    FakeHttps(url, 200, """{"data":[{"id":"old-model"}]}""".toByteArray()) { _, u, _ -> seenProbeUrls += u }
                },
            )
            assertTrue(probeClient.fetchModels(renamed, "") is ImageGenModelsResult.Success)
            assertEquals(listOf("https://legacy.example.test/proxy/v1/models"), seenProbeUrls)

            // Changing baseUrl switches to new free-URL rule, bumps revision, and cancels awaiting job.
            val (moved, _) = account.saveService(
                renamed.id,
                renamed.name,
                "https://legacy.example.test/custom-draw",
                renamed.modelId,
                "",
                verified = true,
            )
            assertFalse(moved.legacyEndpoint)
            assertNotEquals(renamed.revision, moved.revision)
            assertEquals(
                "https://legacy.example.test/custom-draw",
                ImageGenClient.generationEndpoint(moved.baseUrl, moved.legacyEndpoint),
            )
            assertEquals(ImageGenJob.STATE_CANCELLED, ImageGenJobs.read(store.readableDatabase, legacyJob.jobId)?.state)
        } finally {
            store.close()
        }
    }

    @Test fun p0_secretSwapDuringCancelAndCaptureNeverSendsNewKeyToOldUrl() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://old.example.test/v1", "synth", "sk-old-secret", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", true)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画夜景", "fixture")
            ledger.finish(t0.id, t0.attempt, "好")
            val job = ImageGenJobs.enqueueInTx(
                store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                ImageGenIntent("c-swap", "夜景", "portrait"),
            ).copy(state = ImageGenJob.STATE_RUNNING, pollPath = "/v1/images/jobs/job_aaaabbbbccccddddeeeeffff")
            ImageGenJobs.write(store.writableDatabase, job)

            // Replace service URL + key before cancel/capture.
            val (replaced, _) = account.saveService(svc.id, "星绘新", "https://new.example.test/v1", "synth", "sk-new-secret", verified = true)
            assertNotEquals(svc.revision, replaced.revision)
            assertNull(account.secretForExact(job.serviceId, job.serviceRevision, job.keyGen))

            val seenAuth = mutableListOf<String>()
            val seenUrls = mutableListOf<String>()
            val client = ImageGenClient(
                factory = HttpsConnectionFactory { url ->
                    FakeHttps(url, 200, "{}".toByteArray()) { _, u, _ ->
                        seenUrls += u
                        seenAuth += "called"
                    }
                },
                pollIntervalMs = 0L,
            )
            val rt = ImageGenRuntime(store = store, account = account, client = client)
            try {
                // Re-insert stale-version job record simulating a race where capture runs right after swap.
                ImageGenJobs.write(store.writableDatabase, job)
                val captured = rt.captureActiveTargetsForService(svc.id)
                assertEquals(1, captured.size)
                assertNull(captured.single().service)
                assertEquals("", captured.single().secret)
                rt.cancel(job.jobId)
                ui.waitUntil(5_000L) { ImageGenJobs.read(store.readableDatabase, job.jobId) == null }
                assertTrue("Must never send new key to old URL: $seenAuth $seenUrls", seenAuth.isEmpty() && seenUrls.isEmpty())
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun p0_burstBatchDeleteOrEditAInvalidatesImageGenJob() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-burst", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", true)
            val ledger = ChatLedger(store)

            // Case 1: Delete A in burst (A, B).
            val tA = ledger.begin("wanxing", "第一句", "fixture", waiting = true)
            val tB = ledger.begin("wanxing", "第二句", "fixture", waiting = false, previousWaitId = tA.id)
            ledger.finish(tB.id, tB.attempt, "合并回复")
            val posts = AtomicInteger(0)
            val rt = ImageGenRuntime(
                store = store,
                account = account,
                client = ImageGenClient(
                    factory = HttpsConnectionFactory { url ->
                        posts.incrementAndGet()
                        FakeHttps(url, 500, "{}".toByteArray())
                    },
                    pollIntervalMs = 0L,
                ),
            )
            try {
                val job1 = ImageGenJobs.enqueueAwaitingConfirmInTx(
                    store.writableDatabase, tB, 1L, account.resolveForRole("wanxing")!!,
                    ImageGenIntent("c-b1", "海浪", "portrait"),
                )
                assertEquals(listOf(tA.userMessageId to 1L, tB.userMessageId to 1L), job1.effectiveSourceRefs())
                store.writableDatabase.replaceOrThrow(
                    "message_state",
                    null,
                    android.content.ContentValues().apply {
                        put("message_id", tA.userMessageId)
                        put("revision", 2L)
                        put("deleted", 1)
                    },
                )
                rt.confirmAndStart(job1.jobId, "海浪", "", 1, emptyList())
                ui.waitUntil(5_000L) { ImageGenJobs.read(store.readableDatabase, job1.jobId) == null }
                assertEquals(0, posts.get())

                // Case 2: Edit A (bump source_revision) invalidates retry.
                val tC = ledger.begin("wanxing", "丙句", "fixture", waiting = true)
                val tD = ledger.begin("wanxing", "丁句", "fixture", waiting = false, previousWaitId = tC.id)
                ledger.finish(tD.id, tD.attempt, "合并回复2")
                val job2 = ImageGenJobs.enqueueAwaitingConfirmInTx(
                    store.writableDatabase, tD, 1L, account.resolveForRole("wanxing")!!,
                    ImageGenIntent("c-b2", "月色", "portrait"),
                ).copy(state = ImageGenJob.STATE_FAILED, errorText = "上次失败")
                ImageGenJobs.write(store.writableDatabase, job2)
                store.writableDatabase.execSQL(
                    "UPDATE chat_turns SET source_revision = source_revision + 1 WHERE id = ?",
                    arrayOf(tC.id),
                )
                rt.retry(job2.jobId)
                ui.waitUntil(5_000L) { ImageGenJobs.read(store.readableDatabase, job2.jobId) == null }
                assertEquals(0, posts.get())
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun p0_removingRefCancelsJobAndUnboundRefBlocksPost() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-ref", verified = true)
            account.setSelectedService(svc.id)
            val refId = saveSyntheticRef("wanxing", Color.rgb(30, 50, 70), Color.rgb(250, 220, 180))
            account.updateRoleSettings("wanxing", enabled = true, refImageIds = listOf(refId))
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画我", "fixture")
            ledger.finish(t0.id, t0.attempt, "好")

            val job1 = ImageGenJobs.enqueueAwaitingConfirmInTx(
                store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                ImageGenIntent("c-r1", "窗台", "portrait"),
            )
            assertEquals(listOf(refId), job1.refImageIds)
            account.updateRoleSettings("wanxing", refImageIds = emptyList())
            assertEquals(ImageGenJob.STATE_CANCELLED, ImageGenJobs.read(store.readableDatabase, job1.jobId)?.state)

            val ref2 = saveSyntheticRef("wanxing", Color.rgb(50, 30, 70), Color.rgb(240, 200, 160))
            account.updateRoleSettings("wanxing", enabled = true, refImageIds = listOf(ref2))
            val job2 = ImageGenJobs.enqueueAwaitingConfirmInTx(
                store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                ImageGenIntent("c-r2", "廊桥", "portrait"),
            )
            // Simulate ref2 removed directly from binding while job2 stays queued.
            ImageGenPrefs.writeRoleBinding(store.writableDatabase, "wanxing", account.roleBinding("wanxing").copy(refImageIds = emptyList()))
            val posts = AtomicInteger(0)
            val rt = ImageGenRuntime(
                store = store,
                account = account,
                client = ImageGenClient(
                    factory = HttpsConnectionFactory { url ->
                        posts.incrementAndGet()
                        FakeHttps(url, 500, "{}".toByteArray())
                    },
                    pollIntervalMs = 0L,
                ),
            )
            try {
                rt.confirmAndStart(job2.jobId, "廊桥", "", 1, listOf(ref2))
                ui.waitUntil(5_000L) { ImageGenJobs.read(store.readableDatabase, job2.jobId) == null }
                assertEquals(0, posts.get())
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun p0_hostRebuildCallbackRefreshesNewRuntime() = runBlocking {
        val store = Store(context, isolated.database)
        val vault = ModelVault(context, isolated.namespace, store)
        try {
            val chatCfg = ModelConfig("chat-p07", "合成对话", "custom", "https://example.invalid/v1", "fixture", 64000, 1024)
            vault.save(chatCfg, "synthetic-chat-key")
            vault.setPurpose(ModelPurpose.CHAT, chatCfg.id)
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-p07", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", true)

            val oldRt = ImageGenRuntime(store = store, account = account)
            val newRt = ImageGenRuntime(store = store, account = account)
            val callbackHits = AtomicInteger(0)
            val repo = ProcessingRepository(store)
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            val transport = object : TextChatClient {
                private val n = AtomicInteger(0)
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    syntheticCompanionStage(request)?.let { return it }
                    return if (n.getAndIncrement() == 0 && request.tools.any { (it["function"] as? Map<*, *>)?.get("name") == ImageGenJobs.TOOL_NAME }) {
                        TextChatResult.Success(
                            "",
                            toolCalls = listOf(ChatToolCall("img-p07", ImageGenJobs.TOOL_NAME, """{"prompt":"林间雾光","aspect":"portrait"}""")),
                        )
                    } else {
                        TextChatResult.Success("草稿给你啦。")
                    }
                }
            }
            val runner = ConversationRunner(
                scope = scope,
                store = store,
                vault = vault,
                client = transport,
                processing = repo,
                memory = MemoryEngine(scope, repo, ModelAccess(vault), transport, {}),
                changed = {},
                notice = {},
                imageGenAccount = account,
                imageGenRuntime = oldRt,
                onImageGenChanged = {
                    callbackHits.incrementAndGet()
                    newRt.refresh()
                },
            )
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    assertTrue(runner.send("wanxing", "帮我画一张林间雾光") {})
                }
                ui.waitUntil(15_000L) {
                    callbackHits.get() >= 1 && newRt.jobsByRole.value["wanxing"].orEmpty().any { it.state == ImageGenJob.STATE_AWAITING_CONFIRM }
                }
                assertTrue(oldRt.jobsByRole.value["wanxing"].orEmpty().isEmpty())
            } finally {
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                oldRt.stop()
                newRt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun p0_recallHopStickerLibraryChangeStripsGuideAndReminderOnNextHop() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val bytes = StickerFixtures.png("🐱", "笑哭", 0xfff6debd.toInt())
            assertTrue(Stickers.add(store, bytes.inputStream()))
            val entry0 = Stickers.list(store.readableDatabase).first()
            assertTrue(Stickers.update(store.writableDatabase, entry0, "笑哭"))
            val entry = Stickers.list(store.readableDatabase).first()
            val offer = requireNotNull(StickerCandidates.select(listOf(entry)))
            val guide = SendSticker.candidateGuide(offer)
            val liveOffer = AtomicReference<StickerCandidates?>(offer)
            val repo = ProcessingRepository(store)
            repo.saveMemoryRules(MemoryRules(proactiveRecall = true))
            val turn = ChatLedger(store).begin("wanxing", "聊聊旧事", "fixture")
            val refs = repo.references("wanxing", "聊聊旧事", turn.userMessageId)
            val tools = MemoryTools(
                repo = repo,
                turn = turn,
                input = "聊聊旧事",
                initial = refs,
                stickerOffer = offer,
                liveStickerOffer = { liveOffer.get() },
                active = { true },
            )
            val req = TextChatRequest(
                messages = listOf(
                    WireMessage("system", "设定"),
                    WireMessage("system", "最近几轮发过的表情：笑哭", turnContext = true, stickerReminder = true),
                    WireMessage("user", "聊聊旧事"),
                ),
                outputLimit = 256,
            )
            val cfg = ModelConfig("cfg-p08", "合成", "custom", "https://example.invalid/v1", "fixture", 64000, 256)
            val hopRequests = mutableListOf<TextChatRequest>()
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    hopRequests += request
                    return if (hopRequests.size == 1) {
                        // Simulate sticker deletion/rename during recall-only hop 0.
                        liveOffer.set(null)
                        TextChatResult.Success(
                            "",
                            toolCalls = listOf(ChatToolCall("rec-1", "agent_recall_search", """{"query":"旧事"}""")),
                        )
                    } else {
                        TextChatResult.Success("好的，我记起来了。")
                    }
                }
            }
            val result = tools.run(cfg, "mock", req, client)
            assertTrue(result is TextChatResult.Success)
            assertEquals(2, hopRequests.size)
            assertTrue(hopRequests[0].tools.any { (it["function"] as? Map<*, *>)?.get("name") == SendSticker.NAME })
            val hop1 = hopRequests[1]
            assertTrue("send_sticker must be dropped on hop 1", hop1.tools.none { (it["function"] as? Map<*, *>)?.get("name") == SendSticker.NAME })
            assertTrue("stickerGuide must be stripped on hop 1", hop1.messages.none { it.content.contains(guide) })
            assertTrue("stickerReminder must be removed on hop 1", hop1.messages.none { it.stickerReminder || it.content.contains("最近几轮发过的表情") })
        } finally {
            Stickers.directory(store).deleteRecursively()
            store.close()
        }
    }

    @Test fun p0_retryCatchesSqliteFullExceptionWithoutCrash() = runBlocking {
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth", "sk-full", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", true)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画雨景", "fixture")
            ledger.finish(t0.id, t0.attempt, "好")
            val job = ImageGenJobs.enqueueAwaitingConfirmInTx(
                store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!,
                ImageGenIntent("c-full", "雨景", "portrait"),
            ).copy(state = ImageGenJob.STATE_FAILED, errorText = "上次失败")
            ImageGenJobs.write(store.writableDatabase, job)
            val key = ImageGenPrefs.jobKey(job.jobId)
            store.writableDatabase.execSQL(
                """CREATE TRIGGER fail_pref_full BEFORE INSERT ON preferences
                   WHEN NEW.key = '$key' AND NEW.value LIKE '%awaiting_confirm%'
                   BEGIN SELECT RAISE(ABORT, 'SQLITE_FULL: 存储空间不足'); END""",
            )
            val errors = mutableListOf<String>()
            val rt = ImageGenRuntime(
                store = store,
                account = account,
            )
            try {
                rt.retry(job.jobId, onError = { errors += it })
                ui.waitUntil(5_000L) { errors.isNotEmpty() }
                assertTrue(errors.single().contains("存储空间不足"))
                val after = ImageGenJobs.read(store.readableDatabase, job.jobId)
                assertEquals(ImageGenJob.STATE_FAILED, after?.state)
                assertTrue(after?.errorText.orEmpty().contains("存储空间不足"))
            } finally {
                store.writableDatabase.execSQL("DROP TRIGGER IF EXISTS fail_pref_full")
                rt.stop()
            }
        } finally {
            store.close()
        }
    }
}
