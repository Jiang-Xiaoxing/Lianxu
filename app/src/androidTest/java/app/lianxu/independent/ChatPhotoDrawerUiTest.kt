package app.lianxu.independent

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ChatPhotoDrawerUiTest {
    private val captured = CopyOnWriteArrayList<TextChatRequest>()
    private val instrument get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrument.targetContext
    private var previousSource: DeviceMediaSource? = null
    private lateinit var fake: FakeMediaSource
    private lateinit var vm: AppState
    private var permissionLaunches = 0
    private var pickerLaunches = 0
    private var cameraLaunches = 0
    private var permissionResult: Map<String, Boolean> = emptyMap()
    private var pickerUri: Uri? = null
    private var captureId = 90_000
    private var holdCamera = false
    private var cameraLaunchThrows = false
    private var cameraFile: File? = null
    private var pendingCameraDispatch: (() -> Unit)? = null
    private var cameraBehavior: (File) -> Boolean = { file ->
        file.writeBytes(OriginalImageFixtures.paddedJpeg(120_000, 160, 120))
        true
    }

    @get:Rule(order = 0)
    val fixture = MockChatFixture({
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                captured += request
                awaitCancellation()
            }
        }
    }, wrapFinalReply = false)

    @get:Rule(order = 1)
    val ui = createAndroidComposeRule<MainActivity>()

    @Before fun installFake() {
        previousSource = DeviceMediaStore.source
        fake = FakeMediaSource()
        DeviceMediaStore.source = fake
    }

    @After fun restoreSource() {
        previousSource?.let { DeviceMediaStore.source = it }
    }

    private fun fixtureUri(bytes: ByteArray): String {
        val uri = Uri.parse("content://${archiveFixtureAuthority()}/saved/capture-${captureId++}")
        instrument.context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: error("fixture provider unavailable")
        return uri.toString()
    }

    private fun imageItem(id: Long, sizeBytes: Long): DeviceMediaItem {
        val bytes = OriginalImageFixtures.paddedJpeg(sizeBytes.toInt(), 160, 120)
        return DeviceMediaItem(
            id = id, uriString = fixtureUri(bytes), mime = "image/jpeg", kind = MediaKind.IMAGE,
            sizeBytes = bytes.size.toLong(), dateModified = 1_700_000_000L + id, width = 160, height = 120,
            bucketId = "camera", bucketName = "相机",
        )
    }

    private fun videoItem(id: Long, size: Long = 6_200_000, duration: Long = 9_000): DeviceMediaItem =
        DeviceMediaItem(
            id = id, uriString = "content://synthetic/video/$id", mime = "video/mp4", kind = MediaKind.VIDEO,
            sizeBytes = size, durationMillis = duration, dateModified = 1_700_000_100L, width = 1280, height = 720,
            bucketId = "camera", bucketName = "相机",
        )

    private fun show(dark: Boolean = false) {
        ui.runOnUiThread {
            vm = ViewModelProvider(ui.activity, ViewModelProvider.AndroidViewModelFactory.getInstance(ui.activity.application))[AppState::class.java]
        }
        ui.waitUntil(30000) { vm.ready }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) {
                    when (contract) {
                        is ActivityResultContracts.RequestMultiplePermissions -> {
                            permissionLaunches++
                            val result = permissionResult
                            Handler(Looper.getMainLooper()).post { dispatchResult(requestCode, result) }
                        }
                        is ActivityResultContracts.PickVisualMedia -> {
                            pickerLaunches++
                            val chosen = pickerUri
                            Handler(Looper.getMainLooper()).post {
                                dispatchResult(
                                    requestCode,
                                    if (chosen == null) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                                    Intent().setData(chosen),
                                )
                            }
                        }
                        is ActivityResultContracts.TakePicture -> {
                            cameraLaunches++
                            if (cameraLaunchThrows) throw android.content.ActivityNotFoundException("synthetic no camera app")
                            val uri = input as Uri
                            val file = File(File(context.cacheDir, "camera"), requireNotNull(uri.lastPathSegment))
                            cameraFile = file
                            val run: () -> Unit = {
                                val ok = runCatching { cameraBehavior(file) }.getOrDefault(false)
                                dispatchResult(requestCode, if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED, null)
                                Unit
                            }
                            pendingCameraDispatch = run
                            if (!holdCamera) Handler(Looper.getMainLooper()).post(run)
                        }
                        else -> throw AssertionError("unexpected contract $contract")
                    }
                }
            }
        }
        ui.runOnUiThread {
            ui.activity.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    LianxuTheme(dark) { Lianxu(vm) }
                }
            }
        }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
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

    private fun openDrawer() {
        ui.onNodeWithTag("chat-attach").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-grid").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun drawerMultiSelectPreviewComposerStripBatchPersistenceAndRollback() {
        val img1 = imageItem(101, 2_400_000)
        val img2 = imageItem(102, 1_200_000)
        val img3 = imageItem(103, 680_000)
        val img4 = imageItem(104, 900_000)
        val img5 = imageItem(105, 320_000)
        val video = videoItem(201)
        fake.items = listOf(img1, img2, img3, img4, img5, video)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", fake.items.size, 1_700_000_100L))
        show()
        ui.runOnIdle { runBlocking { vm.processing.store.setPreference(ReplyDelay.KEY, "0") } }
        val tempBefore = ImageDisk.root().listFiles()?.map { it.name }.orEmpty().toSet()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-101").fetchSemanticsNodes().isNotEmpty() }

        // Select 3, cancel middle and verify numbering shifts immediately.
        ui.onNodeWithTag("photo-select-101").performClick()
        ui.onNodeWithTag("photo-select-102").performClick()
        ui.onNodeWithTag("photo-select-103").performClick()
        ui.onNodeWithTag("photo-order-101").assertTextEquals("1")
        ui.onNodeWithTag("photo-order-102").assertTextEquals("2")
        ui.onNodeWithTag("photo-order-103").assertTextEquals("3")
        ui.onNodeWithTag("photo-select-102").performClick()
        ui.onNodeWithTag("photo-order-102", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("photo-order-103").assertTextEquals("2")
        // Video is unavailable while images are selected.
        ui.onNodeWithTag("photo-select-201").performClick()
        ui.onNodeWithTag("photo-order-201", useUnmergedTree = true).assertDoesNotExist()
        // Reselect a third image, then verify the WeChat green numbered ball.
        ui.onNodeWithTag("photo-select-104").performClick()
        ui.onNodeWithTag("photo-order-104").assertTextEquals("3")
        val ball = ui.onNodeWithTag("photo-order-104", useUnmergedTree = true).captureToImage().toPixelMap()
        assertEquals(WeChatGreenLight.toArgb(), ball[ball.width / 2, maxOf(2, (ball.height * .08f).toInt())].toArgb())
        shot("photo-drawer-multi.png")

        // Clean full-screen preview has no MB overlay text on the photo.
        ui.onNodeWithTag("photo-cell-103").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-preview-clean").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-preview-select").fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithText("MB", substring = true).assertCountEquals(0)
        ui.onAllNodesWithText("2 / 3").assertCountEquals(1)
        shot("photo-preview-clean.png")
        ui.onNodeWithTag("photo-preview-back").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-preview-clean").fetchSemanticsNodes().isEmpty() }

        // Original toggle is staged inside the drawer; it must not mutate the draft before 完成.
        ui.onNodeWithTag("photo-original").performClick()
        assertFalse("staged original must not leak into draft before 完成", vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        ui.waitUntil(5000) { ui.onAllNodesWithText("原图 4M", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-original").performClick()
        assertFalse(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)

        // Complete imports into the composer strip (does not auto-send).
        ui.onNodeWithTag("photo-complete").performClick()
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 3 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        assertFalse("背景草稿默认不发原图", vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        ui.waitUntil(10000) { ui.onAllNodesWithTag("pending-image-strip").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(5000) { ui.onAllNodesWithText("2.4M", substring = true).fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithText("680K", substring = true).assertCountEquals(1)
        ui.onNodeWithTag("pending-image-add").assertIsDisplayed()
        assertTrue(vm.messages.none { it.mine && it.image != null })

        // Remove one thumbnail (closes its handle) and append another via the trailing +.
        val removed = vm.chatDrafts.getValue("seed-lin").images.value[1]
        ui.onNodeWithTag("pending-image-remove-1").performClick()
        ui.waitUntil(5000) { vm.chatDrafts.getValue("seed-lin").images.value.size == 2 }
        assertTrue(runCatching { removed.retain(); true }.isFailure)
        ui.onNodeWithTag("pending-image-add").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-grid").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("photo-cell-105").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-select-105").performClick()
        ui.onNodeWithTag("photo-complete").performClick()
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 3 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        val draftImages = vm.chatDrafts.getValue("seed-lin").images.value.toList()

        ui.onNodeWithTag("message-input").performTextInput("三张合成照片")
        ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-send-face", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        var faceArg = 0
        ui.waitUntil(5000) {
            val face = ui.onNodeWithTag("chat-send-face", useUnmergedTree = true).captureToImage().toPixelMap()
            faceArg = face[face.width / 2, (face.height * .1f).toInt()].toArgb()
            faceArg == WeChatGreenLight.toArgb()
        }
        assertEquals("send button must be WeChat green", WeChatGreenLight.toArgb(), faceArg)
        shot("composer-multi-green-send.png")

        // Persist a batch while a trigger rejects chat_images => onFailed restores the whole draft.
        val db = vm.processing.store.writableDatabase
        db.execSQL("CREATE TRIGGER reject_batch BEFORE INSERT ON chat_images BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000) {
            val d = vm.chatDrafts.getValue("seed-lin")
            d.images.value.size == 3 && d.text.value == "三张合成照片" && !vm.chatSending && !d.importing.value
        }
        val restored = vm.chatDrafts.getValue("seed-lin").images.value
        assertEquals(draftImages.map { it.hash }, restored.map { it.hash })
        ui.waitUntil(10000) { ui.onAllNodesWithTag("pending-image-strip").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(vm.messages.none { it.friendId == "seed-lin" && it.mine })
        db.execSQL("DROP TRIGGER reject_batch")

        // Retry succeeds: one transaction writes 3 messages + 3 turns, 0-delay BATCH_PREFIX, one model request with 3 images.
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000) {
            vm.turns.count { it.friendId == "seed-lin" } == 3 && captured.isNotEmpty()
        }
        val turns = vm.turns.filter { it.friendId == "seed-lin" }.sortedBy { it.userMessageId }
        assertEquals(3, turns.size)
        assertEquals(listOf(TurnState.SUPERSEDED, TurnState.SUPERSEDED, TurnState.PENDING), turns.map { it.state })
        val messages = vm.messages.filter { it.friendId == "seed-lin" && it.mine }.sortedBy { it.id }
        assertEquals(3, messages.size)
        assertEquals(listOf("", "", "三张合成照片"), messages.map { it.text })
        assertTrue(messages.all { it.image != null })
        val pref = ChatImages.setting(db, ReplyDelay.BATCH_PREFIX + turns.last().id)
        assertEquals(turns.first().userMessageId.toString(), pref)
        assertEquals(1, captured.size)
        assertEquals("model must receive all 3 images in one request", 3, captured.first().messages.sumOf { it.images.size })
        // Owner handles are closed after persistence; no new temp import files are left behind.
        val files = (ImageDisk.root().listFiles()?.map { it.name }.orEmpty().toSet() - tempBefore)
            .filter { it.startsWith("import-") }
        assertEquals(emptyList<String>(), files)
        ui.runOnIdle { vm.stopReply("seed-lin") }
        ui.waitUntil(10000) { !vm.chatSending }
    }

    @Test fun partialAccessTileOpensPermissionPanelAndOnResumeLossClearsCache() {
        fake.items = listOf(imageItem(301, 340_000), imageItem(302, 410_000), imageItem(303, 520_000), imageItem(304, 610_000))
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", fake.items.size, 1_700_000_300L))
        fake.accessState = DeviceMediaAccess(images = true, videos = true, partial = true)
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-partial-more").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-partial-more").assertIsDisplayed()
        shot("photo-drawer-partial.png")
        // Clicking the tile re-requests permissions; once full access arrives the tile disappears.
        fake.accessState = DeviceMediaAccess(images = true, videos = true, partial = false)
        permissionResult = DeviceMediaStore.defaultPermissions(34).associateWith { true }
        ui.onNodeWithTag("photo-partial-more").performClick()
        ui.waitUntil(10000) { permissionLaunches == 1 }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-partial-more").fetchSemanticsNodes().isEmpty() }
        ui.waitUntil(10000) { fake.pageQueries.get() >= 2 }
        // Simulate permission loss while in background: ON_RESUME clears cached items and thumbnails and closes the drawer.
        fake.accessState = DeviceMediaAccess(images = false, videos = false, partial = false)
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitUntil(10000) { fake.clears.get() > 0 }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isEmpty() }
        assertTrue(fake.thumbnails.get() > 0)
    }

    @Test fun deniedPermissionFallsBackToSystemPickerAndImportsIntoDraftOnly() {
        fake.items = emptyList()
        fake.accessState = DeviceMediaAccess(images = false, videos = false, partial = false)
        val bytes = OriginalImageFixtures.paddedJpeg(300_000, 180, 140)
        pickerUri = Uri.parse(fixtureUri(bytes))
        permissionResult = emptyMap()
        show()
        ui.onNodeWithTag("chat-attach").performClick()
        ui.waitUntil(10000) { permissionLaunches == 1 }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-camera-cell").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-empty-system-pick").assertIsDisplayed().performClick()
        ui.waitUntil(10000) { pickerLaunches == 1 }
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 1 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        assertEquals(1, permissionLaunches)
        assertEquals(1, pickerLaunches)
        ui.waitUntil(10000) { ui.onAllNodesWithTag("pending-image-strip").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(vm.messages.none { it.friendId == "seed-lin" && it.mine })
        assertTrue(vm.chatDrafts.getValue("seed-lin").images.value.single().source.size == bytes.size.toLong())
    }

    @Test fun originalToggleIsStagedInDrawerAndSendOrSystemPickerResetsIt() {
        val img = imageItem(401, 300_000)
        fake.items = listOf(img)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 1, 1_700_000_401L))
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-401").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-select-401").performClick()
        ui.onNodeWithTag("photo-original").performClick()
        assertFalse("drawer original is staged only", vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        // Closing/cancelling the drawer discards staged original and selection without touching the draft.
        ui.onNodeWithTag("photo-drawer-close").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isEmpty() }
        assertTrue(vm.chatDrafts.getValue("seed-lin").images.value.isEmpty())
        assertFalse(vm.chatDrafts.getValue("seed-lin").sendOriginal.value)

        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-401").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-select-401").performClick()
        ui.onNodeWithTag("photo-original").performClick()
        ui.onNodeWithTag("photo-complete").performClick()
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 1 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        assertTrue("完成 commits staged original to the draft", vm.chatDrafts.getValue("seed-lin").sendOriginal.value)

        ui.onNodeWithTag("message-input").performTextInput("原图发送后应复位")
        ui.onNodeWithTag("send-message").performClick()
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.isEmpty() && captured.isNotEmpty()
        }
        assertFalse("successful enqueue resets sendOriginal for the next selection", vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
        ui.runOnIdle { vm.stopReply("seed-lin") }
        ui.waitUntil(10000) { !vm.chatSending }

        // System picker fallback imports with original off by default.
        fake.items = emptyList()
        fake.accessState = DeviceMediaAccess(images = false, videos = false, partial = false)
        pickerUri = Uri.parse(fixtureUri(OriginalImageFixtures.paddedJpeg(120_000, 120, 100)))
        permissionResult = emptyMap()
        ui.onNodeWithTag("chat-attach").performClick()
        ui.waitUntil(10000) { permissionLaunches >= 1 }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-empty-system-pick").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-empty-system-pick").performClick()
        ui.waitUntil(10000) { pickerLaunches == 1 }
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 1 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        assertFalse("system picker selection defaults to non-original", vm.chatDrafts.getValue("seed-lin").sendOriginal.value)
    }

    @Test fun partialReselectAndPartialResumeClearOldSelectionPreviewAndThumbnails() {
        val img301 = imageItem(301, 340_000)
        val img302 = imageItem(302, 410_000)
        fake.items = listOf(img301, img302)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 2, 1_700_000_300L))
        fake.accessState = DeviceMediaAccess(images = true, videos = true, partial = true)
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-301").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-select-301").performClick()
        ui.onNodeWithTag("photo-order-301").assertTextEquals("1")
        val clearsBefore = fake.clears.get()

        // Same partial state, but the selected subset changes A→B: old images/selection/thumbnails must reset.
        val img305 = imageItem(305, 450_000)
        fake.items = listOf(img305)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 1, 1_700_000_305L))
        permissionResult = mapOf("android.permission.READ_MEDIA_VISUAL_USER_SELECTED" to true)
        ui.onNodeWithTag("photo-partial-more").performClick()
        ui.waitUntil(10000) { permissionLaunches == 1 }
        ui.waitUntil(15000) {
            fake.clears.get() > clearsBefore && ui.onAllNodesWithTag("photo-cell-305").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("photo-order-301", useUnmergedTree = true).assertDoesNotExist()
        ui.onAllNodesWithTag("photo-cell-301").assertCountEquals(0)
        ui.onNodeWithTag("photo-partial-more").assertIsDisplayed()

        // Foreground resume while still partial also refreshes from scratch and clears thumbnails.
        val clearsBeforeResume = fake.clears.get()
        fake.items = listOf(imageItem(307, 500_000))
        fake.accessState = DeviceMediaAccess(images = true, videos = true, partial = true)
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitUntil(15000) {
            fake.clears.get() > clearsBeforeResume && ui.onAllNodesWithTag("photo-cell-307").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onAllNodesWithTag("photo-cell-305").assertCountEquals(0)
        ui.onNodeWithTag("photo-partial-more").assertIsDisplayed()
    }

    @Test fun failedSendRestoresSourceRoleDraftEvenAfterSwitchingToRoleB() {
        val img = imageItem(501, 260_000)
        fake.items = listOf(img)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 1, 1_700_000_501L))
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-501").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-select-501").performClick()
        ui.onNodeWithTag("photo-complete").performClick()
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 1 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        val sentImage = vm.chatDrafts.getValue("seed-lin").images.value.single()
        ui.onNodeWithTag("message-input").performTextInput("跨角色失败也要还原")
        val db = vm.processing.store.writableDatabase
        db.execSQL("CREATE TRIGGER reject_cross_role BEFORE INSERT ON chat_images BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        ChatReplyTestProbe.beforeBeginBatch = {
            entered.complete(Unit)
            gate.await()
        }
        try {
            ui.onNodeWithTag("send-message").performClick()
            runBlocking { withTimeout(10000) { entered.await() } }
            // Switch away from the sending role while persistence is still pending; the failure arrives while role B is active.
            ui.runOnIdle { vm.open("chat", "seed-an") }
            ui.waitUntil(10000) { vm.activeId == "seed-an" }
            gate.complete(Unit)
            ui.waitUntil(15000) {
                val d = vm.chatDrafts.getValue("seed-lin")
                d.images.value.size == 1 && d.text.value == "跨角色失败也要还原" && !vm.chatSending && !d.importing.value
            }
            assertEquals("seed-an", vm.activeId)
            val restored = vm.chatDrafts.getValue("seed-lin").images.value.single()
            assertEquals(sentImage.hash, restored.hash)
            // Handle was not closed while the source draft lived in the inactive role.
            val extraHold = restored.retain()
            extraHold.close()
        } finally {
            ChatReplyTestProbe.beforeBeginBatch = null
            gate.complete(Unit)
            db.execSQL("DROP TRIGGER IF EXISTS reject_cross_role")
        }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(10000) { vm.activeId == "seed-lin" }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("pending-image-strip").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun syncBatchRejectionKeepsDraftAttachments() {
        val files = (1..9).map { index ->
            File(ImageDisk.root(), "huge-test-$index.jpg").apply {
                java.io.RandomAccessFile(this, "rw").use { it.setLength(4_000_000L) }
            }
        }
        val images = files.map { PendingChatImage("image/jpeg", it, 100, 100) }
        fake.items = emptyList()
        fake.buckets = emptyList()
        show()
        ui.runOnIdle {
            val draft = vm.chatDrafts.getValue("seed-lin")
            draft.images.value = images
            draft.sendOriginal.value = true
            draft.text.value = "九张四兆原图会超限"
            draft.version.longValue++
        }
        ui.waitForIdle()
        ui.onNodeWithTag("send-message").performClick()
        ui.waitForIdle()
        val draft = vm.chatDrafts.getValue("seed-lin")
        assertEquals("sync validation rejection must not clear attachments", 9, draft.images.value.size)
        assertEquals("九张四兆原图会超限", draft.text.value)
        assertTrue(draft.sendOriginal.value)
        assertTrue(vm.messages.none { it.friendId == "seed-lin" && it.mine })
    }

    @Test fun slowValidImageCancelledDuringPrepareLeavesDraftAndDiskClean() {
        val bytes = slowValidPng()
        val img = DeviceMediaItem(
            id = 601, uriString = fixtureUri(bytes), mime = "image/png", kind = MediaKind.IMAGE,
            sizeBytes = bytes.size.toLong(), dateModified = 1_700_000_601L, width = 2, height = 1,
            bucketId = "camera", bucketName = "相机",
        )
        fake.items = listOf(img)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 1, 1_700_000_601L))
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-601").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-select-601").performClick()
        val root = ImageDisk.root()
        val before = root.listFiles()?.map { it.name }.orEmpty().toSet()
        ui.onNodeWithTag("photo-complete").performClick()
        var seen = false
        val seenBy = SystemClock.elapsedRealtime() + 5000
        while (SystemClock.elapsedRealtime() < seenBy) {
            if (root.listFiles()?.any { it.name.startsWith("import-") && it.name !in before } == true) {
                seen = true
                break
            }
            Thread.sleep(2)
        }
        assertTrue("prepare must have started and created its temporary import file", seen)
        // CREATED stops the activity -> ON_STOP -> cancelImport while ChatImages.prepare is still scanning the slow image.
        ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        try {
            var leftover = root.listFiles()?.filter { it.name.startsWith("import-") && it.name !in before }.orEmpty()
            val cleanedBy = SystemClock.elapsedRealtime() + 20000
            while (leftover.isNotEmpty() && SystemClock.elapsedRealtime() < cleanedBy) {
                Thread.sleep(10)
                leftover = root.listFiles()?.filter { it.name.startsWith("import-") && it.name !in before }.orEmpty()
            }
            assertTrue("cancelled prepare must delete its temporary file: ${leftover.map { it.name }}", leftover.isEmpty())
            assertFalse("cancelled import must settle its busy flag", vm.chatDrafts.getValue("seed-lin").importing.value)
            assertTrue("cancelled import must not enter the draft", vm.chatDrafts.getValue("seed-lin").images.value.isEmpty())
        } finally {
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            root.listFiles()?.filter { it.name.startsWith("import-") && it.name !in before }?.forEach { it.delete() }
        }
    }

    /** Valid PNG padded with many small valid ancillary chunks so prepare's animated() scan is slow but bounded. */
    private fun slowValidPng(): ByteArray {
        val base = OriginalImageFixtures.png16()
        val iendAt = base.size - 12
        val count = 120_000
        val chunk = ByteArray(13)
        chunk[3] = 1
        "paDd".toByteArray(Charsets.US_ASCII).copyInto(chunk, 4)
        val crc = java.util.zip.CRC32().apply { update(chunk, 4, 5) }.value.toInt()
        chunk[9] = (crc ushr 24).toByte()
        chunk[10] = (crc ushr 16).toByte()
        chunk[11] = (crc ushr 8).toByte()
        chunk[12] = crc.toByte()
        val out = ByteArray(iendAt + count * 13 + 12)
        base.copyInto(out, 0, 0, iendAt)
        var at = iendAt
        repeat(count) {
            chunk.copyInto(out, at)
            at += 13
        }
        base.copyInto(out, at, iendAt, base.size)
        return out
    }

    private fun shot219(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(400)
        val bitmap = instrument.uiAutomation.takeScreenshot()
        try {
            val dir = File(context.getExternalFilesDir(null), "research-219/screens").apply { mkdirs() }
            File(dir, name).outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun rotatedJpeg(): ByteArray {
        val temp = File.createTempFile("capture-exif-", ".jpg", context.cacheDir)
        try {
            temp.writeBytes(OriginalImageFixtures.picture(220, 120, Bitmap.CompressFormat.JPEG))
            val exif = android.media.ExifInterface(temp.absolutePath)
            exif.setAttribute(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_ROTATE_90.toString())
            exif.saveAttributes()
            return temp.readBytes()
        } finally {
            temp.delete()
        }
    }

    private fun cameraDirEmpty(): Boolean = File(context.cacheDir, "camera").listFiles().orEmpty().isEmpty()

    @Test fun cameraTileIsFirstAndCapturesRotatedJpegWithSelectedPhotoAndOriginalToggle() {
        val img = imageItem(701, 180_000)
        fake.items = listOf(img)
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 1, 1_700_000_701L))
        val capturedBytes = rotatedJpeg()
        cameraBehavior = { file -> file.writeBytes(capturedBytes); true }
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-701").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-camera-cell").assertIsDisplayed()
        val cameraBounds = ui.onNodeWithTag("photo-camera-cell").getUnclippedBoundsInRoot()
        val photoBounds = ui.onNodeWithTag("photo-cell-701").getUnclippedBoundsInRoot()
        assertTrue("camera tile must be the first grid cell", cameraBounds.left <= photoBounds.left && cameraBounds.top <= photoBounds.top)
        shot219("photo-drawer-camera-tile.png")

        ui.onNodeWithTag("photo-select-701").performClick()
        ui.onNodeWithTag("photo-order-701").assertTextEquals("1")
        ui.onNodeWithTag("photo-original").performClick()
        ui.onNodeWithTag("photo-camera-cell").performClick()
        ui.waitUntil(10000) { cameraLaunches == 1 }
        ui.waitUntil(15000) {
            vm.chatDrafts.getValue("seed-lin").images.value.size == 2 && !vm.chatDrafts.getValue("seed-lin").importing.value
        }
        val draft = vm.chatDrafts.getValue("seed-lin")
        assertTrue(draft.sendOriginal.value)
        val selectedBytes = requireNotNull(context.contentResolver.openInputStream(img.uri)).use { it.readBytes() }
        assertEquals(ImageSource(selectedBytes).hash(), draft.images.value[0].hash)
        val captured = draft.images.value[1]
        assertEquals(ImageSource(capturedBytes).hash(), captured.hash)
        val exif = android.media.ExifInterface(captured.source.file!!.absolutePath)
        assertEquals(android.media.ExifInterface.ORIENTATION_ROTATE_90,
            exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1))
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isEmpty() }
        ui.waitUntil(10000) { cameraDirEmpty() }
        assertTrue(cameraDirEmpty())
    }

    @Test fun partialAuthorizationKeepsSelectionAcrossCameraAndFrameTilesDecrementLoadedIndex() {
        fake.items = listOf(imageItem(711, 190_000), imageItem(712, 210_000))
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 2, 1_700_000_712L))
        fake.accessState = DeviceMediaAccess(images = true, videos = true, partial = true)
        holdCamera = true
        cameraBehavior = { false }
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-711").fetchSemanticsNodes().isNotEmpty() }
        val cameraBounds = ui.onNodeWithTag("photo-camera-cell").getUnclippedBoundsInRoot()
        val moreBounds = ui.onNodeWithTag("photo-partial-more").getUnclippedBoundsInRoot()
        assertTrue("camera tile must precede partial more tile", cameraBounds.left <= moreBounds.left && cameraBounds.top <= moreBounds.top)
        ui.onNodeWithTag("photo-select-711").performClick()
        ui.onNodeWithTag("photo-order-711").assertTextEquals("1")
        ui.onNodeWithTag("photo-camera-cell").performClick()
        ui.waitUntil(10000) { cameraLaunches == 1 && holdCamera }
        // Returning from camera in partial permission must not refresh and wipe the staged selection.
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()
        ui.onNodeWithTag("photo-order-711").assertTextEquals("1")
        ui.runOnUiThread { pendingCameraDispatch?.invoke() }
        ui.waitUntil(10000) { cameraDirEmpty() }
        ui.onNodeWithTag("photo-order-711").assertTextEquals("1")
        ui.onNodeWithTag("photo-drawer").assertExists()
    }

    @Test fun cameraZeroBytesNoCameraAppGenerationMismatchAndLimitRejectWithoutLeavingTempFiles() {
        fake.items = listOf(imageItem(721, 150_000))
        fake.buckets = listOf(DeviceMediaBucket("camera", "相机", 1, 1_700_000_721L))
        show()
        openDrawer()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-cell-721").fetchSemanticsNodes().isNotEmpty() }

        // zero bytes from a broken camera app
        cameraBehavior = { file -> file.writeBytes(ByteArray(0)); true }
        ui.onNodeWithTag("photo-camera-cell").performClick()
        ui.waitUntil(10000) { cameraLaunches == 1 }
        ui.waitUntil(10000) { cameraDirEmpty() }
        ui.waitUntil(5000) { ui.onAllNodesWithTag("photo-drawer-error").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("photo-drawer-error").assertTextContains("拍摄没有生成有效照片", substring = true)
        assertTrue(vm.chatDrafts.getValue("seed-lin").images.value.isEmpty())

        // no system camera app
        cameraLaunchThrows = true
        ui.onNodeWithTag("photo-camera-cell").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("没有可用的系统相机应用", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(cameraDirEmpty())
        cameraLaunchThrows = false

        // role/draft generation changed while camera was open: consume once and discard without touching draft
        holdCamera = true
        cameraBehavior = { file -> file.writeBytes(rotatedJpeg()); true }
        ui.onNodeWithTag("photo-camera-cell").performClick()
        ui.waitUntil(10000) { cameraLaunches == 3 }
        ui.runOnIdle { vm.chatDrafts.getValue("seed-lin").version.longValue++ }
        ui.runOnUiThread { pendingCameraDispatch?.invoke() }
        ui.waitUntil(10000) { cameraDirEmpty() }
        assertTrue(vm.chatDrafts.getValue("seed-lin").images.value.isEmpty())
        ui.waitUntil(5000) { ui.onAllNodesWithText("角色或草稿已切换", substring = true).fetchSemanticsNodes().isNotEmpty() }

        // 9 draft images already block the camera tile with a clear notice and no launch.
        ui.runOnIdle {
            val draft = vm.chatDrafts.getValue("seed-lin")
            draft.images.value = (1..9).map { index ->
                val f = File(ImageDisk.root(), "camera-limit-$index.jpg").apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(100) } }
                PendingChatImage("image/jpeg", f, 10, 10)
            }
        }
        val launchesBefore = cameraLaunches
        ui.onNodeWithTag("photo-camera-cell").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithText("最多选择 9 张图片或 1 个视频", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(launchesBefore, cameraLaunches)
        ui.runOnIdle {
            val draft = vm.chatDrafts.getValue("seed-lin")
            draft.images.value.forEach { it.close() }
            draft.images.value = emptyList()
        }
    }

    private class FakeMediaSource : DeviceMediaSource {
        @Volatile var accessState = DeviceMediaAccess(true, true, false)
        @Volatile var items: List<DeviceMediaItem> = emptyList()
        @Volatile var buckets: List<DeviceMediaBucket> = emptyList()
        val pageQueries = AtomicInteger()
        val thumbnails = AtomicInteger()
        val clears = AtomicInteger()

        override fun access(context: android.content.Context) = accessState

        override fun requiredPermissions(api: Int): Array<String> = DeviceMediaStore.defaultPermissions(api)

        override fun queryPage(
            context: android.content.Context,
            access: DeviceMediaAccess,
            bucketId: String?,
            offset: Int,
            limit: Int,
        ): DeviceMediaPage {
            pageQueries.incrementAndGet()
            val visible = items.filter {
                (it.kind == MediaKind.IMAGE && access.images) || (it.kind == MediaKind.VIDEO && access.videos)
            }.filter { bucketId == null || it.bucketId == bucketId }
            return DeviceMediaPage(visible.drop(offset).take(limit), visible.size > offset + limit)
        }

        override fun buckets(context: android.content.Context, access: DeviceMediaAccess) =
            if (access.any) buckets else emptyList()

        override suspend fun thumbnail(context: android.content.Context, item: DeviceMediaItem): Bitmap? {
            thumbnails.incrementAndGet()
            return render(item, 220)
        }

        override suspend fun preview(context: android.content.Context, item: DeviceMediaItem): Bitmap? = render(item, 720)

        override fun clearThumbnails() {
            clears.incrementAndGet()
        }

        private fun render(item: DeviceMediaItem, edge: Int): Bitmap {
            val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val base = if (item.kind == MediaKind.VIDEO) Color.rgb(52, 86, 120) else Color.rgb(214, 226, 194)
            canvas.drawColor(base)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(240, 196, 92) }
            canvas.drawCircle(edge * .42f, edge * .48f, edge * .24f, paint)
            paint.color = Color.rgb(70, 110, 80)
            canvas.drawRect(edge * .62f, edge * .16f, edge * .9f, edge * .36f, paint)
            paint.color = Color.rgb(90, 70, 55)
            paint.textSize = edge * .16f
            canvas.drawText((item.id % 1000).toString(), edge * .1f, edge * .88f, paint)
            return bitmap
        }
    }
}

