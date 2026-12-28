package app.lianxu.independent

import android.app.Activity
import android.content.ClipData
import android.content.Intent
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
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/** Synthetic steward screenshot picker, paste-compatible composer and pure-image send UI checks. */
class QizhiImageUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val launches = CopyOnWriteArrayList<String>()
    private val permissionRequests = CopyOnWriteArrayList<List<String>>()
    private val queuedResults = mutableListOf<List<Uri>>()
    private val requests = CopyOnWriteArrayList<TextChatRequest>()
    private val responder = AtomicReference<suspend (TextChatRequest) -> TextChatResult> { TextChatResult.Success("看到截图里的报错了。") }
    private var uriCounter = 0

    @get:Rule(order = 0) val fixture = MockChatFixture(clientFactory = {
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                requests += request
                return responder.get().invoke(request)
            }
        }
    }, wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    private fun fixtureUri(bytes: ByteArray): Uri {
        val uri = Uri.parse("content://${archiveFixtureAuthority()}/saved/capture-${System.nanoTime()}${String.format("%02d", uriCounter++)}")
        InstrumentationRegistry.getInstrumentation().context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: error("fixture provider unavailable")
        return uri
    }

    private fun imageUri(seed: Int): Uri {
        val bytes = OriginalImageFixtures.picture(220 + seed, 140 + seed, android.graphics.Bitmap.CompressFormat.PNG)
        return fixtureUri(bytes)
    }

    private fun openQizhiWithFakePicker() {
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
                            val requested = (input as? Array<*>)?.mapNotNull { it as? String }.orEmpty()
                            permissionRequests += requested
                            Handler(Looper.getMainLooper()).post {
                                dispatchResult(requestCode, Activity.RESULT_OK, null)
                            }
                        }
                        is ActivityResultContracts.PickVisualMedia -> {
                            launches += "single"
                            val chosen = queuedResults.removeFirstOrNull()?.firstOrNull()
                            Handler(Looper.getMainLooper()).post {
                                dispatchResult(requestCode, if (chosen == null) Activity.RESULT_CANCELED else Activity.RESULT_OK, Intent().setData(chosen))
                            }
                        }
                        is ActivityResultContracts.PickMultipleVisualMedia -> {
                            val max = runCatching {
                                contract.javaClass.getDeclaredField("maxItems").apply { isAccessible = true }.getInt(contract)
                            }.getOrDefault(-1)
                            launches += "multiple:$max"
                            val chosen = queuedResults.removeFirstOrNull().orEmpty().take(max)
                            Handler(Looper.getMainLooper()).post {
                                if (chosen.isEmpty()) {
                                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                                } else {
                                    val data = Intent()
                                    val clip = ClipData.newUri(context.contentResolver, "screenshots", chosen.first())
                                    chosen.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                                    data.clipData = clip
                                    dispatchResult(requestCode, Activity.RESULT_OK, data)
                                }
                            }
                        }
                        else -> throw AssertionError("unexpected contract $contract")
                    }
                }
            }
        }
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(20000) { vm.ready }
        ui.runOnUiThread {
            ui.activity.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    LianxuTheme(false) { Lianxu(vm) }
                }
            }
        }
        ui.waitUntil(20000) { ui.onAllNodesWithTag("tab-0").fetchSemanticsNodes().isNotEmpty() }
        ui.runOnIdle { vm.home(); vm.tab = 2 }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("settings-home").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("settings-qizhi-steward").performScrollTo().assertIsDisplayed().performClick()
        ui.waitUntil(15000) { vm.page == "qizhi-steward" }
        ui.waitUntil(15000) { ui.onAllNodesWithTag("qizhi-home-ready").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun shot219(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(500)
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        try {
            val dir = File(context.getExternalFilesDir(null), "research-219/screens").apply { mkdirs() }
            File(dir, name).outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun pickerContractFollowsRemainingSlotsAndPureScreenshotSendShowsPreviewAndCleansFiles() {
        openQizhiWithFakePicker()
        val session = vm.qizhiSession
        val cacheRoot = File(context.noBackupFilesDir, "qizhi-images")

        // Opening Qizhi photo drawer requests image-only permissions (never video), and falls back cleanly on denial.
        fun openSystemPickerViaDrawer() {
            ui.onNodeWithTag("qizhi-pick-image").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("photo-drawer").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("photo-original").assertDoesNotExist()
            ui.onNodeWithTag("photo-empty-camera").assertExists()
            ui.onNodeWithTag("photo-empty-system-pick").performClick()
        }

        // 0 pending -> remaining 3 -> PickMultipleVisualMedia(3)
        queuedResults += listOf(imageUri(1))
        openSystemPickerViaDrawer()
        assertTrue(permissionRequests.isNotEmpty())
        assertTrue(permissionRequests.last().none { it.contains("VIDEO", ignoreCase = true) })
        ui.waitUntil(15000) { session.pendingImages.size == 1 }
        assertEquals("multiple:3", launches.last())
        ui.waitUntil(10000) { ui.onAllNodesWithTag("qizhi-pending-image-0").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("qizhi-pending-image-add").assertExists()

        // 1 pending -> remaining 2 -> PickMultipleVisualMedia(2)
        queuedResults += listOf(imageUri(2))
        openSystemPickerViaDrawer()
        ui.waitUntil(15000) { session.pendingImages.size == 2 }
        assertEquals("multiple:2", launches.last())

        // 2 pending -> remaining 1 -> PickVisualMedia (never PickMultipleVisualMedia(1), which throws)
        queuedResults += listOf(imageUri(3))
        openSystemPickerViaDrawer()
        ui.waitUntil(15000) { session.pendingImages.size == 3 }
        assertEquals("single", launches.last())
        assertTrue(launches.none { it == "multiple:1" })
        ui.onNodeWithTag("qizhi-pending-image-add").assertDoesNotExist()
        ui.onNodeWithTag("qizhi-pick-image").assertIsNotEnabled()

        // Remove one pending screenshot and verify its temporary file is gone.
        val removed = session.pendingImages.first().file
        ui.onNodeWithTag("qizhi-pending-image-remove-0").performClick()
        ui.waitUntil(10000) { session.pendingImages.size == 2 }
        assertFalse(removed.exists())

        // Pure screenshot send (blank text) is enabled and reaches the chat model as two image parts.
        ui.onNodeWithTag("qizhi-send").assertIsEnabled().performClick()
        ui.waitUntil(15000) { !session.busy && session.messages.size == 2 }
        val sent = requests.single()
        assertTrue(sent.omitPayloadLogs)
        assertEquals(2, sent.messages.last { it.role == "user" }.images.size)
        assertTrue(session.pendingImages.isEmpty())
        ui.waitUntil(15000) { ui.onAllNodesWithTag("qizhi-user-image-1-0").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("qizhi-user-bubble-1").assertIsDisplayed()
        ui.onNodeWithTag("qizhi-user-image-1-1").assertExists()
        ui.onAllNodesWithText("点击放大").assertCountEquals(0)
        ui.onNodeWithTag("qizhi-user-image-1-0").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("image-viewer").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("image-viewer").performTouchInput { click(center) }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("image-viewer").fetchSemanticsNodes().isEmpty() }

        // Keep one pending thumbnail in the composer while the sent screenshots remain in chat for the screen check.
        queuedResults += listOf(imageUri(4))
        openSystemPickerViaDrawer()
        ui.waitUntil(15000) { session.pendingImages.size == 1 }
        shot219("qizhi-image-composer-and-chat.png")

        // New conversation reliably deletes pending and cached preview files.
        val previewFiles = session.messageImages.values.flatten() + session.pendingImages.map { it.file }
        assertTrue(previewFiles.any { it.isFile })
        ui.onNodeWithTag("qizhi-settings-open").performClick()
        ui.waitUntil(10000) { vm.page == "qizhi-settings" }
        ui.onNodeWithTag("qizhi-new-chat").performScrollTo().performClick()
        ui.waitUntil(15000) { vm.page == "qizhi-steward" && session.messages.isEmpty() && !session.busy }
        assertTrue(previewFiles.none { it.exists() })
        assertTrue(cacheRoot.listFiles().orEmpty().isEmpty())
    }
}
