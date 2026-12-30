package app.lianxu.independent

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface PluginCipher {
    fun encrypt(pluginId: String, plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(pluginId: String, ciphertext: ByteArray, aad: ByteArray): ByteArray
    fun deleteKey(pluginId: String)
    fun gcOrphanKeys(activeScopes: Set<String>) {}
}

internal object PluginFileIO {
    fun safeDirName(pluginId: String): String = stableDigest(pluginId).take(24)

    fun writeAtomic(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: error("目标文件缺少父目录")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}

internal class AndroidKeystorePluginCipher(private val databaseName: String) : PluginCipher {
    private val keyStore: KeyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun alias(pluginId: String): String =
        "lianxu.plugin-secret.${stableDigest(databaseName)}.${stableDigest(pluginId)}"

    private fun key(pluginId: String, create: Boolean): SecretKey? {
        val ks = keyStore
        val name = alias(pluginId)
        (ks.getKey(name, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    override fun encrypt(pluginId: String, plaintext: ByteArray, aad: ByteArray): ByteArray {
        val secretKey = requireNotNull(key(pluginId, create = true))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv.size == 12) { "Keystore GCM IV 长度异常" }
        val enc = cipher.doFinal(plaintext)
        return ByteArray(1 + iv.size + enc.size).also { out ->
            out[0] = iv.size.toByte()
            System.arraycopy(iv, 0, out, 1, iv.size)
            System.arraycopy(enc, 0, out, 1 + iv.size, enc.size)
        }
    }

    override fun decrypt(pluginId: String, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        val secretKey = key(pluginId, create = false) ?: error("插件密钥已丢失或不可用")
        require(ciphertext.size > 13) { "插件密文文件已损坏" }
        val ivLen = ciphertext[0].toInt() and 0xFF
        require(ivLen == 12 && ciphertext.size > 1 + ivLen + 16) { "插件密文头无效" }
        val iv = ciphertext.copyOfRange(1, 1 + ivLen)
        val body = ciphertext.copyOfRange(1 + ivLen, ciphertext.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(body)
    }

    override fun deleteKey(pluginId: String) {
        val ks = keyStore
        val name = alias(pluginId)
        if (ks.containsAlias(name)) ks.deleteEntry(name)
    }

    override fun gcOrphanKeys(activeScopes: Set<String>) {
        val prefix = "lianxu.plugin-secret.${stableDigest(databaseName)}."
        val keep = activeScopes.map { alias(it) }.toSet()
        runCatching {
            val ks = keyStore
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val a = aliases.nextElement()
                if (a.startsWith(prefix) && a !in keep) runCatching { ks.deleteEntry(a) }
            }
        }
    }
}

/** Independent AES-256-GCM secret vault for plugins; completely isolated from ModelVault and JS runtimes. */
internal class PluginVault(
    private val secretsDir: File,
    private val cipher: PluginCipher,
) {
    constructor(context: Context, databaseName: String) : this(
        File(context.noBackupFilesDir, "plugin-secrets"),
        AndroidKeystorePluginCipher(databaseName),
    )

    private val lock = Any()
    private fun secretFile(pluginId: String): File = File(secretsDir, "${PluginFileIO.safeDirName(pluginId)}.enc")
    private fun aad(pluginId: String): ByteArray = "lianxu-plugin-vault-v1:$pluginId".toByteArray(Charsets.UTF_8)

    private fun readMapLocked(pluginId: String): MutableMap<String, String> {
        val file = secretFile(pluginId)
        if (!file.exists()) return linkedMapOf()
        val encrypted = file.readBytes()
        val plain = cipher.decrypt(pluginId, encrypted, aad(pluginId))
        val obj = JSONObject(String(plain, Charsets.UTF_8))
        val out = linkedMapOf<String, String>()
        val it = obj.keys()
        while (it.hasNext()) {
            val k = it.next()
            val v = obj.optString(k)
            out[k] = v
            if (v.isNotEmpty()) Diagnostics.registerSecret(v)
        }
        return out
    }

    private fun writeMapLocked(pluginId: String, values: Map<String, String>) {
        if (values.isEmpty()) {
            secretFile(pluginId).delete()
            return
        }
        val obj = JSONObject()
        values.forEach { (k, v) -> obj.put(k, v) }
        val plain = obj.toString().toByteArray(Charsets.UTF_8)
        val enc = cipher.encrypt(pluginId, plain, aad(pluginId))
        PluginFileIO.writeAtomic(secretFile(pluginId), enc)
    }

    fun putSecret(pluginId: String, key: String, value: String) = synchronized(lock) {
        require(key.isNotBlank() && key.length <= 40) { "密钥字段名无效" }
        require(value.isNotEmpty() && value.length <= 4096) { "密钥长度须在 1..4096 字符之间" }
        Diagnostics.registerSecret(value)
        val current = readMapLocked(pluginId)
        current[key] = value
        writeMapLocked(pluginId, current)
    }

    fun getSecret(pluginId: String, key: String): String? = synchronized(lock) {
        readMapLocked(pluginId)[key]?.also { if (it.isNotEmpty()) Diagnostics.registerSecret(it) }
    }

    fun removeSecret(pluginId: String, key: String) = synchronized(lock) {
        val current = readMapLocked(pluginId)
        if (current.remove(key) != null) writeMapLocked(pluginId, current)
    }

    fun configuredKeys(pluginId: String): Set<String> = synchronized(lock) {
        readMapLocked(pluginId).keys.toSet()
    }

    fun deletePluginSecrets(pluginId: String) = synchronized(lock) {
        secretFile(pluginId).delete()
        runCatching { cipher.deleteKey(pluginId) }
        Unit
    }

    fun copyAllowedSecrets(fromScope: String, toScope: String, keys: Set<String>) = synchronized(lock) {
        if (keys.isEmpty() || fromScope == toScope) return@synchronized
        val existing = readMapLocked(fromScope)
        val filtered = existing.filterKeys { it in keys }
        if (filtered.isNotEmpty()) writeMapLocked(toScope, filtered)
    }

    fun gcOrphanSecrets(activeScopes: Set<String>) = synchronized(lock) {
        val keepStems = activeScopes.map { PluginFileIO.safeDirName(it) }.toSet()
        secretsDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".enc")) {
                val stem = f.name.removeSuffix(".enc")
                if (stem !in keepStems) f.delete()
            }
        }
        cipher.gcOrphanKeys(activeScopes)
    }
}
