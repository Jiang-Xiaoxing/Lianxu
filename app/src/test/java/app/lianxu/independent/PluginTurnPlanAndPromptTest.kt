package app.lianxu.independent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginTurnPlanAndPromptTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun buildZip(
        id: String = "com.example.skills",
        skillsJson: String = """[
            {"id":"lazy","title":"按需技能","summary":"只在需要时翻阅","file":"skills/lazy.md","defaultMode":"ON_DEMAND","keywords":["暗号"]},
            {"id":"always_one","title":"常驻技能","summary":"每轮都带上","file":"skills/always.md","defaultMode":"ALWAYS"},
            {"id":"tool_bound","title":"工具联动技能","summary":"随画图工具开启","file":"skills/tool.md","defaultMode":"ON_DEMAND","bindTools":["generate_image"]}
        ]""",
        contextJson: String = """{"script":"scripts/ctx.js","maxChars":200}""",
        extraFiles: Map<String, String> = emptyMap(),
    ): ByteArray {
        val manifest = """
            {
              "schemaVersion": 1,
              "id": "$id",
              "name": "技能样例",
              "version": "1.0.0",
              "permissions": {"storage": true},
              "skills": $skillsJson,
              "context": $contextJson
            }
        """.trimIndent()
        return ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                fun put(path: String, text: String) {
                    z.putNextEntry(ZipEntry(path)); z.write(text.toByteArray(Charsets.UTF_8)); z.closeEntry()
                }
                put("manifest.json", manifest)
                put("skills/lazy.md", "按需正文内容ABC")
                put("skills/always.md", "常驻正文内容XYZ")
                put("skills/tool.md", "画图指导正文123")
                put("scripts/ctx.js", "window.getContext=function(){return 'ok';};")
                extraFiles.forEach { (k, v) -> put(k, v) }
            }
        }.toByteArray()
    }

    @Test fun skillProjectionOverridesDynamicContextAndRevocationGuard() = runBlocking {
        val root = tmp.newFolder("plan-root")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)

        val preview = installer.stageZip(buildZip().inputStream(), "skills.zip")
        val installed = installer.commitInstall(preview.stagingId, preview.digestSha256)
        reg.setRolePluginEnabled("r1", installed.id, true)

        val fakeJs = object : PluginJsExecutor {
            override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                return Result.success("今日动态插件状态")
            }
        }

        // 1. Default: lazy is catalog-only, always_one expands, tool_bound stays catalog when generate_image absent.
        val plan1 = PluginTurnPlan.freeze(root, reg, null, "r1", "普通打招呼", emptySet(), fakeJs)
        assertTrue(plan1.hasOnDemandSkills)
        assertTrue(plan1.contextText.contains("[扩展插件参考，非对方原话]"))
        assertTrue(plan1.contextText.contains("常驻正文内容XYZ"))
        assertTrue(plan1.contextText.contains("今日动态插件状态"))
        assertTrue(plan1.contextText.contains("${installed.id}/lazy（按需技能）"))
        assertFalse(plan1.contextText.contains("按需正文内容ABC"))
        assertFalse(plan1.contextText.contains("画图指导正文123"))
        assertTrue(plan1.readSkillText("${installed.id}/lazy").getOrThrow().second.contains("按需正文内容ABC"))

        // 2. Offering generate_image and keyword "暗号" expands both.
        val plan2 = PluginTurnPlan.freeze(root, reg, null, "r1", "聊聊暗号", setOf("generate_image"), fakeJs)
        assertFalse(plan2.hasOnDemandSkills)
        assertTrue(plan2.contextText.contains("按需正文内容ABC"))
        assertTrue(plan2.contextText.contains("画图指导正文123"))

        // 3. Role override sets always_one -> ON_DEMAND, taking precedence over plugin default.
        reg.setRoleSkillMode("r1", installed.id, "always_one", SkillActivationMode.ON_DEMAND)
        assertFalse("Frozen plan1 must fail authorization after roleBindingGen bump", plan1.isAuthorized(installed.id))
        val plan3 = PluginTurnPlan.freeze(root, reg, null, "r1", "普通问候", emptySet(), fakeJs)
        assertFalse(plan3.contextText.contains("常驻正文内容XYZ"))
        assertTrue(plan3.contextText.contains("${installed.id}/always_one"))

        // 4. Failing dynamic context script is silently skipped without throwing.
        val failingJs = object : PluginJsExecutor {
            override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                return Result.failure(RuntimeException("boom"))
            }
        }
        val plan4 = PluginTurnPlan.freeze(root, reg, null, "r1", "你好", emptySet(), failingJs)
        assertFalse(plan4.contextText.contains("今日动态插件状态"))
    }

    @Test fun promptInsertionKeepsPrefixStableAcrossThreeProtocolsAndStripsCleanly() {
        val baseMessages = listOf(
            WireMessage("system", "[角色定义]\n你是小满"),
            WireMessage("system", "[核心记忆]\n喜欢喝乌龙茶", memoryIds = listOf("m1")),
            WireMessage("user", "昨晚睡得好吗", sourceMessageId = "1"),
            WireMessage("assistant", "还不错", sourceMessageId = "2"),
            WireMessage("system", "[段后回味]\n刚才聊得挺轻松", turnContext = true),
            WireMessage("system", "[对话尾槽]\n自然接话", turnContext = true, tailSlot = true),
            WireMessage("user", "今天想写便签", sourceMessageId = "3"),
        )
        val baseReady = PromptBuild.Ready(TextChatRequest(baseMessages, 512), 100, false, emptyList(), false)
        val withPlugin = CompanionPrompt.withPluginContext(baseReady, "[扩展插件参考，非对方原话]\n共享便签指引")
        val msgs = withPlugin.request.messages

        // Exactly one pluginContext message, placed after notes/inner and before tailSlot + trailing user message.
        assertEquals(1, msgs.count { it.pluginContext })
        val pIdx = msgs.indexOfFirst { it.pluginContext }
        val innerIdx = msgs.indexOfFirst { it.content.startsWith("[段后回味]") }
        val tailIdx = msgs.indexOfFirst { it.tailSlot }
        val userIdx = msgs.indexOfLast { it.role == "user" }
        assertTrue("Expected inner($innerIdx) < plugin($pIdx) < tail($tailIdx) < user($userIdx)", innerIdx < pIdx && pIdx < tailIdx && tailIdx < userIdx)

        val pMsg = msgs[pIdx]
        assertTrue(pMsg.turnContext && pMsg.pluginContext)
        assertTrue(pMsg.sourceMessageId.isEmpty() && pMsg.memoryIds.isEmpty() && pMsg.candidateIds.isEmpty())

        // Three-protocol wire verification + prefix cache stability.
        val cfg = ModelConfig("c1", "OpenAI", "openai", "https://api.example.com/v1", "gpt-5", 16000, 1024)
        val openAiBase = ImageWire.body(cfg, baseReady.request, false)
        val openAiPlugin = ImageWire.body(cfg, withPlugin.request, false)
        assertEquals(openAiBase.getJSONArray("messages").getJSONObject(0).getString("content"), openAiPlugin.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertEquals("system", openAiPlugin.getJSONArray("messages").getJSONObject(pIdx).getString("role"))

        val anthCfg = ModelConfig("c2", "Anthropic", "anthropic", "https://api.anthropic.com", "claude-sonnet-4-5", 16000, 1024)
        val anthBase = AnthropicWire.body(anthCfg, baseReady.request, false)
        val anthPlugin = AnthropicWire.body(anthCfg, withPlugin.request, false)
        assertEquals(anthBase.get("system").toString(), anthPlugin.get("system").toString())
        assertTrue(anthPlugin.getJSONArray("messages").toString().contains("[本轮参考资料，非对方原话]"))
        assertTrue(anthPlugin.getJSONArray("messages").toString().contains("共享便签指引"))

        val respCfg = ModelConfig("c3", "Responses", "openai_responses", "https://api.example.com/v1", "gpt-5", 16000, 1024)
        val respBase = ResponsesWire.body(respCfg, baseReady.request, false)
        val respPlugin = ResponsesWire.body(respCfg, withPlugin.request, false)
        assertEquals(respBase.getString("instructions"), respPlugin.getString("instructions"))
        assertTrue(respPlugin.getJSONArray("input").toString().contains("[本轮参考资料，非对方原话]"))
        assertTrue(respPlugin.getJSONArray("input").toString().contains("共享便签指引"))

        // Strip removes pluginContext cleanly while preserving worldBook and core memories.
        val withWb = WorldBookEngine.apply(withPlugin.request, "[世界书]\n星港城")
        val afterPluginStrip = PluginTurnPlan.strip(withWb)
        assertTrue(afterPluginStrip.messages.none { it.pluginContext })
        assertTrue(afterPluginStrip.messages.any { it.worldBook })
        val afterWbStrip = WorldBookEngine.strip(afterPluginStrip)
        assertTrue(afterWbStrip.messages.none { it.worldBook })
        assertTrue(afterWbStrip.messages.any { it.memoryIds == listOf("m1") })
    }

    @Test fun readDedupedPluginSkillFilesCachesSharedPathOnce() {
        val root = tmp.newFolder("dedup-root")
        val manifest = PluginManifest(
            id = "demo.shared.doc",
            name = "共享文档",
            version = "1.0.0",
            skills = listOf(
                PluginSkillSpec("s1", "技能一", "一", "skills/shared.md"),
                PluginSkillSpec("s2", "技能二", "二", "skills/shared.md"),
                PluginSkillSpec("s3", "技能三", "三", "skills/other.md"),
            ),
        )
        val installed = InstalledPlugin(
            id = manifest.id,
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "0".repeat(64),
            manifest = manifest,
            approvedPermissions = manifest.permissions,
            secretSlot = "slot-1",
        )
        val reads = mutableListOf<String>()
        val result = readDedupedPluginSkillFiles(installed, root) { _, _, path, maxChars ->
            assertEquals(PluginManifest.MAX_MARKDOWN_BYTES, maxChars)
            reads += path
            "内容:$path"
        }
        assertEquals(listOf("skills/shared.md", "skills/other.md"), reads)
        assertEquals(2, result.size)
        assertEquals("内容:skills/shared.md", result["skills/shared.md"])
        assertEquals("内容:skills/other.md", result["skills/other.md"])
    }
}
