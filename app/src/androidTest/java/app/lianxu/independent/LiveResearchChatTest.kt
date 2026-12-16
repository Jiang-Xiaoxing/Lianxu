package app.lianxu.independent

import android.graphics.Bitmap
import android.net.LocalServerSocket
import android.os.SystemClock
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.json.JSONObject

/** 仅显式联调时使用。空白角色，调试机密只通过主机转发的本地套接字进入内存。 */
class LiveResearchChatTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = inst.targetContext
    private val args get() = InstrumentationRegistry.getArguments()
    private val direct get() = args.getString("direct") == "yes"
    private val folder get() = File(context.getExternalFilesDir(null), "lookup-live").apply { mkdirs() }
    private val ns = "public-check-" + System.nanoTime()
    private val role = "visitor"
    private val engine = HttpsTextChatClient()
    private val provider = ToolboxNetwork()
    private var modelKey = ""
    private var searchKey = ""
    private val searches = AtomicInteger()
    private val requests = AtomicInteger()
    @Volatile private var round = 0
    private val start = SystemClock.elapsedRealtime()
    private fun log(event: String, info: String) = synchronized(this) {
        val line = JSONObject().put("turn", round).put("ms", SystemClock.elapsedRealtime() - start)
            .put("event", event).put("info", info).toString()
        check(listOf(modelKey, searchKey).none { it.isNotEmpty() && it in line })
        File(folder, "events.jsonl").appendText(line + "\n")
    }
    private val client = object : TextChatClient by engine {
        private suspend fun trace(cfg: ModelConfig, req: TextChatRequest, call: suspend () -> TextChatResult): TextChatResult {
            check(cfg.providerId == "opencode-go" && cfg.baseUrl == "https://opencode.ai/inference/go/openai/v1")
            check(requests.incrementAndGet() <= 40)
            val review = req.messages.first().content.startsWith("[research.review]")
            val note = req.researchNote()
            val kind = if (review) "review" else if (note != null) "answer" else "chat"
            log("request", kind + " " + cfg.modelId)
            note?.let { log("material", it.take(14000)) }
            val result = call()
            when(result) {
                is TextChatResult.Success -> log("model", kind + " " + result.toolCalls.joinToString { it.name } +
                    if (review) " " + result.text.take(800) else "")
                is TextChatResult.Failure -> log("error", "$kind " + result.reason + " " + result.httpStatus)
                else -> log("error", kind)
            }
            return result
        }
        override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) =
            trace(config, request) { engine.complete(config, modelKey, request) }
        override suspend fun stream(config: ModelConfig, key: String, request: TextChatRequest, onChunk: suspend (String) -> Unit) =
            trace(config, request) { engine.stream(config, modelKey, request, onChunk) }
        override suspend fun streamEvents(config: ModelConfig, key: String, request: TextChatRequest, onEvent: suspend (TextStreamEvent) -> Unit) =
            trace(config, request) { engine.streamEvents(config, modelKey, request, onEvent) }
    }
    private val web = object : ToolboxApi by provider {
        override suspend fun search(provider: String, key: String, question: String): List<ResearchEvidence> {
            check(!direct && provider == "tavily" && searches.incrementAndGet() <= args.getString("budget")!!.toInt().coerceIn(1,12))
            log("search", question)
            return this@LiveResearchChatTest.provider.search(provider, searchKey, question).also { rows ->
                rows.forEach { log("hit", it.url.substringBefore('?') + " " + it.excerpt) }
            }
        }
        override suspend fun read(url: String): List<ResearchEvidence> {
            log("open", url.substringBefore('?'))
            return try { provider.read(url) } catch (e: Exception) {
                val reason = when(e.message) {
                    "访问被拒绝，请检查授权或额度" -> "access-denied"
                    "请求受限，请稍后手动再试" -> "rate-limit"
                    "返回内容超过大小限制" -> "size"
                    "仅支持静态 HTML 或纯文本网页" -> "media-type"
                    else -> "other"
                }
                log("read-error",e.javaClass.simpleName+" "+reason)
                throw e
            }.also { rows ->
                rows.forEach { log("read", it.url.substringBefore('?') + " " + it.body.length + " " + it.body.take(360)) }
                rows.forEach { log("policy-check", "tripod="+it.body.contains("tripod",true)) }
            }
        }
    }
    private val oldDb = AppServices.databaseName
    private val oldVault = AppServices.vaultNamespace
    private val original = AppServices.createTextClient
    private val oldWeb = ToolRegistry.network

    @get:Rule(order = 0) val config: ExternalResource = object : ExternalResource() {
        override fun before() {
            assumeTrue(args.getString("publicLookup") == "live" && android.os.Build.MODEL.contains("sdk", true))
            check(AppServices.researchSource == null)
            AppServices.databaseName = "$ns.db"
            AppServices.vaultNamespace = ns
            AppServices.createTextClient = { client }
            ToolRegistry.network = web
            val db = Store(context, "$ns.db")
            try {
                runBlocking {
                    db.add(listOf(Friend(role,"明溪","喜欢逛博物馆，也爱读书，和朋友说话自然亲切。")), true)
                    db.setPreference(ReplyDelay.KEY, "0")
                    val code = InstalledBuild.read(context).versionCode
                    if (LocalReleaseNotes.forVersion(code) != null) LocalUpdateRepository(db).acknowledge(code)
                    val vault = ModelVault(context, ns, db)
                    val cfg = ModelConfig("test", "实测", "opencode-go","https://opencode.ai/inference/go/openai/v1",
                        "deepseek-v4.1-flash", 64000, 4096)
                    vault.save(cfg, "model-test-placeholder")
                    vault.setPurpose(ModelPurpose.CHAT, cfg.id)
                    vault.setPurpose(ModelPurpose.RESEARCH, cfg.id)
                    val tools = ToolRegistry(db)
                    if (!direct) {
                        tools.configure("tavily", "search-test-placeholder")
                        tools.setSwitch("search", true)
                    }
                    tools.setSwitch("read", true)
                }
            } finally { db.close() }
        }
        override fun after() {
            modelKey = ""
            searchKey = ""
            AppServices.databaseName = oldDb
            AppServices.vaultNamespace = oldVault
            AppServices.createTextClient = original
            ToolRegistry.network = oldWeb
            ModelVault(context, ns).delete("test")
            context.deleteDatabase("$ns.db")
        }
    }
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private fun shot(title: String) {
        val b = inst.uiAutomation.takeScreenshot() ?: return
        try { File(folder,"$round-$title.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG,100,it) } }
        finally { b.recycle() }
    }

    @Test fun publicConversation() {
        File(folder, "events.jsonl").writeText("")
        val vm = ViewModelProvider(ui.activity)[AppState::class.java]
        ui.waitUntil(30000) { vm.ready }
        ui.runOnIdle { vm.open("chat", role) }
        ui.waitUntil(15000) { vm.isReadingChat(role) && vm.chatInputAvailable }
        val questions = listOf(
            "帮我上网查下，伦敦科学博物馆平时早上几点开门呀？",
            "普通周六下午五点二十才到，伦敦科学博物馆和旁边的自然历史博物馆哪家还进得去？帮我查两家官网，对比下最晚入场和闭馆时间。",
            "那就去自然历史博物馆。帮我查查，在里面能用相机拍照吗，能架三脚架吗？",
            "换个地方，帮我上网查下伦敦查令十字路的 Foyles 书店，平常周五晚上几点关门？里面的咖啡馆也一样吗？"
        )
        val serverName = args.getString("channel")!!
        check(serverName.matches(Regex("lookup[a-f0-9]{24}")))
        val server = LocalServerSocket(serverName)
        try {
            log("listening", "ok")
            server.accept().use { s ->
                check(s.peerCredentials.uid in setOf(0,2000))
                s.soTimeout = 30000
                val reader = s.inputStream.bufferedReader()
                val writer = s.outputStream.bufferedWriter()
                fun signal(value: String) { writer.write(value + "\n"); writer.flush() }
                signal("ready")
                modelKey = reader.readLine()
                searchKey = reader.readLine()
                check(modelKey.length > 12 && if (direct) searchKey.isEmpty() else searchKey.startsWith("tvly-"))
                val db = vm.processing.store
                val tasks = ResearchTasks(db)
                for ((n, question) in questions.withIndex()) {
                    if (args.getString("only")?.split(",")?.contains((n+1).toString()) == false) continue
                    val q = if (direct) when (n+1) {
                        3 -> "帮我读一下 https://www.nhm.ac.uk/about-us/visitor-admissions-policy.html 这份摄影规定，能用相机拍照吗，能架三脚架吗？"
                        4 -> "帮我读一下 https://www.foyles.co.uk/shops/london-charing-cross-road 这家书店周五晚上几点关门？里面的咖啡馆也一样吗？"
                        else -> continue
                    } else question
                    round = n+1
                    signal("turn")
                    if (reader.readLine() != "go") break
                    val before = runBlocking { db.messagesFor(role).lastOrNull()?.id ?: 0L }
                    log("question", q)
                    ui.onNodeWithTag("message-input").performTextReplacement(q)
                    ui.waitUntil(10000) { runCatching { ui.onNodeWithTag("send-message").assertIsEnabled() }.isSuccess }
                    ui.onNodeWithTag("send-message").performClick()
                    var opened = false
                    var status = ""
                    ui.waitUntil(210000) {
                        val recent = runBlocking { db.messagesFor(role) }.filter { it.id > before }
                        val task = runBlocking { tasks.list() }.lastOrNull { it.source > before && it.role == role }
                        val prog = task?.let { ResearchProgress.decode(it.progress) }
                        val stage = prog?.headline().orEmpty()
                        if (stage != status && task != null) {
                            status = stage
                            log("state", stage + " " + prog?.tally())
                        }
                        if (!opened && task?.running == true && ui.onAllNodesWithTag("research-capsule").fetchSemanticsNodes().isNotEmpty()) {
                            opened = runCatching { ui.onNodeWithTag("research-capsule").performClick(); shot("progress") }.isSuccess
                        }
                        recent.any { it.mine && it.text == q } && !vm.isReplying(role) && task?.running != true &&
                            (recent.any { !it.mine } || vm.turns.lastOrNull()?.state == TurnState.FAILED)
                    }
                    SystemClock.sleep(850)
                    if (ui.onAllNodesWithTag("research-collapse").fetchSemanticsNodes().isNotEmpty()) {
                        runCatching { ui.onNodeWithTag("research-collapse").performClick() }
                    }
                    val after = runBlocking { db.messagesFor(role) }.filter { it.id > before && !it.mine }
                    val task = runBlocking { tasks.list() }.lastOrNull { it.source > before && it.role == role }
                    if (task != null) log("task", task.state + " " + task.progress)
                    after.forEach { log("reply", it.text) }
                    shot("reply")
                    if (after.isEmpty()) break
                }
                signal("end")
            }
        } finally {
            server.close()
        }
        assertTrue(if(direct) searches.get()==0 else searches.get() in 1..12)
    }
}
