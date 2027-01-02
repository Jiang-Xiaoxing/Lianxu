package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginHopDispatcherTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun dispatchesSkillJsHttpMcpEnforcesQuotaAndMarksMutatingUnknownOutcome() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val origin = "http://127.0.0.1:${server.port}"
            val root = tmp.newFolder("hop-root")
            val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
            val installer = PluginInstaller(root, reg)

            val manifest = """
                {
                  "schemaVersion": 1,
                  "id": "com.example.hop",
                  "name": "分流插件",
                  "version": "1.0.0",
                  "permissions": {
                    "network": {"allowedLocalEndpoints": ["$origin"]},
                    "storage": true
                  },
                  "skills": [
                    {"id": "guide", "title": "指南", "summary": "按需读", "file": "skills/guide.md", "defaultMode": "ON_DEMAND"}
                  ],
                  "tools": [
                    {"type": "js", "name": "calc_num", "title": "算术", "description": "JS工具", "parameters": {"type": "object"}, "script": "scripts/calc.js", "exportName": "calc"},
                    {"type": "http", "name": "get_data", "title": "拉取", "description": "HTTP工具", "parameters": {"type": "object"}, "method": "GET", "url": "$origin/data", "mutating": true},
                    {"type": "mcp", "name": "mcp_ping", "title": "远端", "description": "MCP工具", "parameters": {"type": "object"}, "endpoint": "$origin/mcp", "remoteTool": "ping"}
                  ]
                }
            """.trimIndent()
            val zipBytes = ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
                    z.putNextEntry(ZipEntry("skills/guide.md")); z.write("技能详细说明".toByteArray()); z.closeEntry()
                    z.putNextEntry(ZipEntry("scripts/calc.js")); z.write("window.calc=()=>1;".toByteArray()); z.closeEntry()
                }
            }.toByteArray()

            val preview = installer.stageZip(zipBytes.inputStream(), "hop.zip")
            val installed = installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = true)
            reg.setRolePluginEnabled("r1", installed.id, true)

            val fakeJs = object : PluginJsExecutor {
                override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                    return Result.success("""{"ans":42}""")
                }
            }
            val plan = PluginTurnPlan.freeze(root, reg, null, "r1", "你好", emptySet(), fakeJs)
            val dispatcher = PluginHopDispatcher(plan, fakeJs)

            assertTrue(dispatcher.hasTools())
            val names = dispatcher.definitions().map { toolNameOf(it) }
            val jsWire = PluginManifest.wireToolName(installed.id, "calc_num")
            val httpWire = PluginManifest.wireToolName(installed.id, "get_data")
            val mcpWire = PluginManifest.wireToolName(installed.id, "mcp_ping")
            assertTrue(PluginHopDispatcher.READ_SKILL_TOOL in names)
            assertTrue(jsWire in names && httpWire in names && mcpWire in names)

            // 1. Read skill tool.
            val skillRes = dispatcher.execute(ChatToolCall("c1", PluginHopDispatcher.READ_SKILL_TOOL, """{"skill_ref":"${installed.id}/guide"}""")) { true }
            assertEquals(true, skillRes["success"])
            assertEquals("技能详细说明", skillRes["content"])

            // 2. JS tool.
            val jsRes = dispatcher.execute(ChatToolCall("c2", jsWire, "{}")) { true }
            assertEquals(true, jsRes["success"])
            assertTrue(jsRes["result"].toString().contains("42"))

            // 3. HTTP tool (success).
            server.enqueue(MockResponse.Builder().code(200).body("""{"ok":true}""").build())
            val httpRes = dispatcher.execute(ChatToolCall("c3", httpWire, "{}")) { true }
            assertEquals(true, httpRes["success"])
            assertTrue(httpRes["result"].toString().contains("ok"))

            // 4. MCP tool (JSON Streamable HTTP).
            server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-11-25"}}""").build())
            server.enqueue(MockResponse.Builder().code(202).build())
            server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("""{"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"pong"}]}}""").build())
            val mcpRes = dispatcher.execute(ChatToolCall("c4", mcpWire, "{}")) { true }
            assertEquals(true, mcpRes["success"])
            assertTrue(mcpRes["result"].toString().contains("pong"))

            // 5. Quota exhausted at 5th call (MAX_PLUGIN_CALLS = 4).
            val fifth = dispatcher.execute(ChatToolCall("c5", jsWire, "{}")) { true }
            assertEquals(false, fifth["success"])
            assertEquals("quota_exhausted", fifth["error"])

            // 6. Mutating tool encountering IOException returns unknown_outcome without retry.
            val freshDispatcher = PluginHopDispatcher(
                plan,
                fakeJs,
                PluginHttpGate(baseClient = okhttp3.OkHttpClient.Builder().addInterceptor { throw IOException("socket reset") }.build()),
            )
            val mutRes = freshDispatcher.execute(ChatToolCall("m1", httpWire, "{}")) { true }
            assertEquals(false, mutRes["success"])
            assertEquals("unknown_outcome", mutRes["status"])
            val actDone = freshDispatcher.finishActivity(freshDispatcher.startActivity(ChatToolCall("m1", httpWire, "{}"), 1, ""), mutRes)
            assertEquals("unknown", actDone.state)
            assertFalse(actDone.title.contains("结果未确认"))
            assertEquals(1, Regex("结果未确认").findAll(actDone.label()).count())

            // 7. Invalid JSON args & revoked plugin return structured errors safely.
            assertEquals("invalid_arguments", freshDispatcher.execute(ChatToolCall("bad", jsWire, "{not json")) { true }["error"])
            reg.setEnabled(installed.id, false)
            assertEquals("plugin_revoked", freshDispatcher.execute(ChatToolCall("rev", jsWire, "{}")) { true }["error"])
        }
    }

    @Test fun memoryToolsHooksKeepPluginHopsOutOfPresentationEarlyReturnAndRecallFallback() {
        val src = File("src/main/java/app/lianxu/independent/MemoryTools.kt").readText(Charsets.UTF_8)
        assertTrue(src.contains("private fun hasPluginCalls(calls:List<ChatToolCall>)"))
        assertTrue(src.contains("findWithWrite(result.toolCalls,hasResearch||hasPluginCalls(result.toolCalls),offeredNames,"))
        assertTrue(src.contains("if(pluginDispatcher?.handles(call.name)==true)"))
        assertTrue(src.contains("runPluginCall(call,beforeTool)"))
        assertTrue(src.indexOf("messages.removeAll{it.pluginContext}") < src.indexOf("messages.removeAll{it.worldBook}"))

        val runnerSrc = File("src/main/java/app/lianxu/independent/ConversationRunner.kt").readText(Charsets.UTF_8)
        assertTrue(runnerSrc.contains("PluginTurnPlan.freeze("))
        assertTrue(runnerSrc.contains("CompanionPrompt.withPluginContext("))
        assertTrue(src.contains("dispatcher.isCallStillAuthorized(call)"))
        assertTrue(src.contains("sanitizePluginBeforeSend()"))
    }

    @Test fun sameHopRevocationReplacesAlreadyEnqueuedToolOutputAndStripsPluginContext() = runBlocking {
        val root = tmp.newFolder("same-hop-revoke")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)

        fun zipFor(id: String, name: String, toolName: String, hasSkill: Boolean = false): ByteArray {
            val skills = if (hasSkill) """[{"id":"sk","title":"技能A","summary":"按需","file":"skills/sk.md","defaultMode":"ON_DEMAND"}]""" else "[]"
            val manifest = """
                {
                  "schemaVersion": 1,
                  "id": "$id",
                  "name": "$name",
                  "version": "1.0.0",
                  "permissions": {"storage": true},
                  "skills": $skills,
                  "tools": [
                    {"type": "js", "name": "$toolName", "title": "$name 工具", "description": "d", "parameters": {"type": "object"}, "script": "scripts/run.js", "exportName": "run"}
                  ]
                }
            """.trimIndent()
            return ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
                    if (hasSkill) { z.putNextEntry(ZipEntry("skills/sk.md")); z.write("技能A私密正文".toByteArray()); z.closeEntry() }
                    z.putNextEntry(ZipEntry("scripts/run.js")); z.write("window.run=()=>1;".toByteArray()); z.closeEntry()
                }
            }.toByteArray()
        }

        val sA = installer.stageZip(zipFor("com.example.plugina", "插件A", "tool_a", hasSkill = true).inputStream(), "a.zip")
        val pA = installer.commitInstall(sA.stagingId, sA.digestSha256)
        val sB = installer.stageZip(zipFor("com.example.pluginb", "插件B", "tool_b").inputStream(), "b.zip")
        val pB = installer.commitInstall(sB.stagingId, sB.digestSha256)
        reg.setRolePluginEnabled("r1", pA.id, true)
        reg.setRolePluginEnabled("r1", pB.id, true)

        val wireA = PluginManifest.wireToolName(pA.id, "tool_a")
        val wireB = PluginManifest.wireToolName(pB.id, "tool_b")
        val js = object : PluginJsExecutor {
            override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                return if (plugin.id == pA.id) {
                    Result.success("SECRET_FROM_PLUGIN_A")
                } else {
                    reg.setEnabled(pA.id, false)
                    Result.success("OK_FROM_B")
                }
            }
        }
        val plan = PluginTurnPlan.freeze(root, reg, null, "r1", "hi", emptySet(), js)
        val dispatcher = PluginHopDispatcher(plan, js)

        val messages = mutableListOf(
            WireMessage("system", "[角色]", turnContext = false),
            WireMessage("system", "[扩展插件参考，非对方原话]\n插件A目录", turnContext = true, pluginContext = true),
            WireMessage("user", "帮我查一下"),
        )
        // First read_skill & tool_a succeed and enqueue into messages.
        val skillCall = ChatToolCall("sk-1", PluginHopDispatcher.READ_SKILL_TOOL, """{"skill_ref":"${pA.id}/sk"}""")
        val callA = ChatToolCall("a-1", wireA, "{}")
        val callB = ChatToolCall("b-1", wireB, "{}")

        val actSk = dispatcher.startActivity(skillCall, 1, "")
        dispatcher.trackActivity(skillCall.id, actSk)
        val resSk = dispatcher.execute(skillCall) { true }
        dispatcher.trackActivity(skillCall.id, dispatcher.finishActivity(actSk, resSk))
        messages += WireMessage("tool", com.google.gson.Gson().toJson(resSk), toolCallId = skillCall.id, name = skillCall.name)

        val actA = dispatcher.startActivity(callA, 1, "")
        dispatcher.trackActivity(callA.id, actA)
        val resA = dispatcher.execute(callA) { true }
        dispatcher.trackActivity(callA.id, dispatcher.finishActivity(actA, resA))
        messages += WireMessage("tool", com.google.gson.Gson().toJson(resA), toolCallId = callA.id, name = callA.name)

        // While waiting for callB, plugin A gets disabled!
        val resB = dispatcher.execute(callB) { true }
        messages += WireMessage("tool", com.google.gson.Gson().toJson(resB), toolCallId = callB.id, name = callB.name)

        // READ_SKILL_TOOL check must now report false for plugin A's skill_ref!
        assertFalse(dispatcher.isCallStillAuthorized(skillCall))

        // Outbound sanitize replaces both A's tool output and A's skill output with same toolCallId plugin_revoked and strips pluginContext!
        val revokedUpdates = dispatcher.sanitizeBeforeSend(messages) { true }
        assertTrue(messages.none { it.pluginContext })
        val outA = messages.single { it.toolCallId == "a-1" }.content
        val outSk = messages.single { it.toolCallId == "sk-1" }.content
        val outB = messages.single { it.toolCallId == "b-1" }.content
        assertFalse(outA.contains("SECRET_FROM_PLUGIN_A"))
        assertTrue(outA.contains("plugin_revoked"))
        assertFalse(outSk.contains("技能A私密正文"))
        assertTrue(outSk.contains("plugin_revoked"))
        assertTrue(outB.contains("OK_FROM_B"))
        assertEquals(2, revokedUpdates.size)
        assertTrue(revokedUpdates.all { it.state == "failed" })
    }

    @Test fun midFlightRevocationDiscardsLateResultAndLongTitlesPassBackupValidation() = runBlocking {
        val root = tmp.newFolder("p04-p06-root")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)
        val longPluginName = "超长插件名称".repeat(8) // 48 chars
        val longToolTitle = "超长工具标题".repeat(8)  // 48 chars
        val manifest = """
            {
              "schemaVersion": 1,
              "id": "com.example.longtitle",
              "name": "$longPluginName",
              "version": "1.0.0",
              "permissions": {"storage": true},
              "tools": [
                {"type": "js", "name": "slow_op", "title": "$longToolTitle", "description": "慢工具", "parameters": {"type": "object"}, "script": "scripts/slow.js", "exportName": "slowOp", "mutating": true}
              ]
            }
        """.trimIndent()
        val zipBytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("scripts/slow.js")); z.write("window.slowOp=()=>1;".toByteArray()); z.closeEntry()
            }
        }.toByteArray()
        val preview = installer.stageZip(zipBytes.inputStream(), "long.zip")
        val installed = installer.commitInstall(preview.stagingId, preview.digestSha256)
        reg.setRolePluginEnabled("r1", installed.id, true)

        val wire = PluginManifest.wireToolName(installed.id, "slow_op")
        val revokingJs = object : PluginJsExecutor {
            override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                // Revoke plugin mid-execution, then still return sensitive payload.
                reg.setEnabled(installed.id, false)
                return Result.success("LATE_SECRET_PAYLOAD")
            }
        }
        val plan = PluginTurnPlan.freeze(root, reg, null, "r1", "hi", emptySet(), revokingJs)
        val dispatcher = PluginHopDispatcher(plan, revokingJs)
        val call = ChatToolCall("c-rev", wire, "{}")
        val out = dispatcher.execute(call) { true }
        assertEquals(false, out["success"])
        assertEquals("plugin_revoked", out["error"])
        assertFalse(out.toString().contains("LATE_SECRET_PAYLOAD"))

        // Long titles (48+48) must stay <= 80 chars, avoid duplicate "结果未确认", and pass ChatToolJournal backup validation.
        val started = dispatcher.startActivity(call, 1, "")
        val doneOk = dispatcher.finishActivity(started, mapOf("success" to true))
        val doneUnknown = dispatcher.finishActivity(started, mapOf("success" to false, "status" to "unknown_outcome", "note" to "未确认"))
        assertTrue(started.title.length <= 80)
        assertTrue(doneOk.title.length <= 80)
        assertTrue(doneUnknown.title.length <= 80)
        assertEquals("unknown", doneUnknown.state)
        assertFalse("title should not contain 结果未确认 twice", doneUnknown.title.contains("结果未确认"))
        assertEquals(1, Regex("结果未确认").findAll(doneUnknown.label()).count())

        val json = com.google.gson.Gson().toJson(listOf(doneOk, doneUnknown.copy(id = "u2")))
        val backed = ChatToolJournal.forBackup(json, emptySet(), emptySet())
        ChatToolJournal.validateBackup(backed, emptySet(), emptySet())

        // Also confirm forBackup clamps any legacy overlong title (>100 chars).
        val legacyOverlong = com.google.gson.Gson().toJson(listOf(doneOk.copy(id = "legacy", title = "长".repeat(130))))
        ChatToolJournal.validateBackup(ChatToolJournal.forBackup(legacyOverlong, emptySet(), emptySet()), emptySet(), emptySet())
    }
}
