package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginSamplePacksTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun officialSamplesPassInstallerAndGuidesStayInSync() {
        val repoRoot = File("..").canonicalFile
        val zipSample = File(repoRoot, "samples/shared-notes.lxplugin.zip")
        val mdSample = File(repoRoot, "samples/companion-prompt-skill-sample.md")
        val docsGuide = File(repoRoot, "docs/PLUGIN_DEV_GUIDE.md")
        val assetGuide = File("src/main/assets/plugin_dev_guide.md")

        assertTrue("Missing sample zip: $zipSample", zipSample.exists())
        assertTrue("Missing sample md: $mdSample", mdSample.exists())
        assertTrue("Missing docs guide: $docsGuide", docsGuide.exists())
        assertTrue("Missing asset guide: $assetGuide", assetGuide.exists())
        assertEquals(docsGuide.readText(Charsets.UTF_8), assetGuide.readText(Charsets.UTF_8))
        assertTrue(assetGuide.readText(Charsets.UTF_8).contains("manifest.json"))

        val root = tmp.newFolder("sample-plugins")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)

        val zipPreview = zipSample.inputStream().use { installer.stageZip(it, zipSample.name) }
        val notes = installer.commitInstall(zipPreview.stagingId, zipPreview.digestSha256)
        assertEquals("demo.shared.notes", notes.id)
        assertTrue(notes.manifest.permissions.storage && notes.manifest.permissions.chatSend && notes.manifest.permissions.ui)
        assertEquals(listOf("list_notes", "add_note"), notes.manifest.tools.map { it.name })
        assertEquals("ui/index.html", notes.manifest.ui?.entry)
        assertTrue(notes.manifest.ui?.chatEntry == true)

        val mdPreview = mdSample.inputStream().use { installer.stageMarkdown(it, mdSample.name) }
        val skill = installer.commitInstall(mdPreview.stagingId, mdPreview.digestSha256)
        assertTrue(skill.id.startsWith("md."))
        assertFalse(skill.manifest.permissions.storage || skill.manifest.permissions.chatSend || skill.manifest.permissions.ui)

        // M2 P0-3 regression: PluginAssetServer injects <style>/<script> into <head> before page scripts execute.
        val server = PluginAssetServer(notes, root)
        val resp = server.intercept(
            "GET",
            "${server.virtualOrigin}/ui/index.html",
            injectHeadHtml = "<style>:root{--lx-bg:#F6F2EE;}</style><script>window.__injected=true;</script>",
        )
        assertEquals(200, resp.status)
        val html = String(resp.bytes, Charsets.UTF_8)
        val injPos = html.indexOf("window.__injected=true")
        val bodyPos = html.indexOf("<script>", startIndex = injPos + 1)
        assertTrue("SDK must be injected before body script", injPos in 0 until bodyPos)

        // P0-8: sample shared-notes enforces CAS versioned merge & refuses 101st note without silent truncation.
        val jsFile = File(notes.versionDir(root), "scripts/notes.js").readText(Charsets.UTF_8)
        assertTrue(jsFile.contains("getWithVersion"))
        assertTrue(jsFile.contains("conflict"))
        assertTrue(jsFile.contains("便签已满（最多 100 条），请先清理旧便签"))
        assertFalse(jsFile.contains(".slice(0, 100)"))
        val uiFile = File(notes.versionDir(root), "ui/index.html").readText(Charsets.UTF_8)
        assertTrue(uiFile.contains("getWithVersion"))
        assertTrue(uiFile.contains("conflict"))
        assertTrue(uiFile.contains("便签已满（最多 100 条），请先清理旧便签"))
        assertFalse(uiFile.contains("__notesDebug"))
    }

    @Test fun officialDailyDiaryAssetPassesVerifiedInstallInspectionAndScheduler() = kotlinx.coroutines.runBlocking {
        val assetZip = File("src/main/assets/${OfficialPlugins.DAILY_DIARY_ASSET}")
        assertTrue("Missing official daily-diary asset: $assetZip", assetZip.exists())
        val root = tmp.newFolder("diary-sample")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)

        val preview = assetZip.inputStream().use {
            installer.stageVerifiedAsset(it, OfficialPlugins.DAILY_DIARY_DISPLAY_NAME, OfficialPlugins.DAILY_DIARY_SHA256)
        }
        assertEquals(2, preview.manifest.schemaVersion)
        assertTrue(preview.permissionDiff.requiresRiskConsent)
        assertTrue(preview.permissionDiff.highRiskWarnings.isNotEmpty())
        val inspection = installer.inspectStaged(preview.stagingId, preview.digestSha256)
        assertEquals(listOf("manifest.json", "scripts/diary.js", "ui/index.html"), inspection.files.map { it.path })
        assertFalse(inspection.oversizeForClipboard)
        assertTrue(runCatching {
            installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = false)
        }.isFailure)

        val preview2 = assetZip.inputStream().use {
            installer.stageVerifiedAsset(it, OfficialPlugins.DAILY_DIARY_DISPLAY_NAME, OfficialPlugins.DAILY_DIARY_SHA256)
        }
        val diary = installer.commitInstall(preview2.stagingId, preview2.digestSha256, riskAccepted = true)
        assertEquals("official-daily-diary", diary.id)
        assertEquals(listOf("roleDetail", "settings", "chatTools"), diary.manifest.ui?.slots)
        assertEquals("fullscreen", diary.manifest.ui?.openMode)
        assertEquals("diary_summary", diary.manifest.ui?.roleSummaryKey)
        assertEquals(listOf("list_diary_index", "read_diary_entry", "write_diary_entry"), diary.manifest.tools.map { it.name })
        assertEquals(listOf("daily-settle"), diary.manifest.schedules.map { it.id })
        assertTrue(diary.manifest.schedules.single().requireChatActivity)
        assertTrue(diary.manifest.skills.isEmpty())

        val diaryJs = File(diary.versionDir(root), "scripts/diary.js").readText(Charsets.UTF_8)
        assertTrue(diaryJs.contains("m.created || m.createdAt"))
        assertTrue(diaryJs.contains("profile.role.intro || profile.role.bio"))
        assertTrue(diaryJs.contains("preserveExisting"))
        assertTrue(diaryJs.contains("schedule_done:daily-settle"))
        assertFalse(diaryJs.contains(".slice(0, 365)"))
        val diaryUi = File(diary.versionDir(root), "ui/index.html").readText(Charsets.UTF_8)
        assertTrue(diaryUi.contains("force: true"))
        assertTrue(diaryUi.indexOf("getWithVersion(H.INDEX_KEY)") < diaryUi.indexOf("var existing = await L.storage.get(mk)"))
        assertTrue(diaryUi.contains("H.collectAllEntries(L)"))
        val guideText = File("src/main/assets/plugin_dev_guide.md").readText(Charsets.UTF_8)
        assertTrue(guideText.contains("requireChatActivity"))
        assertTrue(guideText.contains("`created`"))
        assertTrue(guideText.contains("`intro`"))

        reg.setRolePluginEnabled("empty-role", diary.id, true)
        reg.setRolePluginEnabled("chat-role", diary.id, true)
        val engine = PluginDailySchedulerEngine(
            rootDir = root,
            registry = reg,
            data = object : PluginDailyScheduleData {
                override fun hasVisibleMessages(roleId: String, startMs: Long, endMs: Long) = roleId == "chat-role"
            },
            jsExecutor = object : PluginJsExecutor {
                override suspend fun execute(plugin: InstalledPlugin, scriptPath: String, exportName: String, argsJson: String, roleId: String?, guard: () -> Boolean): Result<String> {
                    assertEquals("scripts/diary.js", scriptPath)
                    assertEquals("runDailyDiary", exportName)
                    return Result.success("""{"status":"done"}""")
                }
            },
            roleIdsProvider = { listOf("empty-role", "chat-role") },
            clock = { java.time.ZonedDateTime.of(2027, 1, 2, 7, 0, 0, 0, java.time.ZoneId.of("UTC")).toInstant().toEpochMilli() },
            zone = { java.time.ZoneId.of("UTC") },
        )
        val outcomes = engine.runDueSchedules().associateBy { it.roleId }
        assertEquals("skipped_empty", outcomes["empty-role"]?.status)
        assertEquals("done", outcomes["chat-role"]?.status)
    }
}
