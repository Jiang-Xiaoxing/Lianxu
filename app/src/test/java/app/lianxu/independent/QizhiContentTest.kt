package app.lianxu.independent

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class QizhiContentTest {
    @Test fun manualCoversAllRequiredTopicsAndReadsSingleCards() {
        val required = listOf("api", "purposes", "thinking-display", "toolbox", "voice", "contact", "memory", "stickers", "bilibili", "backup", "errors")
        assertEquals(required.toSet(), QizhiManual.topics.map { it.id }.toSet())
        assertTrue(QizhiManual.indexText().contains("api"))
        assertTrue(QizhiManual.indexForPrompt().contains("backup"))
        for (id in required) {
            val text = requireNotNull(QizhiManual.read(id))
            assertTrue(text.contains("【"))
            assertTrue(text.length > 40)
        }
        assertNull(QizhiManual.read("unknown"))
    }

    @Test fun promptIncludesCommonStyleManualIndexAndWhitelistedActions() {
        val system = QizhiPrompt.system(QizhiStyle.TSUNDERE)
        assertTrue(system.contains(QizhiPrompt.COMMON))
        assertTrue(system.contains(QizhiStyle.TSUNDERE.prompt))
        assertTrue(system.contains("read_help_topic"))
        assertTrue(system.contains("read_health_report"))
        assertTrue(system.contains("read_recent_diagnostics"))
        assertTrue(system.contains("read_recent_turns"))
        assertTrue(system.contains("open_models"))
        assertFalse(system.contains("不会改动你的角色、记忆或设置"))
        val tools = QizhiPrompt.toolDefinitions()
        assertEquals(setOf("read_help_topic", "read_health_report", "read_recent_diagnostics", "read_recent_turns"),
            tools.map { toolNameOf(it) }.toSet())
    }

    @Test fun promptGuidesControlledWebUseOpenToolboxFallbackAndPlainSpokenFormatting() {
        val offline = QizhiPrompt.system(QizhiStyle.GENTLE)
        assertTrue(offline.contains("当前没有开启公开联网工具"))
        assertTrue(offline.contains("open_toolbox"))
        assertTrue(offline.contains("自然口语的纯文本排版"))
        assertFalse(offline.contains("**"))
        val online = QizhiPrompt.system(QizhiStyle.GENTLE, QizhiWebTools("rev-search", "rev-read"))
        assertTrue(online.contains("web_search"))
        assertTrue(online.contains("read_public_page"))
        assertTrue(online.contains("read_recent_turns"))
        assertFalse(online.contains("当前没有开启公开联网工具"))
        assertEquals(
            setOf("read_help_topic", "read_health_report", "read_recent_diagnostics", "read_recent_turns", "web_search", "read_public_page"),
            QizhiPrompt.toolDefinitions(webSearch = true, webRead = true, readRecentTurns = true).map { toolNameOf(it) }.toSet(),
        )
        assertEquals(
            setOf("read_help_topic", "read_health_report", "read_recent_diagnostics", "web_search"),
            QizhiPrompt.toolDefinitions(webSearch = true, webRead = false, readRecentTurns = false).map { toolNameOf(it) }.toSet(),
        )
    }

    @Test fun actionMarkersStripUnknownIdsAndJsonForms() {
        val (first, actions) = QizhiPrompt.parseActions("先用下面入口。\n[actions:open_models,evil_tool,open_guide]")
        assertEquals("先用下面入口。", first)
        assertEquals(listOf(QizhiAction.OPEN_MODELS), actions)
        val (second, jsonActions) = QizhiPrompt.parseActions("结果在这里。\n{\"actions\":[\"open_thinking_display\",\"drop_database\"]}")
        assertEquals("结果在这里。", second)
        assertEquals(listOf(QizhiAction.OPEN_THINKING_DISPLAY), jsonActions)
        val (third, none) = QizhiPrompt.parseActions("普通回答")
        assertEquals("普通回答", third)
        assertTrue(none.isEmpty())
    }

    @Test fun redactionRemovesKeysHeadersSessdataAndLocalPaths() {
        val raw = "Authorization: Bearer secret-bearer-token\nSESSDATA=secret-sessdata; api_key=sk-secret123456\nC:\\Users\\alice\\secret.txt /data/data/app/db"
        val out = QizhiRedaction.excerpt(raw)
        for (sentinel in listOf("secret-bearer-token", "secret-sessdata", "sk-secret123456", "alice", "secret.txt", "/data/data/app")) {
            assertFalse(sentinel, out.contains(sentinel))
        }
        assertTrue(out.contains("[已脱敏]"))
        assertTrue(out.contains("[路径已省略]"))
        assertEquals(21, QizhiRedaction.excerpt("x".repeat(100), limit = 21).length)
    }

    @Test fun redactionHandlesQuotedJsonEscapedValuesAndEscapedOuterQuotes() {
        val samples = listOf(
            """{"SESSDATA": "raw_sess_secret_999"}""",
            """'api_key': 'raw_api_secret_777'""",
            "\\\"SESSDATA\\\":\\\"raw_sess_escaped_111\\\"",
            "\\\"token\\\":\\\"raw_tok_escaped_888\\\"",
            """{"password":"pa\"ss\\raw_password_555"}""",
            """{"Authorization":"Bearer raw_bearer_444","kept":"plain"}""",
            """{"X-Api-Key":"raw_x_key_333","other":"stays"}""",
        )
        val secrets = listOf(
            "raw_sess_secret_999", "raw_api_secret_777", "raw_sess_escaped_111", "raw_tok_escaped_888",
            "raw_password_555", "raw_bearer_444", "raw_x_key_333",
        )
        for ((index, sample) in samples.withIndex()) {
            val sanitized = QizhiRedaction.excerpt(sample)
            assertFalse("leaked ${secrets[index]} in $sanitized", sanitized.contains(secrets[index]))
            assertTrue("expected marker in $sanitized", sanitized.contains("[已脱敏]"))
            assertFalse("leaked other secrets in $sanitized", secrets.any { it != secrets[index] && it in sanitized })
        }
        val out = QizhiRedaction.excerpt(samples.joinToString("\n"))
        for (sentinel in secrets) {
            assertFalse("leaked $sentinel in $out", out.contains(sentinel))
        }
        assertTrue(out.contains("[已脱敏]"))
        assertFalse(out.contains("raw_"))
    }

    @Test fun redactionMasksDoubleJsonStringifiedCredentialToLineEnd() {
        val raw = """前缀 \\"SESSDATA\\": \\"raw_double_escaped_666\\" 后面还有正文"""
        val out = QizhiRedaction.excerpt(raw)
        assertFalse(out.contains("raw_double_escaped_666"))
        assertTrue(out.contains("[已脱敏]"))
        assertFalse(out.contains("SESSDATA"))
        assertFalse(out.contains("后面还有正文"))
    }

    @Test fun diagnosticsTailOnlyProjectsWhitelistedFieldsAndErrorCounts() {
        val dir = Files.createTempDirectory("qizhi-diag").toFile()
        try {
            File(dir, "events-0.jsonl").writeText(
                """{"at":100,"event":"http.request.body","data":{"method":"POST","planned_body_bytes":123,"payload_omitted":true,"body":"PROMPT_SENTINEL"}}""" + "\n" +
                    """{"at":101,"event":"http.error_body","data":{"body_bytes":88,"payload_omitted":true,"error_type":"IOException","body":"ERROR_BODY_SENTINEL"}}""" + "\n" +
                    """{"at":102,"event":"network.response","data":{"status":"failure","reason":"TIMEOUT","text":"REPLY_SENTINEL"}}""" + "\n" +
                    """{"at":103,"event":"unknown.event","data":{"path":"C:\\secret","user":"alice"}}""" + "\n",
                Charsets.UTF_8,
            )
            val rows = QizhiDiagnostics.readTail(dir, 30)
            assertEquals(3, rows.size)
            val text = rows.toString()
            for (sentinel in listOf("PROMPT_SENTINEL", "ERROR_BODY_SENTINEL", "REPLY_SENTINEL", "C:\\secret", "alice")) {
                assertFalse(sentinel, text.contains(sentinel))
            }
            assertTrue(rows.any { it.event == "http.request.body" && it.fields["planned_body_bytes"] == "123" })
            val counts = QizhiDiagnostics.errorCounts(dir)
            assertEquals(1, counts["IOException"])
            assertEquals(1, counts["TIMEOUT"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun healthSummaryIsDeterministicWhitelistText() {
        val report = QizhiHealthReport(
            readiness = QizhiReadiness.READY,
            configCount = 2, chatCapableCount = 1, embeddingCount = 1,
            chatPurposeSelected = true, chatKeyPresent = true, vaultReadError = false,
            purposes = mapOf(ModelPurpose.CHAT to true, ModelPurpose.EMBEDDING to true),
            protocols = listOf("OPENAI_CHAT"), thinkingModes = listOf("跟随模型默认"),
            background = BackgroundAccessState(ignoringBatteryOptimizations = false, powerSaveMode = false, backgroundRestricted = false,
                restrictBackgroundStatus = "disabled", notificationsEnabled = true, chatChannelBlocked = false),
            messageChannelBlocked = true, roles = 2, activeMemories = 7, indexedVectors = 5,
            memoryRecall = true, immediateWrite = false, searchEnabled = true, readEnabled = false, browserEnabled = false,
            voiceConfigured = true, bilibiliLoggedIn = false,
            recentErrors = mapOf("TIMEOUT" to 2), processExits = mapOf("JAVA_CRASH" to 1),
            items = emptyList(), warningCount = 2,
        )
        val text = report.summaryText("v2.2.0")
        assertTrue(text.contains("版本：v2.2.0"))
        assertTrue(text.contains("就绪：已就绪"))
        assertTrue(text.contains("角色消息频道已关闭"))
        assertTrue(text.contains("TIMEOUT×2"))
        assertTrue(text.contains("JAVA_CRASH×1"))
        assertFalse("API_KEY" in text)
        assertFalse("SESSDATA" in text)
        assertEquals(text, report.summaryText("v2.2.0"))
        val toolJson = report.toToolJson()
        assertFalse("summary_text" in toolJson)
        assertFalse("恋叙 · 栖枝排查摘要" in toolJson)
        assertTrue(toolJson.contains("\"readiness\":\"READY\""))
    }

    @Test fun readinessRoutesSelectedChatWithoutKeyBackToModels() {
        assertEquals(QizhiReadiness.NEEDS_API, qizhiReadiness(readError = false, chatCapableCount = 0, chatSelected = false, keyPresent = false))
        assertEquals(QizhiReadiness.READY, qizhiReadiness(readError = true, chatCapableCount = 1, chatSelected = true, keyPresent = true))
        assertEquals(QizhiReadiness.NEEDS_API, qizhiReadiness(readError = true, chatCapableCount = 1, chatSelected = false, keyPresent = false))
        assertEquals(QizhiReadiness.NEEDS_API, qizhiReadiness(readError = false, chatCapableCount = 1, chatSelected = true, keyPresent = false))
        assertEquals(QizhiReadiness.NEEDS_PURPOSE, qizhiReadiness(readError = false, chatCapableCount = 1, chatSelected = false, keyPresent = false))
        assertEquals(QizhiReadiness.NEEDS_PURPOSE, qizhiReadiness(readError = false, chatCapableCount = 2, chatSelected = false, keyPresent = false))
        assertEquals(QizhiReadiness.READY, qizhiReadiness(readError = false, chatCapableCount = 1, chatSelected = true, keyPresent = true))
    }

    @Test fun updatedOpeningCopyAndCopySummaryActionStayScoped() {
        assertEquals("你连模型 API 都还没添呢，先配一条就能和我聊啦。", QizhiStyle.TSUNDERE.noApiLine)
        assertEquals("配置添好啦，但忘了选给「聊天」用途哦，只保存不算数。", QizhiStyle.TSUNDERE.noPurposeLine)
        assertEquals("又哪里卡住了？直接说，我帮你查。", QizhiStyle.TSUNDERE.readyLine)
        assertEquals("还没有添加模型 API 呀，我先带你配好第一条，配完就能聊啦。", QizhiStyle.GENTLE.noApiLine)
        assertEquals("已经添好模型配置啦，只差一步，把它选给「聊天」用途就行。", QizhiStyle.GENTLE.noPurposeLine)
        assertEquals("哪里不太顺手呀？慢慢说，我陪你一起看。", QizhiStyle.GENTLE.readyLine)
        assertEquals("尚未配置聊天模型 API，先添加一条配置即可开始。", QizhiStyle.CRISP.noApiLine)
        assertEquals("已检测到模型配置，但未选定「聊天」用途，选定后立即生效。", QizhiStyle.CRISP.noPurposeLine)
        assertEquals("遇到什么问题，或想了解哪项功能，直接说就行。", QizhiStyle.CRISP.readyLine)
        assertEquals("copy_summary", QizhiAction.COPY_SUMMARY.wire)
        assertEquals("复制排查摘要", QizhiAction.COPY_SUMMARY.label)
        assertEquals("open_guide", QizhiAction.OPEN_GUIDE.wire)
        assertTrue(QizhiAction.OPEN_GUIDE !in QizhiAction.CHAT_NAV_ACTIONS && QizhiAction.COPY_SUMMARY !in QizhiAction.CHAT_NAV_ACTIONS)
        assertEquals(listOf(QizhiAction.OPEN_MODELS), QizhiAction.parseMany(listOf("copy_summary", "open_models", "open_guide")))
        val system = QizhiPrompt.system(QizhiStyle.TSUNDERE)
        assertFalse("copy_summary" in system);assertFalse("open_guide" in system);assertFalse("回复下方按钮复制排查摘要" in system)
        assertTrue("open_models" in system)
    }
}
