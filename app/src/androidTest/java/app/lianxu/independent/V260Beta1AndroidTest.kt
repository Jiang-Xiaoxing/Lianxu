package app.lianxu.independent

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class V260Beta1AndroidTest {
    @get:Rule(order = 0) val fixture = MockChatFixture({
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                TextChatResult.Success("""{"title":"午后的咖啡","mood":"平静","content":"今天陪你聊了好多关于秋天的事，心里暖暖的。"}""")
        }
    })
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    @Before fun setup() {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15_000) { vm.ready }
    }

    @After fun cleanupTheme() {
        setNightMode(false)
    }

    private fun setNightMode(dark: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation()
        runCatching {
            inst.uiAutomation.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}").close()
        }
        Thread.sleep(450)
        ui.waitForIdle()
    }

    private fun shot(name: String) {
        ui.waitForIdle()
        Thread.sleep(350)
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.getExternalFilesDir(null), "research-260-beta1").apply { mkdirs() }
        val bmp = inst.uiAutomation.takeScreenshot()
        try {
            File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bmp.recycle()
        }
    }

    private fun findWebView(root: View?): WebView? {
        if (root == null) return null
        if (root is WebView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun evalJs(wv: WebView, js: String): String {
        val latch = CountDownLatch(1)
        var out = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            wv.evaluateJavascript(js) { res -> out = res.orEmpty(); latch.countDown() }
        }
        latch.await(3, TimeUnit.SECONDS)
        return out
    }

    @Test fun backupRepositoryExcludesV2PrefsAndPreservesQuotaOnDeleteAndFullReplace() = runBlocking {
        val store = vm.processing.store
        val vault = ModelVault(InstrumentationRegistry.getInstrumentation().targetContext, fixture.namespace, store)
        val backup = BackupRepository(store, vault)
        val role = "b260-backup"
        store.add(listOf(Friend(role, "备份角色", "测试")), false)

        val reg = PluginRegistry(ProcessingRepository(store), PluginStore.rootDir(InstrumentationRegistry.getInstrumentation().targetContext))
        val pId = "official-daily-diary"
        reg.setLlmModelOverride(pId, PluginLlmModelOverride("m-1", "stamp-1"))
        reg.setScheduleEnabled(pId, false)
        assertTrue(reg.tryReserveLlmQuota(pId, role, "2027-01-02", 3))
        reg.saveScheduleRun(pId, role, "daily-settle", PluginScheduleRunRecord("2027-01-01", "done", 123L))

        val exported = backup.export()
        val exportedText = exported.root.toString()
        assertFalse(exportedText.contains(PluginRegistry.LLM_MODEL_PREFIX))
        assertFalse(exportedText.contains(PluginRegistry.SCHEDULE_ENABLED_PREFIX))
        assertFalse(exportedText.contains(PluginRegistry.LLM_QUOTA_PREFIX))
        assertFalse(exportedText.contains(PluginRegistry.SCHEDULE_RUN_PREFIX))

        // Delete role clears schedule run record but preserves daily LLM quota.
        val delPlan = backup.previewRoleDeletion(role)
        backup.deleteRole(delPlan, confirmed = true)
        assertNull(reg.scheduleRun(pId, role, "daily-settle"))
        assertEquals(1, reg.llmQuotaUsed(pId, role, "2027-01-02"))

        // Full replace clears model override, schedule switch, schedule run, but preserves daily LLM quota.
        reg.saveScheduleRun(pId, "seed-lin", "daily-settle", PluginScheduleRunRecord("2027-01-01", "done", 456L))
        val pack = BackupArchive.Package(exported.root, exported.files, "digest-test")
        val replacePlan = backup.preview(pack, "REPLACE")
        backup.commit(replacePlan, confirmed = true)
        assertNull(reg.llmModelOverride(pId))
        assertTrue(reg.isScheduleEnabled(pId))
        assertNull(reg.scheduleRun(pId, "seed-lin", "daily-settle"))
        assertEquals(1, reg.llmQuotaUsed(pId, role, "2027-01-02"))
        exported.close()
    }

    @Test fun voiceStickerFallbackEndToEndInMemoryTools() = runBlocking {
        val store = vm.processing.store
        val repo = ProcessingRepository(store)
        val ledger = ChatLedger(store)
        val db = store.writableDatabase
        repo.saveMemoryTools(true, true)
        assertTrue(Stickers.add(store, StickerFixtures.stillGif.inputStream()))
        val rawSticker = Stickers.list(db).single()
        assertTrue(Stickers.update(db, rawSticker, "抱抱"))
        val sticker = Stickers.list(db).single()
        val offer = requireNotNull(StickerCandidates.select(listOf(sticker)))
        val config = ModelConfig("m-vs", "测试", "openai", "https://example.invalid/v1", "gpt-5")
        val voiceTarget = VoiceTarget("acc-1", "voice-1", 1L)

        suspend fun freshRole(id: String): String {
            store.add(listOf(Friend(id, "测试$id", "合成")), false)
            return id
        }

        // 1) Single send_short_voice carrying sticker succeeds when both tools offered.
        val r1 = freshRole("b260-vs-1")
        val t1 = ledger.begin(r1, "抱抱我", config.id)
        val tools1 = MemoryTools(repo, t1, "抱抱我", repo.references(r1, "抱抱我", t1.userMessageId), stickerOffer = offer, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        var step1 = 0
        val res1 = tools1.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "抱抱我")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step1) {
                1 -> TextChatResult.Success("", listOf(ChatToolCall("vc1", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"voice","text":"过来抱抱"},{"type":"sticker","label":"抱抱"}]}""")))
                else -> error("unexpected step $step1")
            }
        })
        assertTrue("case 1 got $res1", res1 is TextChatResult.Success)
        assertEquals(sticker.hash, tools1.selectedSticker?.hash)
        assertTrue(tools1.orderedReply?.parts?.any { it.voice } == true)

        // 2) Parallel with agent_memory_update success finishes cleanly.
        val r2 = freshRole("b260-vs-2")
        val t2 = ledger.begin(r2, "记住我爱喝乌龙茶", config.id)
        val tools2 = MemoryTools(repo, t2, "记住我爱喝乌龙茶", repo.references(r2, "记住我爱喝乌龙茶", t2.userMessageId), stickerOffer = offer, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        val writeArgs = JSONObject()
            .put("op", "add")
            .put("category", "PREFERENCE_BOUNDARY")
            .put("about", "USER")
            .put("content", "记住我爱喝乌龙茶")
            .put("quote", "记住我爱喝乌龙茶")
            .toString()
        var step2 = 0
        val res2 = tools2.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "记住我爱喝乌龙茶")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step2) {
                1 -> TextChatResult.Success("", listOf(
                    ChatToolCall("w2", "agent_memory_update", writeArgs),
                    ChatToolCall("vc2", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"voice","text":"记住啦"},{"type":"sticker","label":"抱抱"}]}"""),
                ))
                else -> error("unexpected step $step2")
            }
        })
        assertTrue("case 2 got $res2", res2 is TextChatResult.Success)
        assertEquals(sticker.hash, tools2.selectedSticker?.hash)

        // 3) Parallel with failing agent_memory_update does NOT finish; keeps raw tool name & id for receipt.
        val r3 = freshRole("b260-vs-3")
        val t3 = ledger.begin(r3, "记住坏参数", config.id)
        val tools3 = MemoryTools(repo, t3, "记住坏参数", repo.references(r3, "记住坏参数", t3.userMessageId), stickerOffer = offer, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        var step3 = 0
        var sawDeferredName = ""
        var sawDeferredId = ""
        val res3 = tools3.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "记住坏参数")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step3) {
                1 -> TextChatResult.Success("", listOf(
                    ChatToolCall("w3", "agent_memory_update", """{"op":"add"}"""),
                    ChatToolCall("vc3", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}"""),
                ))
                2 -> {
                    val toolMsg = request.messages.lastOrNull { it.role == "tool" && it.toolCallId == "vc3" }
                    sawDeferredName = toolMsg?.name.orEmpty()
                    sawDeferredId = toolMsg?.toolCallId.orEmpty()
                    TextChatResult.Success("好的，我记一下。")
                }
                else -> error("unexpected step $step3")
            }
        })
        assertTrue("case 3 got $res3", res3 is TextChatResult.Success)
        assertEquals(OrderedChatReply.TOOL_NAME, sawDeferredName)
        assertEquals("vc3", sawDeferredId)
        assertEquals(sticker.hash, tools3.selectedSticker?.hash)

        // 4) Strictly rejected when send_sticker is NOT offered.
        val r4 = freshRole("b260-vs-4")
        val t4 = ledger.begin(r4, "没开表情", config.id)
        val tools4 = MemoryTools(repo, t4, "没开表情", repo.references(r4, "没开表情", t4.userMessageId), stickerOffer = null, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        var step4 = 0
        val res4 = tools4.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "没开表情")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step4) {
                1 -> TextChatResult.Success("", listOf(ChatToolCall("vc4", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}""")))
                else -> TextChatResult.Success("只用文字回复")
            }
        })
        assertNull(tools4.selectedSticker)
        assertTrue(res4 is TextChatResult.Failure || (res4 is TextChatResult.Success && tools4.selectedSticker == null))

        // 5) Pure sticker in send_short_voice stays deferred across hop 1 -> hop 2.
        val r5 = freshRole("b260-vs-5")
        val t5 = ledger.begin(r5, "发个抱抱", config.id)
        val tools5 = MemoryTools(repo, t5, "发个抱抱", repo.references(r5, "发个抱抱", t5.userMessageId), stickerOffer = offer, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        var step5 = 0
        var deferredNote = ""
        val res5 = tools5.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "发个抱抱")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step5) {
                1 -> TextChatResult.Success("", listOf(ChatToolCall("vc5", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}""")))
                2 -> {
                    deferredNote = request.messages.lastOrNull { it.toolCallId == "vc5" }?.content.orEmpty()
                    TextChatResult.Success("给你一个大大的抱抱。")
                }
                else -> error("unexpected step $step5")
            }
        })
        assertTrue("case 5 got $res5", res5 is TextChatResult.Success)
        assertTrue("expected sticker_ready got $deferredNote", "sticker_ready" in deferredNote)
        assertEquals(sticker.hash, tools5.selectedSticker?.hash)

        // 6) Split two send_short_voice calls (voice + sticker) parallel with valid agent_memory_update succeed.
        val r6 = freshRole("b260-vs-6")
        val t6 = ledger.begin(r6, "记住我爱喝绿茶", config.id)
        val tools6 = MemoryTools(repo, t6, "记住我爱喝绿茶", repo.references(r6, "记住我爱喝绿茶", t6.userMessageId), stickerOffer = offer, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        val writeArgs6 = JSONObject()
            .put("op", "add")
            .put("category", "PREFERENCE_BOUNDARY")
            .put("about", "USER")
            .put("content", "记住我爱喝绿茶")
            .put("quote", "记住我爱喝绿茶")
            .toString()
        var step6 = 0
        val res6 = tools6.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "记住我爱喝绿茶")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step6) {
                1 -> TextChatResult.Success("", listOf(
                    ChatToolCall("w6", "agent_memory_update", writeArgs6),
                    ChatToolCall("vc6a", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"voice","text":"记住绿茶啦"}]}"""),
                    ChatToolCall("vc6b", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}"""),
                ))
                else -> error("unexpected step $step6")
            }
        })
        assertTrue("case 6 got $res6", res6 is TextChatResult.Success)
        assertEquals(sticker.hash, tools6.selectedSticker?.hash)
        assertTrue(tools6.orderedReply?.parts?.any { it.voice } == true)

        // 7) Split two send_short_voice calls parallel with failing write emit separate deferred receipts keeping raw names/IDs.
        val r7 = freshRole("b260-vs-7")
        val t7 = ledger.begin(r7, "记住坏参数2", config.id)
        val tools7 = MemoryTools(repo, t7, "记住坏参数2", repo.references(r7, "记住坏参数2", t7.userMessageId), stickerOffer = offer, voiceEligibility = { VoiceEligibility(voiceTarget, null) }) { true }
        var step7 = 0
        var receiptA: WireMessage? = null
        var receiptB: WireMessage? = null
        val res7 = tools7.run(config, "sk", TextChatRequest(listOf(WireMessage("system", "设定"), WireMessage("user", "记住坏参数2")), outputLimit = 256), object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult = when (++step7) {
                1 -> TextChatResult.Success("", listOf(
                    ChatToolCall("w7", "agent_memory_update", """{"op":"add"}"""),
                    ChatToolCall("vc7a", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"voice","text":"先说"}]}"""),
                    ChatToolCall("vc7b", OrderedChatReply.TOOL_NAME, """{"segments":[{"type":"sticker","label":"抱抱"}]}"""),
                ))
                2 -> {
                    receiptA = request.messages.lastOrNull { it.role == "tool" && it.toolCallId == "vc7a" }
                    receiptB = request.messages.lastOrNull { it.role == "tool" && it.toolCallId == "vc7b" }
                    TextChatResult.Success("好啦，收到了。")
                }
                else -> error("unexpected step $step7")
            }
        })
        assertTrue("case 7 got $res7", res7 is TextChatResult.Success)
        assertEquals(OrderedChatReply.TOOL_NAME, receiptA?.name)
        assertEquals(OrderedChatReply.TOOL_NAME, receiptB?.name)
        assertTrue("voice_deferred" in receiptA?.content.orEmpty())
        assertTrue("voice_deferred" in receiptB?.content.orEmpty())
    }

    @Test fun p0SafInvalidUriReturnsNullSafely() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull(readBoundedUtf8FromUri(ctx, android.net.Uri.parse("content://app.lianxu.invalid.provider/missing.json")))
    }

    @Test fun p0DailyDiaryRealWebViewSemantics() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val zipBytes = ctx.assets.open(OfficialPlugins.DAILY_DIARY_ASSET).use { it.readBytes() }
        val entries = mutableMapOf<String, String>()
        java.util.zip.ZipInputStream(zipBytes.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        val diaryJs = requireNotNull(entries["scripts/diary.js"])
        val diaryHtml = requireNotNull(entries["ui/index.html"])
        val harness = """
            <!doctype html><html><body>
            ${diaryHtml.substringAfter("<body>").substringBefore("<script src=\"../scripts/diary.js\"></script>")}
            <script>
              window.__testResult = null;
              function makeMockL(initial, opts) {
                opts = opts || {};
                var store = JSON.parse(JSON.stringify(initial || {}));
                var ver = 0;
                var llmCalls = [];
                var exported = [];
                var opLog = [];
                var conflictOnce = Boolean(opts.conflictOnce);
                var conflictInject = opts.conflictInject || null;
                var L = {
                  ready: function(){ return Promise.resolve(); },
                  storage: {
                    get: function(k){
                      opLog.push("get:" + k);
                      var v = Object.prototype.hasOwnProperty.call(store, k) ? JSON.parse(JSON.stringify(store[k])) : null;
                      return Promise.resolve(v);
                    },
                    getWithVersion: function(k){
                      opLog.push("gv:" + k);
                      var v = Object.prototype.hasOwnProperty.call(store, k) ? JSON.parse(JSON.stringify(store[k])) : null;
                      return Promise.resolve({ value: v, version: ver });
                    },
                    list: function(){ return Promise.resolve(Object.keys(store)); },
                    writeBatch: function(updates, expectedVer){
                      opLog.push("wb:" + expectedVer);
                      if (conflictOnce) {
                        conflictOnce = false;
                        ver++;
                        if (conflictInject) conflictInject(store);
                        var err = new Error("conflict");
                        err.code = "conflict";
                        return Promise.reject(err);
                      }
                      if (typeof expectedVer === "number" && expectedVer !== ver) {
                        var e2 = new Error("conflict");
                        e2.code = "conflict";
                        return Promise.reject(e2);
                      }
                      ver++;
                      Object.keys(updates).forEach(function(k){
                        if (updates[k] === null || updates[k] === undefined) delete store[k];
                        else store[k] = JSON.parse(JSON.stringify(updates[k]));
                      });
                      return Promise.resolve(ver);
                    }
                  },
                  data: {
                    chat: function(){
                      var ts = new Date(2027, 0, 1, 21, 35, 0, 0).getTime();
                      return Promise.resolve({
                        messages: [{ id: 1, mine: true, text: "晚上喝热茶", created: ts }],
                        hasMore: false, nextCursor: null
                      });
                    },
                    profile: function(){
                      return Promise.resolve({
                        role: { id: "r", name: "晚星", intro: "喜欢看窗外雨声" },
                        user: { calledName: "阿明" }
                      });
                    }
                  },
                  llm: {
                    complete: function(req){
                      llmCalls.push(req);
                      return Promise.resolve({ text: JSON.stringify({ title: "热茶夜", mood: "温暖", content: "喝了热茶很舒服" }) });
                    }
                  },
                  ui: {
                    toast: function(){},
                    exportTextFile: function(name, content){ exported.push({ name: name, content: content }); return Promise.resolve(true); },
                    importTextFile: function(){ return Promise.resolve({ content: opts.importJson || "" }); }
                  }
                };
                return { L: L, store: store, llmCalls: llmCalls, exported: exported, opLog: opLog, setConflictOnce: function(f){ conflictOnce = true; conflictInject = f; } };
              }
              window.Lianxu = makeMockL({}).L;
            </script>
            <script>$diaryJs</script>
            <script>
              (async function(){
                try {
                  var H = window.__DiaryHelpers;
                  // 1) Reads created (21:35, not 08:00) & intro, rolls completion key, removes legacy keys.
                  var init1 = {};
                  for (var d = 1; d <= 10; d++) {
                    var dd = d < 10 ? "0" + d : String(d);
                    init1["schedule_done:daily-settle:2026-12-" + dd] = { done: true };
                  }
                  init1["schedule_done:daily-settle"] = { lastDate: "2026-12-31", recent: ["2026-12-31","2026-12-30","2026-12-29","2026-12-28","2026-12-27","2026-12-26","2026-12-25"], at: 1 };
                  var m1 = makeMockL(init1);
                  var r1 = await window.runDailyDiary({ targetDate: "2027-01-01" }, m1.L);
                  var legacyLeft = Object.keys(m1.store).filter(function(k){ return k.indexOf("schedule_done:daily-settle:") === 0; });
                  var rolling = m1.store["schedule_done:daily-settle"];
                  var okFields = m1.llmCalls.length === 1 &&
                    m1.llmCalls[0].prompt.indexOf("[21:35]") >= 0 &&
                    m1.llmCalls[0].system.indexOf("喜欢看窗外雨声") >= 0;
                  var okRolling = legacyLeft.length === 0 && rolling && rolling.lastDate === "2027-01-01" && rolling.recent.length === 7 && rolling.recent[0] === "2027-01-01";

                  // 2) Existing entry skipped with zero LLM calls when force is omitted.
                  var r2 = await window.runDailyDiary({ targetDate: "2027-01-01" }, m1.L);
                  var okSkip = r2.status === "done" && r2.skipped === "exists" && m1.llmCalls.length === 1;

                  // 3) CAS conflict with preserveExisting=true refuses overwrite when concurrent write lands first.
                  var m3 = makeMockL({});
                  m3.setConflictOnce(function(st){
                    st["diary:2027-01"] = { "2027-01-02": { date: "2027-01-02", title: "手写", mood: "平静", content: "用户手写内容", source: "manual", updatedAt: 99 } };
                  });
                  var s3 = await H.saveEntryAtomic(m3.L, { date: "2027-01-02", title: "AI", mood: "暖", content: "AI覆盖内容", source: "ai", updatedAt: 100 }, null, true);
                  var okPreserve = s3.skipped === "exists" && m3.store["diary:2027-01"]["2027-01-02"].content === "用户手写内容";

                  // 4) 366-day import -> collectAllEntries exports all 366 entries even if index wiped.
                  var many = [];
                  for (var i = 0; i < 366; i++) {
                    var dt = new Date(2026, 0, 1 + i);
                    var ds = H.formatDateLocal(dt);
                    many.push({ date: ds, title: "d" + i, mood: "暖", content: "正文" + i, updatedAt: i + 1 });
                  }
                  var m4 = makeMockL({}, {
                    importJson: JSON.stringify({ format: "lianxu-daily-diary", version: 1, entries: many }),
                    conflictOnce: true,
                    conflictInject: function(st){
                      st["diary:2026-01"] = st["diary:2026-01"] || {};
                      st["diary:2026-01"]["2025-12-31"] = { date: "2025-12-31", title: "并发", mood: "静", content: "并发条目", updatedAt: 500 };
                    }
                  });
                  window.Lianxu = m4.L;
                  // Run real UI script with m4.L
                  window.__m4 = m4;
                  var collectedBefore = await H.collectAllEntries(m4.L);
                  window.__testResult = JSON.stringify({
                    ok: r1.status === "done" && okFields && okRolling && okSkip && okPreserve && collectedBefore.length === 0,
                    okFields: okFields, okRolling: okRolling, okSkip: okSkip, okPreserve: okPreserve,
                    legacyLeft: legacyLeft.length,
                    manyCount: many.length
                  });
                  window.__manyJson = JSON.stringify({ format: "lianxu-daily-diary", version: 1, entries: many });
                } catch (e) {
                  window.__testResult = JSON.stringify({ ok: false, error: String(e && e.message || e) });
                }
              })();
            </script>
            </body></html>
        """.trimIndent()

        var webView: WebView? = null
        try {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val wv = WebView(ctx)
                wv.settings.javaScriptEnabled = true
                webView = wv
                wv.loadDataWithBaseURL("https://example.invalid/", harness, "text/html", "UTF-8", null)
            }
            val wv = requireNotNull(webView)
            ui.waitUntil(10_000) {
                val res = evalJs(wv, "window.__testResult || ''")
                res.isNotEmpty() && res != "null" && res != "\"\""
            }
            val raw1 = com.google.gson.JsonParser.parseString(evalJs(wv, "window.__testResult")).asString
            val obj1 = com.google.gson.JsonParser.parseString(raw1).asJsonObject
            assertTrue("diary.js semantics failed: $raw1", obj1["ok"].asBoolean)

            // Execute the actual ui/index.html inline script against __m4 to verify btnImport CAS order + 366-day export.
            val uiInlineScript = diaryHtml.substringAfter("<script src=\"../scripts/diary.js\"></script>")
                .substringAfter("<script>")
                .substringBefore("</script>")
            val triggerJs = """
                window.__uiResult = null;
                $uiInlineScript
                setTimeout(async function(){
                  try {
                    await document.getElementById("btnImport").onclick();
                    var m4 = window.__m4;
                    var gvIdx = m4.opLog.indexOf("gv:diary_index");
                    var firstBucketIdx = m4.opLog.findIndex(function(x){ return x.indexOf("get:diary:") === 0; });
                    var retried = m4.opLog.filter(function(x){ return x.indexOf("wb:") === 0; }).length === 2;
                    // Wipe diary_index to prove collectAllEntries uses L.storage.list() rather than state.index.
                    delete m4.store["diary_index"];
                    var all = await window.__DiaryHelpers.collectAllEntries(m4.L);
                    var hasConcurrent = all.some(function(e){ return e.date === "2025-12-31" && e.content === "并发条目"; });
                    await document.getElementById("btnExportJson").onclick();
                    var expCount = m4.exported.length ? JSON.parse(m4.exported[0].content).entries.length : -1;
                    window.__uiResult = JSON.stringify({
                      ok: gvIdx >= 0 && firstBucketIdx > gvIdx && retried && hasConcurrent && all.length === 367 && expCount === 367,
                      gvIdx: gvIdx, firstBucketIdx: firstBucketIdx, retried: retried, hasConcurrent: hasConcurrent,
                      allLen: all.length, expCount: expCount
                    });
                  } catch (e) {
                    window.__uiResult = JSON.stringify({ ok: false, error: String(e && e.message || e) });
                  }
                }, 50);
            """.trimIndent()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                wv.evaluateJavascript(triggerJs, null)
            }
            ui.waitUntil(10_000) {
                val res = evalJs(wv, "window.__uiResult || ''")
                res.isNotEmpty() && res != "null" && res != "\"\""
            }
            val raw2 = com.google.gson.JsonParser.parseString(evalJs(wv, "window.__uiResult")).asString
            val obj2 = com.google.gson.JsonParser.parseString(raw2).asJsonObject
            assertTrue("ui/index.html CAS + 366-day semantics failed: $raw2", obj2["ok"].asBoolean)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView?.destroy()
                webView = null
            }
        }
    }

    @Test fun officialDailyDiaryPreviewCodeSlotsFullscreenAndSummaryPillsScreenshots() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = PluginStore.rootDir(ctx)
        val reg = PluginRegistry(ProcessingRepository(vm.processing.store), root, PluginVault(ctx, vm.processing.store.databaseName))

        // 1. Open Toolbox -> tap + -> tap official sample entry -> verify risk warning, unchecked checkbox, disabled install btn.
        ui.runOnIdle { vm.tab = 2; vm.open("home") }
        ui.onNodeWithTag("settings-toolbox").performScrollTo().performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("toolbox-add-button").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("toolbox-add-button").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("install-official-daily-diary").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("install-official-daily-diary").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-install-sheet").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-install-warnings", useUnmergedTree = true).assertExists()
        ui.onNodeWithTag("plugin-install-risk-consent").assertExists()
        ui.onNodeWithTag("plugin-install-confirm").assertIsNotEnabled()
        shot("01-diary-install-preview-light.png")

        // 2. Open read-only code viewer dialog.
        ui.onNodeWithTag("plugin-install-inspect-code").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-code-viewer-dialog").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-code-tab-scripts/diary.js").assertExists()
        ui.onNodeWithTag("plugin-code-export-btn").assertExists()
        shot("02-diary-code-viewer-light.png")
        ui.onNodeWithTag("plugin-code-viewer-close").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("plugin-code-viewer-dialog").fetchSemanticsNodes().isEmpty() }

        // 3. Dark preview with checkbox checked -> confirm enabled -> install.
        // Re-open the dialog after night-mode config change (Dialog state is intentionally transient).
        setNightMode(true)
        if (ui.onAllNodesWithTag("plugin-install-sheet").fetchSemanticsNodes().isEmpty()) {
            ui.waitUntil(10_000) { runCatching { ui.onAllNodesWithTag("toolbox-add-button").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
            ui.onNodeWithTag("toolbox-add-button").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("install-official-daily-diary").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("install-official-daily-diary").performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-install-sheet").fetchSemanticsNodes().isNotEmpty() }
        }
        ui.onNodeWithTag("plugin-install-risk-consent").performScrollTo().performClick()
        ui.onNodeWithTag("plugin-install-confirm").assertIsEnabled()
        shot("03-diary-install-preview-dark.png")
        ui.onNodeWithTag("plugin-install-confirm").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-install-sheet").fetchSemanticsNodes().isEmpty() }
        setNightMode(false)

        // Enable for seed-lin + seed 1 diary entry & summary sidecar for crisp screenshots.
        val diaryId = "official-daily-diary"
        runBlocking {
            reg.setRolePluginEnabled("seed-lin", diaryId, true)
            val entry = """{"diary:2027-01":{"2027-01-01":{"date":"2027-01-01","title":"跨年那一晚的茶","mood":"温暖","content":"今晚我们聊了很久，从窗外的风聊到明年想一起去的地方。把这份安静的小欢喜收进这一页。","source":"ai","updatedAt":1767268800000}},"diary_index":[{"date":"2027-01-01","title":"跨年那一晚的茶","mood":"温暖","updatedAt":1767268800000}],"diary_summary":"共 1 篇 · 最近 01-01"}"""
            val updates = com.google.gson.JsonParser.parseString(entry).asJsonObject.entrySet().associate { it.key to it.value.toString() }
            val w = PluginStore.writeBatch(root, diaryId, "seed-lin", updates, 0L, { true }, summaryKey = "diary_summary")
            assertTrue("seed diary writeBatch failed: $w", w is PluginStore.WriteResult.Ok)
        }
        ui.runOnIdle { vm.bumpPluginRevision() }

        // 4. Role detail page slot row with O(1) summary (light & dark).
        ui.runOnIdle { vm.open("detail", "seed-lin") }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("role-plugin-slot-$diaryId").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("role-plugin-slot-$diaryId").performScrollTo()
        ui.onNodeWithText("日记本").assertExists()
        ui.onNodeWithText("共 1 篇 · 最近 01-01").assertExists()
        shot("04-role-detail-diary-row-light.png")

        setNightMode(true)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("role-plugin-slot-$diaryId").fetchSemanticsNodes().isNotEmpty() }
        shot("05-role-detail-diary-row-dark.png")
        setNightMode(false)

        // 5. Open fullscreen Daily Diary journal WebView (light & dark).
        fun diaryWebViewReady(): Boolean {
            val webViews = mutableListOf<WebView>()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                for (v in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                    findWebView(v)?.let { webViews += it }
                }
            }
            return webViews.any { wv -> "跨年那一晚的茶" in evalJs(wv, "document.body ? document.body.innerText : ''") }
        }
        ui.onNodeWithTag("role-plugin-slot-$diaryId").performClick()
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-ui-fullscreen").fetchSemanticsNodes().isNotEmpty() }
        ui.waitUntil(10_000) { diaryWebViewReady() }
        shot("06-daily-diary-fullscreen-light.png")
        setNightMode(true)
        if (ui.onAllNodesWithTag("plugin-ui-fullscreen").fetchSemanticsNodes().isEmpty()) {
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("role-plugin-slot-$diaryId").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("role-plugin-slot-$diaryId").performScrollTo().performClick()
            ui.waitUntil(10_000) { ui.onAllNodesWithTag("plugin-ui-fullscreen").fetchSemanticsNodes().isNotEmpty() }
        }
        Thread.sleep(600)
        ui.waitUntil(10_000) { diaryWebViewReady() }
        shot("07-daily-diary-fullscreen-dark.png")
        setNightMode(false)
        if (ui.onAllNodesWithTag("plugin-chat-sheet-close").fetchSemanticsNodes().isNotEmpty()) {
            ui.onNodeWithTag("plugin-chat-sheet-close").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("plugin-ui-fullscreen").fetchSemanticsNodes().isEmpty() }
        }

        // 6. Floating summary capsule states (Blocked + send hint) in chat (light & dark).
        runBlocking {
            val repo = vm.processing
            repo.saveMemoryRules(MemoryRules(2, 1))
            val ledger = ChatLedger(repo.store)
            repeat(4) {
                val t = ledger.begin("seed-lin", "总结测试 $it", "fixture")
                assertTrue(ledger.finish(t.id, 1, "好的 $it"))
            }
            val batches = MemoryBatchRepository(repo)
            val work = batches.prepare("seed-lin", repo.recentSources("seed-lin").take(1), "synthetic")
            batches.fail(work, "SUMMARY_TIMEOUT")
            batches.recordFailure(work, "SUMMARY_TIMEOUT", "", 1)
            vm.refreshProcessing()
        }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-summary-banner").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-summary-send-guard").assertExists()
        shot("08-summary-pills-light.png")
        setNightMode(true)
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-summary-banner").fetchSemanticsNodes().isNotEmpty() }
        shot("09-summary-pills-dark.png")
    }
}
