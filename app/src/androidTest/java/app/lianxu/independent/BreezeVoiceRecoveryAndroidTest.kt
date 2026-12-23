package app.lianxu.independent

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.service.notification.StatusBarNotification
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.cert.Certificate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/**
 * Synthetic-only BreezeBlue failure recovery coverage: 401/403 ready=false + safe fault code,
 * 429 batch-local abort without disabling the account, saved-credential refresh, and one
 * deduplicated chat notice/batch with text fallback for all 11 voice parts.
 */
class BreezeVoiceRecoveryAndroidTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val audio by lazy { inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() } }

    @Before fun notificationsReady() {
        if (Build.VERSION.SDK_INT >= 33) {
            val out = inst.uiAutomation.executeShellCommand("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
            ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
        }
        MessageNotifications.ensureChannel(manager)
        assertTrue("notifications must be enabled", manager.areNotificationsEnabled())
        assertNotEquals(NotificationManager.IMPORTANCE_NONE,
            manager.getNotificationChannel(CompanionNotifications.CHANNEL)?.importance)
        manager.cancelAll()
        ChatVoiceDelivery.clearBatchNotices()
    }

    private class FakeBreezeServer(private val audio: ByteArray) {
        @Volatile var ttsStatus = 200
        @Volatile var catalogStatus = 200
        val ttsRequests = CopyOnWriteArrayList<JSONObject>()
        val catalogPaths = CopyOnWriteArrayList<String>()
        val authKeys = CopyOnWriteArrayList<String>()
        val factory = HttpsConnectionFactory { url ->
            check(url.protocol == "https" && url.host == "api.breeze.blue") { "unexpected host" }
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
                    runCatching { getRequestProperty("xi-api-key") }.getOrNull()?.let { authKeys += it }
                    if (url.path.startsWith("/v1/text-to-speech/")) {
                        ttsRequests += JSONObject(sent.toString("UTF-8"))
                        return ttsStatus
                    }
                    catalogPaths += url.path
                    return catalogStatus
                }
                override fun getContentType(): String =
                    if (url.path.startsWith("/v1/text-to-speech/")) "audio/mpeg" else "application/json"
                override fun getInputStream(): InputStream = when {
                    url.path == "/v1/models" ->
                        """[{"model_id":"breeze-tts-2"}]""".byteInputStream()
                    url.path == "/v1/voices" ->
                        """{"voices":[{"voice_id":"v1","name":"合成音色一"},{"voice_id":"v2","name":"合成音色二"}],"has_more":false}""".byteInputStream()
                    url.path.startsWith("/v1/text-to-speech/") -> {
                        check(ttsStatus == 200) { "failure status must not return audio" }
                        audio.inputStream()
                    }
                    else -> error("unexpected BreezeBlue path ${url.path}")
                }
            }
        }
    }

    private class Harness(
        val role: String,
        val store: Store,
        val vault: ModelVault,
        val config: ModelConfig,
        val scope: CoroutineScope,
        val runner: ConversationRunner,
        val account: BreezeVoiceAccount,
        val fake: FakeBreezeServer,
        val replies: ConcurrentLinkedQueue<TextChatResult>,
    )

    private suspend fun withHarness(
        reading: AtomicBoolean = AtomicBoolean(false),
        block: suspend (Harness) -> Unit,
    ) {
        val role = "vr-${System.nanoTime()}"
        val dbName = "vr-${System.nanoTime()}.db"
        val vaultNamespace = "vr-vault-${System.nanoTime()}"
        val ownerKey = "fixture-voice-key-${System.nanoTime()}"
        val synthetic = SyntheticBreezeAccount(app, listOf(ownerKey), listOf(role))
        val store = Store(app, dbName)
        val vault = ModelVault(app, vaultNamespace, store)
        val account = BreezeVoiceAccount(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val oldConnections = AppServices.voiceConnections
        val fake = FakeBreezeServer(audio)
        val config = ModelConfig("voice-recovery-chat", "合成聊天", "custom", "https://example.invalid", "local", 128000, 2048)
        val replies = ConcurrentLinkedQueue<TextChatResult>()
        try {
            AppServices.voiceConnections = fake.factory
            store.add(listOf(Friend(role, "林间", "仅供设备测试")), false)
            vault.save(config, "fixture")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            val voices = account.refresh(ownerKey)
            assertEquals(listOf("v1", "v2"), voices.map { it.id })
            account.enable(role, true)
            account.bind(role, voices.first(), account.accountId())
            assertEquals("v1", account.target(role)?.voice)
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                    replies.poll() ?: TextChatResult.Failure(ChatFailure.NETWORK)
            }
            val repo = ProcessingRepository(store)
            val runner = ConversationRunner(
                scope, store, vault, client, repo,
                MemoryEngine(scope, repo, ModelAccess(vault), client, {}),
                {}, {}, isReadingChat = { reading.get() },
            )
            block(Harness(role, store, vault, config, scope, runner, account, fake, replies))
        } finally {
            runCatching { ChatReplyNotifications.cancelForRole(app, role) }
            runCatching { scope.coroutineContext.job.cancelAndJoin() }
            ChatRequestOwner.active.values.filter { it.title == "正在生成语音" }
                .forEach { runCatching { ChatRequestOwner.release(it) } }
            ChatVoiceDelivery.clearBatchNotices()
            ChatVoiceDelivery.pending.value = emptySet()
            ChatVoiceDelivery.pendingByRole.value = emptyMap()
            ChatVoiceDelivery.revision.value++
            runCatching {
                val turns = ChatLedger(store).all().filter { it.friendId == role }
                for (turn in turns) {
                    val message = turn.assistantMessageId?.let { store.message(it) } ?: continue
                    val parts = OrderedChatReply.decode(message.text, turn.replyLayout) ?: continue
                    parts.forEachIndexed { index, part ->
                        if (part.voice) {
                            ChatVoiceDelivery.file(app, OrderedChatReply.audioKey(turn, message.text, index, part)).delete()
                        }
                    }
                }
            }
            runCatching { account.enable(role, false) }
            runCatching { account.clearRole(role) }
            AppServices.voiceConnections = oldConnections
            runCatching { vault.delete(config.id) }
            runCatching { store.close() }
            runCatching { app.deleteDatabase(dbName) }
            runCatching { synthetic.close() }
        }
    }

    private fun orderedVoiceReply(texts: List<String>): TextChatResult.Success {
        val segments = JSONArray()
        texts.forEach { text -> segments.put(JSONObject().put("type", "voice").put("text", text)) }
        return TextChatResult.Success("", listOf(ChatToolCall("ordered", OrderedChatReply.TOOL_NAME,
            JSONObject().put("segments", segments).toString())))
    }

    private suspend fun sendAndSettle(h: Harness, text: String) {
        withContext(Dispatchers.Main.immediate) {
            assertTrue("send rejected: $text", h.runner.send(h.role, text, {}))
        }
        withTimeout(20000) {
            while (withContext(Dispatchers.Main.immediate) { h.runner.sending.isNotEmpty() }) delay(20)
        }
    }

    private suspend fun awaitPendingEmpty(role: String) {
        withTimeout(20000) {
            while (ChatVoiceDelivery.pendingByRole.value[role].orEmpty().isNotEmpty()) delay(20)
        }
    }

    private fun replyNotices(role: String): List<StatusBarNotification> = manager.activeNotifications.filter {
        MessageNotifications.isChild(it.tag, ChatReplyNotifications.TAG) && MessageNotifications.role(it) == role
    }

    private fun replyTexts(role: String): List<String> = replyNotices(role)
        .sortedBy { it.notification.sortKey }
        .map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }

    @Test fun first401403429FallsBackAllElevenVoicePartsWithSingleDedupedNotice() = runBlocking {
        val voiceTexts = (1..11).map { "语音第${it}段。" }
        for (code in listOf(401, 403, 429)) {
            withHarness(reading = AtomicBoolean(false)) { h ->
                h.fake.ttsStatus = code
                h.replies += orderedVoiceReply(voiceTexts)
                sendAndSettle(h, "整轮十一条语音")
                awaitPendingEmpty(h.role)

                val turn = ChatLedger(h.store).all().single { it.friendId == h.role }
                assertEquals(TurnState.COMPLETED, turn.state)
                val message = requireNotNull(h.store.message(requireNotNull(turn.assistantMessageId)))
                val parts = requireNotNull(OrderedChatReply.decode(message.text, turn.replyLayout))
                assertEquals(11, parts.size)
                assertEquals(voiceTexts, parts.map { it.text })
                assertTrue("all eleven parts must downgrade to text", parts.none { it.voice })
                assertEquals("only the first part may reach synthesis", 1, h.fake.ttsRequests.size)
                assertEquals("语音第1段。", h.fake.ttsRequests.single().getString("text"))

                val notice = requireNotNull(ChatVoiceDelivery.batchNotices.value[h.role])
                val reason = when (code) {
                    401 -> VoiceReason.HTTP_401
                    403 -> VoiceReason.HTTP_403
                    else -> VoiceReason.HTTP_429
                }
                assertEquals(ChatVoiceDelivery.voiceFailureMessage(reason), notice.text)
                assertEquals("chat:${turn.id}:1", notice.batchId)
                assertEquals(1, ChatVoiceDelivery.batchNotices.value.count { it.key == h.role })
                val shownAt = notice.at
                ChatVoiceDelivery.reportBatchFailure(h.role, notice.batchId, reason)
                ChatVoiceDelivery.reportBatchFailure(h.role, notice.batchId, reason)
                assertEquals(1, ChatVoiceDelivery.batchNotices.value.count { it.key == h.role })
                assertEquals(shownAt, ChatVoiceDelivery.batchNotices.value[h.role]!!.at)

                // The pending voice gate clears and the original fallback path posts text-only notifications.
                withTimeout(15000) { while (replyTexts(h.role).size != 8) delay(25) }
                val notices = replyTexts(h.role)
                assertEquals(8, notices.size)
                assertTrue("fallback notification must not keep [语音]: $notices", notices.none { "[语音]" in it })
                assertTrue(notices.any { "语音第1段。" in it })
                assertTrue(notices.any { "语音第11段。" in it })

                h.fake.ttsStatus = 200
                if (code == 429) {
                    assertNull("429 must not persist a fault code", h.account.speechFaultCode())
                    assertNotNull("429 must leave ready=true", h.account.target(h.role))
                    assertTrue(h.account.hasSavedCredential())
                    // The batch abort is local; a later batch can synthesize again.
                    h.replies += orderedVoiceReply(listOf("下一轮能说话。"))
                    sendAndSettle(h, "下一轮")
                    awaitPendingEmpty(h.role)
                    assertEquals(2, h.fake.ttsRequests.size)
                    val secondTurn = ChatLedger(h.store).all().single { it.userMessageId != turn.userMessageId }
                    assertEquals(TurnState.COMPLETED, secondTurn.state)
                    val secondMessage = requireNotNull(h.store.message(requireNotNull(secondTurn.assistantMessageId)))
                    val secondParts = requireNotNull(OrderedChatReply.decode(secondMessage.text, secondTurn.replyLayout))
                    assertEquals(1, secondParts.size)
                    assertTrue("429 must not abort the next batch", secondParts.single().voice)
                    assertEquals("下一轮能说话。", secondParts.single().text)
                } else {
                    assertEquals("HTTP_$code", h.account.speechFaultCode())
                    assertNull(h.account.target(h.role))
                    assertTrue(h.account.hasSavedCredential())
                    assertEquals(VoiceReason.SERVICE_NOT_READY, h.account.eligibility(h.role).reason)
                    val refreshed = h.account.refresh()
                    assertEquals(listOf("v1", "v2"), refreshed.map { it.id })
                    assertNull(h.account.speechFaultCode())
                    assertEquals("v1", h.account.target(h.role)?.voice)
                }
            }
            ChatVoiceDelivery.clearBatchNotices()
        }
    }

    @Test fun authFaultsRecoverWithSavedCredentialRefreshAndSwitchAccountClearsFault() = runBlocking {
        val role = "vr-account-${System.nanoTime()}"
        val synthetic = SyntheticBreezeAccount(app, listOf("account-key-one", "account-key-two"), listOf(role))
        val oldConnections = AppServices.voiceConnections
        val fake = FakeBreezeServer(audio)
        try {
            AppServices.voiceConnections = fake.factory
            val account = BreezeVoiceAccount(app)
            val voices = account.refresh("account-key-one")
            account.enable(role, true)
            account.bind(role, voices.first(), account.accountId())
            assertTrue(account.hasSavedCredential())
            assertNull(account.speechFaultCode())

            for (code in listOf(401, 403)) {
                val target = requireNotNull(account.target(role))
                fake.ttsStatus = code
                val error = runCatching {
                    account.synthesize(role, RequestedVoiceReply("合成测试。", target))
                }.exceptionOrNull()
                assertTrue(error is BreezeBlueSpeechException && error.code == code)
                assertEquals("HTTP_$code", account.speechFaultCode())
                assertNull(account.target(role))
                assertTrue("saved credential must remain usable when ready=false", account.hasSavedCredential())
                assertEquals(VoiceReason.SERVICE_NOT_READY, account.eligibility(role).reason)
                fake.ttsStatus = 200
                account.refresh()
                assertNull(account.speechFaultCode())
                assertNotNull(account.target(role))
            }

            // 429 leaves ready=true and records no fault code.
            val target = requireNotNull(account.target(role))
            fake.ttsStatus = 429
            val limited = runCatching {
                account.synthesize(role, RequestedVoiceReply("合成限流。", target))
            }.exceptionOrNull()
            assertEquals(429, (limited as BreezeBlueSpeechException).code)
            assertNull(account.speechFaultCode())
            assertEquals("v1", account.target(role)?.voice)
            assertTrue(account.hasSavedCredential())
            fake.ttsStatus = 200

            // Catalog auth failures also record the safe code and disable ready until refresh.
            for (code in listOf(401, 403)) {
                fake.catalogStatus = code
                assertTrue(runCatching { account.refresh() }.isFailure)
                assertEquals("HTTP_$code", account.speechFaultCode())
                assertNull(account.target(role))
                assertTrue(account.hasSavedCredential())
                fake.catalogStatus = 200
                account.refresh()
                assertNull(account.speechFaultCode())
                assertNotNull(account.target(role))
            }

            // Switching accounts clears the fault and removes the old credential.
            fake.catalogStatus = 403
            assertTrue(runCatching { account.refresh() }.isFailure)
            assertEquals("HTTP_403", account.speechFaultCode())
            fake.catalogStatus = 200
            account.refresh("account-key-two")
            assertNull(account.speechFaultCode())
            assertEquals(stableDigest("account-key-two"), account.accountId())
            assertTrue(account.hasSavedCredential())
            assertEquals(VoiceReason.NO_VOICE, account.eligibility(role).reason)
            assertEquals(listOf("v1", "v2"), account.voices().map { it.id })
        } finally {
            AppServices.voiceConnections = oldConnections
            runCatching { BreezeVoiceAccount(app).clearRole(role) }
            runCatching { synthetic.close() }
        }
    }
}
