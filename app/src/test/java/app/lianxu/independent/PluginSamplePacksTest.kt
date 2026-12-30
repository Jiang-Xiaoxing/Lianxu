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
}
