package app.lianxu.independent

import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginEndToEndAndroidTest {
    @get:Rule(order = 0) val fixture = MockChatFixture({
        object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult =
                TextChatResult.Success("ok")
        }
    })
    @get:Rule(order = 1) val ui = createAndroidComposeRule<MainActivity>()
    private lateinit var vm: AppState

    @Before fun setup() {
        ui.activityRule.scenario.onActivity { vm = ViewModelProvider(it)[AppState::class.java] }
        ui.waitUntil(15000) { vm.ready }
    }

    @After fun restoreNightMode() {
        setNightMode(false)
    }

    private fun setNightMode(dark: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation()
        runCatching {
            inst.uiAutomation.executeShellCommand("cmd uimode night ${if (dark) "yes" else "no"}").close()
        }
        Thread.sleep(500)
        ui.waitForIdle()
    }

    private fun shot(name: String, dirName: String = "research-250-m3") {
        ui.waitForIdle()
        Thread.sleep(300)
        val inst = InstrumentationRegistry.getInstrumentation()
        val dir = File(inst.targetContext.getExternalFilesDir(null), dirName).apply { mkdirs() }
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

    @Test fun endToEndInstallDetailChatWebViewDraftJsReadAndUninstall() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = PluginStore.rootDir(ctx)
        val vault = PluginVault(ctx, vm.processing.store.databaseName)
        val reg = PluginRegistry(ProcessingRepository(vm.processing.store), root, vault)
        val installer = PluginInstaller(root, reg, vault)

        // 1. Install shared-notes ZIP + standalone Markdown skill.
        val notesZip = buildSharedNotesZip()
        val zipPreview = installer.stageZip(notesZip.inputStream(), "shared-notes.lxplugin.zip")
        val notesPlugin = installer.commitInstall(zipPreview.stagingId, zipPreview.digestSha256)
        val mdPreview = installer.stageMarkdown(sampleSkillMd().byteInputStream(Charsets.UTF_8), "companion-prompt-skill-sample.md")
        val mdPlugin = installer.commitInstall(mdPreview.stagingId, mdPreview.digestSha256)
        ui.runOnIdle { vm.bumpPluginRevision() }

        // Ensure Toolbox screen shows 已装扩展 + both installed Bento tiles (light & dark) + add sheet has 开发规范.
        ui.runOnIdle { vm.tab = 2; vm.open("home") }
        ui.onNodeWithTag("settings-toolbox").performScrollTo().performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("open-plugin-card-${notesPlugin.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("已装扩展").assertExists()
        ui.onNodeWithTag("toolbox-add-button").assertExists().performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("open-plugin-dev-guide").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("关闭").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("toolbox-add-sheet").fetchSemanticsNodes().isEmpty() }
        shot("01-toolbox-light.png")

        setNightMode(true)
        ui.waitUntil(5000) { ui.onAllNodesWithTag("open-plugin-card-${notesPlugin.id}").fetchSemanticsNodes().isNotEmpty() }
        shot("02-toolbox-dark.png")
        setNightMode(false)

        // 2. Open PluginDetailScreen -> open roles dialog to toggle seed-lin ON + toggle skill mode row (light & dark).
        ui.onNodeWithTag("open-plugin-card-${notesPlugin.id}").performScrollTo().performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("plugin-detail-page").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-roles-row").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-roles-dialog").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-role-switch-seed-lin").performClick()
        ui.waitUntil(5000) { notesPlugin.id in reg.roleBindings("seed-lin").enabledPluginIds }
        ui.onNodeWithTag("plugin-roles-done").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-roles-dialog").fetchSemanticsNodes().isEmpty() }
        ui.onNodeWithTag("plugin-skill-mode-notes_guide").performClick()
        ui.waitUntil(5000) { reg.get(notesPlugin.id)?.effectiveSkillMode(notesPlugin.manifest.skills.first()) == SkillActivationMode.ALWAYS }
        ui.onNodeWithTag("plugin-skill-mode-notes_guide").performClick()
        ui.waitUntil(5000) { reg.get(notesPlugin.id)?.effectiveSkillMode(notesPlugin.manifest.skills.first()) == SkillActivationMode.ON_DEMAND }
        shot("05-detail-light.png")

        setNightMode(true)
        ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-detail-page").fetchSemanticsNodes().isNotEmpty() }
        shot("06-detail-dark.png")
        setNightMode(false)

        // 3. Open chat with seed-lin -> record existing message count -> open tools -> launch PluginChatSheet WebView.
        val initialMsgCount = vm.messages.count { it.friendId == "seed-lin" && !it.deleted }
        ui.runOnIdle { vm.open("chat", "seed-lin") }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-tools").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-tools").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-tool-plugin-${notesPlugin.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-tool-plugin-${notesPlugin.id}").performScrollTo().performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isNotEmpty() }

        // Find live WebView across global window views (Dialog owns its own window).
        var wv: WebView? = null
        val deadline = System.currentTimeMillis() + 8000L
        while (wv == null && System.currentTimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val views = android.view.inspector.WindowInspector.getGlobalWindowViews()
                for (v in views) {
                    findWebView(v)?.let { wv = it }
                }
            }
            if (wv == null) Thread.sleep(100)
        }
        val webView = requireNotNull(wv) { "PluginChatSheet WebView did not appear" }

        // Wait until page SDK is ready, then add a note via real DOM interaction.
        var ready = ""
        val readyDeadline = System.currentTimeMillis() + 8000L
        while (System.currentTimeMillis() < readyDeadline) {
            ready = evalJs(webView, "Boolean(document.getElementById('noteInput') && window.Lianxu && document.querySelector('.empty'))")
            if (ready == "true") break
            Thread.sleep(100)
        }
        assertEquals("true", ready)

        // P0-8: Before UI adds its note (while WebView still holds v0), simulate AI writing v1 concurrently!
        val aiRes = PluginStore.write(
            root, notesPlugin.id, "seed-lin", "notes",
            """[{"id":"ai-1","text":"AI便签","done":false}]""", 0L
        ) { true }
        assertTrue("AI concurrent write must succeed at v1", aiRes is PluginStore.WriteResult.Ok)

        // UI now adds 买草莓蛋糕 with stale v0 -> hits conflict, auto-reloads v1, merges & saves v2 containing BOTH notes!
        evalJs(webView, "document.getElementById('noteInput').value='买草莓蛋糕';document.getElementById('addBtn').click();'ok'")
        ui.waitUntil(5000) {
            runBlocking(Dispatchers.IO) {
                val json = PluginStore.read(root, notesPlugin.id, "seed-lin").entries["notes"]?.toString().orEmpty()
                json.contains("买草莓蛋糕") && json.contains("AI便签")
            }
        }
        Thread.sleep(250)
        shot("07-chat-notes-light.png")

        // Click 发给对方 -> closes sheet & populates chat draft ONLY (never auto-sends).
        evalJs(webView, "document.getElementById('sendDraftBtn').click();'sent'")
        ui.waitUntil(10000) { ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isEmpty() }
        val draftText = vm.chatDrafts["seed-lin"]?.text?.value.orEmpty()
        assertTrue("Draft must contain shared note, got: $draftText", draftText.contains("买草莓蛋糕") && draftText.contains("AI便签"))
        assertEquals("Must NOT auto-send message", initialMsgCount, vm.messages.count { it.friendId == "seed-lin" && !it.deleted })

        // P0-8: Fill 100 notes and confirm the 101st note is explicitly rejected without dropping oldest note!
        val hundredJson = (1..100).joinToString(",", "[", "]") { i -> """{"id":"n$i","text":"便签$i","done":false}""" }
        val snapBeforeCap = PluginStore.read(root, notesPlugin.id, "seed-lin")
        assertTrue(PluginStore.write(root, notesPlugin.id, "seed-lin", "notes", hundredJson, snapBeforeCap.version) { true } is PluginStore.WriteResult.Ok)
        val runner = PluginHeadlessRunner(ctx, root, vault, timeoutMs = 10_000L)
        val latest = requireNotNull(reg.get(notesPlugin.id))
        val capRes = runBlocking(Dispatchers.Default) {
            runner.execute(latest, "scripts/notes.js", "addNote", """{"text":"第101条"}""", "seed-lin") { true }
        }
        assertTrue("addNote should return structured refusal, got ${capRes.exceptionOrNull()}", capRes.isSuccess)
        assertTrue(capRes.getOrThrow().contains("limit_reached") && capRes.getOrThrow().contains("便签已满"))
        val afterCap = PluginStore.read(root, notesPlugin.id, "seed-lin").entries["notes"]?.asJsonArray
        assertEquals(100, afterCap?.size())
        assertTrue(afterCap.toString().contains("便签100") && afterCap.toString().contains("便签1"))

        // Re-open briefly in dark mode for 08-chat-notes-dark.png.
        setNightMode(true)
        ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-tools").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-tools").performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("chat-tool-plugin-${notesPlugin.id}").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("chat-tool-plugin-${notesPlugin.id}").performScrollTo().performClick()
        ui.waitUntil(10000) { ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(700)
        shot("08-chat-notes-dark.png")
        ui.onNodeWithTag("plugin-chat-sheet-close").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-chat-sheet").fetchSemanticsNodes().isEmpty() }
        setNightMode(false)

        // 4. Same plugin's JS tool list_notes reads the stored notes cleanly.
        val listRes = runBlocking(Dispatchers.Default) {
            runner.execute(latest, "scripts/notes.js", "listNotes", "{}", "seed-lin") { true }
        }
        assertTrue("JS tool failed: ${listRes.exceptionOrNull()}", listRes.isSuccess)
        val listRaw = listRes.getOrThrow()
        assertTrue("JS tool must see stored notes, got: ${listRaw.take(300)}", listRaw.contains("\"count\":100") && listRaw.contains("便签1") && listRaw.contains("便签99"))

        // 5. Uninstall plugin via detail screen overflow menu -> chat history intact, plugin dir & registry wiped.
        ui.runOnIdle { vm.open("toolbox-open-plugin", notesPlugin.id) }
        ui.waitUntil(10000) { ui.onAllNodesWithTag("plugin-more-btn").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-more-btn").performClick()
        ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-clear-data-btn").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("plugin-uninstall-btn").performClick()
        ui.onNodeWithTag("plugin-uninstall-confirm").performClick()
        ui.waitUntil(10000) { reg.get(notesPlugin.id) == null && vm.page == "toolbox" }
        assertEquals(0L, PluginStore.read(root, notesPlugin.id, "seed-lin").version)
        assertFalse(File(root, PluginFileIO.safeDirName(notesPlugin.id)).exists())
        assertEquals(initialMsgCount, vm.messages.count { it.friendId == "seed-lin" && !it.deleted })

        // Clean up the standalone skill too.
        reg.uninstall(mdPlugin.id)
    }

    @Test fun v4PureSkillDetailLayoutDialogsFullTextCopyAndScreenshots() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = PluginStore.rootDir(ctx)
        val vault = PluginVault(ctx, vm.processing.store.databaseName)
        val reg = PluginRegistry(ProcessingRepository(vm.processing.store), root, vault)
        val installer = PluginInstaller(root, reg, vault)

        val keywords = listOf("画一张", "画张", "插画", "水彩", "手绘", "线稿", "夜景", "雨天", "场景图", "构图")
        val tailMarker = "TAIL_MARKER_FULL_TEXT_OK_3200"
        val longBody = buildString {
            appendLine("---")
            appendLine("name: \"水彩分镜指南\"")
            appendLine("description: \"聊到画场景、配图构图或氛围参考时的轻巧整理笔记\"")
            appendLine("triggers: [${keywords.joinToString(", ") { "\"$it\"" }}]")
            appendLine("---")
            appendLine("# 画面起稿")
            appendLine("- 先确定画面里的光源位置，留出透气的主视觉区域。")
            appendLine("- 人物轮廓保持干净，前景与背景之间用明暗层次区分。")
            appendLine()
            appendLine("## 色彩搭配")
            appendLine("- 雨夜场景用暖黄灯影衬托青灰空气，避免整体偏脏。")
            appendLine("- 阳光午后多用米白与浅赭过渡，纸面留白更耐看。")
            appendLine()
            appendLine("### 细节检查")
            repeat(65) { idx ->
                appendLine("- 第 ${idx + 1} 条构图提示：注意视线引导与近中远三层关系，保持笔触松弛、边缘自然过渡，让观者第一眼落到主体情绪上。")
            }
            appendLine()
            appendLine(tailMarker)
        }
        assertTrue(longBody.length > 3000)

        val preview = installer.stageMarkdown(longBody.byteInputStream(Charsets.UTF_8), "watercolor-guide.md")
        val skillPlugin = installer.commitInstall(preview.stagingId, preview.digestSha256)
        val skill = skillPlugin.manifest.skills.single()
        assertFalse(skillPlugin.manifest.permissions.storage)
        ui.runOnIdle { vm.bumpPluginRevision() }
        try {
            ui.runOnIdle { vm.open("toolbox-open-plugin", skillPlugin.id) }
            ui.waitUntil(10000) {
                ui.onAllNodesWithTag("plugin-skill-content-${skill.id}").fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Capture light & dark v4 detail screenshots (roles collapsed to 1 row, 10 triggers collapsed, full paper body).
            setNightMode(false)
            shot("07-plugin-detail-light.png", "research-250-beta5")
            setNightMode(true)
            shot("08-plugin-detail-dark.png", "research-250-beta5")
            setNightMode(false)

            // 2. Pure skill overflow menu must NOT show 清空数据.
            ui.onNodeWithTag("plugin-more-btn").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-uninstall-btn").fetchSemanticsNodes().isNotEmpty() }
            assertTrue(ui.onAllNodesWithTag("plugin-clear-data-btn").fetchSemanticsNodes().isEmpty())
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-uninstall-btn").fetchSemanticsNodes().isEmpty() }

            // 3. Roles row shows 未选择 -> opens centered dialog -> toggles seed-lin ON -> closes -> summary updates.
            ui.onNodeWithText("未选择").assertExists()
            ui.onNodeWithTag("plugin-roles-row").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-roles-dialog").fetchSemanticsNodes().isNotEmpty() }
            val seedName = vm.friends.first { it.id == "seed-lin" }.name
            ui.onNodeWithTag("plugin-role-switch-seed-lin").performClick()
            ui.waitUntil(5000) { skillPlugin.id in reg.roleBindings("seed-lin").enabledPluginIds }
            ui.onNodeWithTag("plugin-roles-done").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-roles-dialog").fetchSemanticsNodes().isEmpty() }
            ui.onNodeWithText(seedName).assertExists()

            // 4. Triggers row shows 前2个等 10 个 -> opens centered dialog showing ALL 10 keywords.
            ui.onNodeWithText("画一张、画张等 10 个").assertExists()
            ui.onNodeWithTag("plugin-keywords-row").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-keywords-dialog").fetchSemanticsNodes().isNotEmpty() }
            keywords.forEach { kw ->
                assertTrue(
                    "Keyword missing in dialog: $kw",
                    ui.onAllNodesWithText(kw, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty(),
                )
            }
            ui.onNodeWithTag("plugin-keywords-close").performClick()
            ui.waitUntil(5000) { ui.onAllNodesWithTag("plugin-keywords-dialog").fetchSemanticsNodes().isEmpty() }

            // 5. Skill content displays complete untruncated text past 3000 chars and copy button copies full text.
            val nodeText = ui.onNodeWithTag("plugin-skill-content-${skill.id}")
                .fetchSemanticsNode()
                .config
                .get(androidx.compose.ui.semantics.SemanticsProperties.Text)
                .joinToString("") { it.text }
            assertTrue("Rendered markdown must include full tail marker", nodeText.contains(tailMarker))
            assertTrue("Rendered markdown must include heading text", nodeText.contains("画面起稿") && nodeText.contains("色彩搭配"))

            ui.onNodeWithTag("plugin-skill-copy-${skill.id}").performClick()
            var copied = ""
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                copied = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            }
            assertTrue("Clipboard must contain full untruncated markdown", copied.contains("# 画面起稿") && copied.contains(tailMarker))
        } finally {
            reg.uninstall(skillPlugin.id)
        }
    }

    companion object {
        internal fun sampleSkillMd(): String = """
            ---
            name: "短笺与睡前随笔"
            description: "聊到写小纸条、晚安短笺或心情整理时的柔和表达指南"
            triggers: ["短笺", "小纸条", "随笔"]
            ---
            # 表达方式
            - 句子简短自然，每次落笔留出透气感。
        """.trimIndent()

        internal fun buildSharedNotesZip(): ByteArray {
            val manifest = """
                {
                  "schemaVersion": 1,
                  "id": "demo.shared.notes",
                  "name": "共享便签本",
                  "version": "1.0.0",
                  "description": "记下一起想到的小事，也能把清单草稿填进输入框。",
                  "author": "恋叙示例",
                  "permissions": {"storage": true, "chatSend": true, "ui": true},
                  "configFields": [],
                  "skills": [{
                    "id": "notes_guide",
                    "title": "便签整理习惯",
                    "summary": "查看或增补共享便签时的简洁说法",
                    "file": "skills/notes_guide.md",
                    "defaultMode": "ON_DEMAND",
                    "bindTools": [],
                    "keywords": ["便签", "备忘", "待办"]
                  }],
                  "tools": [
                    {"type": "js", "name": "list_notes", "title": "查看便签", "description": "读取当前角色的共享便签列表", "parameters": {"type": "object", "properties": {}}, "mutating": false, "script": "scripts/notes.js", "exportName": "listNotes"},
                    {"type": "js", "name": "add_note", "title": "新增便签", "description": "往当前角色的共享便签里追加一条小事", "parameters": {"type": "object", "properties": {"text": {"type": "string"}}, "required": ["text"]}, "mutating": true, "script": "scripts/notes.js", "exportName": "addNote"}
                  ],
                  "context": null,
                  "ui": {"entry": "ui/index.html", "title": "共享便签本", "mode": "sheet", "chatEntry": true}
                }
            """.trimIndent()
            val skill = "# 便签整理习惯\n- 先查看再增补。"
            val js = """
                window.listNotes = async function (args, L) {
                  var snap = await L.storage.getWithVersion("notes");
                  var items = Array.isArray(snap && snap.value) ? snap.value : [];
                  return { count: items.length, version: snap ? snap.version : 0, items: items };
                };
                window.addNote = async function (args, L) {
                  var MAX_NOTES = 100;
                  var text = String((args && args.text) || "").trim().slice(0, 120);
                  if (!text) return { added: false, reason: "empty_text" };
                  var note = { id: String(Date.now()) + "-" + String(Math.floor(Math.random() * 10000)), text: text, done: false };
                  for (var attempt = 0; attempt < 3; attempt++) {
                    var snap = await L.storage.getWithVersion("notes");
                    var items = Array.isArray(snap && snap.value) ? snap.value.slice() : [];
                    if (items.length >= MAX_NOTES) {
                      return { added: false, reason: "limit_reached", count: items.length, message: "便签已满（最多 100 条），请先清理旧便签" };
                    }
                    var next = [note].concat(items);
                    try {
                      await L.storage.set("notes", next, snap ? snap.version : 0);
                      return { added: true, note: note, count: next.length };
                    } catch (e) {
                      if (!e || e.code !== "conflict" || attempt === 2) throw e;
                    }
                  }
                  return { added: false, reason: "conflict" };
                };
            """.trimIndent()
            val html = """
                <!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <title>共享便签本</title>
                <style>
                  *{box-sizing:border-box}body{margin:0;padding:16px;background:var(--lx-bg,#F6F2EE);color:var(--lx-ink,#28231F);font-family:sans-serif}
                  .row{display:flex;gap:8px;margin-bottom:10px}input{flex:1;min-width:0;padding:11px 14px;border-radius:14px;border:1px solid var(--lx-line,#E5DED7);background:var(--lx-surface,#FFFCFA);color:var(--lx-ink,#28231F);font-size:15px}
                  .notice{display:none;margin-bottom:10px;padding:8px 12px;border-radius:12px;background:var(--lx-accent,#ECE3D8);color:var(--lx-ink,#28231F);font-size:13px}.notice.show{display:block}
                  button{border:none;border-radius:14px;padding:10px 16px;font-size:14px;font-weight:500}.primary{background:var(--lx-primary,#6B5847);color:var(--lx-surface,#FFFCFA)}
                  .list{display:flex;flex-direction:column;gap:8px;margin-bottom:16px}.card{display:flex;align-items:center;gap:10px;padding:12px 14px;border-radius:16px;background:var(--lx-surface,#FFFCFA);border:1px solid var(--lx-line,#E5DED7)}
                  .empty{padding:28px 12px;text-align:center;color:var(--lx-muted,#756B62);background:var(--lx-surface,#FFFCFA);border-radius:16px;border:1px dashed var(--lx-line,#E5DED7)}
                  .footer button{width:100%;padding:12px}
                </style></head><body>
                <div class="row"><input id="noteInput" type="text" placeholder="写下一条小事…" maxlength="120"><button id="addBtn" class="primary" type="button">添加</button></div>
                <div id="notice" class="notice"></div>
                <div id="list" class="list"></div>
                <div class="footer"><button id="sendDraftBtn" class="primary" type="button">发给对方</button></div>
                <script>
                  (function(){
                    var MAX_NOTES=100;var items=[];var version=0;
                    var listEl=document.getElementById("list");var inputEl=document.getElementById("noteInput");var noticeEl=document.getElementById("notice");
                    function showNotice(m){noticeEl.textContent=m||"";noticeEl.className=m?"notice show":"notice";}
                    function render(){listEl.innerHTML="";if(!items.length){var e=document.createElement("div");e.className="empty";e.textContent="还没有便签";listEl.appendChild(e);return;}
                      items.forEach(function(it){var c=document.createElement("div");c.className="card";c.textContent=it.text;listEl.appendChild(c);});}
                    function load(){return window.Lianxu.storage.getWithVersion("notes").then(function(s){items=Array.isArray(s&&s.value)?s.value:[];version=s&&typeof s.version==="number"?s.version:0;render();});}
                    function mutate(fn,att){var a=att||0;var r=fn(items.slice());if(r&&r.error){showNotice(r.error);return Promise.resolve(false);}
                      return window.Lianxu.storage.set("notes",r.items,version).then(function(v){items=r.items;version=typeof v==="number"?v:version+1;showNotice("");render();return true;})
                        .catch(function(e){if(e&&e.code==="conflict"&&a<2)return load().then(function(){return mutate(fn,a+1);});showNotice((e&&e.message)||"保存失败");return false;});}
                    document.getElementById("addBtn").onclick=function(){var t=(inputEl.value||"").trim();if(!t)return;var note={id:String(Date.now())+"-"+Math.floor(Math.random()*10000),text:t,done:false};
                      mutate(function(latest){if(latest.length>=MAX_NOTES)return{error:"便签已满（最多 100 条），请先清理旧便签"};return{items:[note].concat(latest)};}).then(function(ok){if(ok)inputEl.value="";});};
                    document.getElementById("sendDraftBtn").onclick=function(){if(!items.length)return;window.Lianxu.chat.proposeDraft("共享便签："+items.map(function(i){return i.text;}).join("、"));};
                    window.Lianxu.ready().then(load);
                  })();
                </script></body></html>
            """.trimIndent()
            return ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    fun put(p: String, s: String) {
                        z.putNextEntry(ZipEntry(p)); z.write(s.toByteArray(Charsets.UTF_8)); z.closeEntry()
                    }
                    put("manifest.json", manifest)
                    put("skills/notes_guide.md", skill)
                    put("scripts/notes.js", js)
                    put("ui/index.html", html)
                }
            }.toByteArray()
        }
    }
}
