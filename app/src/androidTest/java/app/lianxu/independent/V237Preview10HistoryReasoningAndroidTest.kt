package app.lianxu.independent

import android.app.UiModeManager
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection

/** Targeted Android 15 verification and screenshots for v2.3.7-preview.10 history reasoning. */
class V237Preview10HistoryReasoningAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val shots get() = File(context.getExternalFilesDir(null), "research-237").apply { mkdirs() }

    @get:Rule(order = 0) val isolated = MockChatFixture(wrapFinalReply = false)
    @get:Rule(order = 1) val ui = createAndroidComposeRule<ComponentActivity>()

    private val createdNamespaces = mutableListOf<String>()
    private val createdDbs = mutableListOf<String>()

    @After fun cleanup() {
        createdNamespaces.forEach { ns ->
            runCatching {
                val v = ModelVault(context, ns)
                v.list().forEach { v.delete(it.id) }
            }
            runCatching { File(context.noBackupFilesDir, ns).deleteRecursively() }
        }
        createdDbs.forEach { db -> runCatching { context.deleteDatabase(db) } }
    }

    private fun closeKeyboard() {
        ui.activityRule.scenario.onActivity { activity ->
            activity.getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
            activity.window.decorView.clearFocus()
        }
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        SystemClock.sleep(650)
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

    private class CapturingHttps(
        url: URL,
        private val responseBody: String,
        private val contentType: String = "application/json",
        private val onBody: (String) -> Unit,
    ) : HttpsURLConnection(url) {
        private val out = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                onBody(toString("UTF-8"))
            }
        }
        override fun setRequestProperty(key: String, value: String?) {}
        override fun getOutputStream(): OutputStream = out
        override fun getResponseCode(): Int = 200
        override fun getResponseMessage(): String? = null
        override fun getContentType(): String = contentType
        override fun getInputStream(): InputStream = ByteArrayInputStream(responseBody.toByteArray(Charsets.UTF_8))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }

    @Test fun uiSwitchRoundsInfoProbeProtocolsDuplicateAndScreenshots() {
        val manager = context.getSystemService(UiModeManager::class.java)
        val initialNight = context.resources.configuration.isNightModeActive
        val ns = "p10-ui-${System.nanoTime()}"
        val dbName = "$ns.db"
        createdNamespaces += ns
        createdDbs += dbName
        val store = Store(context, dbName)
        val vault = ModelVault(context, ns, store)
        val go = ModelConfig(
            id = "go-glm",
            name = "OpenCode Go / glm-5.4",
            providerId = "opencode-go",
            baseUrl = "https://opencode.ai/inference/go/openai/v1",
            modelId = "glm-5.4",
            contextTokens = 128000,
            outputTokens = 4096,
            thinkingMode = "default",
            streamReplies = true,
        )
        val anthropic = ModelConfig(
            id = "anth-c",
            name = "Anthropic / claude",
            providerId = "anthropic",
            baseUrl = "https://api.anthropic.com/v1",
            modelId = "claude-sonnet-4-5",
            contextTokens = 128000,
            outputTokens = 4096,
        )
        val responses = ModelConfig(
            id = "resp-o",
            name = "Responses / gpt-5",
            providerId = "custom-responses",
            baseUrl = "https://api.openai.com/v1",
            modelId = "gpt-5",
            contextTokens = 128000,
            outputTokens = 4096,
        )
        vault.save(go, "synthetic-go-key-001")
        vault.save(anthropic, "synthetic-anth-key-001")
        vault.save(responses, "synthetic-resp-key-001")
        vault.setPurpose(ModelPurpose.CHAT, go.id)
        val models = ViewModelStore()
        var dark by mutableStateOf(false)
        lateinit var state: ModelConfigState
        try {
            ui.runOnIdle {
                state = ModelConfigState(ui.activity.application, object : ModelDirectoryClient {
                    override suspend fun request(config: ModelConfig, key: String, fetchModels: Boolean): ConfigResult =
                        ConfigResult.Success(listOf(config.modelId))
                }, ns)
                state.testClient = object : TextChatClient {
                    override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                        TextChatResult.Success("ok")
                }
                models.put("state", state)
            }
            ui.setContent {
                LianxuTheme(dark) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        ModelConfigScreen({}, state)
                    }
                }
            }
            ui.waitUntil(10000) { state.configs.size == 3 }

            // Open OpenCode Go / glm-5.4 editor
            ui.onNodeWithTag("config-edit-go-glm").performScrollTo().performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("history-reasoning-switch").fetchSemanticsNodes().isNotEmpty() }

            // Default OFF: no rounds input, no note, no clutter
            ui.onNodeWithTag("history-reasoning-switch").performScrollTo().assertIsOff()
            assertTrue(ui.onAllNodesWithTag("history-reasoning-rounds").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("history-reasoning-note").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithText("留空按安全余量自动带回", substring = true).fetchSemanticsNodes().isEmpty())

            // Tap info icon to toggle short explanation
            ui.onNodeWithTag("history-reasoning-info").performScrollTo().performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("history-reasoning-note").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("history-reasoning-note").assertIsDisplayed()
            ui.onNodeWithTag("history-reasoning-info").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("history-reasoning-note").fetchSemanticsNodes().isEmpty() }

            // Run probe so green "已连通" dot is active
            ui.onNodeWithTag("config-test").performScrollTo().performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithText("已连通", substring = true).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("已连通", substring = true).assertIsDisplayed()

            // Toggle ON -> rounds row appears with 自动 placeholder; "已连通" survives!
            ui.onNodeWithTag("history-reasoning-switch").performScrollTo().performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("history-reasoning-rounds").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("history-reasoning-switch").assertIsOn()
            ui.onNodeWithText("带回轮数").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("自动").assertIsDisplayed()
            ui.onNodeWithText("已连通", substring = true).performScrollTo().assertIsDisplayed()
            ui.onNodeWithTag("history-reasoning-switch").performScrollTo()
            shot("v237p10-history-reasoning-light")

            // Enter 5 -> shows "5 轮"; "已连通" still survives!
            ui.onNodeWithTag("history-reasoning-rounds").performScrollTo().performTextClearance()
            ui.onNodeWithTag("history-reasoning-rounds").performTextInput("5")
            closeKeyboard()
            ui.waitUntil(5000) { ui.onAllNodesWithText("轮", substring = false).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("轮", substring = false).assertIsDisplayed()
            ui.onNodeWithText("已连通", substring = true).performScrollTo().assertIsDisplayed()

            // Switch to dark mode and capture screenshot (ON + 5 轮)
            ui.runOnIdle { dark = true }
            ui.waitForIdle()
            ui.onNodeWithTag("history-reasoning-switch").performScrollTo()
            shot("v237p10-history-reasoning-dark")

            // Save and verify persisted values
            ui.onNodeWithTag("config-save").performClick()
            ui.waitUntil(10000) {
                !state.busy && vault.list().first { it.id == go.id }.let { it.historyReasoning && it.historyReasoningRounds == 5 }
            }

            // Duplicate copies switch & rounds without copying local index (different originStamp)
            val savedGo = vault.list().first { it.id == go.id }
            val roleId = "role-dup"
            store.writableDatabase.execSQL(
                "INSERT OR REPLACE INTO preferences(key, value) VALUES(?, ?)",
                arrayOf(HistoryReasoningIndex.key(roleId), """[{"m":1,"s":0,"e":2,"d":"aa","v":1,"o":"old"}]"""),
            )
            ui.onNodeWithTag("config-edit-go-glm").performScrollTo().performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("config-more").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("config-more").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("config-duplicate-go-glm").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("config-duplicate-go-glm").performClick()
            ui.waitUntil(10000) { !state.busy && vault.list().size == 4 }
            val dup = vault.list().single { it.id != go.id && it.id != anthropic.id && it.id != responses.id }
            assertTrue(dup.historyReasoning)
            assertEquals(5, dup.historyReasoningRounds)
            assertNotEquals(
                vault.historyReasoningOriginStamp(roleId, savedGo),
                vault.historyReasoningOriginStamp(roleId, dup),
            )
            ui.onNodeWithTag("config-back").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("config-edit-anth-c").fetchSemanticsNodes().isNotEmpty() }

            // Anthropic hides the section
            ui.onNodeWithTag("config-edit-anth-c").performScrollTo().performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("config-model").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithTag("history-reasoning-switch").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("history-reasoning-info").fetchSemanticsNodes().isEmpty())
            ui.onNodeWithTag("config-back").performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("config-edit-resp-o").fetchSemanticsNodes().isNotEmpty() }

            // Responses hides the section
            ui.onNodeWithTag("config-edit-resp-o").performScrollTo().performClick()
            ui.waitUntil(10000) { ui.onAllNodesWithTag("config-model").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithTag("history-reasoning-switch").fetchSemanticsNodes().isEmpty())
            assertTrue(ui.onAllNodesWithTag("history-reasoning-info").fetchSemanticsNodes().isEmpty())
        } finally {
            ui.runOnIdle { models.clear() }
            store.close()
        }
    }

    @Test fun endToEndCaptureRestartRoundsIsolationInvalidationBackupAndOverLimitDrop(): Unit = runBlocking {
        val ns = "p10-e2e-${System.nanoTime()}"
        val dbName = "$ns.db"
        createdNamespaces += ns
        createdDbs += dbName
        val role = Friend("p10-role", "晚风", "合成角色")
        val initialStore = Store(context, dbName)
        initialStore.add(listOf(role), false)
        initialStore.savePreference(
            MemoryRules.KEY,
            MemoryRules(recentRounds = 40, summaryRounds = 20, proactiveRecall = true, immediateWrite = true)
                .json().put("version", 1).toString(),
        )
        val initialVault = ModelVault(context, ns, initialStore)
        val baseCfg = ModelConfig(
            id = "e2e-chat",
            name = "兼容合成",
            providerId = "custom",
            baseUrl = "https://example.invalid/v1",
            modelId = "glm-5.4-synthetic",
            contextTokens = 64000,
            outputTokens = 4096,
            thinkingMode = "default",
            streamReplies = false,
            historyReasoning = false,
            historyReasoningRounds = 0,
        )
        initialVault.save(baseCfg, "synthetic-e2e-key-001")
        initialVault.setPurpose(ModelPurpose.CHAT, baseCfg.id)
        initialStore.close()

        val sentBodies = CopyOnWriteArrayList<JSONObject>()
        val responses = CopyOnWriteArrayList<String>()
        val step = AtomicInteger(0)

        fun jsonReply(content: String, reasoning: String): String =
            JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put("finish_reason", "stop")
                        .put(
                            "message",
                            JSONObject()
                                .put("role", "assistant")
                                .put("reasoning_content", reasoning)
                                .put("content", content),
                        ),
                ),
            ).toString()

        fun toolCallReply(name: String, args: String, reasoning: String): String =
            JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put("finish_reason", "tool_calls")
                        .put(
                            "message",
                            JSONObject()
                                .put("role", "assistant")
                                .put("reasoning_content", reasoning)
                                .put("content", "")
                                .put(
                                    "tool_calls",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "tc-${step.get()}")
                                            .put("type", "function")
                                            .put("function", JSONObject().put("name", name).put("arguments", args)),
                                    ),
                                ),
                        ),
                ),
            ).toString()

        fun reasoningValuesIn(body: JSONObject): List<String> {
            val arr = body.getJSONArray("messages")
            return buildList {
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    if (m.has("reasoning_content")) add(m.getString("reasoning_content"))
                }
            }
        }

        val notices = CopyOnWriteArrayList<String>()

        suspend fun sendRound(input: String, activeScope: CoroutineScope, runner: ConversationRunner, st: Store) {
            val beforeCount = st.messages().count { it.friendId == role.id && !it.mine }
            assertTrue(runner.send(role.id, input) {})
            val deadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < deadline) {
                val nowCount = st.messages().count { it.friendId == role.id && !it.mine }
                if (nowCount > beforeCount && !runner.isBusy(role.id)) return
                kotlinx.coroutines.delay(50)
            }
            error("Timed out waiting for reply to '$input'; notices=$notices sent=${sentBodies.size} scope=$activeScope")
        }

        fun packBytes(root: JsonObject, files: Map<String, ByteArray>): ByteArray =
            ByteArrayOutputStream().also { BackupArchive.write(root, files, it) }.toByteArray()

        fun openStack(): Triple<Store, ModelVault, Pair<ProcessingRepository, Pair<CoroutineScope, ConversationRunner>>> {
            val st = Store(context, dbName)
            val v = ModelVault(context, ns, st)
            val repo = ProcessingRepository(st)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val client = HttpsTextChatClient(HttpsConnectionFactory { url ->
                val idx = step.getAndIncrement()
                val body = responses[idx]
                CapturingHttps(url, body) { raw -> sentBodies += JSONObject(raw) }
            })
            val engine = MemoryEngine(scope, repo, ModelAccess(v), client, {})
            val runner = ConversationRunner(scope, st, v, client, repo, engine, {}, { notices += it })
            return Triple(st, v, repo to (scope to runner))
        }

        // Phase 1: switch OFF, chat 2 rounds (single-hop + 2-hop tool final).
        responses += jsonReply("你好呀", "第一轮原生思考内容")
        responses += toolCallReply("agent_recall_search", """{"query":"天气"}""", "过渡思考不入索引")
        responses += jsonReply("查完了，今天晴朗。", "第二轮终答原生思考内容")
        run {
            val (st, _, stack) = openStack()
            val (_, pair) = stack
            val (scope, runner) = pair
            try {
                sendRound("打个招呼", scope, runner, st)
                sendRound("查一下之前天气", scope, runner, st)
                val rawIndex = st.preference(HistoryReasoningIndex.key(role.id), "")
                assertTrue("index should be recorded while switch is off", rawIndex.isNotBlank())
                assertFalse("index must not duplicate reasoning text", rawIndex.contains("第一轮原生思考内容"))
                assertFalse("index must not duplicate reasoning text", rawIndex.contains("第二轮终答原生思考内容"))
            } finally {
                scope.cancel()
                st.close()
            }
        }

        // Phase 2: turn switch ON + simulated restart (fresh Store/Vault/Repo/Runner).
        responses += jsonReply("第三轮回复", "第三轮原生思考内容")
        sentBodies.clear()
        run {
            val (st, v, stack) = openStack()
            val (_, pair) = stack
            val (scope, runner) = pair
            try {
                val cfg = v.list().single()
                v.save(cfg.copy(historyReasoning = true, historyReasoningRounds = 0), "synthetic-e2e-key-001")
                sendRound("第三句", scope, runner, st)
                val carried = reasoningValuesIn(sentBodies.last())
                assertEquals(listOf("第一轮原生思考内容", "第二轮终答原生思考内容"), carried)
            } finally {
                scope.cancel()
                st.close()
            }
        }

        // Set rounds=1 + restart -> origin NOT rotated, sends ONLY newest 1 qualified round (round 3).
        responses += jsonReply("第四轮回复", "第四轮原生思考内容")
        sentBodies.clear()
        run {
            val (st, v, _) = openStack()
            try {
                val cfg = v.list().single()
                v.save(cfg.copy(historyReasoning = true, historyReasoningRounds = 1), "synthetic-e2e-key-001")
            } finally {
                st.close()
            }
        }
        run {
            val (st, _, stack) = openStack()
            val (_, pair) = stack
            val (scope, runner) = pair
            try {
                sendRound("第四句", scope, runner, st)
                val carried = reasoningValuesIn(sentBodies.last())
                assertEquals(listOf("第三轮原生思考内容"), carried)
            } finally {
                scope.cancel()
                st.close()
            }
        }

        // Phase 3: isolation on modelId / Key / baseUrl changes.
        run {
            val (st, v, stack) = openStack()
            val (_, pair) = stack
            val (scope, runner) = pair
            try {
                val cfg = v.list().single()
                responses += jsonReply("换模型后", "新模型思考")
                sentBodies.clear()
                v.save(cfg.copy(modelId = "other-model-id", historyReasoningRounds = 0), "synthetic-e2e-key-001")
                sendRound("换模型", scope, runner, st)
                assertTrue("changing modelId must isolate old index", reasoningValuesIn(sentBodies.last()).isEmpty())

                responses += jsonReply("换密钥后", "新密钥思考")
                sentBodies.clear()
                v.save(cfg.copy(historyReasoningRounds = 0), "synthetic-e2e-key-999")
                sendRound("换密钥", scope, runner, st)
                assertTrue("changing key must rotate originGen", reasoningValuesIn(sentBodies.last()).isEmpty())

                responses += jsonReply("换端点后", "新端点思考")
                sentBodies.clear()
                v.save(cfg.copy(baseUrl = "https://other.invalid/v1", historyReasoningRounds = 0), "synthetic-e2e-key-999")
                sendRound("换端点", scope, runner, st)
                assertTrue("changing baseUrl must rotate originGen", reasoningValuesIn(sentBodies.last()).isEmpty())
            } finally {
                scope.cancel()
                st.close()
            }
        }

        // Phase 4: small context drops entire historyReasoning batch cleanly without CONTEXT_CAPACITY / IMAGE_LIMIT.
        run {
            val (st, v, stack) = openStack()
            val (_, pair) = stack
            val (scope, runner) = pair
            try {
                val bigThought = "很".repeat(3000)
                responses += jsonReply("大思考回复", bigThought)
                responses += jsonReply("小窗口也正常", "小窗口思考")
                val cfg = v.list().single().copy(
                    providerId = "custom",
                    baseUrl = "https://drop.invalid/v1",
                    modelId = "drop-model",
                    contextTokens = 64000,
                    outputTokens = 1024,
                    historyReasoning = true,
                    historyReasoningRounds = 0,
                )
                v.save(cfg, "synthetic-drop-key")
                sendRound("先产生一条大思考", scope, runner, st)
                // Shrink context so base prompt + output fits comfortably, while bigThought (~3600 tokens > 10240/4) drops cleanly.
                val tightCfg = cfg.copy(contextTokens = 10240, outputTokens = 1024)
                v.save(tightCfg, "synthetic-drop-key")
                sentBodies.clear()
                sendRound("小窗口继续聊", scope, runner, st)
                assertTrue("oversized batch must be dropped completely", reasoningValuesIn(sentBodies.last()).isEmpty())
                // Also verify byte-limit/capacity overage drops the whole batch cleanly without throwing.
                val lastMsg = st.messages().last { it.friendId == role.id && !it.mine }
                val origin = v.historyReasoningOriginStamp(role.id, tightCfg)
                val overCapReq = TextChatRequest(
                    listOf(
                        WireMessage("user", "hi"),
                        WireMessage("assistant", lastMsg.text, sourceMessageId = lastMsg.id.toString()),
                    ),
                    outputLimit = tightCfg.contextTokens - 20,
                )
                val (droppedReq, droppedIds) = HistoryReasoningIndex.attachIfFits(st, role.id, tightCfg, overCapReq, origin, null)
                assertTrue(droppedIds.isEmpty())
                assertTrue(droppedReq.messages.all { it.historyReasoning == null })
            } finally {
                scope.cancel()
                st.close()
            }
        }

        // Phase 5: invalidation (delete + regenerate) and BackupRepository strict checks + overwrite restore.
        run {
            val (st, v, stack) = openStack()
            val (repo, pair) = stack
            val (scope, runner) = pair
            try {
                val cfg = v.list().single().copy(
                    historyReasoning = false,
                    historyReasoningRounds = 0,
                    contextTokens = 64000,
                    outputTokens = 4096,
                )
                v.save(cfg, "synthetic-drop-key")
                val backup = BackupRepository(st, v)
                backup.export(includeKeys = false).use { exp ->
                    val cfgJson = exp.root.getAsJsonArray("models").get(0).asJsonObject.getAsJsonObject("config")
                    assertFalse("default historyReasoning must be omitted", cfgJson.has("historyReasoning"))
                    assertFalse("default historyReasoningRounds must be omitted", cfgJson.has("historyReasoningRounds"))
                    val prefKeys = exp.root.getAsJsonObject("preferences").keySet()
                    assertTrue(prefKeys.none { it.startsWith(HistoryReasoningIndex.PREFIX) })
                    assertTrue(prefKeys.none { it.startsWith(ModelVault.ORIGIN_GEN_PREFIX) })

                    // Missing fields import as defaults.
                    val legacyPack = BackupArchive.read(packBytes(exp.root, exp.files).inputStream())
                    val legacyPreview = backup.preview(legacyPack, "REPLACE")
                    assertTrue(legacyPreview.fingerprint.isNotBlank())

                    // Strict validation rejects malformed boolean/string/decimal/exponent/out-of-range values.
                    val badMutations: List<(JsonObject) -> Unit> = listOf(
                        { c -> c.addProperty("historyReasoning", "true") },
                        { c -> c.addProperty("historyReasoning", 1) },
                        { c -> c.addProperty("historyReasoningRounds", "5") },
                        { c -> c.addProperty("historyReasoningRounds", 1.5) },
                        { c -> c.addProperty("historyReasoningRounds", 1.0) },
                        { c -> c.add("historyReasoningRounds", com.google.gson.JsonParser.parseString("1e1")) },
                        { c -> c.addProperty("historyReasoningRounds", -1) },
                        { c -> c.addProperty("historyReasoningRounds", 100) },
                        { c -> c.addProperty("historyReasoningRounds", true) },
                    )
                    for ((idx, mutate) in badMutations.withIndex()) {
                        val copyRoot = exp.root.deepCopy()
                        mutate(copyRoot.getAsJsonArray("models").get(0).asJsonObject.getAsJsonObject("config"))
                        val badPack = BackupArchive.read(packBytes(copyRoot, exp.files).inputStream())
                        assertTrue("case $idx must fail strict backup validation", runCatching { backup.preview(badPack, "REPLACE") }.isFailure)
                    }
                }

                // Enable historyReasoning, record 1 reply, delete it -> index invalidated.
                v.save(cfg.copy(historyReasoning = true, historyReasoningRounds = 0), "synthetic-drop-key")
                responses += jsonReply("将被删除的回复", "将被删除的思考")
                sendRound("准备删除", scope, runner, st)
                val targetDelete = st.messages().last { it.friendId == role.id && !it.mine }
                val sources = SourceChanges(repo)
                val delImpact = sources.previewChatDeletion(role.id, setOf(targetDelete.id))
                sources.confirmChatDeletion(delImpact, deleteMemories = false)
                assertFalse(st.preference(HistoryReasoningIndex.key(role.id), "").contains("\"m\":${targetDelete.id}"))

                // Record another reply, regenerate -> index invalidated.
                responses += jsonReply("将被重生的回复", "将被重生的思考")
                sendRound("准备重生", scope, runner, st)
                val targetRegen = st.messages().last { it.friendId == role.id && !it.mine }
                val regenImpact = sources.previewRegeneration(targetRegen)
                val regenResult = sources.confirmRegeneration(regenImpact, retractMemories = false, currentConfigId = cfg.id)
                assertFalse(st.preference(HistoryReasoningIndex.key(role.id), "").contains("\"m\":${targetRegen.id}"))
                ChatLedger(st).cancel(regenResult.turn.id, regenResult.turn.attempt)

                // Red-team P0 regressions:
                // (a) Delete ONLY the user message (leaving orphan assistant reply) -> index cleared & orphan SQL rejects.
                responses += jsonReply("孤立测试回复", "用户原话被删后绝不回传")
                sendRound("待删用户原话", scope, runner, st)
                val orphanUser = st.messages().last { it.friendId == role.id && it.mine }
                val orphanAssistant = st.messages().last { it.friendId == role.id && !it.mine }
                val orphanBefore = st.preference(HistoryReasoningIndex.key(role.id), "")
                assertTrue(orphanBefore.contains("\"m\":${orphanAssistant.id}"))
                val delUserImpact = sources.previewChatDeletion(role.id, setOf(orphanUser.id))
                sources.confirmChatDeletion(delUserImpact, deleteMemories = false)
                assertTrue("deleting user message must clear history reasoning index", st.preference(HistoryReasoningIndex.key(role.id), "").isEmpty())
                // Double-insurance SQL check: even if index entry were present, deleted user message blocks attach.
                val span = HistoryReasoningSpan(0, "用户原话被删后绝不回传".length, stableDigest("用户原话被删后绝不回传"))
                val activeOrigin = v.historyReasoningOriginStamp(role.id, cfg.copy(historyReasoning = true))
                HistoryReasoningIndex.record(st.writableDatabase, role.id, orphanAssistant.id, "用户原话被删后绝不回传", span, activeOrigin)
                val (orphanChecked, orphanChosen) = HistoryReasoningIndex.attachIfFits(
                    st,
                    role.id,
                    cfg.copy(historyReasoning = true),
                    TextChatRequest(listOf(WireMessage("assistant", orphanAssistant.text, sourceMessageId = orphanAssistant.id.toString()))),
                    activeOrigin,
                    null,
                )
                assertTrue("SQL check must reject orphan assistant reply when user message is deleted", orphanChosen.isEmpty())
                assertTrue(orphanChecked.messages.all { it.historyReasoning == null })

                // (b) SourceChanges.confirm editing user message clears history reasoning index.
                responses += jsonReply("改原话测试回复", "改原话后绝不回传")
                sendRound("将被修改的原话", scope, runner, st)
                val editUser = st.messages().last { it.friendId == role.id && it.mine }
                assertTrue(st.preference(HistoryReasoningIndex.key(role.id), "").isNotBlank())
                val editImpact = sources.preview(role.id, editUser.id, "user", "修改后的新原话", retract = false)
                sources.confirm(editImpact)
                assertTrue("editing user message must clear history reasoning index", st.preference(HistoryReasoningIndex.key(role.id), "").isEmpty())

                // (c) Manual MemoryDeletion clears history reasoning index.
                responses += jsonReply("手删记忆测试回复", "手删记忆后绝不回传")
                sendRound("手删记忆测试原话", scope, runner, st)
                assertTrue(st.preference(HistoryReasoningIndex.key(role.id), "").isNotBlank())
                val syntheticMem = StoredMemory(
                    id = "mem-del-p10",
                    friendId = role.id,
                    category = MemoryCategory.PREFERENCE_BOUNDARY,
                    text = "测试将被手删的记忆",
                    life = MemoryLife.ACTIVE,
                    version = 1,
                    valid = true,
                    evidence = emptyList(),
                    about = MemoryAbout.USER,
                )
                repo.tx { db ->
                    db.insertOrThrow(
                        "memory_current",
                        null,
                        android.content.ContentValues().apply {
                            put("id", syntheticMem.id)
                            put("friend_id", role.id)
                            put("json", syntheticMem.json().toString())
                            put("version", syntheticMem.version)
                            put("valid", 1)
                        },
                    )
                }
                repo.deleteMemory(role.id, syntheticMem.id)
                assertTrue("manual MemoryDeletion must clear history reasoning index", st.preference(HistoryReasoningIndex.key(role.id), "").isEmpty())

                // (d) Key rotation rotates originGen and prevents sending old reasoning.
                responses += jsonReply("换Key测试回复", "旧Key思考绝不发给新Key")
                sendRound("换Key前聊一句", scope, runner, st)
                val genPreKey = v.historyReasoningOriginGen(cfg.id)
                v.save(cfg.copy(historyReasoning = true, historyReasoningRounds = 0), "synthetic-rotated-key-2")
                val genPostKey = v.historyReasoningOriginGen(cfg.id)
                assertNotEquals("rotating key must rotate originGen", genPreKey, genPostKey)
                sentBodies.clear()
                responses += jsonReply("新Key回复", "新Key思考")
                sendRound("换Key后聊一句", scope, runner, st)
                assertTrue("new key must never receive old key reasoning", reasoningValuesIn(sentBodies.last()).isEmpty())

                // Record 1 reply, export full backup, overwrite restore -> index & originGen cleared.
                responses += jsonReply("覆盖前回复", "覆盖前思考")
                sendRound("覆盖前聊一句", scope, runner, st)
                assertTrue(st.preference(HistoryReasoningIndex.key(role.id), "").isNotBlank())
                val genBeforeRestore = v.historyReasoningOriginGen(cfg.id)
                assertNotEquals("0", genBeforeRestore)
                val packBytesOut = backup.export(includeKeys = false).use { packBytes(it.root, it.files) }
                val pack = BackupArchive.read(packBytesOut.inputStream())
                val plan = backup.preview(pack, "REPLACE")
                backup.commit(plan, confirmed = true)
                assertTrue("overwrite restore must clear history reasoning index", st.preference(HistoryReasoningIndex.key(role.id), "").isEmpty())
                assertEquals("overwrite restore must clear originGen", "0", v.historyReasoningOriginGen(cfg.id))
            } finally {
                scope.cancel()
                st.close()
            }
        }
    }
}
