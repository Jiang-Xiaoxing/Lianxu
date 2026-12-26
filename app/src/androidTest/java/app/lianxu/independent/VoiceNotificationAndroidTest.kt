package app.lianxu.independent

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/** End-to-end anti-race coverage for voice reply system notifications. */
class VoiceNotificationAndroidTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before fun notificationsReady() {
        if (Build.VERSION.SDK_INT >= 33) {
            val out = inst.uiAutomation.executeShellCommand("pm grant ${app.packageName} android.permission.POST_NOTIFICATIONS")
            ParcelFileDescriptor.AutoCloseInputStream(out).use { it.readBytes() }
        }
        MessageNotifications.ensureChannel(manager)
        assertTrue("notifications must be enabled", manager.areNotificationsEnabled())
        assertNotEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(CompanionNotifications.CHANNEL)?.importance)
        manager.cancelAll()
    }

    private class Harness(
        val role: String,
        val store: Store,
        val vault: ModelVault,
        val config: ModelConfig,
        val scope: CoroutineScope,
        val runner: ConversationRunner,
        val account: BreezeVoiceAccount,
        val speechRequests: CopyOnWriteArrayList<String>,
        val speechPayloads: CopyOnWriteArrayList<JSONObject>,
        val reading: AtomicBoolean,
        val stickerId: String?,
    )

    private suspend fun withHarness(
        withSticker: Boolean = false,
        ownForegroundRequests: Boolean = false,
        reading: AtomicBoolean = AtomicBoolean(false),
        readingThrows: Boolean = false,
        speech: (JSONObject) -> Int = { 200 },
        model: suspend (TextChatRequest) -> TextChatResult,
        block: suspend (Harness) -> Unit,
    ) {
        val role = "vn-${System.nanoTime()}"
        val synthetic = SyntheticBreezeAccount(app, listOf("vn-account"), listOf(role))
        val dbName = "vn-${System.nanoTime()}.db"
        val store = Store(app, dbName)
        val vault = ModelVault(app, "vn-vault-${System.nanoTime()}", store)
        val account = BreezeVoiceAccount(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val oldConnections = AppServices.voiceConnections
        val audio = inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() }
        val speechRequests = CopyOnWriteArrayList<String>()
        val speechPayloads = CopyOnWriteArrayList<JSONObject>()
        val config = ModelConfig("local-voice", "本地语音", "custom", "https://example.invalid", "local", 128000, 2048)
        try {
            AppServices.voiceConnections = HttpsConnectionFactory { url: URL ->
                val data = ByteArrayOutputStream()
                val isSpeech = url.path.contains("text-to-speech")
                object : HttpsURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "fixture"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream() = data
                    override fun getResponseCode(): Int {
                        if (!isSpeech) return 200
                        val body = JSONObject(data.toString("UTF-8"))
                        speechPayloads += body
                        speechRequests += body.getString("text")
                        return speech(body)
                    }
                    override fun getContentType() = if (isSpeech) "audio/mpeg" else "application/json"
                    override fun getInputStream() = when (url.path) {
                        "/v1/models" -> """[{"model_id":"breeze-tts-2"}]""".byteInputStream()
                        "/v1/voices" -> """{"voices":[{"voice_id":"v","name":"样例"}],"has_more":false}""".byteInputStream()
                        else -> audio.inputStream()
                    }
                }
            }
            store.add(listOf(Friend(role, "林间", "仅供设备测试")), false)
            val companion = CompanionRepository(store)
            companion.setPolicy(role, true, "test")
            store.savePreference(QuietHours.KEY, QuietHours(enabled = false).encode())
            vault.save(config, "fixture")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            val voice = account.refresh("vn-account").single()
            account.enable(role, true)
            account.bind(role, voice, account.accountId())
            var stickerId: String? = null
            if (withSticker) {
                assertTrue(Stickers.add(store, StickerFixtures.gif.inputStream()))
                val entry = Stickers.list(store.readableDatabase).single()
                assertTrue(Stickers.update(store.writableDatabase, entry, "挥手"))
                assertEquals(1, Stickers.list(store.readableDatabase).size)
                stickerId = "挥手"
            }
            val client = object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = model(request)
            }
            val repo = ProcessingRepository(store)
            val runner = ConversationRunner(
                scope, store, vault, client, repo,
                MemoryEngine(scope, repo, ModelAccess(vault), client, {}),
                {}, {}, ownForegroundRequests = ownForegroundRequests,
                isReadingChat = {
                    if (readingThrows) throw android.database.sqlite.SQLiteDatabaseLockedException("synthetic lock")
                    reading.get()
                },
            )
            block(Harness(role, store, vault, config, scope, runner, account, speechRequests, speechPayloads, reading, stickerId))
        } finally {
            runCatching { ChatReplyNotifications.cancelForRole(app, role) }
            scope.coroutineContext.job.cancelAndJoin()
            ChatRequestOwner.active.values.filter { it.title == "正在生成语音" }.forEach { runCatching { ChatRequestOwner.release(it) } }
            ChatVoiceDelivery.pending.value = emptySet()
            ChatVoiceDelivery.pendingByRole.value = emptyMap()
            ChatVoiceDelivery.revision.value++
            runCatching {
                val turns = ChatLedger(store).all().filter { it.friendId == role }
                for (turn in turns) {
                    val msg = turn.assistantMessageId?.let { store.message(it) } ?: continue
                    val parts = OrderedChatReply.decode(msg.text, turn.replyLayout) ?: continue
                    parts.forEachIndexed { index, part ->
                        if (part.voice) ChatVoiceDelivery.file(app, OrderedChatReply.audioKey(turn, msg.text, index, part)).delete()
                    }
                }
            }
            runCatching { Stickers.directory(store).deleteRecursively() }
            runCatching { account.enable(role, false) }
            runCatching { account.clearRole(role) }
            AppServices.voiceConnections = oldConnections
            runCatching { vault.delete(config.id) }
            runCatching { store.close() }
            runCatching { app.deleteDatabase(dbName) }
            runCatching { synthetic.close() }
        }
    }

    private suspend fun sendAndSettle(h: Harness, text: String) {
        withContext(Dispatchers.Main) { assertTrue("send rejected: $text", h.runner.send(h.role, text, {})) }
        withTimeout(15000) { while (withContext(Dispatchers.Main) { h.runner.sending.isNotEmpty() }) delay(20) }
    }

    private suspend fun awaitPendingEmpty(role: String) {
        withTimeout(15000) { ChatVoiceDelivery.pendingByRole.first { it[role].orEmpty().isEmpty() } }
    }

    private fun replies(role: String) = manager.activeNotifications.filter {
        MessageNotifications.isChild(it.tag, ChatReplyNotifications.TAG) && MessageNotifications.role(it) == role
    }
    private fun summaries(role: String) = manager.activeNotifications.filter {
        it.notification.group == "lianxu-role-$role" &&
            it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
    }
    private fun texts(role: String) = replies(role).sortedBy { it.notification.sortKey }
        .map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }
    private suspend fun awaitReplies(role: String, count: Int) {
        withTimeout(15000) { while (replies(role).size != count) delay(25) }
    }

    private fun voiceReply(body: String, stickerId: String? = null, withSticker: Boolean = false): TextChatResult.Success {
        val arguments = if (!withSticker) {
            """{"text":"$body"}"""
        } else {
            """{"segments":[{"type":"text","text":"先说"},{"type":"voice","text":"语音一"},{"type":"sticker","label":"$stickerId"},{"type":"voice","text":"语音二"},{"type":"text","text":"收尾"}]}"""
        }
        return TextChatResult.Success("", listOf(ChatToolCall("v", if (withSticker) SendSticker.NAME else OrderedChatReply.TOOL_NAME, arguments)))
    }

    @Test fun mixedVoiceWaitsWithoutBlockingRoleThenPostsOneOrderedBatchWithFallbackText() = runBlocking {
        val speechStarted = CountDownLatch(1)
        val speechGate = CountDownLatch(1)
        val reading = AtomicBoolean(true)
        val responses = CopyOnWriteArrayList<TextChatResult>()
        var stickerId: String? = null
        withHarness(
            withSticker = true, reading = reading,
            speech = { body ->
                val text = body.getString("text")
                if (text.startsWith("语音一")) {
                    speechStarted.countDown()
                    check(speechGate.await(20, TimeUnit.SECONDS)) { "speech gate timed out" }
                    200
                } else if (text.startsWith("语音二")) 503 else 200
            },
            model = { synchronized(responses) { responses.removeAt(0) } },
        ) { h ->
            stickerId = h.stickerId
            responses += voiceReply("", stickerId, withSticker = true)
            responses += TextChatResult.Success("第二条文字")
            try {
                sendAndSettle(h, "混排语音")
                if (!speechStarted.await(10, TimeUnit.SECONDS)) {
                    val turnsNow = ChatLedger(h.store).all().filter { it.friendId == h.role }
                    val textsNow = turnsNow.map { it.state to it.failureDetail to (it.assistantMessageId?.let { id -> h.store.message(id)?.text }) }
                    val partsNow = turnsNow.firstOrNull()?.assistantMessageId?.let { id -> h.store.message(id)?.let { m -> OrderedChatReply.decode(m.text, turnsNow.first().replyLayout) } }
                    fail("speech must start; turns=$textsNow parts=$partsNow target=${h.account.target(h.role)} requests=${h.speechRequests} pending=${ChatVoiceDelivery.pendingByRole.value}")
                }
                assertTrue("first reply must finish without waiting for voice", h.runner.sending.isEmpty())
                assertTrue(ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isNotEmpty())
                assertTrue("must not post before voice audio is ready", replies(h.role).isEmpty())

                // Same role can still send and complete another turn while the voice reply is pending.
                sendAndSettle(h, "第二条")
                val turns = ChatLedger(h.store).all().filter { it.friendId == h.role }
                assertEquals(2, turns.size)
                assertTrue(turns.all { it.state == TurnState.COMPLETED })
                assertTrue("reading chat suppresses both notices", replies(h.role).isEmpty())

                // Leave the chat while the first voice is still missing: the completed text turn stays suppressed,
                // and only the voice reply is posted once its audio/fallback settles.
                reading.set(false)
                assertTrue(replies(h.role).isEmpty())
                speechGate.countDown()
                awaitPendingEmpty(h.role)
                awaitReplies(h.role, 5)
                assertEquals(listOf("先说", "[语音]", "[表情：挥手]", "语音二", "收尾"), texts(h.role))
                val voiceTurn = turns.single { it.userMessageId == turns.minOf { t -> t.userMessageId } }
                val saved = requireNotNull(voiceTurn.assistantMessageId)
                assertTrue(replies(h.role).all { MessageNotifications.messageId(it) == saved })
                assertTrue(replies(h.role).sortedBy { it.notification.sortKey }.zipWithNext().all { (a, b) -> a.notification.`when` < b.notification.`when` })
                assertEquals(1, summaries(h.role).size)
            } finally {
                speechGate.countDown()
            }
        }
    }

    @Test fun voiceNotificationSuppressesWhenStillReadingAndPostsAfterLeavingPendingVoice() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        withHarness(
            reading = AtomicBoolean(true),
            speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
            model = { voiceReply("语音内容") },
        ) { h ->
            try {
                sendAndSettle(h, "看聊天时发语音")
                assertTrue(started.await(10, TimeUnit.SECONDS))
                gate.countDown()
                awaitPendingEmpty(h.role)
                delay(400)
                assertTrue("reading the chat must suppress the settled voice notification", replies(h.role).isEmpty())
            } finally {
                gate.countDown()
            }
        }

        val gate2 = CountDownLatch(1)
        val started2 = CountDownLatch(1)
        withHarness(
            reading = AtomicBoolean(true),
            speech = { started2.countDown(); check(gate2.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
            model = { voiceReply("离开后语音") },
        ) { h ->
            try {
                sendAndSettle(h, "只看到正在说话就切走")
                assertTrue(started2.await(10, TimeUnit.SECONDS))
                assertTrue("no premature notice while voice pending", replies(h.role).isEmpty())
                h.reading.set(false)
                gate2.countDown()
                awaitPendingEmpty(h.role)
                awaitReplies(h.role, 1)
                assertEquals(listOf("[语音]"), texts(h.role))
            } finally {
                gate2.countDown()
            }
        }
    }

    @Test fun pendingVoiceNotificationIsDroppedWhenMessageSourceOrBodyChangesDuringWait() = runBlocking {
        val variants = listOf(
            "delete-message" to { h: Harness, turn: ChatTurn, saved: Long -> h.store.writableDatabase.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,1,1)", arrayOf(saved.toString())) },
            "delete-source" to { h: Harness, turn: ChatTurn, saved: Long -> h.store.writableDatabase.execSQL("INSERT OR REPLACE INTO message_state(message_id,revision,deleted) VALUES(?,1,1)", arrayOf(turn.userMessageId.toString())) },
            "rewrite-message" to { h: Harness, turn: ChatTurn, saved: Long -> h.store.writableDatabase.execSQL("UPDATE messages SET body=? WHERE id=?", arrayOf("改写后的正文", saved.toString())) },
            "rewrite-source" to { h: Harness, turn: ChatTurn, saved: Long -> h.store.writableDatabase.execSQL("UPDATE messages SET body=? WHERE id=?", arrayOf("改写后的来源", turn.userMessageId.toString())) },
            "bump-source-revision" to { h: Harness, turn: ChatTurn, _: Long -> h.store.writableDatabase.execSQL("UPDATE chat_turns SET source_revision=source_revision+1 WHERE id=?", arrayOf(turn.id)) },
        )
        for ((name, mutate) in variants) {
            val gate = CountDownLatch(1)
            val started = CountDownLatch(1)
            withHarness(
                reading = AtomicBoolean(false),
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { voiceReply("将失效语音") },
            ) { h ->
                try {
                    sendAndSettle(h, "等待中失效-$name")
                    assertTrue(started.await(10, TimeUnit.SECONDS))
                    val turn = ChatLedger(h.store).all().single { it.friendId == h.role }
                    mutate(h, turn, requireNotNull(turn.assistantMessageId))
                    gate.countDown()
                    awaitPendingEmpty(h.role)
                    delay(500)
                    assertTrue("$name must not post a notification", replies(h.role).isEmpty())
                } finally {
                    gate.countDown()
                }
            }
        }
    }

    @Test fun coldRestoreReceiptWithCachedVoicePostsImmediatelyWithoutSynthesis() = runBlocking {
        withHarness(
            model = { error("cold restore must not call the model") },
        ) { h ->
            val ledger = ChatLedger(h.store, "cold-${System.nanoTime()}")
            val repo = ProcessingRepository(h.store)
            val companion = CompanionRepository(h.store) { System.currentTimeMillis() }
            companion.checkContinuity(CompanionRuntime.owner)
            companion.beginInput(h.role)
            val turn = ledger.begin(h.role, "冷恢复语音请求", h.config.id)
            val context = ledger.context(turn.id)
            val parts = listOf(ReplyPart("冷恢复语音", true))
            val body = OrderedChatReply.body(parts)
            val layout = OrderedChatReply.encode(parts)
            val target = requireNotNull(h.account.target(h.role))
            val key = OrderedChatReply.audioKey(turn, body, 0, parts[0])
            val cached = ChatVoiceDelivery.file(app, key).apply {
                parentFile?.mkdirs()
                writeBytes(inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() })
            }
            assertTrue(cached.isFile)
            val receipt = ReceivedChatReply(
                bubbles = listOf(body), reasoning = "", contextStamp = context.legacyStamp,
                referencesStamp = repo.referenceStamp(h.store.readableDatabase, h.role),
                configStamp = stableDigest(h.config.toString()), companion = companion.snapshot(h.role),
                images = ReceivedImageEffects(false, "", emptyMap(), emptyList(), emptyList(), null),
                memory = ReceivedMemoryEffects(emptyMap(), 0, stableDigest(Gson().toJson(repo.memoryRules(h.store.readableDatabase)))),
                recordAccepted = false, replyLayout = layout, voiceTarget = target,
            )
            assertTrue(ledger.saveReceived(turn, receipt, ChatAttemptLease()) { true })
            withContext(Dispatchers.Main) { h.runner.restoreReceived() }
            withTimeout(15000) {
                while (true) {
                    val state = ChatLedger(h.store).all().single { it.id == turn.id }.state
                    val sending = withContext(Dispatchers.Main) { h.runner.sending.isNotEmpty() }
                    if (state != TurnState.PENDING && !sending) break
                    delay(20)
                }
            }
            awaitReplies(h.role, 1)
            assertEquals(listOf("[语音]"), texts(h.role))
            assertTrue("cached audio must not trigger synthesis", h.speechRequests.isEmpty())
            val done = ChatLedger(h.store).all().single { it.id == turn.id }
            assertEquals(TurnState.COMPLETED, done.state)
            assertEquals(body, h.store.message(requireNotNull(done.assistantMessageId))?.text)
        }
    }

    @Test fun stopDuringVoicePendingCancelsSynthesisDegradesAndReleasesKeepAliveSlot() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use {
            withHarness(
                reading = AtomicBoolean(false),
                ownForegroundRequests = true,
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { voiceReply("被停止语音") },
            ) { h ->
                try {
                    sendAndSettle(h, "退后台保活然后点停止")
                    assertTrue(started.await(10, TimeUnit.SECONDS))
                    withTimeout(10000) {
                        while (ChatRequestOwner.active.values.none { it.title == "正在生成语音" }) delay(20)
                    }
                    val slot = ChatRequestOwner.active.values.singleOrNull { it.title == "正在生成语音" }
                    assertNotNull("keepalive slot must cover the voice wait", slot)
                    assertTrue(ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isNotEmpty())
                    withTimeout(8000) {
                        while (manager.activeNotifications.none { it.id == slot!!.notificationId }) delay(30)
                    }
                    manager.activeNotifications.single { it.id == slot!!.notificationId }
                        .notification.actions.single().actionIntent.send()
                    withTimeout(8000) {
                        while (ChatRequestOwner.active.values.none { it.id == slot!!.id }) delay(20)
                    }
                    assertTrue("slot remains until fallback wait finishes", ChatRequestOwner.active.values.any { it.id == slot!!.id })
                    assertTrue("must not notify before synthesis/fallback settles", replies(h.role).isEmpty())
                    gate.countDown()
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 1)
                    assertEquals(listOf("被停止语音"), texts(h.role))
                    withTimeout(10000) {
                        while (ChatRequestOwner.active.values.any { it.id == slot!!.id } || ChatRequestOwner.service != null) delay(30)
                    }
                    val turn = ChatLedger(h.store).all().single { it.friendId == h.role }
                    val parts = OrderedChatReply.decode(
                        requireNotNull(h.store.message(requireNotNull(turn.assistantMessageId))).text,
                        turn.replyLayout,
                    )
                    assertNotNull(parts)
                    assertTrue("stopped synthesis must have downgraded the layout", parts!!.none { it.voice })
                } finally {
                    gate.countDown()
                }
            }
        }
    }

    private suspend fun seedResearchTask(h: Harness, question: String, answer: String, parts: List<ReplyPart>?): String {
        val tasks = ResearchTasks(h.store)
        val ledger = ChatLedger(h.store)
        val source = requireNotNull(AppServices.researchSource)
        val stamp = requireNotNull(ModelAccess(h.vault).researchCredential()).stamp
        val turn = ledger.begin(h.role, question, h.config.id)
        val id = tasks.submit(turn, question, source.id, stamp) { true }
        assertTrue(ledger.finish(turn.id, turn.attempt, "好的，我查一下。"))
        h.store.writableDatabase.execSQL("UPDATE research_tasks SET state='ready',answer=? WHERE id=?", arrayOf<Any>(answer, id))
        if (parts != null) {
            val target = requireNotNull(h.account.target(h.role))
            val staged = requireNotNull(ResearchOutput(answer, parts, target = target).staged())
            ResearchDelivery.write(h.store.writableDatabase, id, staged)
        }
        return id
    }

    @Test fun concurrentResearchPublishSynthesizesOnceAndWaitsBeforePosting() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run") }
            withHarness(
                speech = { body -> started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { error("no chat model") },
            ) { h ->
                val parts = listOf(ReplyPart("并发研究语音", true))
                val answer = OrderedChatReply.body(parts)
                val id = seedResearchTask(h, "并发研究问题", answer, parts)
                val first = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                val second = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                try {
                    assertTrue("research speech must start", started.await(10, TimeUnit.SECONDS))
                    delay(350)
                    assertTrue("concurrent publish must not post before synthesis settles", replies(h.role).isEmpty())
                    assertEquals("only one synthesis batch may be triggered", 1, h.speechRequests.size)
                    gate.countDown()
                    assertTrue(withTimeout(15000) { first.await() })
                    assertTrue(withTimeout(15000) { second.await() })
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 1)
                    assertEquals(listOf("[语音]"), texts(h.role))
                    assertEquals(1, h.speechRequests.size)
                    assertTrue(requireNotNull(ResearchTasks(h.store).one(id)).notified)
                } finally {
                    gate.countDown()
                }
            }
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
        }
    }

    @Test fun deletingResearchSourceDuringSynthesisClosesNoticeAndColdRerunDoesNotPostOldAnswer() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run") }
            withHarness(
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { error("no chat model") },
            ) { h ->
                val parts = listOf(ReplyPart("删源研究语音", true))
                val answer = OrderedChatReply.body(parts)
                val id = seedResearchTask(h, "删源研究问题", answer, parts)
                val job = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                try {
                    assertTrue("research speech must start", started.await(10, TimeUnit.SECONDS))
                    val sourceId = requireNotNull(ResearchTasks(h.store).one(id)).source
                    val changes = SourceChanges(ProcessingRepository(h.store))
                    changes.confirmChatDeletion(changes.previewChatDeletion(h.role, setOf(sourceId)), false)
                    gate.countDown()
                    assertTrue(withTimeout(15000) { job.await() })
                    awaitPendingEmpty(h.role)
                    delay(350)
                    assertTrue("deleted source must suppress the voice notification", replies(h.role).isEmpty())
                    assertTrue("confirmed-invalid notice must close notified for the same attempt/message",
                        requireNotNull(ResearchTasks(h.store).one(id)).notified)

                    // Cold-style rerun of the same persisted (now unnotified) task must not replay the old answer.
                    h.store.writableDatabase.execSQL("UPDATE research_tasks SET notified=0 WHERE id=?", arrayOf(id))
                    assertTrue(withTimeout(15000) { ResearchRuntime.run(h.store, h.vault, id) })
                    delay(350)
                    assertTrue("cold rerun must not post an old answer", replies(h.role).isEmpty())
                    assertTrue("cold rerun must close notified", requireNotNull(ResearchTasks(h.store).one(id)).notified)
                } finally {
                    gate.countDown()
                }
            }
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
        }
    }

    @Test fun sourceChangesBubbleDeleteDuringResearchSynthesisSuppressesNotice() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run") }
            withHarness(
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { error("no chat model") },
            ) { h ->
                val parts = listOf(ReplyPart("研究文字段", false), ReplyPart("研究语音段", true))
                val answer = OrderedChatReply.body(parts)
                val id = seedResearchTask(h, "删气泡研究问题", answer, parts)
                val job = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                try {
                    assertTrue("research speech must start", started.await(10, TimeUnit.SECONDS))
                    val delivered = requireNotNull(ResearchTasks(h.store).one(id))
                    val messageId = delivered.message
                    assertTrue(messageId > 0)
                    val layout = requireNotNull(delivered.layout)
                    val message = requireNotNull(h.store.message(messageId))
                    val changes = SourceChanges(ProcessingRepository(h.store))
                    val plan = changes.previewChatBubbleDeletion(message, 0, "text", layout)
                    changes.confirmChatDeletion(plan, false)
                    gate.countDown()
                    assertTrue(withTimeout(15000) { job.await() })
                    awaitPendingEmpty(h.role)
                    delay(350)
                    assertTrue("bubble-deleted research reply must not notify", replies(h.role).isEmpty())
                    assertTrue(requireNotNull(ResearchTasks(h.store).one(id)).notified)
                } finally {
                    gate.countDown()
                }
            }
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
        }
    }

    @Test fun inlineResearchSharingAssistantMessagePrefersChatTurnVoiceLayout() = runBlocking {
        withHarness(model = { error("no chat model") }) { h ->
            val ledger = ChatLedger(h.store)
            val parts = listOf(ReplyPart("语音原文秘密", true))
            val body = OrderedChatReply.body(parts)
            val layout = OrderedChatReply.encode(parts)
            val pending = ledger.begin(h.role, "同轮联网问题", h.config.id)
            assertTrue(ledger.finishWithMemory(
                pending.id, pending.attempt, body,
                onCompleted = { db: android.database.sqlite.SQLiteDatabase -> OrderedChatReply.save(db, pending.id, layout) },
                displayReasoning = "", layout = layout,
            ))
            val completed = requireNotNull(ledger.all().firstOrNull { it.id == pending.id })
            val saved = requireNotNull(completed.assistantMessageId)
            val audio = inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() }
            ChatVoiceDelivery.file(app, OrderedChatReply.audioKey(completed, body, 0, parts[0])).apply {
                parentFile?.mkdirs()
                writeBytes(audio)
            }
            val db = h.store.writableDatabase
            val revision = db.rawQuery("SELECT source_revision FROM chat_turns WHERE id=?", arrayOf(completed.id)).use {
                check(it.moveToFirst()); it.getLong(0)
            }
            val taskId = "inline-${System.nanoTime()}"
            db.execSQL(
                """INSERT INTO research_tasks(id,friend_id,turn_id,source_id,revision,attempt,backend,question,stamp,state,steps,followed,evidence,answer,message_id,updated,owner,notified)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf<Any>(taskId, h.role, completed.id, completed.userMessageId, revision, completed.attempt,
                    "search", "inline q", "stamp", "done", 0, 0, "[]", body, saved, System.currentTimeMillis(), "", 1),
            )
            ResearchDelivery.write(db, taskId, JSONObject().put("layout",
                OrderedChatReply.encode(listOf(ReplyPart("错误研究布局", false)))).toString())
            assertEquals(LocalResult.SUBMITTED, ChatReplyNotifications.post(h.store, h.role, "inline-anchor", saved) { false })
            awaitReplies(h.role, 1)
            assertEquals(listOf("[语音]"), texts(h.role))
            assertFalse(texts(h.role).single().contains("语音原文秘密"))
        }
    }

    @Test fun researchStopDuringDoneVoiceWaitCancelsSynthesisDegradesAndCloses() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run") }
            withHarness(
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { error("no chat model") },
            ) { h ->
                val parts = listOf(ReplyPart("研究取消降级", true))
                val answer = OrderedChatReply.body(parts)
                val id = seedResearchTask(h, "取消研究问题", answer, parts)
                val job = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                try {
                    assertTrue("research speech must start", started.await(10, TimeUnit.SECONDS))
                    withTimeout(8000) {
                        while (ResearchTasks(h.store).one(id)?.state != "done" ||
                            ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isEmpty()) delay(20)
                    }
                    delay(200)
                    ResearchRuntime.cancel(h.store, h.vault, id)
                    gate.countDown()
                    assertTrue(withTimeout(15000) { job.await() })
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 1)
                    assertEquals(listOf("研究取消降级"), texts(h.role))
                    val latest = requireNotNull(ResearchTasks(h.store).one(id))
                    assertEquals("done", latest.state)
                    assertTrue(latest.notified)
                    val layout = requireNotNull(ResearchDelivery.metadata(h.store.writableDatabase, id)?.optString("layout"))
                    assertTrue(requireNotNull(OrderedChatReply.decode(latest.answer, layout)).none { it.voice })
                } finally {
                    gate.countDown()
                }
            }
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
        }
    }

    @Test fun voiceWaitJobSwallowsDatabaseLockedExceptionWithoutCrashing() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        withHarness(
            readingThrows = true,
            speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
            model = { voiceReply("锁异常语音") },
        ) { h ->
            try {
                sendAndSettle(h, "锁异常测试")
                assertTrue(started.await(10, TimeUnit.SECONDS))
                gate.countDown()
                awaitPendingEmpty(h.role)
                delay(700)
                assertTrue("failed visibility check must be swallowed and post nothing", replies(h.role).isEmpty())
            } finally {
                gate.countDown()
            }
        }
    }

    @Test fun newMessageImmediatelyAfterVoiceCommitKeepsKeepAliveAndVoiceNotice() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val responses = CopyOnWriteArrayList<TextChatResult>().apply {
            add(voiceReply("打断保活语音"))
            add(TextChatResult.Success("第二条文字"))
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            withHarness(
                ownForegroundRequests = true,
                reading = AtomicBoolean(false),
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { synchronized(responses) { responses.removeAt(0) } },
            ) { h ->
                try {
                    sendAndSettle(h, "保活语音")
                    assertTrue(started.await(10, TimeUnit.SECONDS))
                    withTimeout(10000) {
                        while (ChatRequestOwner.active.values.none { it.title == "正在生成语音" }) delay(20)
                    }
                    // A new same-role message arrives while the first voice is still pending.
                    sendAndSettle(h, "立即打断的新消息")
                    assertTrue("new_message stop must not drop the voice keepalive slot",
                        ChatRequestOwner.active.values.any { it.title == "正在生成语音" })
                    gate.countDown()
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 2)
                    assertTrue(texts(h.role).contains("[语音]"))
                    assertTrue(texts(h.role).contains("第二条文字"))
                    withTimeout(10000) {
                        while (ChatRequestOwner.active.values.any { it.title == "正在生成语音" } || ChatRequestOwner.service != null) delay(30)
                    }
                } finally {
                    gate.countDown()
                }
            }
        }
    }

    @Test fun researchDoubleWaiterCancelKeepsBatchForStopAndThirdWaiterDoesNotPreempt() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run") }
            withHarness(
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { error("no chat model") },
            ) { h ->
                val parts = listOf(ReplyPart("双等待者语音", true))
                val answer = OrderedChatReply.body(parts)
                val id = seedResearchTask(h, "双等待者问题", answer, parts)
                val jobs = CopyOnWriteArrayList<Job>()
                try {
                    val first = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                    jobs += first
                    assertTrue("research speech must start", started.await(10, TimeUnit.SECONDS))
                    withTimeout(8000) {
                        while (ResearchTasks(h.store).one(id)?.state != "done" ||
                            ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isEmpty()) delay(20)
                    }
                    delay(150)
                    val second = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                    jobs += second
                    delay(250)
                    assertTrue("second waiter must not post before TTS settles", replies(h.role).isEmpty())
                    first.cancelAndJoin()
                    delay(150)
                    val third = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                    jobs += third
                    delay(300)
                    assertTrue("third waiter must not preempt the still pending TTS with original text", replies(h.role).isEmpty())
                    assertEquals(1, h.speechRequests.size)
                    // Even after one waiter was cancelled, stop must still cancel this batch's synthesis jobs.
                    ResearchRuntime.cancel(h.store, h.vault, id)
                    gate.countDown()
                    assertTrue(withTimeout(15000) { second.await() })
                    assertTrue(withTimeout(15000) { third.await() })
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 1)
                    assertEquals(listOf("双等待者语音"), texts(h.role))
                    assertTrue(requireNotNull(ResearchTasks(h.store).one(id)).notified)
                } finally {
                    gate.countDown()
                    jobs.forEach { it.cancel() }
                }
            }
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
        }
    }

    @Test fun researchSingleWaiterCancelledThenImmediateRerunStillWaitsInFlightTtsForVoicePlaceholder() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run") }
            withHarness(
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { error("no chat model") },
            ) { h ->
                val parts = listOf(ReplyPart("重入等待语音", true))
                val answer = OrderedChatReply.body(parts)
                val id = seedResearchTask(h, "重入等待问题", answer, parts)
                val jobs = CopyOnWriteArrayList<Job>()
                try {
                    val first = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                    jobs += first
                    assertTrue("research speech must start", started.await(10, TimeUnit.SECONDS))
                    withTimeout(8000) {
                        while (ResearchTasks(h.store).one(id)?.state != "done" ||
                            ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isEmpty()) delay(20)
                    }
                    delay(150)
                    first.cancelAndJoin()
                    assertTrue("TTS must still be in flight after cancelling the first waiter",
                        ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isNotEmpty())
                    delay(200)
                    assertTrue(replies(h.role).isEmpty())

                    val rerun = async(Dispatchers.Default) { ResearchRuntime.run(h.store, h.vault, id) }
                    jobs += rerun
                    delay(350)
                    assertTrue("immediate same-process rerun must wait for in-flight TTS instead of posting original text",
                        replies(h.role).isEmpty())
                    assertEquals(1, h.speechRequests.size)
                    gate.countDown()
                    assertTrue(withTimeout(15000) { rerun.await() })
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 1)
                    assertEquals(listOf("[语音]"), texts(h.role))
                    assertEquals(1, h.speechRequests.size)
                    assertTrue(requireNotNull(ResearchTasks(h.store).one(id)).notified)
                } finally {
                    gate.countDown()
                    jobs.forEach { it.cancel() }
                }
            }
        } finally {
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
        }
    }

    @Test fun newMessageRightAfterCommittedHandoffKeepsVoiceDispatchKeepAliveAndNotice() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val responses = CopyOnWriteArrayList<TextChatResult>().apply {
            add(voiceReply("提交后语音"))
            add(TextChatResult.Success("打断后的文字"))
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            withHarness(
                ownForegroundRequests = true,
                reading = AtomicBoolean(false),
                speech = { started.countDown(); check(gate.await(20, TimeUnit.SECONDS)) { "gate timeout" }; 200 },
                model = { synchronized(responses) { responses.removeAt(0) } },
            ) { h ->
                val fired = AtomicBoolean(false)
                ChatReplyTestProbe.afterCommitBeforeVoiceDispatch = {
                    if (fired.compareAndSet(false, true)) {
                        assertTrue("new same-role message during committed handoff must be accepted",
                            h.runner.send(h.role, "打断新消息", {}))
                    }
                }
                try {
                    withContext(Dispatchers.Main) { assertTrue(h.runner.send(h.role, "提交后立即打断", {})) }
                    assertTrue("committed reply must still dispatch voice synthesis", started.await(10, TimeUnit.SECONDS))
                    assertTrue(fired.get())
                    withTimeout(20000) {
                        while (true) {
                            val twoCompleted = ChatLedger(h.store).all().filter { it.friendId == h.role }
                                .count { it.state == TurnState.COMPLETED } >= 2
                            val idle = withContext(Dispatchers.Main) { h.runner.sending.isEmpty() }
                            if (twoCompleted && idle) break
                            delay(30)
                        }
                    }
                    withTimeout(10000) {
                        while (ChatRequestOwner.active.values.none { it.title == "正在生成语音" }) delay(20)
                    }
                    assertTrue(ChatVoiceDelivery.pendingByRole.value[h.role].orEmpty().isNotEmpty())
                    gate.countDown()
                    awaitPendingEmpty(h.role)
                    awaitReplies(h.role, 2)
                    val delivered = texts(h.role)
                    assertTrue("old committed voice reply must still notify with [语音]: $delivered", delivered.contains("[语音]"))
                    assertTrue("new same-role message must deliver normally: $delivered", delivered.contains("打断后的文字"))
                    withTimeout(10000) {
                        while (ChatRequestOwner.active.values.any { it.title == "正在生成语音" } || ChatRequestOwner.service != null) delay(30)
                    }
                    val turns = ChatLedger(h.store).all().filter { it.friendId == h.role }
                    assertEquals(2, turns.size)
                    assertTrue(turns.all { it.state == TurnState.COMPLETED })
                    val oldTurn = turns.minBy { it.userMessageId }
                    val oldMessage = requireNotNull(h.store.message(requireNotNull(oldTurn.assistantMessageId)))
                    assertTrue(oldMessage.text.contains("提交后语音"))
                } finally {
                    ChatReplyTestProbe.afterCommitBeforeVoiceDispatch = null
                    gate.countDown()
                }
            }
        }
    }

    @Test fun researchVoiceWaitsOutsideNotificationLockAndShowsVoiceOrFallbackText() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        val previousSource = AppServices.researchSource
        val previousClient = AppServices.createTextClient
        val speechPayloads = CopyOnWriteArrayList<JSONObject>()
        val synthetic = SyntheticBreezeAccount(app, listOf("vn-account"), listOf())
        val roleA = "vn-research-a-${System.nanoTime()}"
        val roleB = "vn-research-b-${System.nanoTime()}"
        val dbName = "vn-research-${System.nanoTime()}.db"
        val store = Store(app, dbName)
        val vault = ModelVault(app, "vn-research-vault-${System.nanoTime()}", store)
        val account = BreezeVoiceAccount(app)
        val oldConnections = AppServices.voiceConnections
        val audio = inst.context.assets.open("voice/modulated-tone.mp3").use { it.readBytes() }
        val config = ModelConfig("local-voice", "本地语音", "custom", "https://example.invalid", "local", 128000, 2048)
        try {
            AppServices.researchSource = object : ResearchSource {
                override val id = "vn-source"
                override suspend fun read(question: String, observeImage: suspend (WireImage) -> String): List<ResearchEvidence> = emptyList()
            }
            AppServices.createTextClient = { error("research worker model must not run in this fixture") }
            AppServices.voiceConnections = HttpsConnectionFactory { url: URL ->
                val data = ByteArrayOutputStream()
                val isSpeech = url.path.contains("text-to-speech")
                object : HttpsURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getCipherSuite() = "fixture"
                    override fun getLocalCertificates(): Array<Certificate>? = null
                    override fun getServerCertificates(): Array<Certificate> = emptyArray()
                    override fun getOutputStream() = data
                    override fun getResponseCode(): Int {
                        if (!isSpeech) return 200
                        val body = JSONObject(data.toString("UTF-8"))
                        speechPayloads += body
                        val text = body.getString("text")
                        if (text.startsWith("研究语音一")) {
                            started.countDown()
                            check(gate.await(20, TimeUnit.SECONDS)) { "research speech gate timeout" }
                            return 200
                        } else if (text.startsWith("研究语音二")) return 503 else return 200
                    }
                    override fun getContentType() = if (isSpeech) "audio/mpeg" else "application/json"
                    override fun getInputStream() = when (url.path) {
                        "/v1/models" -> """[{"model_id":"breeze-tts-2"}]""".byteInputStream()
                        "/v1/voices" -> """{"voices":[{"voice_id":"v","name":"样例"}],"has_more":false}""".byteInputStream()
                        else -> audio.inputStream()
                    }
                }
            }
            store.add(listOf(Friend(roleA, "研究甲", "合成角色"), Friend(roleB, "研究乙", "合成角色")), false)
            store.savePreference(QuietHours.KEY, QuietHours(enabled = false).encode())
            vault.save(config, "fixture")
            vault.setPurpose(ModelPurpose.CHAT, config.id)
            val voice = account.refresh("vn-account").single()
            account.enable(roleA, true)
            account.bind(roleA, voice, account.accountId())
            val stamp = requireNotNull(ModelAccess(vault).researchCredential()).stamp
            val source = requireNotNull(AppServices.researchSource)
            val ledger = ChatLedger(store)
            val tasks = ResearchTasks(store)
            suspend fun seedTask(role: String, question: String, answer: String, parts: List<ReplyPart>?): String {
                val turn = ledger.begin(role, question, config.id)
                val id = tasks.submit(turn, question, source.id, stamp) { true }
                assertTrue(ledger.finish(turn.id, turn.attempt, "好的，我查一下。"))
                store.writableDatabase.execSQL("UPDATE research_tasks SET state='ready',answer=? WHERE id=?", arrayOf<Any>(answer, id))
                if (parts != null) {
                    val target = requireNotNull(account.target(role))
                    val staged = requireNotNull(ResearchOutput(answer, parts, target = target).staged())
                    ResearchDelivery.write(store.writableDatabase, id, staged)
                }
                return id
            }
            val voiceParts = listOf(ReplyPart("研究语音一", true), ReplyPart("研究语音二", true))
            val voiceBody = OrderedChatReply.body(voiceParts)
            val voiceId = seedTask(roleA, "研究语音问题", voiceBody, voiceParts)
            val plainId = seedTask(roleB, "另一角色问题", "另一角色的文字研究结果", null)

            val voiceRun = async(Dispatchers.Default) { ResearchRuntime.run(store, vault, voiceId) }
            if (!started.await(10, TimeUnit.SECONDS)) {
                val row = tasks.one(voiceId)
                fail("research speech must start; task=$row notifications=${replies(roleA).map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() }}")
            }
            assertTrue("voice task must not notify while audio pending", replies(roleA).isEmpty())

            // Another role's plain research reply must publish without waiting for role A's notificationLock hold.
            assertTrue("plain research publish must complete while voice waits", withTimeout(12000) { ResearchRuntime.run(store, vault, plainId) })
            awaitReplies(roleB, 1)
            assertEquals(listOf("另一角色的文字研究结果"), texts(roleB))
            assertTrue("voice task still must not notify before gate releases", replies(roleA).isEmpty())

            gate.countDown()
            assertTrue(withTimeout(15000) { voiceRun.await() })
            awaitPendingEmpty(roleA)
            awaitReplies(roleA, 2)
            assertEquals(listOf("[语音]", "研究语音二"), texts(roleA))
            val latest = requireNotNull(tasks.one(voiceId))
            assertTrue("notified flag must be marked after posting", latest.notified)
        } finally {
            gate.countDown()
            AppServices.researchSource = previousSource
            AppServices.createTextClient = previousClient
            AppServices.voiceConnections = oldConnections
            ChatVoiceDelivery.pending.value = emptySet()
            ChatVoiceDelivery.pendingByRole.value = emptyMap()
            ChatVoiceDelivery.revision.value++
            runCatching { ChatReplyNotifications.cancelForRole(app, roleA) }
            runCatching { ChatReplyNotifications.cancelForRole(app, roleB) }
            runCatching {
                val turns = ChatLedger(store).all().filter { it.friendId == roleA }
                for (turn in turns) {
                    val msg = turn.assistantMessageId?.let { store.message(it) } ?: continue
                    val parts = OrderedChatReply.decode(msg.text, turn.replyLayout) ?: continue
                    parts.forEachIndexed { index, part ->
                        if (part.voice) ChatVoiceDelivery.file(app, OrderedChatReply.audioKey(turn, msg.text, index, part)).delete()
                    }
                }
            }
            runCatching { account.enable(roleA, false) }
            runCatching { account.clearRole(roleA) }
            runCatching { vault.delete(config.id) }
            runCatching { store.close() }
            runCatching { app.deleteDatabase(dbName) }
            runCatching { synthetic.close() }
        }
    }
}
