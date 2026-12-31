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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

class V250ImageGenAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val app get() = context.applicationContext as Application
    private val shots get() = File(context.getExternalFilesDir(null), "research-250").apply { mkdirs() }

    private lateinit var prevImageFactory: HttpsConnectionFactory
    private lateinit var prevUrlFactory: HttpsConnectionFactory
    private lateinit var prevDns: (String) -> List<java.net.InetAddress>

    @get:Rule(order = 0) val isolated = MockChatFixture(wrapFinalReply = false, seedLegacyRoles = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    @Before fun saveSeams() {
        prevImageFactory = AppServices.imageGenConnections
        prevUrlFactory = AppServices.imageGenUrlConnections
        prevDns = AppServices.imageGenDns
        val store = Store(context, isolated.database)
        try {
            runBlocking {
                store.addConfigured(
                    Friend("wanxing", "晚星", "喜欢拍雨夜街景的陪聊伙伴"),
                    RolePrompts(characterDefinition = "温柔爱画画的晚星"),
                )
                store.addConfigured(
                    Friend("linjian", "林间", "未开启画图的角色"),
                    RolePrompts(characterDefinition = "安静的林间"),
                )
            }
        } finally {
            store.close()
        }
    }

    @After fun restoreSeams() {
        val store = Store(context, isolated.database)
        try {
            runCatching { ImageGenAccount(context, store).clearAll() }
        } finally {
            store.close()
        }
        AppServices.imageGenConnections = prevImageFactory
        AppServices.imageGenUrlConnections = prevUrlFactory
        AppServices.imageGenDns = prevDns
    }

    private fun syntheticPngBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(36, 46, 66))
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.rgb(245, 200, 130)
        c.drawCircle(170f, 92f, 38f, p)
        p.color = Color.rgb(220, 148, 86)
        c.drawRoundRect(52f, 190f, 188f, 278f, 24f, 24f, p)
        p.color = Color.rgb(255, 238, 204)
        c.drawCircle(96f, 224f, 9f, p)
        c.drawCircle(144f, 224f, 9f, p)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(700)
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.uiAutomation.waitForIdle(300, 3000)
        val bitmap = inst.uiAutomation.takeScreenshot()
        try {
            File(shots, "$name.png").outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private class FakeConn(
        url: URL,
        private val code: Int,
        private val body: ByteArray,
        private val onCall: (String, String) -> Unit = { _, _ -> },
    ) : HttpsURLConnection(url) {
        private var method = "GET"
        private val out = ByteArrayOutputStream()
        override fun setRequestMethod(m: String?) { super.setRequestMethod(m); method = m ?: "GET" }
        override fun setRequestProperty(key: String?, value: String?) {}
        override fun getOutputStream(): OutputStream = out
        override fun getResponseCode(): Int { onCall(method, url.path); return code }
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
        override fun getErrorStream(): InputStream = ByteArrayInputStream(body)
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates() = null
        override fun getServerCertificates() = emptyArray<Certificate>()
    }

    private fun waitUntil(timeoutMs: Long = 15_000L, cond: () -> Boolean) {
        ui.waitUntil(timeoutMs) { cond() }
    }

    @Test fun endToEndAsync202ChatWhileDrawingScreenshotsCompatAndBackup() {
        val png = syntheticPngBytes()
        val b64 = Base64.getEncoder().encodeToString(png)
        val jobPath = "/v1/images/jobs/job_111122223333444455556666"
        val allowFinish = CompletableDeferred<Unit>()
        val pollHits = AtomicInteger(0)
        val httpLog = CopyOnWriteArrayList<String>()

        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            when {
                url.path.endsWith("/images/generations") -> FakeConn(
                    url, 202, """{"poll_url":"$jobPath"}""".toByteArray(),
                ) { m, p -> httpLog += "$m $p" }
                url.path == jobPath -> {
                    val hit = pollHits.incrementAndGet()
                    if (hit == 1 || !allowFinish.isCompleted) {
                        FakeConn(url, 200, """{"status":"running"}""".toByteArray()) { m, p -> httpLog += "$m $p" }
                    } else {
                        FakeConn(
                            url, 200,
                            """{"status":"completed","result":{"data":[{"b64_json":"$b64"}]}}""".toByteArray(),
                        ) { m, p -> httpLog += "$m $p" }
                    }
                }
                else -> FakeConn(url, 404, """{"error":{"message":"not found"}}""".toByteArray()) { m, p -> httpLog += "$m $p" }
            }
        }

        val offeredToolsByRole = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val roundCounter = AtomicInteger(0)
        val prevClient = AppServices.createTextClient
        AppServices.createTextClient = {
            object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    syntheticCompanionStage(request)?.let { return it }
                    val userText = request.latestUserText()
                    val hasImageGenTool = request.tools.any { toolNameOf(it) == ImageGenJobs.TOOL_NAME }
                    offeredToolsByRole += userText to hasImageGenTool
                    if (userText.contains("画一只") && hasImageGenTool && request.messages.none { it.role == "tool" && it.name == ImageGenJobs.TOOL_NAME }) {
                        return TextChatResult.Success(
                            text = "",
                            toolCalls = listOf(
                                ChatToolCall(
                                    id = "call-img-1",
                                    name = ImageGenJobs.TOOL_NAME,
                                    arguments = """{"prompt":"雨夜窗台的橘猫和暖黄台灯","aspect":"portrait"}""",
                                ),
                            ),
                        )
                    }
                    val idx = roundCounter.incrementAndGet()
                    return when {
                        userText.contains("画一只") -> TextChatResult.Success("好呀，我先帮你画着，咱们接着聊。")
                        userText.contains("听见雨声") -> TextChatResult.Success("嗯，窗外雨点轻轻敲着玻璃呢。")
                        else -> TextChatResult.Success("收到第 $idx 句。")
                    }
                }
            }
        }

        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("test-app", it) }
        try {
        waitUntil { vm.ready }

        val (svc1, _) = vm.imageGenAccount.saveService(null, "星绘工坊", "https://img.example.test/v1", "synth-draw-v1", "sk-synth-111", verified = true)
        vm.imageGenAccount.saveService(null, "备用工坊", "https://img2.example.test/v1", "synth-draw-v2", "sk-synth-222", verified = false)
        vm.imageGenAccount.setSelectedService(svc1.id)
        vm.imageGenAccount.setRoleEnabled("wanxing", enabled = true)

        // Screenshot 1: light mode config tab 3
        val darkState = mutableStateOf(false)
        val screenMode = mutableStateOf("config")
        ui.setContent {
            LianxuTheme(dark = darkState.value) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                    when (screenMode.value) {
                        "config" -> ModelConfigScreen(onBack = {}, initialTab = 3, imageGenAccount = vm.imageGenAccount)
                        else -> Lianxu(vm)
                    }
                }
            }
        }
        ui.onNodeWithText("星绘工坊").assertIsDisplayed()
        shot("v250p1-config-light")

        // Switch to chat with wanxing
        ui.runOnIdle { vm.open("chat", "wanxing"); screenMode.value = "app" }
        waitUntil { vm.page == "chat" && vm.activeId == "wanxing" }

        // Round 1: triggers generate_image -> text replies first -> lands in STATE_AWAITING_CONFIRM (zero auto POST!)
        ui.runOnIdle { assertTrue(vm.send("帮我画一只雨夜窗台的橘猫吧")) }
        waitUntil(20_000L) {
            vm.messages.any { !it.mine && it.text.contains("先帮你画着") } &&
                vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.isAwaitingConfirm }
        }
        assertEquals("Zero network POST before explicit confirmation", 0, httpLog.size)
        ui.onNodeWithTag("image-gen-confirm-dialog").assertIsDisplayed()
        ui.onNodeWithTag("image-gen-confirm-start").performClick()
        waitUntil(10_000L) { pollHits.get() >= 1 }

        // Round 2 while 202 is STILL blocked: proves non-blocking chat-while-drawing!
        ui.runOnIdle { assertTrue(vm.send("现在能听见雨声吗？")) }
        waitUntil(15_000L) { vm.messages.any { !it.mine && it.text.contains("敲着玻璃") } }
        assertTrue("202 job must still be running during round 2", vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { !it.isTerminal })
        // Screenshot 3: chat with async drawing capsule (light)
        shot("v250p1-chat-drawing-light")

        // Complete 202 async job
        allowFinish.complete(Unit)
        waitUntil(20_000L) {
            vm.messages.any { !it.mine && it.image != null } &&
                vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().isEmpty()
        }
        val photoMsg = vm.messages.first { !it.mine && it.image != null }
        assertEquals("", photoMsg.text)
        assertNotNull(photoMsg.image)

        // Screenshot 4: dark mode chat showing committed assistant photo bubble
        ui.runOnIdle { darkState.value = true }
        ui.onNodeWithTag("message-${photoMsg.id}").assertIsDisplayed()
        shot("v250p1-chat-photo-dark")

        // Unbound role must NOT expose generate_image
        ui.runOnIdle { vm.open("chat", "linjian") }
        waitUntil { vm.page == "chat" && vm.activeId == "linjian" }
        ui.runOnIdle { assertTrue(vm.send("林间你好")) }
        waitUntil(15_000L) { vm.messages.any { it.friendId == "linjian" && !it.mine } }
        assertEquals(false, offeredToolsByRole.first { it.first.contains("林间你好") }.second)
        assertEquals(true, offeredToolsByRole.first { it.first.contains("画一只") }.second)

        // Prompt projection of assistant image must be text-only with empty imageRefs
        val descStored = runBlocking { vm.processing.read { db -> ImageGenPrefs.readDesc(db, photoMsg.id) } }
        assertTrue(descStored.contains("雨夜窗台"))
        val built = CompanionPrompt.build(
            friend = vm.friends.first { it.id == "wanxing" },
            prompts = RolePrompts(characterDefinition = "晚星"),
            recent = vm.messages.filter { it.friendId == "wanxing" },
            input = "好看！",
            assistantImageDescs = mapOf(photoMsg.id to descStored),
        ) as PromptBuild.Ready
        assertTrue(built.request.messages.filter { it.role == "assistant" }.all { it.imageRefs.isEmpty() })
        assertTrue(built.request.messages.any { it.role == "assistant" && it.content.contains("[发送了图片：$descStored]") })

        // Quoting assistant photo must NOT crash or attach assistant image
        val store = Store(context, isolated.database)
        try {
            runBlocking {
                val quoteTurn = ChatLedger(store).begin("wanxing", "这张真可爱", "fixture", quote = ChatReplyQuote(photoMsg.id, false, "[图片]", "image"))
                val cfg = ModelVault(context, isolated.namespace).list().first()
                var capturedQuotedReq: TextChatRequest? = null
                val captureClient = object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        capturedQuotedReq = request
                        return TextChatResult.Success("谢谢夸奖")
                    }
                }
                val route = ChatImageRoute(store, ModelVault(context, isolated.namespace), captureClient, quoteTurn, cfg, AppMutationGate.dataEpoch()) { true }
                val prep = route.complete(cfg, "synthetic-key-only", TextChatRequest(listOf(WireMessage("user", "这张真可爱"))))
                assertTrue(prep is TextChatResult.Success)
                assertTrue(capturedQuotedReq!!.messages.all { it.imageRefs.isEmpty() && it.images.isEmpty() })

                // Backup export excludes local image-gen config/jobs and keeps assistant image + desc
                val backup = BackupRepository(store, ModelVault(context, isolated.namespace))
                val export = backup.export(null, includeKeys = false)
                try {
                    val rootStr = export.root.toString()
                    assertFalse(rootStr.contains(ImageGenPrefs.SERVICES_KEY))
                    assertFalse(rootStr.contains(ImageGenPrefs.PURPOSE_SERVICE_KEY))
                    assertFalse(rootStr.contains(ImageGenPrefs.ROLE_PREFIX))
                    assertFalse(rootStr.contains(ImageGenPrefs.JOB_PREFIX))
                    assertTrue(rootStr.contains(ImageGenPrefs.SOURCE_PREFIX))
                    assertTrue(rootStr.contains(ImageGenPrefs.DESC_PREFIX))

                    // ADD restore into a fresh DB
                    val addDb = "v250-add-${System.nanoTime()}.db"
                    val addStore = Store(context, addDb)
                    try {
                        val addBackup = BackupRepository(addStore, ModelVault(context, "add-${System.nanoTime()}"))
                        val addedIds = BackupArchive.Package(export.root, export.files, "digest-add").use { pkg ->
                            val plan = addBackup.preview(pkg, "ADD")
                            addBackup.commit(plan, confirmed = true)
                        }
                        val restoredPhoto = addedIds.flatMap { addStore.messagesFor(it) }.firstOrNull { !it.mine && it.image != null }
                        assertNotNull("ADD restore must preserve assistant photo", restoredPhoto)
                        assertTrue(ImageGenPrefs.readDesc(addStore.readableDatabase, restoredPhoto!!.id).contains("雨夜窗台"))
                        assertTrue(ImageGenPrefs.readServices(addStore.readableDatabase).isEmpty())
                    } finally {
                        addStore.close(); context.deleteDatabase(addDb)
                    }

                    // REPLACE restore into a fresh DB (fresh export so ZipBackupAssets workspace isn't closed)
                    val repDb = "v250-rep-${System.nanoTime()}.db"
                    val repStore = Store(context, repDb)
                    val exportRep = backup.export(null, includeKeys = false)
                    val repBackup = BackupRepository(repStore, ModelVault(context, "rep-${System.nanoTime()}", repStore))
                    try {
                        val repIds = BackupArchive.Package(exportRep.root, exportRep.files, "digest-rep").use { pkg ->
                            val plan = repBackup.preview(pkg, "REPLACE")
                            repBackup.commit(plan, confirmed = true)
                        }
                        val restoredPhoto = repIds.flatMap { repStore.messagesFor(it) }.firstOrNull { !it.mine && it.image != null }
                        assertNotNull("REPLACE restore must preserve assistant photo", restoredPhoto)
                        assertTrue(ImageGenPrefs.readDesc(repStore.readableDatabase, restoredPhoto!!.id).contains("雨夜窗台"))
                        assertTrue(ImageGenPrefs.readServices(repStore.readableDatabase).isEmpty())
                        assertTrue(ImageGenJobs.listAll(repStore.readableDatabase).isEmpty())
                    } finally {
                        exportRep.close(); repStore.close(); context.deleteDatabase(repDb)
                    }
                } finally {
                    export.close()
                }

                // Delete assistant photo cleans chat_images, role_assets, and desc metadata
                val oldPath = photoMsg.image!!.path
                val sc = SourceChanges(ProcessingRepository(store))
                val delPlan = sc.previewChatDeletion("wanxing", setOf(photoMsg.id))
                sc.confirmChatDeletion(delPlan, deleteMemories = false)
                assertNull(ChatImages.ref(store.readableDatabase, photoMsg.id))
                val assetGone = store.readableDatabase.rawQuery("SELECT 1 FROM role_assets WHERE friend_id=? AND path=?", arrayOf("wanxing", oldPath)).use { !it.moveToFirst() }
                assertTrue(assetGone)
                assertEquals("", ImageGenPrefs.readDesc(store.readableDatabase, photoMsg.id))
                assertNull(ImageGenPrefs.readSource(store.readableDatabase, photoMsg.id))
            }
        } finally {
            store.close()
        }
        } finally {
            val pv = vm.chatPreview
            val bubbleBounds = pv?.let { runCatching { ui.onNodeWithTag("bubble-draft-${it.turnId}-${vm.turns.firstOrNull { t -> t.id == it.turnId }?.attempt}-0", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow }.getOrElse { e -> e.message } }
            val dbRows = runCatching { Store(context, isolated.database).use { s -> s.readableDatabase.rawQuery("SELECT id,state,assistant_message_id,error_code FROM chat_turns", null).use { c -> buildList { while (c.moveToNext()) add("${c.getString(0)}:${c.getString(1)}:${if (c.isNull(2)) "null" else c.getLong(2)}:${if (c.isNull(3)) "null" else c.getString(3)}") } } } }.getOrElse { listOf(it.toString()) }
            val diag = "page=${vm.page} active=${vm.activeId} reading=${vm.isReadingChat("wanxing")} lc=${vm.chatHostLifecycle?.currentState} replying=${vm.isReplying("wanxing")} bubbleBounds=$bubbleBounds dbTurns=$dbRows preview=${pv?.let { "turn=${it.turnId} phase=${it.phase} vis=${it.visible} bubbles=${it.bubbles.size} gen=${it.responseGen} ord=${it.ordered} text=${it.text.take(20)}" }} err=${vm.error} msgs=${vm.messages.map { "${it.id}:${it.mine}:${it.text.take(20)}:img=${it.image != null}" }} jobs=${vm.imageGenRuntime.jobsByRole.value} offered=$offeredToolsByRole http=$httpLog"
            android.util.Log.e("V250TEST", diag)
            if (vm.messages.none { !it.mine }) runCatching { shot("v250p1-debug-stuck") }
            vm.cancelChat("wanxing")
            vm.cancelChat("linjian")
            vm.imageGenRuntime.stop()
            ui.runOnIdle { vmStore.clear() }
            SystemClock.sleep(300)
        }
    }

    @Test fun cancelDeleteRoleKeyRotationAndColdStartRecoveryBlockLateWrites() = runBlocking {
        val png = syntheticPngBytes()
        val b64 = Base64.getEncoder().encodeToString(png)
        val jobPath = "/v1/images/jobs/job_aaaa1111bbbb2222cccc3333"
        val deleteCalled = CompletableDeferred<Unit>()
        val releasePoll = CompletableDeferred<Unit>()
        val pollStarted = CompletableDeferred<Unit>()

        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            when {
                url.path.endsWith("/images/generations") -> FakeConn(
                    url, 202, """{"poll_url":"$jobPath"}""".toByteArray(),
                )
                url.path == jobPath -> object : HttpsURLConnection(url) {
                    private var m = "GET"
                    override fun setRequestMethod(method: String?) { super.setRequestMethod(method); m = method ?: "GET" }
                    override fun setRequestProperty(key: String?, value: String?) {}
                    override fun getResponseCode(): Int {
                        if (m == "DELETE") { deleteCalled.complete(Unit); return 200 }
                        pollStarted.complete(Unit)
                        runBlocking { releasePoll.await() }
                        return 200
                    }
                    override fun getInputStream(): InputStream =
                        ByteArrayInputStream("""{"status":"completed","result":{"data":[{"b64_json":"$b64"}]}}""".toByteArray())
                    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "fixture"
                    override fun getLocalCertificates() = null
                    override fun getServerCertificates() = emptyArray<Certificate>()
                }
                else -> FakeConn(url, 404, ByteArray(0))
            }
        }

        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val runtime = ImageGenRuntime(store, account, client = ImageGenClient(pollIntervalMs = 0L))
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth-draw", "sk-initial-1")
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", enabled = true)

            // 1. Cancel sends DELETE and blocks late write
            val ledger = ChatLedger(store)
            val t1 = ledger.begin("wanxing", "画海边", "fixture")
            ledger.finish(t1.id, t1.attempt, "马上画")
            val resolved1 = account.resolveForRole("wanxing")!!
            val j1 = ImageGenJobs.enqueueInTx(store.writableDatabase, t1, 1L, resolved1, ImageGenIntent("c1", "海边", "portrait"))
            runtime.submit(j1)
            pollStarted.await()
            runtime.cancel(j1.jobId)
            kotlinx.coroutines.withTimeout(5000L) { deleteCalled.await() }
            releasePoll.complete(Unit)
            SystemClock.sleep(300)
            assertTrue(store.messagesFor("wanxing").none { !it.mine && it.image != null })

            // 2. Key rotation invalidates in-flight job revision/keyGen AND keeps role binding usable for new turns
            val t2 = ledger.begin("wanxing", "画灯塔", "fixture")
            ledger.finish(t2.id, t2.attempt, "好")
            val resolved2 = account.resolveForRole("wanxing")!!
            val j2 = ImageGenJobs.enqueueInTx(store.writableDatabase, t2, 1L, resolved2, ImageGenIntent("c2", "灯塔", "portrait"))
            val (svcRotated, changed) = account.saveService(svc.id, "星绘", "https://img.example.test/v1", "synth-draw-v2", "sk-rotated-2")
            assertTrue(changed)
            assertTrue(svcRotated.keyGen != svc.keyGen)
            assertEquals(ImageGenJob.STATE_CANCELLED, ImageGenJobs.read(store.readableDatabase, j2.jobId)?.state)
            val resolvedAfterEdit = account.resolveForRole("wanxing")
            assertNotNull("Role binding must stay valid after editing service model/key", resolvedAfterEdit)
            assertEquals(svcRotated.revision, resolvedAfterEdit!!.binding.serviceRevision)
            assertEquals("synth-draw-v2", resolvedAfterEdit.service.modelId)

            // 2b. Source invalidation + syncCancelled immediately cancels active job and emits DELETE
            val syncDeleteCalled = CompletableDeferred<Unit>()
            val syncPollStarted = CompletableDeferred<Unit>()
            val syncRelease = CompletableDeferred<Unit>()
            val syncPath = "/v1/images/jobs/job_bbbb2222cccc3333dddd4444"
            AppServices.imageGenConnections = HttpsConnectionFactory { url ->
                when {
                    url.path.endsWith("/images/generations") -> FakeConn(url, 202, """{"poll_url":"$syncPath"}""".toByteArray())
                    url.path == syncPath -> object : HttpsURLConnection(url) {
                        private var verb = "GET"
                        override fun setRequestMethod(method: String?) { super.setRequestMethod(method); verb = method ?: "GET" }
                        override fun setRequestProperty(key: String?, value: String?) {}
                        override fun getResponseCode(): Int {
                            if (verb == "DELETE") { syncDeleteCalled.complete(Unit); return 200 }
                            syncPollStarted.complete(Unit)
                            runBlocking { syncRelease.await() }
                            return 200
                        }
                        override fun getInputStream(): InputStream = ByteArrayInputStream("""{"status":"running"}""".toByteArray())
                        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                        override fun connect() {}
                        override fun disconnect() {}
                        override fun usingProxy() = false
                        override fun getCipherSuite() = "fixture"
                        override fun getLocalCertificates() = null
                        override fun getServerCertificates() = emptyArray<Certificate>()
                    }
                    else -> FakeConn(url, 404, ByteArray(0))
                }
            }
            val runtimeSync = ImageGenRuntime(store, account, client = ImageGenClient(pollIntervalMs = 0L))
            val tSync = ledger.begin("wanxing", "画森林", "fixture")
            ledger.finish(tSync.id, tSync.attempt, "画着呢")
            val jSync = ImageGenJobs.enqueueInTx(store.writableDatabase, tSync, 1L, account.resolveForRole("wanxing")!!, ImageGenIntent("c-sync", "森林", "square"))
            runtimeSync.submit(jSync)
            kotlinx.coroutines.withTimeout(5000L) { syncPollStarted.await() }
            ImageGenJobs.invalidateBySource(store.writableDatabase, "wanxing", setOf(tSync.userMessageId))
            runtimeSync.syncCancelled()
            kotlinx.coroutines.withTimeout(5000L) { syncDeleteCalled.await() }
            syncRelease.complete(Unit)
            SystemClock.sleep(150)
            assertTrue(runtimeSync.jobsByRole.value["wanxing"].orEmpty().none { it.jobId == jSync.jobId })
            runtimeSync.stop()

            // 3. Cold-start recovery marks unfinished job failed without retrying
            val t3 = ledger.begin("wanxing", "画星空", "fixture")
            ledger.finish(t3.id, t3.attempt, "画啦")
            ImageGenJobs.write(
                store.writableDatabase,
                j2.copy(jobId = "cold-1", sourceTurnId = t3.id, state = ImageGenJob.STATE_RUNNING),
            )
            val recovered = ImageGenJobs.recoverInterrupted(store.writableDatabase)
            assertEquals(1, recovered.size)
            assertEquals(ImageGenJob.STATE_FAILED, recovered.single().state)
            assertEquals("画图已中断", recovered.single().errorText)

            // 4. Delete role invalidates role binding & removes all role jobs (including in-flight/failed)
            account.setRoleEnabled("linjian", enabled = true)
            val t4 = ledger.begin("linjian", "画竹林", "fixture")
            ledger.finish(t4.id, t4.attempt, "嗯")
            val j4 = ImageGenJobs.enqueueInTx(store.writableDatabase, t4, 1L, account.resolveForRole("linjian")!!, ImageGenIntent("c4", "竹林", "square"))
            val backup = BackupRepository(store, ModelVault(context, isolated.namespace))
            backup.deleteRole(backup.previewRoleDeletion("linjian"), confirmed = true)
            assertNull(ImageGenJobs.read(store.readableDatabase, j4.jobId))
            assertFalse(ImageGenPrefs.readRoleBinding(store.readableDatabase, "linjian").enabled)

            runtime.stop()
        } finally {
            store.close()
        }
    }

    @Test fun retryFailedImageGenUsesLatestConfigSkipsDeletedSourceAndRendersCapsule() {
        val png = syntheticPngBytes()
        val b64 = Base64.getEncoder().encodeToString(png)
        val postBodies = CopyOnWriteArrayList<String>()
        val postAuths = CopyOnWriteArrayList<String>()
        val postCount = AtomicInteger(0)
        AppServices.imageGenDns = { listOf(java.net.InetAddress.getByName("93.184.216.34")) }
        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            if (url.path.endsWith("/images/generations")) {
                object : HttpsURLConnection(url) {
                    private val bodyOut = ByteArrayOutputStream()
                    private var auth = ""
                    override fun setRequestProperty(key: String?, value: String?) {
                        if (key.equals("Authorization", ignoreCase = true)) auth = value.orEmpty()
                    }
                    override fun getOutputStream(): OutputStream = bodyOut
                    override fun getResponseCode(): Int {
                        val n = postCount.incrementAndGet()
                        postBodies += bodyOut.toString(Charsets.UTF_8.name())
                        postAuths += auth
                        return if (n == 1) 500 else 200
                    }
                    override fun getInputStream(): InputStream = ByteArrayInputStream(
                        """{"data":[{"b64_json":"$b64"}]}""".toByteArray(),
                    )
                    override fun getErrorStream(): InputStream = ByteArrayInputStream(
                        """{"error":{"message":"服务暂时繁忙"}}""".toByteArray(),
                    )
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "fixture"
                    override fun getLocalCertificates() = null
                    override fun getServerCertificates() = emptyArray<Certificate>()
                }
            } else {
                FakeConn(url, 404, ByteArray(0))
            }
        }
        val prevClient = AppServices.createTextClient
        AppServices.createTextClient = {
            object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    syntheticCompanionStage(request)?.let { return it }
                    val userText = request.latestUserText()
                    if (userText.contains("雨夜台灯") && request.messages.none { it.role == "tool" && it.name == ImageGenJobs.TOOL_NAME }) {
                        return TextChatResult.Success(
                            text = "",
                            toolCalls = listOf(
                                ChatToolCall(
                                    id = "call-img-retry",
                                    name = ImageGenJobs.TOOL_NAME,
                                    arguments = """{"prompt":"雨夜暖黄台灯","aspect":"landscape"}""",
                                ),
                            ),
                        )
                    }
                    return TextChatResult.Success("好呀，我先帮你画这盏台灯。")
                }
            }
        }

        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("retry-test", it) }
        try {
            waitUntil { vm.ready }
            val (svc, _) = vm.imageGenAccount.saveService(null, "星绘工坊", "https://img.example.test/v1", "synth-draw-v1", "sk-old-1", verified = true)
            vm.imageGenAccount.setSelectedService(svc.id)
            vm.imageGenAccount.setRoleEnabled("wanxing", enabled = true)

            val darkState = mutableStateOf(false)
            ui.setContent {
                LianxuTheme(dark = darkState.value) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        Lianxu(vm)
                    }
                }
            }
            ui.runOnIdle { vm.open("chat", "wanxing") }
            waitUntil { vm.page == "chat" && vm.activeId == "wanxing" }
            ui.runOnIdle { assertTrue(vm.send("帮我画一盏雨夜台灯")) }

            waitUntil(20_000L) {
                vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.isAwaitingConfirm }
            }
            assertEquals("Zero network POST before explicit confirmation", 0, postCount.get())
            ui.onNodeWithTag("image-gen-confirm-start").performClick()

            waitUntil(20_000L) {
                vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.state == ImageGenJob.STATE_FAILED }
            }
            val failedJob = vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().first { it.state == ImageGenJob.STATE_FAILED }
            assertEquals(1, postCount.get())
            ui.onNodeWithTag("image-gen-failed-${failedJob.jobId}").assertIsDisplayed()
            ui.onNodeWithTag("image-gen-retry-${failedJob.jobId}").assertIsDisplayed()
            ui.onNodeWithTag("image-gen-dismiss-${failedJob.jobId}").assertIsDisplayed()
            shot("v250p1-image-retry-light")

            // Update service model & API key before retrying -> retry returns to confirm dialog using latest active config.
            vm.imageGenAccount.saveService(svc.id, "星绘工坊", "https://img.example.test/v1", "synth-draw-v2", "sk-new-2", verified = true)
            ui.onNodeWithTag("image-gen-retry-${failedJob.jobId}").performClick()
            waitUntil(10_000L) {
                vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == failedJob.jobId && it.isAwaitingConfirm }
            }
            assertEquals("Retry must reopen confirm dialog before posting", 1, postCount.get())
            ui.onNodeWithTag("image-gen-confirm-start").performClick()
            // Rapid duplicate confirm call while in flight must be ignored (no duplicate paid request).
            vm.imageGenRuntime.confirmAndStart(failedJob.jobId, "雨夜暖黄台灯", "", 1, emptyList())

            waitUntil(20_000L) {
                vm.messages.any { !it.mine && it.image != null } &&
                    vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().isEmpty()
            }
            assertEquals(2, postCount.get())
            val retryJson = JSONObject(postBodies[1])
            assertEquals("雨夜暖黄台灯", retryJson.getString("prompt"))
            assertFalse("Blank default size must be omitted", retryJson.has("size"))
            assertEquals("synth-draw-v2", retryJson.getString("model"))
            assertEquals("Bearer sk-new-2", postAuths[1])

            // Deleted source message -> retry drops stale failed job without emitting any HTTP call.
            val store = Store(context, isolated.database)
            try {
                val ledger = ChatLedger(store)
                val tDel = runBlocking {
                    ledger.begin("wanxing", "画远山", "fixture").also { ledger.finish(it.id, it.attempt, "嗯") }
                }
                val resolved = vm.imageGenAccount.resolveForRole("wanxing")!!
                val staleJob = ImageGenJobs.enqueueInTx(store.writableDatabase, tDel, 1L, resolved, ImageGenIntent("c-del", "远山", "square"))
                ImageGenJobs.write(store.writableDatabase, staleJob.copy(state = ImageGenJob.STATE_FAILED, errorText = "网络断开"))
                store.writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO message_state(message_id, revision, deleted) VALUES(?, 2, 1)",
                    arrayOf(tDel.userMessageId),
                )
                vm.imageGenRuntime.refresh()
                waitUntil(5_000L) { vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == staleJob.jobId } }
                val countBefore = postCount.get()
                vm.imageGenRuntime.retry(staleJob.jobId)
                waitUntil(5_000L) {
                    ImageGenJobs.read(store.readableDatabase, staleJob.jobId) == null &&
                        vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().none { it.jobId == staleJob.jobId }
                }
                assertEquals(countBefore, postCount.get())
            } finally {
                store.close()
            }
        } finally {
            vmStore.clear()
            AppServices.createTextClient = prevClient
        }
    }

    @Test fun purposeSelectionImageGenLightDarkAndViewerGestures() {
        val store = Store(context, isolated.database)
        val png = syntheticPngBytes()
        val sampleFile = File(context.cacheDir, "v250p6-viewer-sample.png").apply { writeBytes(png) }
        val sampleRef = ChatImageRef("wanxing", 999L, "chat-images/sample/original.png", "image/png", "a".repeat(64), 240, 320)
        try {
            val account = ImageGenAccount(context, store)
            val (svc1, _) = account.saveService(null, "星绘工坊", "https://img.example.test/v1", "synth-draw-v1", "sk-1", verified = true)
            // Legacy enabled role binding acts as fallback only BEFORE PURPOSE_SERVICE_KEY is ever written.
            ImageGenPrefs.writeRoleBinding(store.writableDatabase, "wanxing", RoleImageGenBinding(enabled = true, serviceId = svc1.id, serviceRevision = svc1.revision))
            assertEquals(svc1.id, account.selectedServiceId())
            // Explicitly clearing writes PURPOSE_SERVICE_KEY="" and stops legacy fallback.
            account.setSelectedService("")
            assertEquals("", account.selectedServiceId())

            val darkState = mutableStateOf(false)
            val showViewer = mutableStateOf(false)
            val savedHits = AtomicInteger(0)
            ui.setContent {
                LianxuTheme(dark = darkState.value) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                        if (showViewer.value) {
                            ChatMediaViewer(
                                ChatMediaPreview(ImageSource(sampleFile), "image/png", sampleRef),
                                onClose = { showViewer.value = false },
                                onSave = { _, done -> savedHits.incrementAndGet(); done("已保存到相册") },
                            )
                        } else {
                            ModelConfigScreen(
                                onBack = {},
                                startAtPurposes = true,
                                imageGenAccount = account,
                            )
                        }
                    }
                }
            }
            ui.waitUntil(10_000L) { ui.onAllNodesWithTag("purpose-select-image_gen").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("purpose-select-image_gen").assertIsDisplayed()
            ui.onNodeWithTag("purpose-select-image_gen").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("purpose-option-image_gen-${svc1.id}").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("purpose-option-image_gen-${svc1.id}").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("purpose-dot-image_gen", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(svc1.id, account.selectedServiceId())
            shot("v250p6-purpose-image-light")

            ui.runOnIdle { darkState.value = true }
            ui.onNodeWithTag("purpose-dot-image_gen", useUnmergedTree = true).assertIsDisplayed()
            shot("v250p6-purpose-image-dark")

            // Clear via sheet and confirm delete cleans selection.
            ui.onNodeWithTag("purpose-select-image_gen").performClick()
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("purpose-clear-image_gen").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("purpose-clear-image_gen").performClick()
            ui.waitUntil(5_000L) { account.selectedServiceId().isEmpty() }
            account.setSelectedService(svc1.id)
            account.deleteService(svc1.id)
            assertEquals("", account.selectedServiceId())

            // Fullscreen viewer: pure black, no close button, save toast stays open, double-tap zooms/resets, single tap closes.
            ui.runOnIdle { darkState.value = false; showViewer.value = true }
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("image-viewer").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("image-viewer-close").assertDoesNotExist()
            ui.onNodeWithTag("image-viewer-save").assertIsDisplayed()
            shot("v250p6-viewer-fullscreen")

            ui.onNodeWithTag("image-viewer-save").performClick()
            ui.waitUntil(5_000L) { savedHits.get() == 1 && ui.onAllNodesWithTag("image-viewer-toast").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("image-viewer").assertIsDisplayed()

            ui.onNodeWithTag("image-viewer").performTouchInput { doubleClick(center) }
            SystemClock.sleep(350)
            ui.onNodeWithTag("image-viewer").assertIsDisplayed()
            ui.onNodeWithTag("image-viewer").performTouchInput { doubleClick(center) }
            SystemClock.sleep(350)
            ui.onNodeWithTag("image-viewer").assertIsDisplayed()

            ui.onNodeWithTag("image-viewer").performTouchInput { click(center) }
            ui.waitUntil(5_000L) { ui.onAllNodesWithTag("image-viewer").fetchSemanticsNodes().isEmpty() }
            assertFalse(showViewer.value)
        } finally {
            sampleFile.delete()
            store.close()
        }
    }

    @Test fun assistantImageInspectAuxRetryBarrierSourceClearAndConcurrency() = runBlocking {
        val png = syntheticPngBytes()
        val b64 = Base64.getEncoder().encodeToString(png)
        val store = Store(context, isolated.database)
        val vault = ModelVault(context, isolated.namespace, store)
        try {
            val account = ImageGenAccount(context, store)
            val ledger = ChatLedger(store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth-draw", "sk-1", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", enabled = true)
            val chatCfg = vault.list().first()

            // Helper to insert a committed standalone assistant image via ImageGenRuntime with concurrent PENDING wait check.
            val t0 = ledger.begin("wanxing", "给我画一只橘猫", "fixture")
            ledger.finish(t0.id, t0.attempt, "好呀")
            val resolved0 = account.resolveForRole("wanxing")!!
            val j0 = ImageGenJobs.enqueueInTx(store.writableDatabase, t0, 1L, resolved0, ImageGenIntent("c0", "橘猫趴在窗台", "portrait"))

            // Start a concurrent PENDING turn and confirm waitAndDeliver does NOT bump dataEpoch while waiting.
            val tPending = ledger.begin("wanxing", "等会再聊呀", "fixture")
            val epochBeforeWait = AppMutationGate.dataEpoch()
            AppServices.imageGenDns = { listOf(java.net.InetAddress.getByName("93.184.216.34")) }
            AppServices.imageGenConnections = HttpsConnectionFactory { url ->
                if (url.path.endsWith("/images/generations")) FakeConn(url, 200, """{"data":[{"b64_json":"$b64"}]}""".toByteArray())
                else FakeConn(url, 404, ByteArray(0))
            }
            val rt = ImageGenRuntime(store, account, client = ImageGenClient(pollIntervalMs = 0L))
            try {
                rt.submit(j0)
                SystemClock.sleep(500)
                // Must still be waiting (no assistant image yet) and dataEpoch MUST NOT have bumped.
                assertEquals(epochBeforeWait, AppMutationGate.dataEpoch())
                assertTrue(store.messagesFor("wanxing").none { !it.mine && it.image != null })
                // Finish pending turn cleanly (would fail with SOURCE_CHANGED if waitAndDeliver had used writeData!).
                assertTrue(ledger.finish(tPending.id, tPending.attempt, "好呀，慢慢等"))
                val deadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < deadline && store.messagesFor("wanxing").none { !it.mine && it.image != null }) {
                    SystemClock.sleep(80)
                }
                val imgMsg = store.messagesFor("wanxing").first { !it.mine && it.image != null }
                assertEquals(t0.userMessageId to 1L, ImageGenPrefs.readSource(store.readableDatabase, imgMsg.id))

                // 1. Real ChatLedger.completedWithOrphans + context includes standalone assistant image & desc.
                val t1 = ledger.begin("wanxing", "看看这张图", "fixture")
                val ctx1 = ledger.context(t1.id)
                assertTrue(ctx1.recent.any { it.id == imgMsg.id && it.image != null })
                assertEquals("橘猫趴在窗台", ctx1.assistantImageDescs[imgMsg.id])
                val built1 = CompanionPrompt.build(ctx1.friend, RolePrompts(characterDefinition = "晚星"), ctx1.recent, ctx1.input, assistantImageDescs = ctx1.assistantImageDescs) as PromptBuild.Ready

                // Direct mode Turn 1 attaches optional inspect image on last user message (once across hops).
                val sent1 = CopyOnWriteArrayList<TextChatRequest>()
                val client1 = object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        sent1 += request
                        return TextChatResult.Success("哇，橘猫很可爱")
                    }
                }
                val route1 = ChatImageRoute(store, vault, client1, t1, chatCfg, AppMutationGate.dataEpoch()) { true }
                assertTrue(route1.complete(chatCfg, "synthetic-key-only", built1.request) is TextChatResult.Success)
                assertTrue(route1.complete(chatCfg, "synthetic-key-only", built1.request) is TextChatResult.Success)
                assertEquals(1, sent1[0].messages.last { it.role == "user" }.images.size)
                assertEquals(AssistantImageInspect.DIRECT_IMAGE_DESC, sent1[0].messages.last { it.role == "user" }.images.single().description)
                assertTrue(sent1[1].messages.last { it.role == "user" }.images.isEmpty())

                // Complete Turn 1 -> Turn 2 must NOT re-send pixels, only text placeholder.
                ledger.finish(t1.id, t1.attempt, "哇，橘猫很可爱")
                val t2 = ledger.begin("wanxing", "接着聊", "fixture")
                val ctx2 = ledger.context(t2.id)
                val built2 = CompanionPrompt.build(ctx2.friend, RolePrompts(characterDefinition = "晚星"), ctx2.recent, ctx2.input, assistantImageDescs = ctx2.assistantImageDescs) as PromptBuild.Ready
                val sent2 = CopyOnWriteArrayList<TextChatRequest>()
                val route2 = ChatImageRoute(store, vault, object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        sent2 += request
                        return TextChatResult.Success("好的呀")
                    }
                }, t2, chatCfg, AppMutationGate.dataEpoch()) { true }
                assertTrue(route2.complete(chatCfg, "synthetic-key-only", built2.request) is TextChatResult.Success)
                assertTrue(sent2.single().messages.all { it.images.isEmpty() })
                assertTrue(sent2.single().messages.any { it.role == "assistant" && it.content.contains("[发送了图片：橘猫趴在窗台]") })

                // Soft-delete Turn 1 -> Turn 3 must keep Turn 1 as barrier (never revive imgMsg).
                ledger.finish(t2.id, t2.attempt, "好的呀")
                val t1Row = store.readableDatabase.rawQuery("SELECT user_message_id, assistant_message_id FROM chat_turns WHERE id=?", arrayOf(t1.id)).use {
                    it.moveToFirst(); it.getLong(0) to it.getLong(1)
                }
                val t2Row = store.readableDatabase.rawQuery("SELECT user_message_id, assistant_message_id FROM chat_turns WHERE id=?", arrayOf(t2.id)).use {
                    it.moveToFirst(); it.getLong(0) to it.getLong(1)
                }
                for (delId in listOf(t1Row.first, t1Row.second, t2Row.first, t2Row.second)) {
                    store.writableDatabase.execSQL("INSERT OR REPLACE INTO message_state(message_id, revision, deleted) VALUES(?, 2, 1)", arrayOf(delId))
                }
                val t3 = ledger.begin("wanxing", "现在呢", "fixture")
                val ctx3 = ledger.context(t3.id)
                val built3 = CompanionPrompt.build(ctx3.friend, RolePrompts(characterDefinition = "晚星"), ctx3.recent, ctx3.input, assistantImageDescs = ctx3.assistantImageDescs) as PromptBuild.Ready
                val sent3 = CopyOnWriteArrayList<TextChatRequest>()
                val route3 = ChatImageRoute(store, vault, object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        sent3 += request
                        return TextChatResult.Success("嗯嗯")
                    }
                }, t3, chatCfg, AppMutationGate.dataEpoch()) { true }
                assertTrue(route3.complete(chatCfg, "synthetic-key-only", built3.request) is TextChatResult.Success)
                assertTrue(sent3.single().messages.all { it.images.isEmpty() })
                ledger.finish(t3.id, t3.attempt, "嗯嗯")

                // Fresh standalone image for plain-text 400 retry + aux vision mode + source-clear check.
                val tFresh = ledger.begin("wanxing", "再画一张海边", "fixture")
                ledger.finish(tFresh.id, tFresh.attempt, "好哒")
                val jFresh = ImageGenJobs.enqueueInTx(store.writableDatabase, tFresh, 1L, account.resolveForRole("wanxing")!!, ImageGenIntent("c-fresh", "日落海边", "landscape"))
                rt.submit(jFresh)
                val imgDeadline = System.currentTimeMillis() + 10_000L
                while (System.currentTimeMillis() < imgDeadline && store.messagesFor("wanxing").count { !it.mine && it.image != null } < 2) {
                    SystemClock.sleep(80)
                }
                val freshImg = store.messagesFor("wanxing").last { !it.mine && it.image != null }

                // Plain-text 400 rejection retries ONCE without optional image.
                val t400 = ledger.begin("wanxing", "好看吗", "fixture")
                val ctx400 = ledger.context(t400.id)
                val built400 = CompanionPrompt.build(ctx400.friend, RolePrompts(characterDefinition = "晚星"), ctx400.recent, ctx400.input, assistantImageDescs = ctx400.assistantImageDescs) as PromptBuild.Ready
                val calls400 = CopyOnWriteArrayList<TextChatRequest>()
                val route400 = ChatImageRoute(store, vault, object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        calls400 += request
                        return if (calls400.size == 1) TextChatResult.Failure(ChatFailure.REJECTED, 400, "This model does not support image input")
                        else TextChatResult.Success("海边日落听着就很温柔")
                    }
                }, t400, chatCfg, AppMutationGate.dataEpoch()) { true }
                assertTrue(route400.complete(chatCfg, "synthetic-key-only", built400.request) is TextChatResult.Success)
                assertEquals(2, calls400.size)
                assertEquals(1, calls400[0].messages.last { it.role == "user" }.images.size)
                assertTrue(calls400[1].messages.last { it.role == "user" }.images.isEmpty())

                // Auxiliary vision mode runs once on hop 1 and does NOT write image_observations.
                val auxCfg = chatCfg.copy(id = "aux-v", name = "辅助看图", streamReplies = false)
                vault.save(auxCfg, "sk-aux-only")
                vault.setPurpose(ModelPurpose.AUX_VISION, auxCfg.id)
                ChatImages.setEnabled(store.writableDatabase, true)
                val obsBefore = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM image_observations", null).use { it.moveToFirst(); it.getInt(0) }
                val auxHits = AtomicInteger(0)
                val chatAuxReqs = CopyOnWriteArrayList<TextChatRequest>()
                val routeAux = ChatImageRoute(store, vault, object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                        if (config.id == auxCfg.id) {
                            auxHits.incrementAndGet()
                            return TextChatResult.Success("金色落日铺在海面上。")
                        }
                        chatAuxReqs += request
                        return TextChatResult.Success("收到")
                    }
                }, t400, chatCfg, AppMutationGate.dataEpoch()) { true }
                assertTrue(routeAux.complete(chatCfg, "synthetic-key-only", built400.request) is TextChatResult.Success)
                assertTrue(routeAux.complete(chatCfg, "synthetic-key-only", built400.request) is TextChatResult.Success)
                assertEquals(1, auxHits.get())
                val firstAuxUser = chatAuxReqs[0].messages.last { it.role == "user" }
                assertTrue(firstAuxUser.content.contains(AssistantImageInspect.AUX_OBS_PREFIX))
                assertTrue(firstAuxUser.content.contains("金色落日铺在海面上。"))
                assertEquals("好看吗", firstAuxUser.content.drop(firstAuxUser.sourcePrefix))
                assertFalse(chatAuxReqs[1].messages.last { it.role == "user" }.content.contains(AssistantImageInspect.AUX_OBS_PREFIX))
                val obsAfter = store.readableDatabase.rawQuery("SELECT COUNT(*) FROM image_observations", null).use { it.moveToFirst(); it.getInt(0) }
                assertEquals(obsBefore, obsAfter)

                // Deleting/clearing source user message removes desc & source link while keeping the chat image bubble row.
                ImageGenJobs.clearDescAndSourceByUserMessages(store.writableDatabase, "wanxing", setOf(tFresh.userMessageId))
                assertNotNull(ChatImages.ref(store.readableDatabase, freshImg.id))
                assertEquals("", ImageGenPrefs.readDesc(store.readableDatabase, freshImg.id))
                assertNull(ImageGenPrefs.readSource(store.readableDatabase, freshImg.id))
                val ctxCleared = ledger.context(t400.id)
                assertFalse(ctxCleared.assistantImageDescs.containsKey(freshImg.id))
                assertNull(AssistantImageInspect.findLatestCandidate(store.readableDatabase, "wanxing", t400.userMessageId, built400.request))
                ChatImages.setEnabled(store.writableDatabase, false)
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    private fun insertStandaloneAssistantImage(
        store: Store,
        friendId: String,
        sourceUserMessageId: Long,
        sourceRevision: Long,
        desc: String,
        png: ByteArray,
    ): Long {
        val db = store.writableDatabase
        val msgId = db.insertOrThrow(
            "messages",
            null,
            android.content.ContentValues().apply {
                put("friend_id", friendId)
                put("mine", 0)
                put("body", "")
                put("created", System.currentTimeMillis())
            },
        )
        PendingChatImage("image/png", png, 240, 320).use { ChatImages.put(db, friendId, msgId, it) }
        ImageGenPrefs.writeDesc(db, msgId, desc)
        ImageGenPrefs.writeSource(db, msgId, sourceUserMessageId, sourceRevision)
        return msgId
    }

    @Test fun p01DeleteUserPhotoWithObservationEvidenceKeepsBackupValid() = runBlocking {
        val png = syntheticPngBytes()
        val store = Store(context, isolated.database)
        try {
            val ledger = ChatLedger(store)
            val repo = ProcessingRepository(store)
            val t = ledger.begin("wanxing", "看看这张橘猫照片", "fixture")
            ledger.finish(t.id, t.attempt, "收到了")
            val db = store.writableDatabase
            PendingChatImage("image/png", png, 240, 320).use { ChatImages.put(db, "wanxing", t.userMessageId, it) }
            val ref = requireNotNull(ChatImages.ref(db, t.userMessageId))
            val obsBody = "窗台上的橘猫"
            val obsId = "obs-p01-keep"
            val now = db.rawQuery("SELECT created FROM messages WHERE id=?", arrayOf(t.userMessageId.toString())).use { it.moveToFirst(); it.getLong(0) }
            val turnZone = db.rawQuery("SELECT source_zone FROM chat_turns WHERE id=?", arrayOf(t.id)).use { it.moveToFirst(); it.getString(0) }
            db.insertOrThrow(
                "image_observations",
                null,
                android.content.ContentValues().apply {
                    put("id", obsId)
                    put("friend_id", "wanxing")
                    put("message_id", t.userMessageId)
                    put("question_message_id", t.userMessageId)
                    put("question_revision", 1L)
                    put("source_revision", 1L)
                    put("image_hash", ref.hash)
                    put("model_id", "aux-test")
                    put("body", obsBody)
                    put("created", now)
                },
            )
            val src = SourceRef("wanxing", t.userMessageId, 1L)
            db.beginTransaction()
            try {
                repo.saveMemory(
                    db,
                    StoredMemory(
                        id = "mem-p01-locked",
                        friendId = "wanxing",
                        category = MemoryCategory.EXPERIENCE_MEMORY,
                        text = "用户发过窗台上的橘猫照片",
                        locked = true,
                        about = MemoryAbout.USER,
                        evidence = listOf(
                            MemoryEvidence(src, "image", obsBody, obsBody, now, turnZone, ImageEvidence(src, ref.hash, obsId)),
                        ),
                    ),
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val sc = SourceChanges(repo)
            val delPlan = sc.previewChatDeletion("wanxing", setOf(t.userMessageId))
            sc.confirmChatDeletion(delPlan, deleteMemories = false)

            assertNotNull("user chat_images row must remain for locked image evidence", ChatImages.ref(db, t.userMessageId))
            val obsExists = db.rawQuery("SELECT 1 FROM image_observations WHERE id=?", arrayOf(obsId)).use { it.moveToFirst() }
            assertTrue("image_observations row must survive user image soft delete", obsExists)

            val backup = BackupRepository(store, ModelVault(context, isolated.namespace, store))
            backup.export("wanxing", includeKeys = false).close()
            backup.export(null, includeKeys = false).close()
        } finally {
            store.close()
        }
    }

    @Test fun p02AuxVisionDeletionBlocksMainChatAndStripsStaleObservation() = runBlocking {
        val png = syntheticPngBytes()
        val store = Store(context, isolated.database)
        val vault = ModelVault(context, isolated.namespace, store)
        try {
            val ledger = ChatLedger(store)
            val repo = ProcessingRepository(store)
            val sc = SourceChanges(repo)
            val chatCfg = vault.list().first()
            val auxCfg = chatCfg.copy(id = "aux-p02", name = "辅助看图", streamReplies = false)
            vault.save(auxCfg, "sk-aux-p02")
            vault.setPurpose(ModelPurpose.AUX_VISION, auxCfg.id)
            ChatImages.setEnabled(store.writableDatabase, true)

            // Subcase A: ChatImageRoute with real requireCurrent() blocks main request with SOURCE_CHANGED
            val t0 = ledger.begin("wanxing", "画一盏灯", "fixture")
            ledger.finish(t0.id, t0.attempt, "好哒")
            val imgA = insertStandaloneAssistantImage(store, "wanxing", t0.userMessageId, 1L, "暖黄台灯", png)
            val tA = ledger.begin("wanxing", "灯好看吗", "fixture")
            val ctxA = ledger.context(tA.id)
            val builtA = CompanionPrompt.build(ctxA.friend, RolePrompts(characterDefinition = "晚星"), ctxA.recent, ctxA.input, assistantImageDescs = ctxA.assistantImageDescs) as PromptBuild.Ready
            val mainCallsA = AtomicInteger(0)
            val routeA = ChatImageRoute(store, vault, object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    if (config.id == auxCfg.id) {
                        val plan = sc.previewChatDeletion("wanxing", setOf(imgA))
                        sc.confirmChatDeletion(plan, deleteMemories = false)
                        return TextChatResult.Success("一盏已撤回的台灯观察")
                    }
                    mainCallsA.incrementAndGet()
                    return TextChatResult.Success("不应该收到")
                }
            }, tA, chatCfg, AppMutationGate.dataEpoch()) { true }
            val rejected = runCatching { routeA.complete(chatCfg, "synthetic-key-only", builtA.request) }.exceptionOrNull()
            assertTrue("Expected SOURCE_CHANGED rejection, got $rejected", rejected is CompanionModelFailure && rejected.failure == ChatFailure.SOURCE_CHANGED)
            assertEquals(0, mainCallsA.get())
            ledger.finish(tA.id, tA.attempt, "取消")

            // Subcase B: Even with empty valid{}, sendAuxOrPlain re-checks candidate and strips stale observation
            val t1 = ledger.begin("wanxing", "再画月亮", "fixture")
            ledger.finish(t1.id, t1.attempt, "嗯")
            val imgB = insertStandaloneAssistantImage(store, "wanxing", t1.userMessageId, 1L, "弯弯的月亮", png)
            val refB = requireNotNull(ChatImages.ref(store.readableDatabase, imgB))
            val baseReqB = TextChatRequest(listOf(WireMessage("user", "月亮好看吗")))
            val dispatchedB = CopyOnWriteArrayList<TextChatRequest>()
            val auxClientB = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    val plan = sc.previewChatDeletion("wanxing", setOf(imgB))
                    sc.confirmChatDeletion(plan, deleteMemories = false)
                    return TextChatResult.Success("失效观察文案-P02")
                }
            }
            val resB = AssistantImageInspect.sendAuxOrPlain(
                store = store,
                vault = vault,
                delegate = auxClientB,
                friendId = "wanxing",
                chat = chatCfg,
                auxConfigId = auxCfg.id,
                candidate = refB,
                baseRequest = baseReqB,
                capacityOk = { _, _ -> true },
                valid = {},
                dispatch = { req -> dispatchedB += req; TextChatResult.Success("纯文字回复") },
            )
            assertTrue(resB is TextChatResult.Success)
            assertEquals(1, dispatchedB.size)
            assertTrue(dispatchedB.single().messages.none {
                it.content.contains(AssistantImageInspect.AUX_OBS_PREFIX) || it.content.contains("失效观察文案-P02")
            })
            ChatImages.setEnabled(store.writableDatabase, false)
        } finally {
            store.close()
        }
    }

    @Test fun p03BackupRestoreRemapsImageSourceAndDeleteTriggerClearsDesc() = runBlocking {
        val png = syntheticPngBytes()
        val store = Store(context, isolated.database)
        try {
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "帮我画雨夜窗台", "fixture")
            ledger.finish(t0.id, t0.attempt, "画好啦")
            insertStandaloneAssistantImage(store, "wanxing", t0.userMessageId, 1L, "雨夜窗台橘猫-P03", png)

            val backup = BackupRepository(store, ModelVault(context, isolated.namespace, store))
            for (mode in listOf("ADD", "REPLACE")) {
                val dbName = "v241-p03-${mode.lowercase()}-${System.nanoTime()}.db"
                val targetStore = Store(context, dbName)
                val export = backup.export(null, includeKeys = false)
                try {
                    // Seed dummy messages so restored message IDs are shifted relative to source DB.
                    val dummyRole = "dummy-shift"
                    targetStore.addConfigured(Friend(dummyRole, "占位", "偏移编号"), RolePrompts(characterDefinition = "占位"))
                    val dummyLedger = ChatLedger(targetStore)
                    repeat(3) { i ->
                        val dt = dummyLedger.begin(dummyRole, "占位-$i", "fixture")
                        dummyLedger.finish(dt.id, dt.attempt, "嗯-$i")
                    }
                    val targetBackup = BackupRepository(targetStore, ModelVault(context, "p03-$mode-${System.nanoTime()}", targetStore))
                    val restoredIds = BackupArchive.Package(export.root, export.files, "digest-p03-$mode").use { pkg ->
                        val plan = targetBackup.preview(pkg, mode)
                        targetBackup.commit(plan, confirmed = true)
                    }
                    val targetMsgs = restoredIds.flatMap { targetStore.messagesFor(it) }
                    val restoredUser = targetMsgs.first { it.mine && it.text == "帮我画雨夜窗台" }
                    val restoredImg = targetMsgs.first { !it.mine && it.image != null }
                    if (mode == "ADD") assertTrue("ADD must shift message ids", restoredUser.id != t0.userMessageId)
                    assertEquals(restoredUser.id to 1L, ImageGenPrefs.readSource(targetStore.readableDatabase, restoredImg.id))
                    assertEquals("雨夜窗台橘猫-P03", ImageGenPrefs.readDesc(targetStore.readableDatabase, restoredImg.id))

                    val targetSc = SourceChanges(ProcessingRepository(targetStore))
                    val delPlan = targetSc.previewChatDeletion(restoredImg.friendId, setOf(restoredUser.id))
                    targetSc.confirmChatDeletion(delPlan, deleteMemories = false)
                    assertEquals("", ImageGenPrefs.readDesc(targetStore.readableDatabase, restoredImg.id))
                    assertNull(ImageGenPrefs.readSource(targetStore.readableDatabase, restoredImg.id))

                    val nextTurn = ChatLedger(targetStore).begin(restoredImg.friendId, "再聊聊", "fixture")
                    val nextCtx = ChatLedger(targetStore).context(nextTurn.id)
                    assertFalse(nextCtx.assistantImageDescs.containsKey(restoredImg.id))
                } finally {
                    export.close()
                    targetStore.close()
                    context.deleteDatabase(dbName)
                }
            }
        } finally {
            store.close()
        }
    }

    @Test fun p04LowSpaceDeliveryFailureRollsBackAndRetriesCleanly() = runBlocking {
        val png = syntheticPngBytes()
        val b64 = Base64.getEncoder().encodeToString(png)
        AppServices.imageGenDns = { listOf(java.net.InetAddress.getByName("93.184.216.34")) }
        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            if (url.path.endsWith("/images/generations")) {
                FakeConn(url, 200, """{"data":[{"b64_json":"$b64"}]}""".toByteArray())
            } else FakeConn(url, 404, ByteArray(0))
        }
        val store = Store(context, isolated.database)
        try {
            val account = ImageGenAccount(context, store)
            val (svc, _) = account.saveService(null, "星绘", "https://img.example.test/v1", "synth-draw", "sk-p04", verified = true)
            account.setSelectedService(svc.id)
            account.setRoleEnabled("wanxing", enabled = true)
            val ledger = ChatLedger(store)
            val t0 = ledger.begin("wanxing", "画森林小屋", "fixture")
            ledger.finish(t0.id, t0.attempt, "马上画")
            val msgCountBefore = store.messagesFor("wanxing").size

            val failLowSpace = java.util.concurrent.atomic.AtomicBoolean(true)
            val rt = ImageGenRuntime(
                store = store,
                account = account,
                client = ImageGenClient(pollIntervalMs = 0L),
                putImage = { db, f, m, img ->
                    if (failLowSpace.get()) throw android.database.sqlite.SQLiteFullException("存储空间不足")
                    else ChatImages.put(db, f, m, img)
                },
            )
            try {
                val j0 = ImageGenJobs.enqueueInTx(store.writableDatabase, t0, 1L, account.resolveForRole("wanxing")!!, ImageGenIntent("c-p04", "森林小屋", "portrait"))
                rt.submit(j0)
                waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == j0.jobId && it.state == ImageGenJob.STATE_FAILED }
                }
                assertEquals("手机存储空间不足，图片保存失败", rt.jobsByRole.value["wanxing"]!!.first { it.jobId == j0.jobId }.errorText)
                assertEquals(msgCountBefore, store.messagesFor("wanxing").size)
                assertEquals(0, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) })

                // Retry returns to STATE_AWAITING_CONFIRM first (zero auto POST)
                rt.retry(j0.jobId)
                waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == j0.jobId && it.state == ImageGenJob.STATE_AWAITING_CONFIRM }
                }
                // Confirm while low space persists -> still fails gracefully with rollback
                rt.confirmAndStart(j0.jobId, "森林小屋", "", 1, emptyList())
                waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == j0.jobId && it.state == ImageGenJob.STATE_FAILED }
                }
                assertEquals("手机存储空间不足，图片保存失败", rt.jobsByRole.value["wanxing"]!!.first { it.jobId == j0.jobId }.errorText)
                assertEquals(msgCountBefore, store.messagesFor("wanxing").size)
                assertEquals(0, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) })

                // Free space, retry back to confirm dialog, then confirm -> succeeds cleanly
                failLowSpace.set(false)
                rt.retry(j0.jobId)
                waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == j0.jobId && it.state == ImageGenJob.STATE_AWAITING_CONFIRM }
                }
                rt.confirmAndStart(j0.jobId, "森林小屋", "", 1, emptyList())
                waitUntil(10_000L) {
                    rt.jobsByRole.value["wanxing"].orEmpty().isEmpty() &&
                        store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) } == 1
                }
                assertTrue(store.messagesFor("wanxing").any { !it.mine && it.image != null })
                assertEquals(1, store.readableDatabase.rawQuery("SELECT COUNT(*) FROM chat_images", null).use { it.moveToFirst(); it.getInt(0) })
            } finally {
                rt.stop()
            }
        } finally {
            store.close()
        }
    }

    @Test fun p05ReplaceBackupWithActive202PreservesOnFailureCancelsAfterCommit() {
        val png = syntheticPngBytes()
        val b64 = Base64.getEncoder().encodeToString(png)
        val jobPath = "/v1/images/jobs/job_050505050606060607070707"
        val deleteCalled = CompletableDeferred<Unit>()
        val pollStarted = CompletableDeferred<Unit>()
        val releasePoll = CompletableDeferred<Unit>()

        AppServices.imageGenDns = { listOf(java.net.InetAddress.getByName("93.184.216.34")) }
        AppServices.imageGenConnections = HttpsConnectionFactory { url ->
            when {
                url.path.endsWith("/images/generations") -> FakeConn(url, 202, """{"poll_url":"$jobPath"}""".toByteArray())
                url.path == jobPath -> object : HttpsURLConnection(url) {
                    private var verb = "GET"
                    override fun setRequestMethod(method: String?) { super.setRequestMethod(method); verb = method ?: "GET" }
                    override fun setRequestProperty(key: String?, value: String?) {}
                    override fun getResponseCode(): Int {
                        if (verb == "DELETE") { deleteCalled.complete(Unit); return 200 }
                        pollStarted.complete(Unit)
                        runBlocking { releasePoll.await() }
                        return 200
                    }
                    override fun getInputStream(): InputStream = ByteArrayInputStream("""{"status":"running","result":{"data":[{"b64_json":"$b64"}]}}""".toByteArray())
                    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "fixture"
                    override fun getLocalCertificates() = null
                    override fun getServerCertificates() = emptyArray<Certificate>()
                }
                else -> FakeConn(url, 404, ByteArray(0))
            }
        }

        val vmStore = androidx.lifecycle.ViewModelStore()
        val vm = AppState(app).also { vmStore.put("p05-app", it) }
        try {
            waitUntil { vm.ready }
            val (svc, _) = vm.imageGenAccount.saveService(null, "星绘", "https://img.example.test/v1", "synth-draw", "sk-p05", verified = true)
            vm.imageGenAccount.setSelectedService(svc.id)
            vm.imageGenAccount.setRoleEnabled("wanxing", enabled = true)

            val store = Store(context, isolated.database)
            val export = runBlocking {
                val backup = BackupRepository(store, ModelVault(context, isolated.namespace, store))
                backup.export(null, includeKeys = true, password = "pass1234".toCharArray())
            }
            try {
                val ledger = ChatLedger(store)
                val t0 = runBlocking { ledger.begin("wanxing", "画夜空", "fixture").also { ledger.finish(it.id, it.attempt, "画着呢") } }
                val job = ImageGenJobs.enqueueInTx(store.writableDatabase, t0, 1L, vm.imageGenAccount.resolveForRole("wanxing")!!, ImageGenIntent("c-p05", "夜空星河", "portrait"))
                vm.imageGenRuntime.submit(job)
                runBlocking { kotlinx.coroutines.withTimeout(5_000L) { pollStarted.await() } }

                val backup = BackupRepository(store, ModelVault(context, isolated.namespace, store))
                BackupArchive.Package(export.root, export.files, "digest-p05").use { pkg ->
                    val plan = runBlocking { backup.preview(pkg, "REPLACE") }
                    // Wrong password must fail commit while keeping 202 running and emitting zero DELETE.
                    val wrongErr = runBlocking {
                        runCatching { vm.importBackup(plan, confirmed = true, lease = ChatAttemptLease(), password = "wrongpw".toCharArray()) }.exceptionOrNull()
                    }
                    assertNotNull(wrongErr)
                    assertFalse("DELETE must not fire on failed commit", deleteCalled.isCompleted)
                    assertTrue(vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == job.jobId && !it.isTerminal })
                    assertNotNull(ImageGenJobs.read(store.readableDatabase, job.jobId))

                    // Correct password succeeds without fingerprint mismatch, cancels job, emits DELETE, clears UI state.
                    runBlocking { vm.importBackup(plan, confirmed = true, lease = ChatAttemptLease(), password = "pass1234".toCharArray()) }
                    runBlocking { kotlinx.coroutines.withTimeout(5_000L) { deleteCalled.await() } }
                    waitUntil(5_000L) { vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().isEmpty() }
                }
            } finally {
                releasePoll.complete(Unit)
                export.close()
                store.close()
            }
        } finally {
            vm.imageGenRuntime.stop()
            ui.runOnIdle { vmStore.clear() }
        }
    }

    @Test fun p06SingleRoleReplaceClearsFailedJobFromOldRole() {
        val secretErr = "甲角色私密绘图报错-XYZ"
        val store = Store(context, isolated.database)
        val failedJobId = "job-p06-failed"
        try {
            ImageGenJobs.write(
                store.writableDatabase,
                ImageGenJob(
                    jobId = failedJobId,
                    friendId = "wanxing",
                    sourceTurnId = "turn-old",
                    sourceUserMessageId = 1L,
                    sourceRevision = 1L,
                    serviceId = "svc-old",
                    serviceRevision = "1",
                    keyGen = "1",
                    prompt = "旧角色画图提示",
                    aspect = "portrait",
                    state = ImageGenJob.STATE_FAILED,
                    errorText = secretErr,
                ),
            )
            val exportB = runBlocking {
                BackupRepository(store, ModelVault(context, isolated.namespace, store)).export("linjian", includeKeys = false)
            }
            val vmStore = androidx.lifecycle.ViewModelStore()
            val vm = AppState(app).also { vmStore.put("p06-app", it) }
            try {
                waitUntil { vm.ready }
                vm.imageGenRuntime.refresh()
                waitUntil(5_000L) { vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().any { it.jobId == failedJobId } }

                BackupArchive.Package(exportB.root, exportB.files, "digest-p06").use { pkg ->
                    val backup = BackupRepository(store, ModelVault(context, isolated.namespace, store))
                    val plan = runBlocking { backup.preview(pkg, "REPLACE", target = "wanxing") }
                    runBlocking { vm.importBackup(plan, confirmed = true, lease = ChatAttemptLease()) }
                }

                assertTrue(ImageGenJobs.listAll(store.readableDatabase).none { it.friendId == "wanxing" })
                assertTrue(vm.imageGenRuntime.jobsByRole.value["wanxing"].orEmpty().isEmpty())

                ui.setContent {
                    LianxuTheme(dark = false) {
                        Surface(Modifier.fillMaxSize().safeDrawingPadding(), color = Chrome) {
                            Lianxu(vm)
                        }
                    }
                }
                ui.runOnIdle { vm.open("chat", "wanxing") }
                waitUntil { vm.page == "chat" && vm.activeId == "wanxing" }
                assertTrue(ui.onAllNodesWithText(secretErr, substring = true).fetchSemanticsNodes().isEmpty())
                assertTrue(ui.onAllNodesWithTag("image-gen-failed-$failedJobId").fetchSemanticsNodes().isEmpty())
            } finally {
                exportB.close()
                vm.imageGenRuntime.stop()
                ui.runOnIdle { vmStore.clear() }
            }
        } finally {
            store.close()
        }
    }
}
