package app.lianxu.independent

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection

/** Settings/studio UI for BreezeBlue fault recovery and credential cleanup. */
class BreezeVoiceRecoveryUiTest {
    @get:Rule(order = 0) val fixture = MockChatFixture()
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val audio by lazy { inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() } }

    private class FakeServer(private val audio: ByteArray) {
        @Volatile var ttsStatus = 200
        @Volatile var catalogStatus = 200
        val requests = CopyOnWriteArrayList<String>()
        val factory = HttpsConnectionFactory { url ->
            check(url.protocol == "https" && url.host == "api.breeze.blue")
            val sent = ByteArrayOutputStream()
            object : HttpsURLConnection(url) {
                override fun connect() {}
                override fun disconnect() {}
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream(): java.io.OutputStream = sent
                override fun getResponseCode(): Int {
                    requests += url.path
                    return if (url.path.startsWith("/v1/text-to-speech/")) ttsStatus else catalogStatus
                }
                override fun getContentType(): String =
                    if (url.path.startsWith("/v1/text-to-speech/")) "audio/mpeg" else "application/json"
                override fun getInputStream(): InputStream = when {
                    url.path == "/v1/models" -> """[{"model_id":"breeze-tts-2"}]""".byteInputStream()
                    url.path == "/v1/voices" ->
                        """{"voices":[{"voice_id":"v1","name":"合成音色一"},{"voice_id":"v2","name":"合成音色二"}],"has_more":false}""".byteInputStream()
                    url.path.startsWith("/v1/text-to-speech/") -> {
                        check(ttsStatus == 200)
                        audio.inputStream()
                    }
                    else -> error("unexpected path ${url.path}")
                }
            }
        }
    }

    private suspend fun induceFault(account: BreezeVoiceAccount, fake: FakeServer, role: String, code: Int) {
        val target = requireNotNull(account.target(role))
        fake.ttsStatus = code
        val failure = runCatching {
            account.synthesize(role, RequestedVoiceReply("合成测试。", target))
        }.exceptionOrNull()
        assertTrue(failure is BreezeBlueSpeechException && failure.code == code)
        assertEquals("HTTP_$code", account.speechFaultCode())
        assertNull(account.target(role))
        assertTrue(account.hasSavedCredential())
        fake.ttsStatus = 200
    }

    private suspend fun induce401(account: BreezeVoiceAccount, fake: FakeServer, role: String) =
        induceFault(account, fake, role, 401)

    @Test fun savedCredentialRolePageRefreshRecoversAfter401() {
        val synthetic = SyntheticBreezeAccount(app, listOf("ui-role-key"), listOf("seed-lin"))
        val oldConnections = AppServices.voiceConnections
        val fake = FakeServer(audio)
        try {
            AppServices.voiceConnections = fake.factory
            val account = BreezeVoiceAccount(app)
            val voices = runBlocking { account.refresh("ui-role-key") }
            account.enable("seed-lin", true)
            account.bind("seed-lin", voices.first(), account.accountId())
            runBlocking { induce401(account, fake, "seed-lin") }

            lateinit var vm: AppState
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15000) { vm.ready }
            ui.runOnIdle { vm.open("role-voice", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-voice-page").fetchSemanticsNodes().isNotEmpty() }
            val refresh = ui.onNodeWithTag("voice-role-refresh")
            refresh.performScrollTo().assertIsDisplayed().assertIsEnabled().assertTextContains("刷新 / 重新验证", substring = true)
            refresh.performClick()
            ui.waitUntil(15000) { account.speechFaultCode() == null && account.target("seed-lin") != null }
            assertEquals("v1", account.target("seed-lin")?.voice)
            ui.waitUntil(10000) { ui.onAllNodesWithTag("voice-role-refresh").fetchSemanticsNodes().isEmpty() }
        } finally {
            AppServices.voiceConnections = oldConnections
            synthetic.close()
        }
    }

    @Test fun savedCredentialStudioLibraryReverifyRecoversAfterAuthFault() {
        val synthetic = SyntheticBreezeAccount(app, listOf("ui-studio-key"), listOf("seed-lin"))
        val oldConnections = AppServices.voiceConnections
        val fake = FakeServer(audio)
        try {
            AppServices.voiceConnections = fake.factory
            val account = BreezeVoiceAccount(app)
            val voices = runBlocking { account.refresh("ui-studio-key") }
            account.enable("seed-lin", true)
            account.bind("seed-lin", voices.first(), account.accountId())
            fake.catalogStatus = 401
            assertTrue(runBlocking { runCatching { account.refresh() }.isFailure })
            assertEquals("HTTP_401", account.speechFaultCode())
            assertNull(account.target("seed-lin"))
            assertTrue(account.hasSavedCredential())
            fake.catalogStatus = 200

            lateinit var vm: AppState
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15000) { vm.ready }
            ui.onNodeWithTag("tab-2").performClick()
            ui.onNodeWithTag("settings-models").performClick()
            ui.onNodeWithTag("config-tab-voice").performClick()
            ui.onNodeWithTag("voice-studio-open").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("voice-studio-page").fetchSemanticsNodes().isNotEmpty() }
            val refresh = ui.onNodeWithTag("voice-library-refresh")
            refresh.assertIsDisplayed().assertIsEnabled().assertTextEquals("重新验证")
            refresh.performClick()
            ui.waitUntil(15000) { account.speechFaultCode() == null && account.target("seed-lin") != null }
            ui.waitUntil(10000) {
                ui.onAllNodes(hasTestTag("voice-library-refresh") and hasText("刷新")).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("v1", account.target("seed-lin")?.voice)
            assertTrue("saved credential must have been revalidated", fake.requests.count { it == "/v1/voices" } >= 2)
        } finally {
            AppServices.voiceConnections = oldConnections
            synthetic.close()
        }
    }

    @Test fun chatShowsOneDedupedNoticePerFailedBatchAndDismisses() {
        lateinit var vm: AppState
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15000) { vm.ready }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty() }

        // Another role's failure must not show in this chat.
        ChatVoiceDelivery.reportBatchFailure("seed-an", "other-role-batch", VoiceReason.HTTP_403)
        ui.waitForIdle()
        ui.onNodeWithTag("chat-voice-notice").assertDoesNotExist()

        for ((batchId, reason) in listOf(
            "batch-401" to VoiceReason.HTTP_401,
            "batch-403" to VoiceReason.HTTP_403,
            "batch-429" to VoiceReason.HTTP_429,
        )) {
            val expected = requireNotNull(ChatVoiceDelivery.voiceFailureMessage(reason))
            ui.runOnIdle { ChatVoiceDelivery.reportBatchFailure("seed-lin", batchId, reason) }
            ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-voice-notice-text").fetchSemanticsNodes().isNotEmpty() }
            ui.onAllNodesWithTag("chat-voice-notice").assertCountEquals(1)
            ui.onNodeWithTag("chat-voice-notice-text").assertTextEquals(expected)
            val shownAt = ChatVoiceDelivery.batchNotices.value.getValue("seed-lin").at
            ui.runOnIdle {
                ChatVoiceDelivery.reportBatchFailure("seed-lin", batchId, reason)
                ChatVoiceDelivery.reportBatchFailure("seed-lin", batchId, reason)
            }
            ui.waitForIdle()
            ui.onAllNodesWithTag("chat-voice-notice").assertCountEquals(1)
            ui.onNodeWithTag("chat-voice-notice-text").assertTextEquals(expected)
            assertEquals(shownAt, ChatVoiceDelivery.batchNotices.value.getValue("seed-lin").at)
            ui.onNodeWithTag("chat-voice-notice-dismiss").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-voice-notice").fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test fun coldStartPersistent403FaultNoticeIsVisibleInChatAndDismissable() {
        val synthetic = SyntheticBreezeAccount(app, listOf("ui-chat-403-key"), listOf("seed-lin"))
        val oldConnections = AppServices.voiceConnections
        val fake = FakeServer(audio)
        try {
            AppServices.voiceConnections = fake.factory
            val account = BreezeVoiceAccount(app)
            val voices = runBlocking { account.refresh("ui-chat-403-key") }
            account.enable("seed-lin", true)
            account.bind("seed-lin", voices.first(), account.accountId())
            runBlocking { induceFault(account, fake, "seed-lin", 403) }

            lateinit var vm: AppState
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15000) { vm.ready }
            ui.runOnIdle { vm.open("chat", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty() }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-voice-notice-text").fetchSemanticsNodes().isNotEmpty() }
            val expected = requireNotNull(ChatVoiceDelivery.voiceFailureMessage(VoiceReason.HTTP_403))
            ui.onAllNodesWithTag("chat-voice-notice").assertCountEquals(1)
            ui.onNodeWithTag("chat-voice-notice-text").assertTextEquals(expected)
            ui.onNodeWithTag("chat-voice-notice-dismiss").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("chat-voice-notice").fetchSemanticsNodes().isEmpty() }
        } finally {
            AppServices.voiceConnections = oldConnections
            ChatVoiceDelivery.clearBatchNotices()
            synthetic.close()
        }
    }

    @Test fun refreshRecoveryAutoRemovesPersistentAndOldBatchFaultNotice() {
        val synthetic = SyntheticBreezeAccount(app, listOf("ui-chat-refresh-key"), listOf("seed-lin"))
        val oldConnections = AppServices.voiceConnections
        val fake = FakeServer(audio)
        try {
            AppServices.voiceConnections = fake.factory
            val account = BreezeVoiceAccount(app)
            val voices = runBlocking { account.refresh("ui-chat-refresh-key") }
            account.enable("seed-lin", true)
            account.bind("seed-lin", voices.first(), account.accountId())
            runBlocking { induceFault(account, fake, "seed-lin", 401) }
            ChatVoiceDelivery.reportBatchFailure("seed-lin", "batch-old-401", VoiceReason.HTTP_401)
            assertEquals("HTTP_401", account.speechFaultCode())
            assertFalse(account.speechFaultSnapshot().ready)

            lateinit var vm: AppState
            ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
            ui.waitUntil(15000) { vm.ready }
            ui.runOnIdle { vm.open("chat", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-voice-notice-text").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("chat-voice-notice-text").assertTextEquals(
                requireNotNull(ChatVoiceDelivery.voiceFailureMessage(VoiceReason.HTTP_401)),
            )

            runBlocking { account.refresh() }
            assertNull(account.speechFaultCode())
            assertTrue(account.speechFaultSnapshot().ready)
            assertTrue(account.target("seed-lin") != null)
            ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-voice-notice").fetchSemanticsNodes().isEmpty() }

            // Returning to chat after refresh still has no stale fault bar.
            ui.runOnIdle { vm.open("role-voice", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("role-voice-page").fetchSemanticsNodes().isNotEmpty() }
            ui.runOnIdle { vm.open("chat", "seed-lin") }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-history").fetchSemanticsNodes().isNotEmpty() }
            ui.waitForIdle()
            ui.onNodeWithTag("chat-voice-notice").assertDoesNotExist()
        } finally {
            AppServices.voiceConnections = oldConnections
            ChatVoiceDelivery.clearBatchNotices()
            synthetic.close()
        }
    }

    @Test fun disconnectClearsSpeechFaultAndSavedCredential() {
        val synthetic = SyntheticBreezeAccount(app, listOf("ui-disconnect-key"), listOf("seed-lin"))
        val oldConnections = AppServices.voiceConnections
        val fake = FakeServer(audio)
        try {
            AppServices.voiceConnections = fake.factory
            val account = BreezeVoiceAccount(app)
            val voices = runBlocking { account.refresh("ui-disconnect-key") }
            account.enable("seed-lin", true)
            account.bind("seed-lin", voices.first(), account.accountId())
            runBlocking { induce401(account, fake, "seed-lin") }
            val owner = account.accountId()
            assertTrue(owner.isNotEmpty())
            assertNotNull(ModelVault.existingSecret(app.noBackupFilesDir, "breezeblue-speech", "tts-$owner"))

            var dismissed = false
            ui.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    LianxuTheme {
                        BreezeVoiceConnectSheet(account, true) { dismissed = true }
                    }
                }
            }
            ui.waitUntil(10000) { ui.onAllNodesWithTag("voice-connect-sheet").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("voice-disconnect").performScrollTo().performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("voice-disconnect-confirm").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("voice-disconnect-confirm").performScrollTo().performClick()
            ui.waitUntil(5000) { dismissed }
            assertNull(account.speechFaultCode())
            assertEquals("", account.accountId())
            assertFalse(account.hasSavedCredential())
            assertNull(ModelVault.existingSecret(app.noBackupFilesDir, "breezeblue-speech", "tts-$owner"))
            val prefs = app.getSharedPreferences("breezeblue-roles", Context.MODE_PRIVATE)
            assertFalse(prefs.getBoolean("ready", false))
            assertNull(prefs.getString("speech-fault", null))
            assertNull(prefs.getString("account", null))
        } finally {
            AppServices.voiceConnections = oldConnections
            runCatching { app.getSharedPreferences("breezeblue-roles", Context.MODE_PRIVATE).edit().remove("speech-fault").commit() }
            synthetic.close()
        }
    }
}
