package app.lianxu.independent

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginV2EngineTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zipBytes(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((path, body) in entries) {
                z.putNextEntry(ZipEntry(path))
                z.write(body.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun v2ManifestJson(
        version: String = "1.0.0",
        perms: String = """{"storage":true,"data.chat":true,"llm":true,"schedules":true}""",
        schedules: String = """[{"id":"diary","kind":"daily","script":"scripts/daily.js","export":"runDaily","description":"每日回顾"}]""",
        ui: String = """{"entry":"ui/index.html","title":"日记","slots":["chatTools","roleDetail","messageMenu"],"openMode":"fullscreen","slotLabel":"日记本","roleSummaryKey":"latest_summary"}""",
        skills: String = """[{"id":"guide","title":"说明","summary":"按需说明","file":"skills/guide.md","catalog":false,"keywordExpand":false,"keywords":["日记"]}]""",
    ): String = """
        {
          "schemaVersion": 2,
          "id": "com.example.diary",
          "name": "合成日记",
          "version": "$version",
          "description": "测试用 v2 插件",
          "permissions": $perms,
          "skills": $skills,
          "schedules": $schedules,
          "ui": $ui
        }
    """.trimIndent()

    @Test fun schemaV2ValidationWarningsAndBackwardsCompat() {
        // Strict integer version rejects float/string/v3.
        assertTrue(runCatching { PluginManifest.parseJson(v2ManifestJson().replace("\"schemaVersion\": 2", "\"schemaVersion\": 2.0")) }.isFailure)
        assertTrue(runCatching { PluginManifest.parseJson(v2ManifestJson().replace("\"schemaVersion\": 2", "\"schemaVersion\": 3")) }.isFailure)
        assertTrue(runCatching { PluginManifest.parseJson(v2ManifestJson().replace("\"schemaVersion\": 2", "\"schemaVersion\": \"2\"")) }.isFailure)

        // Unknown / deferred beta.1 permissions rejected.
        for (bad in listOf("data.stickers", "imageGen", "hooks", "unknown.cap")) {
            assertTrue("Expected rejection for $bad", runCatching {
                PluginManifest.parseJson(v2ManifestJson(perms = """{"$bad":true}""", schedules = "[]", ui = "null"))
            }.isFailure)
        }

        // schedules requires permissions.schedules & script in declaredFiles().
        assertTrue(runCatching {
            PluginManifest.parseJson(v2ManifestJson(perms = """{"storage":true}""", ui = "null"))
        }.isFailure)
        val parsed = PluginManifest.parseJson(v2ManifestJson(perms = """{"storage":true,"ui":true,"data.chat":true,"llm":true,"schedules":true}"""))
        assertEquals(2, parsed.schemaVersion)
        assertTrue("scripts/daily.js" in parsed.declaredFiles())
        assertEquals("runDaily", parsed.schedules.single().exportName)
        assertEquals(false, parsed.skills.single().catalog)
        assertEquals(false, parsed.skills.single().keywordExpand)
        assertFalse(parsed.skills.single().showInCatalog())
        assertFalse(parsed.skills.single().allowKeywordExpand())
        assertEquals("fullscreen", parsed.ui?.openMode)
        assertEquals("日记本", parsed.ui?.slotLabel)
        assertEquals("latest_summary", parsed.ui?.roleSummaryKey)

        // messageMenu slot requires data.chat.
        assertTrue(runCatching {
            PluginManifest.parseJson(v2ManifestJson(perms = """{"ui":true}"""))
        }.isFailure)

        // High risk warnings include data + network exfiltration alert.
        val risky = PluginManifest.parseJson(v2ManifestJson(
            perms = """{"network":{"domains":["api.example.com"]},"data.chat":true,"llm":true,"schedules":true}""",
            ui = "null",
        ))
        val diff = PluginPermissionDiff.between(null, risky.permissions)
        assertTrue(diff.requiresRiskConsent)
        assertTrue(diff.expandedPermissions)
        assertTrue(diff.highRiskWarnings.any { "数据外发" in it })
        assertTrue(diff.highRiskWarnings.any { "模型调用与联网" in it })
        assertTrue(diff.highRiskWarnings.any { "后台定时任务" in it })

        // v1 manifest keeps v2 permissions false and skill defaults true.
        val v1 = PluginManifest.parseJson("""
            {"schemaVersion":1,"id":"com.example.v1","name":"旧插件","version":"1.0.0",
             "skills":[{"id":"s1","title":"旧技能","summary":"摘要","file":"skills/s1.md"}]}
        """.trimIndent())
        assertFalse(v1.permissions.dataChat || v1.permissions.llm || v1.permissions.schedules)
        assertTrue(v1.skills.single().showInCatalog() && v1.skills.single().allowKeywordExpand())
    }

    @Test fun registryCorruptionThrowsAndUpgradeRevokesBindingsOnPermissionExpansion() {
        val root = tmp.newFolder("reg-v2")
        val backend = InMemoryPluginPrefsBackend()
        val reg = PluginRegistry(backend, root)

        // Corrupt catalog JSON must throw instead of silently returning emptyList (which would trigger GC deletion).
        backend.tx { _, put, _, _ -> put(PluginRegistry.PREF, "{not-valid-json") }
        assertTrue(runCatching { reg.list() }.isFailure)
        assertTrue(runCatching { reg.get("anything") }.isFailure)

        // Reset clean registry and install v2 v1.0.0 without data.memory.
        val cleanBackend = InMemoryPluginPrefsBackend()
        val cleanReg = PluginRegistry(cleanBackend, root)
        val installer = PluginInstaller(root, cleanReg)
        val pkg1 = zipBytes(mapOf(
            "manifest.json" to v2ManifestJson(version = "1.0.0", perms = """{"storage":true,"ui":true,"data.chat":true}""", schedules = "[]"),
            "ui/index.html" to "<html><head></head><body>ok</body></html>",
            "skills/guide.md" to "# guide",
        ))
        val p1 = installer.stageZip(pkg1.inputStream(), "diary.lxplugin.zip")
        // Missing riskAccepted must fail for v2 risky plugin.
        assertTrue(runCatching { installer.commitInstall(p1.stagingId, p1.digestSha256) }.isFailure)
        val p1b = installer.stageZip(pkg1.inputStream(), "diary.lxplugin.zip")
        assertTrue(runCatching { installer.commitInstall(p1b.stagingId, p1b.digestSha256, riskAccepted = false) }.isFailure)
        val p1c = installer.stageZip(pkg1.inputStream(), "diary.lxplugin.zip")
        val v1 = installer.commitInstall(p1c.stagingId, p1c.digestSha256, riskAccepted = true)
        cleanReg.setRolePluginEnabled("role-a", v1.id, true)
        assertTrue(v1.id in cleanReg.roleBindings("role-a").enabledPluginIds)

        // stageVerifiedAsset rejects bad sha256 and accepts exact sha256.
        assertTrue(runCatching { installer.stageVerifiedAsset(pkg1.inputStream(), "diary.lxplugin.zip", "0".repeat(64)) }.isFailure)
        val verified = installer.stageVerifiedAsset(pkg1.inputStream(), "diary.lxplugin.zip", sha256(pkg1))
        assertEquals(v1.id, verified.manifest.id)

        // Concurrent stale upgrade check + permission expansion revokes existing role bindings atomically.
        val pkg2 = zipBytes(mapOf(
            "manifest.json" to v2ManifestJson(version = "2.0.0", perms = """{"storage":true,"ui":true,"data.chat":true,"data.memory":true}""", schedules = "[]"),
            "ui/index.html" to "<html><head></head><body>ok2</body></html>",
            "skills/guide.md" to "# guide2",
        ))
        val p2 = installer.stageZip(pkg2.inputStream(), "diary-v2.lxplugin.zip")
        val p2Stale = installer.stageZip(pkg2.inputStream(), "diary-v2-stale.lxplugin.zip")
        val revoked = mutableListOf<String>()
        val listener = object : PluginLifecycleBus.Listener {
            override fun onRoleRevoked(friendId: String) { revoked += friendId }
        }
        PluginLifecycleBus.register(listener)
        try {
            val v2 = installer.commitInstall(p2.stagingId, p2.digestSha256, riskAccepted = true)
            assertNotEquals(v1.packageDirName, v2.packageDirName)
            assertTrue(v2.packageDirName.startsWith("v_2_"))
            assertFalse("role binding must be revoked when permissions expand", v2.id in cleanReg.roleBindings("role-a").enabledPluginIds)
            assertTrue("role-a" in revoked)
            // Stale preview built against gen 1 must fail.
            assertTrue(runCatching { installer.commitInstall(p2Stale.stagingId, p2Stale.digestSha256, riskAccepted = true) }.isFailure)
        } finally {
            PluginLifecycleBus.unregister(listener)
        }
    }

    @Test fun codeInspectorChecksZipBoundsAndSymlinks() {
        val dir = tmp.newFolder("inspect-dir")
        val big = "a".repeat(PluginCodeInspector.MAX_FILE_BYTES + 2048)
        val zip = File(dir, "pkg.zip").apply {
            writeBytes(zipBytes(mapOf(
                "manifest.json" to """{"schemaVersion":1}""",
                "scripts/big.js" to big,
                "assets/icon.png" to "binary-placeholder",
            )))
        }
        val zipRes = PluginCodeInspector.inspectZip(zip)
        assertTrue(zipRes.truncated)
        assertTrue(zipRes.oversizeForClipboard)
        assertEquals(listOf("assets/icon.png"), zipRes.skippedPaths)
        assertEquals(PluginCodeInspector.MAX_FILE_BYTES, zipRes.files.single { it.path == "scripts/big.js" }.bytes)

        val installDir = tmp.newFolder("installed-inspect")
        File(installDir, "scripts").mkdirs()
        File(installDir, "scripts/a.js").writeText("console.log('ok');")
        val outside = File(tmp.root, "secret.txt").apply { writeText("secret") }
        val link = File(installDir, "scripts/evil.js").toPath()
        val symlinkCreated = runCatching { Files.createSymbolicLink(link, outside.toPath()) }.isSuccess
        if (symlinkCreated) {
            assertTrue(runCatching { PluginCodeInspector.inspectDirectory(installDir) }.isFailure)
            Files.delete(link)
        }
        val clean = PluginCodeInspector.inspectDirectory(installDir)
        assertFalse(clean.truncated)
        assertFalse(clean.oversizeForClipboard)
        assertEquals(listOf("scripts/a.js"), clean.files.map { it.path })
    }

    @Test fun pluginStoreSupports2MiBWriteBatchCorruptGuardAndSummarySidecar() {
        val root = tmp.newFolder("store-v2")
        val id = "com.example.diary"
        // Write > 600 KiB across 12 keys (60 KiB each), exceeding old 512 KiB limit but under 2 MiB.
        var ver = 0L
        val chunk = "\"" + "x".repeat(55_000) + "\""
        for (i in 1..12) {
            val res = PluginStore.write(root, id, "r1", "m$i", chunk, ver) { true }
            assertTrue("Expected Ok at key $i, got $res", res is PluginStore.WriteResult.Ok)
            ver = (res as PluginStore.WriteResult.Ok).version
        }
        assertTrue(PluginStore.scopeFile(root, id, "r1").length() > 600 * 1024)

        // Atomic writeBatch writes month + marker + summary sidecar together.
        val batch = PluginStore.writeBatch(
            root = root,
            pluginId = id,
            roleId = "r1",
            updates = mapOf(
                "diary:2027-01" to """{"entries":["今天聊得很开心"]}""",
                "schedule_done:diary:2027-01-01" to "true",
                "latest_summary" to """{"date":"2027-01-01","title":"晴朗的一天"}""",
            ),
            expectedVersion = ver,
            guard = { true },
            summaryKey = "latest_summary",
        )
        assertTrue(batch is PluginStore.WriteResult.Ok)
        val newVer = (batch as PluginStore.WriteResult.Ok).version
        val summary = PluginStore.readSummary(root, id, "r1")
        assertNotNull(summary)
        assertEquals(newVer, summary!!.version)
        assertEquals("latest_summary", summary.key)
        assertEquals("晴朗的一天", summary.value.asJsonObject["title"].asString)
        assertTrue(PluginStore.summaryFile(root, id, "r1").length() < PluginStore.MAX_SUMMARY_BYTES)

        // Stale CAS conflicts without partial commit.
        assertTrue(
            PluginStore.writeBatch(root, id, "r1", mapOf("k" to "1"), ver, { true }) is PluginStore.WriteResult.Conflict
        )

        // Corrupt file blocks overwrite!
        val corruptFile = PluginStore.scopeFile(root, id, "r-corrupt").apply {
            parentFile?.mkdirs()
            writeText("{broken-json")
        }
        assertTrue(PluginStore.read(root, id, "r-corrupt").corrupt)
        assertTrue(PluginStore.write(root, id, "r-corrupt", "a", "1", 0L) { true } is PluginStore.WriteResult.Denied)
        assertEquals("{broken-json", corruptFile.readText())

        // clearRoleData cleans both role scope and summary sidecar.
        PluginStore.clearRoleData(root, "r1")
        assertFalse(PluginStore.scopeFile(root, id, "r1").exists())
        assertFalse(PluginStore.summaryFile(root, id, "r1").exists())
    }

    @Test fun dataBridgeIsolatesRolesFiltersDeletedAndPaginates() = runBlocking {
        val deleted = mutableSetOf(2L)
        val fake = object : PluginDataSource {
            override fun roleExists(roleId: String) = roleId in setOf("a", "b")
            override fun visibleChat(roleId: String, startMs: Long?, endMs: Long?): List<PluginChatRow> {
                val base = if (roleId == "a") listOf(
                    PluginChatRow(1, true, "你好", 100L),
                    PluginChatRow(2, false, "已删", 200L),
                    PluginChatRow(3, false, "在呢", 300L),
                    PluginChatRow(4, true, "晚安", 400L),
                ) else listOf(PluginChatRow(99, true, "别的角色", 100L))
                return base.filter { it.id !in deleted && (startMs == null || it.created >= startMs) && (endMs == null || it.created < endMs) }
            }
            override fun visibleChatMessage(roleId: String, messageId: Long) =
                visibleChat(roleId, null, null).firstOrNull { it.id == messageId }
            override fun usableMemories(roleId: String) = if (roleId == "a") (1..5).map {
                PluginMemoryRow("m$it", "事实", "记忆 $it")
            } else emptyList()
            override fun profile(roleId: String, today: LocalDate) = PluginProfileSnapshot(
                roleId, "姜晚星", "温柔", "2000-05-01", ProfileBirthday.ageOn("2000-05-01", today),
                "阿林", "1998-06-01", ProfileBirthday.ageOn("1998-06-01", today),
            )
            override fun inner(roleId: String, nowMs: Long) = PluginInnerSnapshot("温和", listOf("惦记晚饭"), listOf("喜欢清茶"))
            override fun enabledWorldBooks(roleId: String) = listOf(PluginWorldBookRow("世界观", listOf("咖啡馆" to "街角")))
        }
        val bridge = PluginDataBridge(fake, epochProvider = { 7L }, clock = { 1000L })
        val plugin = InstalledPlugin(
            id = "com.example.diary",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "a".repeat(64),
            manifest = PluginManifest.parseJson(v2ManifestJson(perms = """{"data.chat":true,"data.memory":true,"data.profile":true,"data.inner":true,"data.worldBook":true}""", schedules = "[]", ui = "null")),
            approvedPermissions = PluginPermissions(dataChat = true, dataMemory = true, dataProfile = true, dataInner = true, dataWorldBook = true),
        )
        // Missing roleId always rejected.
        assertTrue(bridge.readChat(plugin, null, null, null, null, 10) { true }.isFailure)
        // Page 1 returns id=1,3 with hasMore=true (id=2 filtered out).
        val p1 = bridge.readChat(plugin, "a", 100L, 500L, null, 2) { true }.getOrThrow()
        assertEquals(listOf(1L, 3L), p1.getAsJsonArray("messages").map { it.asJsonObject["id"].asLong })
        assertTrue(p1.get("hasMore").asBoolean)
        val p2 = bridge.readChat(plugin, "a", 100L, 500L, p1.get("nextCursor").asLong, 2) { true }.getOrThrow()
        assertEquals(listOf(4L), p2.getAsJsonArray("messages").map { it.asJsonObject["id"].asLong })
        assertFalse(p2.get("hasMore").asBoolean)
        // Role A cannot fetch role B's message 99, and deleted message 2 is unavailable.
        assertTrue(bridge.getChatMessage(plugin, "a", 99L) { true }.isFailure)
        assertTrue(bridge.getChatMessage(plugin, "a", 2L) { true }.isFailure)
        assertEquals("在呢", bridge.getChatMessage(plugin, "a", 3L) { true }.getOrThrow().get("text").asString)
        // Deleting message 3 live immediately invalidates getChatMessage.
        deleted += 3L
        assertTrue(bridge.getChatMessage(plugin, "a", 3L) { true }.isFailure)

        val memPage = bridge.readMemory(plugin, "a", 0, 2) { true }.getOrThrow()
        assertEquals(2, memPage.getAsJsonArray("memories").size())
        assertTrue(memPage.get("hasMore").asBoolean)
        assertEquals("阿林", bridge.readProfile(plugin, "a") { true }.getOrThrow().getAsJsonObject("user").get("calledName").asString)
        assertEquals("温和", bridge.readInner(plugin, "a") { true }.getOrThrow().get("atmosphere").asString)
        assertEquals("世界观", bridge.readWorldBook(plugin, "a") { true }.getOrThrow().getAsJsonArray("books")[0].asJsonObject.get("title").asString)
    }

    @Test fun llmProxyEnforcesContextBlockStampMismatchQuotaNoRetryAndSecretRedaction() = runBlocking {
        val reg = PluginRegistry(InMemoryPluginPrefsBackend())
        val calls = AtomicInteger(0)
        val secret = "sk-synthetic-secret-987654"
        var stampValid = true
        var failNetwork = false
        val fakeCreds = object : PluginLlmCredentialProvider {
            override suspend fun resolve(pluginId: String): Result<ModelCredential> =
                if (!stampValid) Result.failure(IllegalStateException("plugin_model_changed"))
                else Result.success(ModelCredential(ModelConfig("m1", "合成", "openai", "https://example.invalid/v1", "gpt-5"), secret, "override:m1:s1"))
            override fun isCurrent(pluginId: String, stamp: String) = stampValid
        }
        val fakeClient = object : TextChatClient {
            override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                calls.incrementAndGet()
                assertTrue(request.omitPayloadLogs)
                assertTrue(request.tools.isEmpty())
                if (failNetwork) throw IOException("network reset $secret")
                return TextChatResult.Success("日记摘要（含回显 $secret）")
            }
        }
        val nowMs = ZonedDateTime.of(2027, 1, 2, 10, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val proxy = PluginLlmProxy(reg, fakeCreds, fakeClient, clock = { nowMs }, zone = { ZoneId.of("UTC") })
        val plugin = InstalledPlugin(
            id = "com.example.diary",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "a".repeat(64),
            manifest = PluginManifest.parseJson(v2ManifestJson(schedules = "[]", ui = "null")),
            approvedPermissions = PluginPermissions(llm = true),
        )

        // CONTEXT mode is strictly forbidden and spends no quota.
        val ctxRes = proxy.complete(plugin, "r1", PluginRunMode.CONTEXT, "", "hi") { true }
        assertFalse(ctxRes.ok)
        assertEquals("llm_forbidden_in_context", ctxRes.error)
        assertEquals(0, reg.llmQuotaUsed(plugin.id, "r1", "2027-01-02"))

        // Secret echo redacted.
        val ok1 = proxy.complete(plugin, "r1", PluginRunMode.TOOL, "sys", "hello") { true }
        assertTrue(ok1.ok)
        assertFalse(secret in ok1.text)

        // Unknown network outcome does NOT retry or refund quota.
        failNetwork = true
        val netErr = proxy.complete(plugin, "r1", PluginRunMode.SCHEDULE, "", "day2") { true }
        assertFalse(netErr.ok)
        assertEquals("unknown_outcome", netErr.error)
        assertEquals(2, calls.get())
        assertEquals(2, reg.llmQuotaUsed(plugin.id, "r1", "2027-01-02"))

        // Concurrent burst: only 1 remaining slot succeeds (total cap 3/day).
        failNetwork = false
        val burst = (1..3).map {
            async(Dispatchers.Default) { proxy.complete(plugin, "r1", PluginRunMode.SCHEDULE, "", "try $it") { true } }
        }.awaitAll()
        assertEquals(1, burst.count { it.ok })
        assertEquals(2, burst.count { it.error == "daily_quota_exceeded" })
        assertEquals(3, reg.llmQuotaUsed(plugin.id, "r1", "2027-01-02"))

        // Changed model stamp fails cleanly without fallback AND does NOT burn daily quota.
        stampValid = false
        val changed = proxy.complete(plugin, "r2", PluginRunMode.TOOL, "", "hello") { true }
        assertFalse(changed.ok)
        assertEquals("model_changed", changed.error)
        assertEquals(0, reg.llmQuotaUsed(plugin.id, "r2", "2027-01-02"))

        // UI mode shares the same ledger with a bounded ceiling (UI_DAILY_TOTAL_QUOTA = 6), never bypassed by JS params.
        stampValid = true
        val ui1 = proxy.complete(plugin, "r1", PluginRunMode.UI, "", "ui 1") { true }
        val ui2 = proxy.complete(plugin, "r1", PluginRunMode.UI, "", "ui 2") { true }
        val ui3 = proxy.complete(plugin, "r1", PluginRunMode.UI, "", "ui 3") { true }
        val ui4 = proxy.complete(plugin, "r1", PluginRunMode.UI, "", "ui 4") { true }
        assertTrue(ui1.ok && ui2.ok && ui3.ok)
        assertFalse(ui4.ok)
        assertEquals("daily_quota_exceeded", ui4.error)
        assertEquals(PluginLlmProxy.UI_DAILY_TOTAL_QUOTA, reg.llmQuotaUsed(plugin.id, "r1", "2027-01-02"))
    }

    @Test fun schedulerHandlesDstEmptyDaysDedupAndReconciliationAndQueuePriority() = runBlocking {
        // DST spring-forward in America/New_York: 2026-03-08 is 23 hours long.
        val ny = ZoneId.of("America/New_York")
        val nowSpring = ZonedDateTime.of(2026, 3, 9, 9, 0, 0, 0, ny).toInstant().toEpochMilli()
        val springWin = PluginDailySchedulerEngine.previousDayWindow(nowSpring, ny)
        assertEquals("2026-03-08", springWin.targetDate)
        assertEquals(23L * 3600_000L, springWin.endMs - springWin.startMs)

        // DST fall-back: 2026-11-01 is 25 hours long.
        val nowFall = ZonedDateTime.of(2026, 11, 2, 9, 0, 0, 0, ny).toInstant().toEpochMilli()
        val fallWin = PluginDailySchedulerEngine.previousDayWindow(nowFall, ny)
        assertEquals("2026-11-01", fallWin.targetDate)
        assertEquals(25L * 3600_000L, fallWin.endMs - fallWin.startMs)

        val nextMorningMs = PluginDailySchedulerEngine.nextMorningDelayMillis(
            ZonedDateTime.of(2026, 3, 7, 23, 5, 0, 0, ny).toInstant().toEpochMilli(), ny
        )
        // 2026-03-07 23:05 EST -> 2026-03-08 06:05 EDT (spring-forward skips 02:00..03:00, so 6 hours!).
        assertEquals(6L * 3600_000L, nextMorningMs)

        val root = tmp.newFolder("sched")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)
        val pkg = zipBytes(mapOf(
            "manifest.json" to v2ManifestJson(
                ui = "null",
                schedules = """[{"id":"diary","kind":"daily","script":"scripts/daily.js","export":"runDaily","description":"每日回顾","requireChatActivity":true}]""",
            ),
            "skills/guide.md" to "# guide",
            "scripts/daily.js" to "function runDaily(){ return {status:'done'}; }",
        ))
        val preview = installer.stageZip(pkg.inputStream(), "diary.zip")
        val plugin = installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = true)
        reg.setRolePluginEnabled("empty-role", plugin.id, true)
        reg.setRolePluginEnabled("active-role", plugin.id, true)
        reg.setRolePluginEnabled("reconcile-role", plugin.id, true)

        // Cold-start rolling marker already present in PluginStore for reconcile-role.
        val targetDate = springWin.targetDate
        PluginStore.write(
            root, plugin.id, "reconcile-role",
            PluginDailySchedulerEngine.completionKey("diary"),
            """{"lastDate":"$targetDate","recent":["$targetDate"],"at":1}""", 0L,
        ) { true }

        val executedRoles = mutableListOf<String>()
        val engine = PluginDailySchedulerEngine(
            rootDir = root,
            registry = reg,
            data = object : PluginDailyScheduleData {
                override fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long) = roleId != "empty-role"
            },
            jsExecutor = object : PluginJsExecutor {
                override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                    executedRoles += roleId.orEmpty()
                    return Result.success("""{"status":"done"}""")
                }
            },
            roleIdsProvider = { listOf("empty-role", "active-role", "reconcile-role") },
            clock = { nowSpring },
            zone = { ny },
        )
        val first = engine.runDueSchedules().associateBy { it.roleId }
        assertEquals("skipped_empty", first["empty-role"]?.status)
        assertEquals("done", first["active-role"]?.status)
        assertEquals("reconciled", first["reconcile-role"]?.status)
        assertEquals(listOf("active-role"), executedRoles)

        // Second run same day deduplicates all three.
        val second = engine.runDueSchedules().associateBy { it.roleId }
        assertTrue(second.values.all { it.status == "skipped_duplicate" })
        assertEquals(listOf("active-role"), executedRoles)

        // unknown_outcome and missing status are strictly differentiated; unknown_outcome blocks auto-rerun.
        val day2 = ZonedDateTime.of(2026, 3, 10, 9, 0, 0, 0, ny).toInstant().toEpochMilli()
        val engine2 = PluginDailySchedulerEngine(
            rootDir = root,
            registry = reg,
            data = object : PluginDailyScheduleData {
                override fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long) = true
            },
            jsExecutor = object : PluginJsExecutor {
                override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> = when (roleId) {
                    "active-role" -> Result.success("""{"status":"unknown_outcome","error":"timeout"}""")
                    "empty-role" -> Result.success("""{"status":"skipped_empty"}""")
                    else -> Result.success("""{}""")
                }
            },
            roleIdsProvider = { listOf("active-role", "empty-role", "reconcile-role") },
            clock = { day2 },
            zone = { ny },
        )
        val d2First = engine2.runDueSchedules().associateBy { it.roleId }
        assertEquals("unknown_outcome", d2First["active-role"]?.status)
        assertEquals("skipped_empty", d2First["empty-role"]?.status)
        assertEquals("failed", d2First["reconcile-role"]?.status)
        val d2Second = engine2.runDueSchedules().associateBy { it.roleId }
        assertEquals("skipped_duplicate", d2Second["active-role"]?.status)
        assertEquals("skipped_duplicate", d2Second["empty-role"]?.status)
        assertEquals("failed", d2Second["reconcile-role"]?.status)

        // Foreground priority in PluginHeadlessQueue runs ahead of queued background jobs.
        val order = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.Default) {
            PluginHeadlessQueue.withSlot(foreground = false) {
                order += "holder"
                gate.await()
            }
        }
        delay(30)
        val bg = async(Dispatchers.Default) {
            PluginHeadlessQueue.withSlot(foreground = false) { order += "bg" }
        }
        delay(20)
        val fg = async(Dispatchers.Default) {
            PluginHeadlessQueue.withSlot(foreground = true) { order += "fg" }
        }
        delay(20)
        gate.complete(Unit)
        listOf(holder, bg, fg).awaitAll()
        assertEquals(listOf("holder", "fg", "bg"), order.toList())
    }

    @Test fun turnPlanHonorsSkillCatalogAndKeywordExpandFlags() = runBlocking {
        val root = tmp.newFolder("turn-plan")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)
        val pkg = zipBytes(mapOf(
            "manifest.json" to v2ManifestJson(ui = "null", schedules = "[]"),
            "skills/guide.md" to "隐藏日记说明正文",
        ))
        val preview = installer.stageZip(pkg.inputStream(), "diary.zip")
        val plugin = installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = true)
        reg.setRolePluginEnabled("role-a", plugin.id, true)
        val plan = PluginTurnPlan.freeze(root, reg, null, "role-a", "帮我看看日记", emptySet())
        assertFalse(plan.skills.single().expanded)
        assertFalse(plan.contextText.contains("隐藏日记说明正文"))
        assertFalse(plan.contextText.contains("com.example.diary/guide"))

        // Verify v2 RPC router methods (storage.writeBatch, data.chat, llm.complete, ui.copyText/export/import).
        var copied = ""
        var exportedName = ""
        val bridge = PluginDataBridge(object : PluginDataSource {
            override fun roleExists(roleId: String) = roleId == "role-a"
            override fun visibleChat(roleId: String, startMs: Long?, endMs: Long?) = listOf(PluginChatRow(1L, true, "早安", 10L))
            override fun visibleChatMessage(roleId: String, messageId: Long) = if (messageId == 1L) PluginChatRow(1L, true, "早安", 10L) else null
            override fun usableMemories(roleId: String) = emptyList<PluginMemoryRow>()
            override fun profile(roleId: String, today: LocalDate) = null
            override fun inner(roleId: String, nowMs: Long) = PluginInnerSnapshot(null, emptyList(), emptyList())
            override fun enabledWorldBooks(roleId: String) = emptyList<PluginWorldBookRow>()
        }, epochProvider = { 1L })
        val router = PluginRpcRouter(
            plugin = plugin.copy(approvedPermissions = plugin.approvedPermissions.copy(storage = true, dataChat = true, llm = true, ui = true)),
            rootDir = root,
            roleId = "role-a",
            headless = false,
            sessionToken = "tok-v2",
            vault = null,
            guard = { true },
            dataBridge = bridge,
            llmProxy = PluginLlmProxy(reg, object : PluginLlmCredentialProvider {
                override suspend fun resolve(pluginId: String) = Result.success(ModelCredential(ModelConfig("c", "c", "openai", "https://example.invalid/v1", "gpt-5"), "sk-test", "s"))
                override fun isCurrent(pluginId: String, stamp: String) = true
            }, object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest) = TextChatResult.Success("ok-llm")
            }),
            sessionMode = PluginRunMode.UI,
            onCopyText = { copied = it; true },
            onExportTextFile = { name, _ -> exportedName = name; true },
            onImportTextFile = { "imported-text" },
        )
        val batchResp = JsonParser.parseString(router.handle("""{"id":"1","sessionToken":"tok-v2","method":"storage.writeBatch","params":{"updates":{"diary:2027-01":{"a":1},"schedule_done:d:2027-01-01":true},"expectedVersion":0}}""")).asJsonObject
        assertTrue(batchResp["ok"].asBoolean)
        val chatResp = JsonParser.parseString(router.handle("""{"id":"2","sessionToken":"tok-v2","method":"data.chat","params":{"limit":10}}""")).asJsonObject
        assertTrue(chatResp["ok"].asBoolean)
        assertEquals(1, chatResp["result"].asJsonObject.getAsJsonArray("messages").size())
        val llmResp = JsonParser.parseString(router.handle("""{"id":"3","sessionToken":"tok-v2","method":"llm.complete","params":{"prompt":"hi","userGesture":true}}""")).asJsonObject
        assertTrue(llmResp["ok"].asBoolean)
        assertEquals("ok-llm", llmResp["result"].asJsonObject["text"].asString)
        assertEquals(1, reg.llmQuotaUsed(plugin.id, "role-a", java.time.LocalDate.now().toString()))
        val copyResp = JsonParser.parseString(router.handle("""{"id":"4","sessionToken":"tok-v2","method":"ui.copyText","params":{"text":"hello"}}""")).asJsonObject
        assertTrue(copyResp["ok"].asBoolean && copied == "hello")
        val expResp = JsonParser.parseString(router.handle("""{"id":"5","sessionToken":"tok-v2","method":"ui.exportTextFile","params":{"fileName":"code.txt","content":"x"}}""")).asJsonObject
        assertTrue(expResp["ok"].asBoolean && exportedName == "code.txt")
        val impResp = JsonParser.parseString(router.handle("""{"id":"6","sessionToken":"tok-v2","method":"ui.importTextFile","params":{}}""")).asJsonObject
        assertEquals("imported-text", impResp["result"].asJsonObject["content"].asString)
    }

    @Test fun backupRepositoryExcludesNewPluginPrefixesAndPreservesQuotaOnClearAll() {
        val src = File("src/main/java/app/lianxu/independent/BackupRepository.kt").readText(Charsets.UTF_8)
        for (constName in listOf(
            "PluginRegistry.LLM_MODEL_PREFIX",
            "PluginRegistry.SCHEDULE_ENABLED_PREFIX",
            "PluginRegistry.LLM_QUOTA_PREFIX",
            "PluginRegistry.SCHEDULE_RUN_PREFIX",
        )) {
            assertTrue("BackupRepository.excludedPrefs must contain $constName", constName in src)
        }
        assertTrue("clearAll must preserve LLM_QUOTA_PREFIX", "key NOT GLOB ?" in src && "PluginRegistry.LLM_QUOTA_PREFIX" in src)
        assertTrue("clearRole must call clearRoleScheduleRunsInTx", "PluginRegistry.clearRoleScheduleRunsInTx(db,id)" in src)
    }

    @Test fun p0LegacySkillDefaultsNormalizeToTrue() {
        val root = tmp.newFolder("legacy-skill")
        val backend = InMemoryPluginPrefsBackend()
        val legacyJson = """
            [{
              "id": "md.legacy.12345678",
              "sourceKind": "MARKDOWN",
              "installGen": 1,
              "enabled": true,
              "digestSha256": "${"a".repeat(64)}",
              "manifest": {
                "schemaVersion": 1,
                "id": "md.legacy.12345678",
                "name": "旧技能",
                "version": "1.0.0",
                "description": "兼容测试",
                "author": "",
                "permissions": {"network":{"domains":[],"allowLan":false,"allowedLocalEndpoints":[]},"storage":false,"chatSend":false,"ui":false},
                "configFields": [],
                "skills": [{"id":"main","title":"旧技能","summary":"说明","file":"skills/SKILL.md","defaultMode":"ON_DEMAND","bindTools":[],"keywords":["旧词"]}],
                "tools": []
              },
              "approvedPermissions": {"network":{"domains":[],"allowLan":false,"allowedLocalEndpoints":[]},"storage":false,"chatSend":false,"ui":false},
              "nonSecretConfig": {},
              "skillModeOverrides": {},
              "installedAt": 1
            }]
        """.trimIndent()
        backend.tx { _, put, _, _ -> put(PluginRegistry.PREF, legacyJson) }
        val reg = PluginRegistry(backend, root)
        val loaded = requireNotNull(reg.get("md.legacy.12345678"))
        val sk = loaded.manifest.skills.single()
        assertTrue(sk.showInCatalog())
        assertTrue(sk.allowKeywordExpand())
        assertEquals(true, sk.catalog)
        assertEquals(true, sk.keywordExpand)
    }

    @Test fun p0HeadlessQueueCancelRaceNeverDeadlocks() = runBlocking {
        repeat(40) {
            val gate = CompletableDeferred<Unit>()
            val holder = async(Dispatchers.Default) {
                PluginHeadlessQueue.withSlot(foreground = false) { gate.await() }
            }
            delay(5)
            val waiterB = async(Dispatchers.Default) {
                PluginHeadlessQueue.withSlot(foreground = true) { delay(1) }
            }
            delay(5)
            waiterB.cancel()
            gate.complete(Unit)
            holder.await()
            runCatching { waiterB.await() }
            val next = kotlinx.coroutines.withTimeoutOrNull(1_000L) {
                PluginHeadlessQueue.withSlot(foreground = true) { "ok" }
            }
            assertEquals("ok", next)
        }
    }

    @Test fun p0ScheduleAtomicDispatchMarksUnknownAndDateBucketQuotaSurvivesTzFlip() = runBlocking {
        val root = tmp.newFolder("atomic-sched")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val plugin = InstalledPlugin(
            id = "com.example.diary",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "b".repeat(64),
            manifest = PluginManifest.parseJson(v2ManifestJson(ui = "null")),
            approvedPermissions = PluginPermissions(storage = true, dataChat = true, llm = true, schedules = true),
        )
        reg.upsertInstalled(plugin, expectedPrevGen = null)
        reg.setRolePluginEnabled("r1", plugin.id, true)

        // Date-bucketed quota: D -> D+1 -> D keeps D's count intact.
        assertTrue(reg.tryReserveLlmQuota(plugin.id, "r1", "2027-01-01", 3))
        assertTrue(reg.tryReserveLlmQuota(plugin.id, "r1", "2027-01-01", 3))
        assertTrue(reg.tryReserveLlmQuota(plugin.id, "r1", "2027-01-02", 3))
        assertEquals(2, reg.llmQuotaUsed(plugin.id, "r1", "2027-01-01"))
        assertEquals(1, reg.llmQuotaUsed(plugin.id, "r1", "2027-01-02"))
        assertTrue(reg.tryReserveLlmQuota(plugin.id, "r1", "2027-01-01", 3))
        assertFalse(reg.tryReserveLlmQuota(plugin.id, "r1", "2027-01-01", 3))

        // Atomic SCHEDULE dispatch persists unknown_outcome BEFORE HTTP executes.
        var sawUnknownDuringHttp = false
        val dayMs = ZonedDateTime.of(2027, 1, 3, 9, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        val proxy = PluginLlmProxy(
            reg,
            object : PluginLlmCredentialProvider {
                override suspend fun resolve(pluginId: String) =
                    Result.success(ModelCredential(ModelConfig("m1", "c", "openai", "https://example.invalid/v1", "gpt-5"), "sk-atomic", "s1"))
                override fun isCurrent(pluginId: String, stamp: String) = true
            },
            object : TextChatClient {
                override suspend fun complete(config: ModelConfig, key: String, request: TextChatRequest): TextChatResult {
                    val rec = reg.scheduleRun(plugin.id, "r1", "diary")
                    sawUnknownDuringHttp = rec?.targetDate == "2027-01-02" && rec.status == "unknown_outcome"
                    throw RuntimeException("simulated_renderer_crash")
                }
            },
            clock = { dayMs },
            zone = { ZoneId.of("UTC") },
        )
        val res = proxy.complete(plugin, "r1", PluginRunMode.SCHEDULE, "", "hi", scheduleContext = "diary" to "2027-01-02") { true }
        assertFalse(res.ok)
        assertTrue("expected unknown_outcome persisted before HTTP", sawUnknownDuringHttp)
        assertEquals("unknown_outcome", reg.scheduleRun(plugin.id, "r1", "diary")?.status)

        // Scheduler waking afterward sees unknown_outcome and skips without re-running or downgrading.
        var reran = false
        val engine = PluginDailySchedulerEngine(
            rootDir = root,
            registry = reg,
            data = object : PluginDailyScheduleData {
                override fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long) = true
            },
            jsExecutor = object : PluginJsExecutor {
                override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                    reran = true
                    return Result.success("""{"status":"done"}""")
                }
            },
            roleIdsProvider = { listOf("r1") },
            clock = { dayMs },
            zone = { ZoneId.of("UTC") },
        )
        val outcome = engine.runDueSchedules().single()
        assertEquals("skipped_duplicate", outcome.status)
        assertFalse(reran)
    }

    @Test fun p0RequireChatActivityGuardInvalidLegacyMarkerAndExceptionIsolation() = runBlocking {
        // requireChatActivity: true requires permissions.data.chat.
        assertTrue(runCatching {
            PluginManifest.parseJson(v2ManifestJson(
                perms = """{"storage":true,"schedules":true}""",
                schedules = """[{"id":"diary","kind":"daily","script":"scripts/daily.js","export":"runDaily","requireChatActivity":true}]""",
                ui = "null",
            ))
        }.isFailure)

        val root = tmp.newFolder("sched-isolation")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val pNoChat = InstalledPlugin(
            id = "com.example.nochat",
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "c".repeat(64),
            manifest = PluginManifest.parseJson(v2ManifestJson(
                perms = """{"storage":true,"schedules":true}""",
                ui = "null",
            ).replace("com.example.diary", "com.example.nochat")),
            approvedPermissions = PluginPermissions(storage = true, schedules = true),
        )
        val pOther = pNoChat.copy(
            id = "com.example.other",
            manifest = PluginManifest.parseJson(v2ManifestJson(
                perms = """{"storage":true,"schedules":true}""",
                ui = "null",
            ).replace("com.example.diary", "com.example.other")),
        )
        reg.upsertInstalled(pNoChat, null)
        reg.upsertInstalled(pOther, null)
        reg.setRolePluginEnabled("role-1", pNoChat.id, true)
        reg.setRolePluginEnabled("role-1", pOther.id, true)

        val targetDate = "2027-01-01"
        val dayMs = ZonedDateTime.of(2027, 1, 2, 8, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli()
        // Corrupt legacy done object must not throw ClassCastException.
        PluginStore.write(
            root, pNoChat.id, "role-1",
            PluginDailySchedulerEngine.legacyCompletionKey("diary", targetDate),
            """{"done":{"unexpected":true}}""", 0L,
        ) { true }

        var checkedChatActivity = false
        val ranIds = mutableListOf<String>()
        val engine = PluginDailySchedulerEngine(
            rootDir = root,
            registry = reg,
            data = object : PluginDailyScheduleData {
                override fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long): Boolean {
                    checkedChatActivity = true
                    return false
                }
            },
            jsExecutor = object : PluginJsExecutor {
                override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                    ranIds += plugin.id
                    if (plugin.id == pNoChat.id) throw IllegalStateException("boom")
                    return Result.success("""{"status":"done"}""")
                }
            },
            roleIdsProvider = { listOf("role-1") },
            clock = { dayMs },
            zone = { ZoneId.of("UTC") },
        )
        val outcomes = engine.runDueSchedules().associateBy { it.pluginId }
        assertFalse("must not leak chat activity when data.chat is ungranted", checkedChatActivity)
        assertEquals(listOf(pNoChat.id, pOther.id), ranIds)
        assertEquals("failed", outcomes[pNoChat.id]?.status)
        assertEquals("done", outcomes[pOther.id]?.status)

        val schedSrc = File("src/main/java/app/lianxu/independent/PluginScheduler.kt").readText(Charsets.UTF_8).replace("\r\n", "\n")
        assertTrue(schedSrc.contains("finally {\n            if (!shouldRetry)"))
        assertTrue(schedSrc.contains("enqueueNextMorning"))
    }
}
