package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PluginRegistryAndStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zipFor(id: String): ByteArray {
        val manifest = """
            {
              "schemaVersion": 1,
              "id": "$id",
              "name": "测试插件",
              "version": "1.0.0",
              "permissions": {"storage": true},
              "configFields": [
                {"key": "mode", "label": "模式", "secret": false},
                {"key": "apiKey", "label": "密钥", "secret": true}
              ],
              "skills": [{"id": "s1", "title": "技能", "summary": "概要", "file": "skills/s1.md"}]
            }
        """.trimIndent()
        return ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
                z.putNextEntry(ZipEntry("skills/s1.md")); z.write("# 技能".toByteArray()); z.closeEntry()
            }
        }.toByteArray()
    }

    @Test fun registryLifecycleRoleBindingsConfigGuardAndUninstallCleanup() {
        val root = tmp.newFolder("reg-plugins")
        val secrets = tmp.newFolder("reg-secrets")
        val vault = PluginVault(secrets, FakeAesGcmPluginCipher())
        val registry = PluginRegistry(InMemoryPluginPrefsBackend(), root, vault)
        val installer = PluginInstaller(root, registry, vault)

        val events = mutableListOf<String>()
        val listener = object : PluginLifecycleBus.Listener {
            override fun onPluginRevoked(pluginId: String) { events += "plugin:$pluginId" }
            override fun onRoleRevoked(friendId: String) { events += "role:$friendId" }
        }
        PluginLifecycleBus.register(listener)
        try {
            val preview = installer.stageZip(zipFor("com.example.kv").inputStream(), "kv.zip")
            val installed = installer.commitInstall(preview.stagingId, preview.digestSha256)
            vault.putSecret(installed.id, "apiKey", "sk-plugin-123")

            // Secret field must not enter nonSecretConfig.
            assertTrue(runCatching { registry.updateConfig(installed.id, mapOf("apiKey" to "leak")) }.isFailure)
            val cfgUpdated = registry.updateConfig(installed.id, mapOf("mode" to "quiet"))
            assertEquals("quiet", cfgUpdated.nonSecretConfig["mode"])
            assertTrue(cfgUpdated.installGen > installed.installGen)

            val r1 = registry.setRolePluginEnabled("role-a", installed.id, true)
            assertEquals(1L, r1.roleBindingGen)
            assertTrue(installed.id in r1.enabledPluginIds)
            val r2 = registry.setRoleSkillMode("role-a", installed.id, "s1", SkillActivationMode.ALWAYS)
            assertEquals(SkillActivationMode.ALWAYS, r2.skillModeOverrides["${installed.id}:s1"])
            assertTrue(registry.roleBindings("role-b").enabledPluginIds.isEmpty())

            // Write global + role KV data then uninstall -> everything removed.
            assertTrue(PluginStore.write(root, installed.id, null, "g", "\"v\"", 0L) { true } is PluginStore.WriteResult.Ok)
            assertTrue(PluginStore.write(root, installed.id, "role-a", "r", "1", 0L) { true } is PluginStore.WriteResult.Ok)
            assertTrue(PluginStore.write(root, installed.id, "role-b", "r", "2", 0L) { true } is PluginStore.WriteResult.Ok)

            // Role-level cleanup removes only role-a data.
            PluginStore.clearRoleData(root, "role-a")
            assertEquals(0L, PluginStore.read(root, installed.id, "role-a").version)
            assertEquals(1L, PluginStore.read(root, installed.id, "role-b").version)

            assertTrue(registry.uninstall(installed.id))
            assertNull(registry.get(installed.id))
            assertTrue(registry.roleBindings("role-a").enabledPluginIds.isEmpty())
            assertTrue(registry.roleBindings("role-a").skillModeOverrides.isEmpty())
            assertFalse(File(root, PluginFileIO.safeDirName(installed.id)).exists())
            assertTrue(vault.configuredKeys(installed.id).isEmpty())
            assertTrue("plugin:${installed.id}" in events)
            assertTrue("role:role-a" in events)
        } finally {
            PluginLifecycleBus.unregister(listener)
        }
    }

    @Test fun storeEnforcesCasConflictsGuardRevocationAndQuotas() {
        val root = tmp.newFolder("store-test")
        val id = "com.example.store"

        val w1 = PluginStore.write(root, id, "r1", "k1", "\"hello\"", 0L) { true }
        assertEquals(PluginStore.WriteResult.Ok(1L), w1)

        // Stale version fails with CAS conflict.
        val conflict = PluginStore.write(root, id, "r1", "k1", "\"stale\"", 0L) { true }
        assertEquals(PluginStore.WriteResult.Conflict(1L), conflict)

        // Revoked guard refuses write without bumping version.
        val denied = PluginStore.write(root, id, "r1", "k2", "true", 1L) { false }
        assertTrue(denied is PluginStore.WriteResult.Denied)
        assertEquals(1L, PluginStore.read(root, id, "r1").version)

        // Single value > 64 KiB rejected.
        val hugeVal = "\"${"x".repeat(PluginStore.MAX_VALUE_BYTES + 1)}\""
        assertTrue(PluginStore.write(root, id, "r1", "big", hugeVal, 1L) { true } is PluginStore.WriteResult.QuotaExceeded)

        // Key count > 256 rejected.
        var ver = 1L
        for (i in 2..PluginStore.MAX_KEYS) {
            val res = PluginStore.write(root, id, "r1", "k$i", "$i", ver) { true }
            assertTrue(res is PluginStore.WriteResult.Ok)
            ver = (res as PluginStore.WriteResult.Ok).version
        }
        assertTrue(PluginStore.write(root, id, "r1", "overflow", "1", ver) { true } is PluginStore.WriteResult.QuotaExceeded)

        // clearAllRoleData preserves global.json while deleting all role_*.json files.
        assertTrue(PluginStore.write(root, id, null, "keep", "true", 0L) { true } is PluginStore.WriteResult.Ok)
        PluginStore.clearAllRoleData(root)
        assertEquals(0L, PluginStore.read(root, id, "r1").version)
        assertEquals(1L, PluginStore.read(root, id, null).version)
    }

    @Test fun backupPolicyKeysAndClearRoleHooksAreWiredCorrectly() {
        assertEquals("plugin-registry-local-v1", PluginRegistry.PREF)
        assertEquals("plugin-role-v1:role-1", PluginRegistry.roleKey("role-1"))
        val backupSrc = File("src/main/java/app/lianxu/independent/BackupRepository.kt").readText(Charsets.UTF_8)
        assertTrue(backupSrc.contains("PluginRegistry.ROLE_PREFIX"))
        assertTrue(backupSrc.contains("key==PluginRegistry.PREF"))
        assertTrue(backupSrc.contains("PluginRegistry.clearRoleBindingsInTx(db,id)"))
        assertTrue(backupSrc.contains("key NOT IN (?,?)"))
        assertTrue(backupSrc.contains("PluginStore.clearRoleData"))
        assertTrue(backupSrc.contains("PluginLifecycleBus.onAllRolesRevoked()"))

        val archiveSrc = File("src/main/java/app/lianxu/independent/RoleArchiveRepository.kt").readText(Charsets.UTF_8)
        assertTrue(archiveSrc.contains("if(target!=null)PluginRegistry.clearRoleBindingsInTx(db,id)"))
        assertTrue(archiveSrc.contains("PluginLifecycleBus.onRoleRevoked(id)"))
        assertTrue(archiveSrc.contains("PluginStore.clearRoleData"))
    }

    @Test fun lifecycleUpdatesKeepImmutablePackageDirAndSurviveGc() {
        val root = tmp.newFolder("gc-plugins")
        val registry = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, registry)

        val preview = installer.stageZip(zipFor("com.example.stabledir").inputStream(), "stable.zip")
        val initial = installer.commitInstall(preview.stagingId, preview.digestSha256)
        val origDirName = initial.packageDirName
        val origDir = initial.versionDir(root)
        assertTrue(File(origDir, "manifest.json").exists())

        val disabled = registry.setEnabled(initial.id, false)
        val enabled = registry.setEnabled(initial.id, true)
        val configured = registry.updateConfig(initial.id, mapOf("mode" to "calm"))
        val skilled = registry.setSkillMode(initial.id, "s1", SkillActivationMode.ALWAYS)

        assertTrue(skilled.installGen > disabled.installGen && enabled.installGen > disabled.installGen && configured.installGen > enabled.installGen)
        assertEquals(origDirName, disabled.packageDirName)
        assertEquals(origDirName, enabled.packageDirName)
        assertEquals(origDirName, configured.packageDirName)
        assertEquals(origDirName, skilled.packageDirName)

        // Add a real orphan directory alongside the active one and run GC.
        val orphan = File(origDir.parentFile, "v_999")
        orphan.mkdirs()
        File(orphan, "stale.txt").writeText("old")

        PluginInstaller.gcOrphanDirs(root, registry.list())

        assertFalse(orphan.exists())
        assertTrue(skilled.versionDir(root).exists())
        assertEquals(origDir.canonicalPath, skilled.versionDir(root).canonicalPath)
        assertTrue(File(skilled.versionDir(root), "manifest.json").exists())
    }

    @Test fun upgradeSecretScopeIsolationOriginChangeAndOrphanGc() {
        val root = tmp.newFolder("secret-upgrade-root")
        val secrets = tmp.newFolder("secret-upgrade-vault")
        val vault = PluginVault(secrets, FakeAesGcmPluginCipher())
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root, vault)
        val installer = PluginInstaller(root, reg, vault)

        fun pkg(version: String, domains: List<String>, allowedOrigin: String): ByteArray {
            val dJson = domains.joinToString(",") { "\"$it\"" }
            val manifest = """
                {
                  "schemaVersion": 1,
                  "id": "com.example.secretup",
                  "name": "密钥升级测试",
                  "version": "$version",
                  "permissions": {"network": {"domains": [$dJson]}},
                  "configFields": [
                    {"key": "apiKey", "label": "Key", "secret": true, "allowedOrigin": "$allowedOrigin"}
                  ]
                }
            """.trimIndent()
            return ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
                }
            }.toByteArray()
        }

        // Install v1 bound to https://a.example and store secret.
        val p1 = installer.stageZip(pkg("1.0.0", listOf("a.example"), "https://a.example").inputStream(), "v1.zip")
        val v1 = installer.commitInstall(p1.stagingId, p1.digestSha256, riskAccepted = true)
        vault.putSecret(v1.secretScope(), "apiKey", "sk-for-a-only")

        // Upgrade to v2 with keepExistingSecrets=true and SAME allowedOrigin -> secret inherited into new secretScope.
        val p2 = installer.stageZip(pkg("1.1.0", listOf("a.example"), "https://a.example").inputStream(), "v2.zip")
        val v2 = installer.commitInstall(p2.stagingId, p2.digestSha256, keepExistingSecrets = true, riskAccepted = true)
        assertTrue(v2.secretGen > v1.secretGen)
        assertEquals("sk-for-a-only", vault.getSecret(v2.secretScope(), "apiKey"))
        assertNull("Old secret scope must be removed after upgrade", vault.getSecret(v1.secretScope(), "apiKey"))

        // Upgrade to v3 with keepExistingSecrets=true BUT changed allowedOrigin (a -> b) -> secret MUST NOT inherit!
        val p3 = installer.stageZip(pkg("2.0.0", listOf("b.example"), "https://b.example").inputStream(), "v3.zip")
        val v3 = installer.commitInstall(p3.stagingId, p3.digestSha256, keepExistingSecrets = true, riskAccepted = true)
        assertTrue(v3.secretGen > v2.secretGen)
        assertNull("Changed allowedOrigin must NOT inherit secret", vault.getSecret(v3.secretScope(), "apiKey"))

        // Simulate crash before old-secret cleanup on keepExistingSecrets=false: stale .enc remains on disk, new scope is empty.
        vault.putSecret(v3.secretScope(), "apiKey", "sk-v3-secret")
        val staleEnc = File(secrets, "${PluginFileIO.safeDirName(v3.secretScope())}.enc")
        val staleBytes = staleEnc.readBytes()
        val p4 = installer.stageZip(pkg("2.1.0", listOf("b.example"), "https://b.example").inputStream(), "v4.zip")
        val v4 = installer.commitInstall(p4.stagingId, p4.digestSha256, keepExistingSecrets = false, riskAccepted = true)
        // Re-plant old v3 ciphertext to mimic crash before post-commit deletion.
        staleEnc.writeBytes(staleBytes)
        assertNull("New secretGen must never read stale old secret", vault.getSecret(v4.secretScope(), "apiKey"))
        PluginInstaller.gcOrphanDirs(root, reg.list(), vault)
        assertFalse("Orphan secret file must be removed by GC", staleEnc.exists())

        // Final-2 regression (1): failed upgrade that wrote a new slot before crashing must never collide on subsequent upgrade.
        vault.putSecret(v4.secretScope(), "apiKey", "sk-v4-live")
        val crashInstaller = PluginInstaller(root, reg, vault, beforePointerCommit = { error("simulated crash before commit") })
        val pFail = crashInstaller.stageZip(pkg("2.2.0", listOf("b.example"), "https://b.example").inputStream(), "fail.zip")
        assertTrue(runCatching { crashInstaller.commitInstall(pFail.stagingId, pFail.digestSha256, keepExistingSecrets = true, riskAccepted = true) }.isFailure)
        val p5 = installer.stageZip(pkg("2.3.0", listOf("c.example"), "https://c.example").inputStream(), "v5.zip")
        val v5 = installer.commitInstall(p5.stagingId, p5.digestSha256, keepExistingSecrets = false, riskAccepted = true)
        assertTrue(v5.secretSlot.isNotBlank() && v5.secretSlot != v4.secretSlot)
        assertNull("Must never reuse secret from aborted upgrade", vault.getSecret(v5.secretScope(), "apiKey"))

        // Final-2 regression (2): uninstall -> simulated crash leaving old .enc -> reinstall same ID -> brand-new empty slot + GC cleans orphan.
        vault.putSecret(v5.secretScope(), "apiKey", "sk-v5-old")
        val v5Enc = File(secrets, "${PluginFileIO.safeDirName(v5.secretScope())}.enc")
        val v5Bytes = v5Enc.readBytes()
        assertTrue(reg.uninstall(v5.id))
        v5Enc.writeBytes(v5Bytes) // mimic crash before uninstall deleted ciphertext
        val pRe = installer.stageZip(pkg("2.3.0", listOf("c.example"), "https://c.example").inputStream(), "re.zip")
        val reinstalled = installer.commitInstall(pRe.stagingId, pRe.digestSha256, keepExistingSecrets = false, riskAccepted = true)
        assertTrue(reinstalled.secretSlot.isNotBlank() && reinstalled.secretSlot != v5.secretSlot)
        assertNull("Reinstalled plugin must have fresh empty secret slot", vault.getSecret(reinstalled.secretScope(), "apiKey"))
        PluginInstaller.gcOrphanDirs(root, reg.list(), vault)
        assertFalse("Orphan ciphertext from pre-uninstall slot must be deleted by GC", v5Enc.exists())
    }

    @Test fun storeAndAppMutationGateHaveNoAbbaDeadlock() {
        val root = tmp.newFolder("deadlock-root")
        val id = "com.example.lock"
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val t1 = Thread {
            try {
                for (i in 1..200) {
                    if (stop.get()) break
                    val snap = PluginStore.read(root, id, "role-d")
                    PluginStore.write(root, id, "role-d", "k", "$i", snap.version) {
                        AppMutationGate.read { true }
                    }
                }
            } catch (t: Throwable) { err.compareAndSet(null, t) }
        }
        val t2 = Thread {
            try {
                for (i in 1..200) {
                    if (stop.get()) break
                    AppMutationGate.read { PluginStore.clearRoleData(root, "role-d") }
                }
            } catch (t: Throwable) { err.compareAndSet(null, t) }
        }
        t1.start(); t2.start()
        t1.join(3000); t2.join(3000)
        stop.set(true)
        assertFalse("Thread 1 deadlocked", t1.isAlive)
        assertFalse("Thread 2 deadlocked", t2.isAlive)
        assertNull(err.get())
    }

    @Test fun registryUsesChunkedPreferenceReaderAndEnforcesConfigSizeCap() {
        val src = File("src/main/java/app/lianxu/independent/PluginRegistry.kt").readText(Charsets.UTF_8)
        assertTrue(src.contains("preferenceText(db, key)"))
        assertFalse(src.contains("SELECT value FROM preferences WHERE key=?"))

        val root = tmp.newFolder("cap-root")
        val reg = PluginRegistry(InMemoryPluginPrefsBackend(), root)
        val installer = PluginInstaller(root, reg)
        val manifest = """
            {
              "schemaVersion": 1,
              "id": "com.example.bigcfg",
              "name": "大配置插件",
              "version": "1.0.0",
              "configFields": [
                {"key": "f1", "label": "F1"}, {"key": "f2", "label": "F2"},
                {"key": "f3", "label": "F3"}, {"key": "f4", "label": "F4"},
                {"key": "f5", "label": "F5"}
              ]
            }
        """.trimIndent()
        val zipBytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toByteArray()); z.closeEntry()
            }
        }.toByteArray()
        val preview = installer.stageZip(zipBytes.inputStream(), "bigcfg.zip")
        val installed = installer.commitInstall(preview.stagingId, preview.digestSha256)
        val bigMap = (1..5).associate { "f$it" to "x".repeat(2000) } // 10 KB > 8 KB cap
        assertTrue(runCatching { reg.updateConfig(installed.id, bigMap) }.isFailure)
    }
}
