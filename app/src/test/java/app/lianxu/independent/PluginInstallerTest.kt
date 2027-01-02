package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class InMemoryPluginPrefsBackend : PluginPrefsBackend {
    private val map = linkedMapOf<String, String>()
    override fun <T> read(block: (get: (String) -> String?, listKeysWithPrefix: (String) -> List<String>) -> T): T =
        synchronized(map) { block({ map[it] }, { p -> map.keys.filter { it.startsWith(p) }.toList() }) }

    override fun <T> tx(
        block: (
            get: (String) -> String?,
            put: (String, String) -> Unit,
            delete: (String) -> Unit,
            listKeysWithPrefix: (String) -> List<String>,
        ) -> T,
    ): T = synchronized(map) {
        val snapshot = map.toMap()
        try {
            block(
                { map[it] },
                { k, v -> map[k] = v },
                { k -> map.remove(k) },
                { p -> map.keys.filter { it.startsWith(p) }.toList() },
            )
        } catch (e: Throwable) {
            map.clear()
            map.putAll(snapshot)
            throw e
        }
    }
}

internal class FakeAesGcmPluginCipher : PluginCipher {
    private val keys = mutableMapOf<String, javax.crypto.SecretKey>()
    private fun key(id: String, create: Boolean): javax.crypto.SecretKey? {
        keys[id]?.let { return it }
        if (!create) return null
        return javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { keys[id] = it }
    }
    override fun encrypt(pluginId: String, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, requireNotNull(key(pluginId, true)))
        c.updateAAD(aad)
        val iv = c.iv
        val enc = c.doFinal(plaintext)
        return byteArrayOf(iv.size.toByte()) + iv + enc
    }
    override fun decrypt(pluginId: String, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        val k = key(pluginId, false) ?: error("missing key")
        val ivLen = ciphertext[0].toInt() and 0xFF
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        c.init(javax.crypto.Cipher.DECRYPT_MODE, k, javax.crypto.spec.GCMParameterSpec(128, ciphertext.copyOfRange(1, 1 + ivLen)))
        c.updateAAD(aad)
        return c.doFinal(ciphertext.copyOfRange(1 + ivLen, ciphertext.size))
    }
    override fun deleteKey(pluginId: String) { keys.remove(pluginId) }
}

class PluginInstallerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun manifestJson(version: String = "1.0.0", domains: String = "[]", storage: Boolean = false): String = """
        {
          "schemaVersion": 1,
          "id": "com.example.demo",
          "name": "示例插件",
          "version": "$version",
          "permissions": {"network":{"domains":$domains},"storage":$storage},
          "configFields": [{"key":"token","label":"令牌","secret":true}],
          "skills": [{"id":"s1","title":"技能一","summary":"演示","file":"skills/s1.md","defaultMode":"ON_DEMAND"}]
        }
    """.trimIndent()

    private fun buildZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /** Craft a raw ZIP carrying a UNIX symlink external attribute (0xA1FF0000). */
    private fun buildZipWithSymlink(name: String, target: String): ByteArray {
        val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
        val data = target.toByteArray(StandardCharsets.UTF_8)
        val crc = CRC32().apply { update(data) }.value
        val out = ByteArrayOutputStream()
        fun le16(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        fun le32(v: Long) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()

        // Local file header
        out.write(le32(0x04034b50)); out.write(le16(20)); out.write(le16(0)); out.write(le16(0))
        out.write(le16(0)); out.write(le16(0)); out.write(le32(crc)); out.write(le32(data.size.toLong()))
        out.write(le32(data.size.toLong())); out.write(le16(nameBytes.size)); out.write(le16(0))
        out.write(nameBytes); out.write(data)
        val cdOffset = out.size().toLong()
        // Central directory header with versionMadeBy = UNIX (3 << 8) and externalAttr = symlink (0xA1FF << 16)
        out.write(le32(0x02014b50)); out.write(le16((3 shl 8) or 20)); out.write(le16(20)); out.write(le16(0))
        out.write(le16(0)); out.write(le16(0)); out.write(le16(0)); out.write(le32(crc))
        out.write(le32(data.size.toLong())); out.write(le32(data.size.toLong()))
        out.write(le16(nameBytes.size)); out.write(le16(0)); out.write(le16(0))
        out.write(le16(0)); out.write(le16(0)); out.write(le32(0xA1FF0000L)); out.write(le32(0))
        out.write(nameBytes)
        val cdSize = out.size().toLong() - cdOffset
        // EOCD
        out.write(le32(0x06054b50)); out.write(le16(0)); out.write(le16(0))
        out.write(le16(1)); out.write(le16(1)); out.write(le32(cdSize)); out.write(le32(cdOffset)); out.write(le16(0))
        return out.toByteArray()
    }

    @Test fun twoStepZipAndMarkdownInstallUpgradeClearsSecretsByDefaultAndDigestCheck() {
        val root = tmp.newFolder("plugins")
        val secretsDir = tmp.newFolder("secrets")
        val vault = PluginVault(secretsDir, FakeAesGcmPluginCipher())
        val registry = PluginRegistry(InMemoryPluginPrefsBackend(), root, vault)
        val installer = PluginInstaller(root, registry, vault)

        val v1Zip = buildZip(listOf(
            "manifest.json" to manifestJson("1.0.0").toByteArray(),
            "skills/s1.md" to "# 技能 v1".toByteArray(),
        ))
        val preview1 = installer.stageZip(v1Zip.inputStream(), "demo-v1.lxplugin.zip")
        assertNull(preview1.existingVersion)

        // Wrong digest must reject install.
        assertTrue(runCatching { installer.commitInstall(preview1.stagingId, "0".repeat(64)) }.isFailure)

        val preview1b = installer.stageZip(v1Zip.inputStream(), "demo-v1.lxplugin.zip")
        val v1 = installer.commitInstall(preview1b.stagingId, preview1b.digestSha256)
        assertEquals(1L, v1.installGen)
        assertTrue(File(v1.versionDir(root), "skills/s1.md").exists())
        vault.putSecret(v1.secretScope(), "token", "secret-v1")
        assertEquals("secret-v1", vault.getSecret(v1.secretScope(), "token"))

        // Upgrade with new domain + storage: default keepExistingSecrets=false clears old secret!
        val v2Zip = buildZip(listOf(
            "manifest.json" to manifestJson("2.0.0", domains = """["api.example.com"]""", storage = true).toByteArray(),
            "skills/s1.md" to "# 技能 v2".toByteArray(),
        ))
        val preview2 = installer.stageZip(v2Zip.inputStream(), "demo-v2.lxplugin.zip")
        assertEquals("1.0.0", preview2.existingVersion)
        assertEquals(listOf("api.example.com"), preview2.permissionDiff.addedDomains)
        assertTrue(preview2.permissionDiff.addedStorage)

        val v2 = installer.commitInstall(preview2.stagingId, preview2.digestSha256, riskAccepted = true)
        assertEquals(2L, v2.installGen)
        assertEquals(listOf("api.example.com"), v2.approvedPermissions.network.domains)
        assertNotEquals(v1.secretScope(), v2.secretScope())
        assertNull("Default upgrade must not inherit old secret", vault.getSecret(v2.secretScope(), "token"))
        assertNull("Old version secret scope must be deleted", vault.getSecret(v1.secretScope(), "token"))
        assertFalse("Old version directory must be cleaned after commit", v1.versionDir(root).exists())
        assertTrue(v2.versionDir(root).readTextIf("skills/s1.md").contains("v2"))

        // Standalone Markdown two-step install
        val mdBytes = "---\nname: 极简技能\ndescription: 描述\n---\n正文内容".toByteArray()
        val mdPreview = installer.stageMarkdown(mdBytes.inputStream(), "simple.md")
        val mdInstalled = installer.commitInstall(mdPreview.stagingId, mdPreview.digestSha256)
        assertEquals(PluginSourceKind.MARKDOWN, mdInstalled.sourceKind)
        assertTrue(File(mdInstalled.versionDir(root), "skills/SKILL.md").exists())
    }

    private fun File.readTextIf(rel: String) = File(this, rel).readText(Charsets.UTF_8)

    @Test fun rejectsSymlinkTraversalCaseCollisionMissingFileAndCompressionBomb() {
        val root = tmp.newFolder("plugins-bad")
        val registry = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, registry)

        // Symlink
        assertTrue(runCatching { installer.stageZip(buildZipWithSymlink("manifest.json", "/etc/passwd").inputStream(), "sym.zip") }.isFailure)
        // Traversal
        val traversal = buildZip(listOf("../evil.txt" to "x".toByteArray(), "manifest.json" to manifestJson().toByteArray(), "skills/s1.md" to "ok".toByteArray()))
        assertTrue(runCatching { installer.stageZip(traversal.inputStream(), "trav.zip") }.isFailure)
        // Case-insensitive collision
        val collision = buildZip(listOf("manifest.json" to manifestJson().toByteArray(), "skills/s1.md" to "a".toByteArray(), "skills/S1.MD" to "b".toByteArray()))
        assertTrue(runCatching { installer.stageZip(collision.inputStream(), "col.zip") }.isFailure)
        // Missing declared file
        val missing = buildZip(listOf("manifest.json" to manifestJson().toByteArray()))
        assertTrue(runCatching { installer.stageZip(missing.inputStream(), "miss.zip") }.isFailure)
        // Compression bomb (> 100x ratio over 64 KiB)
        val zeros = ByteArray(512 * 1024)
        val bombOut = ByteArrayOutputStream()
        ZipOutputStream(bombOut).apply { setLevel(Deflater.BEST_COMPRESSION) }.use { z ->
            z.putNextEntry(ZipEntry("manifest.json")); z.write(manifestJson().toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("skills/s1.md")); z.write(zeros); z.closeEntry()
        }
        assertTrue(runCatching { installer.stageZip(bombOut.toByteArray().inputStream(), "bomb.zip") }.isFailure)
    }

    @Test fun failedPointerCommitRollsBackNewVersionAndGcCleansOrphans() {
        val root = tmp.newFolder("plugins-rb")
        val registry = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, registry)

        val v1Zip = buildZip(listOf("manifest.json" to manifestJson("1.0.0").toByteArray(), "skills/s1.md" to "v1".toByteArray()))
        val p1 = installer.stageZip(v1Zip.inputStream(), "v1.zip")
        val v1 = installer.commitInstall(p1.stagingId, p1.digestSha256)

        val failingInstaller = PluginInstaller(root, registry, beforePointerCommit = { error("simulated power loss") })
        val v2Zip = buildZip(listOf("manifest.json" to manifestJson("2.0.0").toByteArray(), "skills/s1.md" to "v2".toByteArray()))
        val p2 = failingInstaller.stageZip(v2Zip.inputStream(), "v2.zip")
        assertTrue(runCatching { failingInstaller.commitInstall(p2.stagingId, p2.digestSha256) }.isFailure)

        assertEquals(1L, registry.get(v1.id)?.installGen)
        assertTrue("v1 dir must remain intact", v1.versionDir(root).exists())
        assertFalse("Uncommitted v2 dir must be rolled back", File(v1.versionDir(root).parentFile, "v_2").exists())

        // Create orphan staging + stale version dir and verify GC cleans them without touching v1 or data.
        File(root, "_staging/leftover").apply { mkdirs(); File(this, "x").writeText("tmp") }
        File(v1.versionDir(root).parentFile, "v_99").apply { mkdirs() }
        File(v1.versionDir(root).parentFile, "data/global.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        PluginInstaller.gcOrphanDirs(root, registry.list())
        assertFalse(File(root, "_staging").exists())
        assertFalse(File(v1.versionDir(root).parentFile, "v_99").exists())
        assertTrue(v1.versionDir(root).exists())
        assertTrue(File(v1.versionDir(root).parentFile, "data/global.json").exists())
    }
}
