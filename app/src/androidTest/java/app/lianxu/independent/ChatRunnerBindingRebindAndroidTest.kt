package app.lianxu.independent

import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** P1-3: a detached host's slow voice wait must read the current rebound host for the same database/namespace. */
class ChatRunnerBindingRebindAndroidTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val speechStarted = CountDownLatch(1)
    private val speechGate = CountDownLatch(1)
    private var previousConnections: HttpsConnectionFactory? = null

    @get:Rule val fixture = MockChatFixture(clientFactory = {
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                syntheticCompanionStage(request)?.let { return it }
                return TextChatResult.Success("", listOf(ChatToolCall("rebind-v", OrderedChatReply.TOOL_NAME, """{"text":"绑定重建语音"}""")))
            }
        }
    }, wrapFinalReply = false)

    @Before fun prepare() {
        if (Build.VERSION.SDK_INT >= 33) {
            val out = inst.uiAutomation.executeShellCommand("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
            ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
        }
        MessageNotifications.ensureChannel(manager)
        manager.cancelAll()
        previousConnections = AppServices.voiceConnections
        val audio = inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() }
        AppServices.voiceConnections = HttpsConnectionFactory { url: URL ->
            val data = ByteArrayOutputStream()
            val speech = url.path.contains("text-to-speech")
            object : HttpsURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream() = data
                override fun getResponseCode(): Int {
                    if (!speech) return 200
                    speechStarted.countDown()
                    check(speechGate.await(20, TimeUnit.SECONDS)) { "speech gate timeout" }
                    return 200
                }
                override fun getContentType() = if (speech) "audio/mpeg" else "application/json"
                override fun getInputStream() = when (url.path) {
                    "/v1/models" -> """[{"model_id":"breeze-tts-2"}]""".byteInputStream()
                    "/v1/voices" -> """{"voices":[{"voice_id":"v","name":"样例"}],"has_more":false}""".byteInputStream()
                    else -> audio.inputStream()
                }
            }
        }
    }

    @After fun cleanup() {
        speechGate.countDown()
        previousConnections?.let { AppServices.voiceConnections = it }
        runCatching { ChatReplyNotifications.cancelForRole(app, "seed-lin") }
        ChatVoiceDelivery.pending.value = emptySet()
        ChatVoiceDelivery.pendingByRole.value = emptyMap()
        ChatVoiceDelivery.revision.value++
        File(app.cacheDir, "reply-audio").listFiles()?.forEach { it.delete() }
    }

    @Test fun detachedOldHostDoesNotPostWhileReboundHostReadsSameChat() = runBlocking {
        val synthetic = SyntheticBreezeAccount(app, listOf("rebind-account"), listOf("seed-lin"))
        try {
            val account = BreezeVoiceAccount(app)
            val voice = account.refresh("rebind-account").single()
            account.enable("seed-lin", true)
            account.bind("seed-lin", voice, account.accountId())

            val first = ActivityScenario.launch(MainActivity::class.java)
            var firstVm: AppState? = null
            try {
                first.onActivity { firstVm = ViewModelProvider(it)[AppState::class.java] }
                withTimeout(30000) { while (firstVm?.ready != true) delay(50) }
                withContext(Dispatchers.Main.immediate) {
                    val vm = requireNotNull(firstVm)
                    vm.open("chat", "seed-lin")
                    assertTrue(vm.isReadingChat("seed-lin"))
                    assertTrue(vm.send("绑定重建测试"))
                }
                assertTrue("voice synthesis must start", speechStarted.await(10, TimeUnit.SECONDS))
                withTimeout(20000) {
                    while (true) {
                        val settled = withContext(Dispatchers.Main.immediate) {
                            val vm = requireNotNull(firstVm)
                            vm.turns.any { it.friendId == "seed-lin" && it.state == TurnState.COMPLETED } &&
                                !vm.isReplying("seed-lin")
                        }
                        if (settled) break
                        delay(30)
                    }
                }
            } finally {
                first.close()
            }
            delay(250)

            val second = ActivityScenario.launch(MainActivity::class.java)
            try {
                var secondVm: AppState? = null
                second.onActivity { secondVm = ViewModelProvider(it)[AppState::class.java] }
                withTimeout(30000) { while (secondVm?.ready != true) delay(50) }
                withContext(Dispatchers.Main.immediate) {
                    val vm = requireNotNull(secondVm)
                    vm.open("chat", "seed-lin")
                    assertTrue(vm.isReadingChat("seed-lin"))
                }
                // Old host is gone, new host is reading the same chat. Release the old wait's synthesis.
                speechGate.countDown()
                withTimeout(10000) { ChatVoiceDelivery.pendingByRole.first { it["seed-lin"].orEmpty().isEmpty() } }
                delay(700)
                val notices = manager.activeNotifications.filter {
                    MessageNotifications.isChild(it.tag, ChatReplyNotifications.TAG) && MessageNotifications.role(it) == "seed-lin"
                }
                assertTrue("rebound reading host must suppress the notification", notices.isEmpty())
            } finally {
                second.close()
            }
        } finally {
            speechGate.countDown()
            runCatching { synthetic.close() }
        }
    }
}
