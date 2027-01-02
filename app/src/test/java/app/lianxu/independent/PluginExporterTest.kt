package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class PluginExporterTest {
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

    @Test fun officialZipExportIsDeterministicAndRestagesCleanly() {
        val assetZip = File("src/main/assets/${OfficialPlugins.DAILY_DIARY_ASSET}")
        assertTrue("Missing daily-diary asset", assetZip.exists())
        val root = tmp.newFolder("export-zip")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)

        val preview = assetZip.inputStream().use {
            installer.stageVerifiedAsset(it, OfficialPlugins.DAILY_DIARY_DISPLAY_NAME, OfficialPlugins.DAILY_DIARY_SHA256)
        }
        val diary = installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = true)

        val exp1 = PluginExporter.exportBytes(diary, root)
        val exp2 = PluginExporter.exportBytes(diary, root)
        assertEquals("每日日记-v1.0.0.lxplugin.zip", exp1.fileName)
        assertEquals("application/zip", exp1.mimeType)
        assertArrayEquals("ZIP export must be byte-for-byte deterministic", exp1.bytes, exp2.bytes)
        assertTrue(exp1.sizeBytes in 100L..PluginInstaller.MAX_ZIP_BYTES)

        val names = mutableListOf<String>()
        ZipInputStream(exp1.bytes.inputStream()).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                names += e.name
                assertEquals(0L, e.time)
                zis.closeEntry()
            }
        }
        assertEquals(listOf("manifest.json", "scripts/diary.js", "ui/index.html"), names)

        // Round-trip re-install into a fresh registry must pass cleanly.
        val root2 = tmp.newFolder("export-zip-reimport")
        val reg2 = PluginRegistry(InMemoryPluginPrefsBackend(), root2)
        val installer2 = PluginInstaller(root2, reg2)
        val restaged = installer2.stageZip(exp1.bytes.inputStream(), exp1.fileName)
        assertEquals(diary.id, restaged.manifest.id)
        assertEquals(diary.manifest.version, restaged.manifest.version)
        assertEquals(diary.manifest.tools.map { it.name }, restaged.manifest.tools.map { it.name })
        assertEquals(diary.manifest.schedules.map { it.id }, restaged.manifest.schedules.map { it.id })
        val reinstalled = installer2.commitInstall(restaged.stagingId, restaged.digestSha256, riskAccepted = true)
        assertEquals("official-daily-diary", reinstalled.id)
    }

    @Test fun markdownSkillExportsCleanlyAndRestages() {
        val mdSample = File("../samples/companion-prompt-skill-sample.md").canonicalFile
        assertTrue("Missing md sample: $mdSample", mdSample.exists())
        val root = tmp.newFolder("export-md")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)

        val preview = mdSample.inputStream().use { installer.stageMarkdown(it, mdSample.name) }
        val skill = installer.commitInstall(preview.stagingId, preview.digestSha256)

        val exported = PluginExporter.exportBytes(skill, root)
        assertTrue(exported.fileName.endsWith(".md"))
        assertEquals("text/markdown", exported.mimeType)
        val rawText = String(exported.bytes, Charsets.UTF_8)
        assertEquals(File(skill.versionDir(root), "skills/SKILL.md").readText(Charsets.UTF_8), rawText)

        // Round-trip back into stageMarkdown passes cleanly.
        val root2 = tmp.newFolder("export-md-reimport")
        val reg2 = PluginRegistry(InMemoryPluginPrefsBackend(), root2)
        val installer2 = PluginInstaller(root2, reg2)
        val restaged = installer2.stageMarkdown(exported.bytes.inputStream(), exported.fileName)
        assertEquals(skill.id, restaged.manifest.id)
        val reinstalled = installer2.commitInstall(restaged.stagingId, restaged.digestSha256)
        assertEquals(PluginSourceKind.MARKDOWN, reinstalled.sourceKind)
    }

    @Test fun exportNeverLeaksStoreDataSecretsConfigOrRoleBindings() {
        val root = tmp.newFolder("export-privacy")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)
        val manifest = """
            {
              "schemaVersion": 1,
              "id": "com.example.secretpack",
              "name": "隐私隔离测试包",
              "version": "1.2.3",
              "description": "synthetic test",
              "permissions": {"network":{"domains":["api.example.com"]},"storage":true},
              "configFields": [
                {"key":"api_key","label":"Key","secret":true,"allowedOrigin":"https://api.example.com"},
                {"key":"nickname","label":"昵称","secret":false,"defaultValue":"default-nick"}
              ],
              "tools": []
            }
        """.trimIndent()
        val pkg = zipBytes(mapOf("manifest.json" to manifest))
        val preview = installer.stageZip(pkg.inputStream(), "secretpack.lxplugin.zip")
        val installed = installer.commitInstall(preview.stagingId, preview.digestSha256, riskAccepted = true)

        val privateDiary = "PRIVATE_DIARY_SENTINEL_9f82a1"
        val privateConfig = "PRIVATE_CONFIG_VALUE_7731cc"
        val privateRole = "private-role-id-8844dd"
        val privateSecret = "sk-SENTINEL-SECRET-11223344"

        reg.setRolePluginEnabled(privateRole, installed.id, true)
        reg.updateConfig(installed.id, mapOf("nickname" to privateConfig))
        val w = PluginStore.write(root, installed.id, privateRole, "diary:2027-01", "\"$privateDiary\"", 0L) { true }
        assertTrue(w is PluginStore.WriteResult.Ok)
        // Simulate stray secret file next to data/ outside versionDir.
        val dataDir = File(root, "${PluginFileIO.safeDirName(installed.id)}/data")
        dataDir.mkdirs()
        File(dataDir, "vault_copy.txt").writeText(privateSecret, Charsets.UTF_8)

        val live = requireNotNull(reg.get(installed.id))
        val exported = PluginExporter.exportBytes(live, root)
        val rawDump = buildString {
            ZipInputStream(exported.bytes.inputStream()).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    append(e.name).append('\n')
                    append(zis.readBytes().toString(Charsets.UTF_8)).append('\n')
                    zis.closeEntry()
                }
            }
        }
        assertFalse("must not leak diary data", privateDiary in rawDump)
        assertFalse("must not leak nonSecretConfig", privateConfig in rawDump)
        assertFalse("must not leak role binding", privateRole in rawDump)
        assertFalse("must not leak secret sentinel", privateSecret in rawDump)
        assertFalse("must not include data/ directory", "data/" in rawDump)
        assertTrue("default value from manifest stays intact", "default-nick" in rawDump)
    }

    @Test fun filenameSanitizationAndSymlinkRejection() {
        val root = tmp.newFolder("export-sec")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val manifest = PluginManifest(
            schemaVersion = 1,
            id = "com.example.safe",
            name = "a/b\\c:d*e?f\"g<h>i|j",
            version = "1.0.0",
        )
        val plugin = InstalledPlugin(
            id = manifest.id,
            sourceKind = PluginSourceKind.ZIP,
            installGen = 1L,
            enabled = true,
            digestSha256 = "0".repeat(64),
            manifest = manifest,
            approvedPermissions = PluginPermissions(),
        )
        val sanitized = PluginExporter.suggestedFileName(plugin)
        assertFalse(Regex("""[\\/:*?"<>|]""").containsMatchIn(sanitized))
        assertTrue(sanitized.endsWith("-v1.0.0.lxplugin.zip"))

        val dotPlugin = plugin.copy(manifest = manifest.copy(name = ".."), sourceKind = PluginSourceKind.MARKDOWN)
        assertEquals("com.example.safe.md", PluginExporter.suggestedFileName(dotPlugin))

        val blankPlugin = plugin.copy(manifest = manifest.copy(name = "   "), sourceKind = PluginSourceKind.MARKDOWN)
        assertEquals("com.example.safe.md", PluginExporter.suggestedFileName(blankPlugin))

        // Long name capped at 48 chars before suffix.
        val longName = "星".repeat(80)
        val longFile = PluginExporter.suggestedFileName(plugin.copy(manifest = manifest.copy(name = longName), sourceKind = PluginSourceKind.MARKDOWN))
        assertEquals(48 + 3, longFile.length)

        // Symlink inside versionDir must be rejected when OS permits creating symlinks.
        val vDir = plugin.versionDir(root)
        vDir.mkdirs()
        File(vDir, "manifest.json").writeText("""{"schemaVersion":1,"id":"com.example.safe","name":"safe","version":"1.0.0"}""")
        val outside = tmp.newFile("outside-secret.txt").apply { writeText("TOP_SECRET") }
        val linkPath = File(vDir, "leak.txt").toPath()
        val createdLink = runCatching { Files.createSymbolicLink(linkPath, outside.toPath()) }.isSuccess
        if (createdLink) {
            assertTrue("symlink must cause export rejection", runCatching { PluginExporter.exportBytes(plugin, root) }.isFailure)
        }
        assertTrue(PluginExporter.formatSize(512L) == "512 B")
        assertTrue(PluginExporter.formatSize(9830L) == "9.6 KB")
    }
}
