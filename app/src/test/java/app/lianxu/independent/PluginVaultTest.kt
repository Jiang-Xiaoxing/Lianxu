package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginVaultTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aesGcmRoundTripAadTamperRejectionDeleteAndRedaction() {
        val dir = tmp.newFolder("vault-secrets")
        val cipher = FakeAesGcmPluginCipher()
        val vault = PluginVault(dir, cipher)
        val secretVal = "sk-plugin-ultra-secret-987654"

        vault.putSecret("com.example.v", "apiKey", secretVal)
        assertEquals(secretVal, vault.getSecret("com.example.v", "apiKey"))
        assertEquals(setOf("apiKey"), vault.configuredKeys("com.example.v"))
        assertEquals("Diagnostics must mask registered plugin secret", "header=[已脱敏]", Diagnostics.redact("header=$secretVal"))

        // Verify ciphertext file does not contain plaintext.
        val encFile = File(dir, "${PluginFileIO.safeDirName("com.example.v")}.enc")
        assertTrue(encFile.exists())
        assertFalse(String(encFile.readBytes(), Charsets.ISO_8859_1).contains(secretVal))

        // Verify AAD mismatch (copying ciphertext under another pluginId) fails loudly.
        val copy = File(dir, "${PluginFileIO.safeDirName("com.example.other")}.enc")
        encFile.copyTo(copy, overwrite = true)
        assertTrue(runCatching { vault.getSecret("com.example.other", "apiKey") }.isFailure)

        // Verify corrupt ciphertext fails loudly.
        val corrupt = encFile.readBytes().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        encFile.writeBytes(corrupt)
        assertTrue(runCatching { vault.getSecret("com.example.v", "apiKey") }.isFailure)

        // Delete removes ciphertext and key cleanly.
        vault.deletePluginSecrets("com.example.v")
        assertFalse(encFile.exists())
        assertNull(vault.getSecret("com.example.v", "apiKey"))
        assertTrue(vault.configuredKeys("com.example.v").isEmpty())
    }
}
