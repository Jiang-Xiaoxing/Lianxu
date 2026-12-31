package app.lianxu.independent

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Per-call, read-only credential context. Never stored on the global adapter or transport. */
internal data class BilibiliAuthContext(
    val storeKey: String,
    val sessdata: String? = null,
    val state: String = "none",
    val authGen: String = "",
    val expire: suspend () -> Boolean = { false },
) {
    val active: Boolean get() = state == "active" && !sessdata.isNullOrBlank()
}

internal data class BilibiliAuthSnapshot(
    val enabled: Boolean = false,
    val present: Boolean = false,
    val state: String = "none",
    val name: String = "",
    val gen: String = "",
    val rev: String = "",
    val sessdata: String? = null,
)

internal object BilibiliAuthVault {
    private const val KEYSTORE = "AndroidKeyStore"

    fun alias(databaseName: String, keyGen: String) =
        "lianxu.bilibili.${stableDigest(databaseName)}.$keyGen"

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun getOrCreate(alias: String): SecretKey {
        val store = keyStore()
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
        }.generateKey()
    }

    fun encrypt(databaseName: String, keyGen: String, plaintext: String): String {
        val key = getOrCreate(alias(databaseName, keyGen))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val payload = cipher.iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    fun decrypt(databaseName: String, keyGen: String, encoded: String): String? = runCatching {
        val store = keyStore()
        val key = store.getKey(alias(databaseName, keyGen), null) as? SecretKey ?: return null
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        if (data.size <= 12) return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        String(cipher.doFinal(data, 12, data.size - 12), Charsets.UTF_8)
    }.getOrNull()

    fun delete(databaseName: String, keyGen: String) {
        runCatching { keyStore().deleteEntry(alias(databaseName, keyGen)) }
    }

    fun deleteAllForStore(databaseName: String) {
        val prefix = "lianxu.bilibili.${stableDigest(databaseName)}."
        runCatching {
            val store = keyStore()
            store.aliases().toList().filter { it.startsWith(prefix) }.forEach { store.deleteEntry(it) }
        }
    }
}

/**
 * One-shot linearization token shared by the QR sheet cancel path and the credential
 * write transaction. Once committed, a late cancel/ON_STOP can no longer revoke or
 * delete the newly committed key; if revoked first, the transaction refuses to commit.
 */
internal class BilibiliLoginToken {
    private val state = java.util.concurrent.atomic.AtomicInteger(0) // 0 active, 1 revoked, 2 committed

    @Synchronized fun revoke(): Boolean {
        if (state.get() != 0) return false
        state.set(1)
        return true
    }

    @Synchronized fun commitAtomically(commit: () -> Unit): Boolean {
        if (state.get() != 0) return false
        commit()
        state.set(2)
        return true
    }

    fun isRevoked(): Boolean = state.get() == 1
    fun isCommitted(): Boolean = state.get() == 2
}

internal object BilibiliSecurity {
    private val qrHosts = setOf("account.bilibili.com", "passport.bilibili.com")
    private val qrPaths = setOf("/h5/account-h5/auth/scan-web", "/h5-app/passport/login/scan")
    private val authedHost = "api.bilibili.com"
    private val authedPaths = setOf("/x/web-interface/nav", "/x/player/wbi/v2")

    fun validQrLoginUrl(raw: String): Boolean {
        if (raw.length > 2048) return false
        val url = raw.toHttpUrlOrNull() ?: return false
        if (!url.isHttps || url.port != 443 || url.host !in qrHosts) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        return url.encodedPath.trimEnd('/') in qrPaths
    }

    fun validQrKey(key: String): Boolean =
        key.length in 1..512 && key.all { it.code in 0x21..0x7E }

    fun validSessdata(value: String): Boolean =
        value.length in 1..4096 && value.all { it.code in 0x21..0x7E && it != ';' }

    fun extractSessdataFromSetCookie(headers: List<String>): String? {
        for (header in headers) {
            val first = header.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq <= 0) continue
            if (first.substring(0, eq).trim() != "SESSDATA") continue
            val value = first.substring(eq + 1).trim()
            if (validSessdata(value)) return value
        }
        return null
    }

    fun extractSessdataFromUrl(raw: String): String? {
        if (!raw.startsWith("https://", ignoreCase = true)) return null
        val query = raw.substringAfter('?', "").substringBefore('#')
        if (query.isBlank()) return null
        for (part in query.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq) == "SESSDATA") {
                val value = part.substring(eq + 1)
                if (validSessdata(value)) return value
            }
        }
        return null
    }

    /** /x/web-interface/nav returns a JSON boolean, while mocks/fixtures may use numeric 1. */
    fun isLoginTrue(data: JSONObject): Boolean = when (val value = data.opt("isLogin")) {
        is Boolean -> value
        is Number -> value.toDouble() == 1.0
        else -> false
    }

    fun sanitizeNickname(raw: String): String {
        val out = StringBuilder()
        var count = 0
        var i = 0
        while (i < raw.length && count < 40) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isISOControl(cp)) continue
            out.appendCodePoint(cp)
            count++
        }
        return out.toString().trim().take(40)
    }

    fun validAuthedUrl(url: HttpUrl): Boolean =
        url.isHttps && url.host == authedHost && url.port == 443 && url.username.isEmpty() &&
            url.password.isEmpty() && url.encodedPath in authedPaths
}

internal data class BilibiliQrCode(val url: String, val qrcodeKey: String)

internal sealed class BilibiliQrPollResult {
    data object Waiting : BilibiliQrPollResult()
    data object Scanned : BilibiliQrPollResult()
    data object Expired : BilibiliQrPollResult()
    data class Success(val sessdata: String) : BilibiliQrPollResult()
    data class Error(val code: Int, val message: String) : BilibiliQrPollResult()
}

internal sealed class BilibiliNavResult {
    data class Ok(val name: String, val imgKey: String, val subKey: String) : BilibiliNavResult()
    data object Expired : BilibiliNavResult()
    data class Failed(val message: String) : BilibiliNavResult()
}

/** Minimal read-only login flow. All messages are fixed strings: URLs/keys never enter exceptions. */
internal open class BilibiliQrClient(
    private val wire: PublicWebTransport = PublicWebTransport(),
    val pollIntervalMs: Long = 3_000L,
    val maxPolls: Int = 60,
) {
    private fun builder(url: HttpUrl): Request.Builder = Request.Builder().url(url).get()
        .header("User-Agent", "Lianxu/2.5.0-beta.4 (public read-only)")
        .header("Referer", "https://www.bilibili.com/")

    private suspend fun json(request: Request): JSONObject = wire.use(request, RequestSafety.ReadOnly) { response ->
        if (response.code in 300..399) throw IOException("B 站请求发生跳转，已拒绝")
        if (!response.isSuccessful) throw IOException("B 站服务暂时不可用")
        val bytes = PublicWebTransport.bytes(response, 64L * 1024)
        try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            throw IOException("B 站返回数据格式异常")
        }
    }

    open suspend fun generate(): BilibiliQrCode {
        val url = PublicWeb.url("https://passport.bilibili.com/x/passport-login/web/qrcode/generate")
        val obj = json(builder(url).build())
        if (obj.optInt("code", -1) != 0) throw IOException("二维码生成失败，请稍后重试")
        val data = obj.optJSONObject("data") ?: throw IOException("二维码生成失败，请稍后重试")
        val qrUrl = data.optString("url")
        val key = data.optString("qrcode_key")
        if (!BilibiliSecurity.validQrLoginUrl(qrUrl) || !BilibiliSecurity.validQrKey(key)) {
            throw IOException("二维码地址校验失败，请稍后重试")
        }
        Diagnostics.registerSecret(qrUrl)
        Diagnostics.registerSecret(key)
        return BilibiliQrCode(qrUrl, key)
    }

    open suspend fun poll(qrcodeKey: String): BilibiliQrPollResult {
        require(BilibiliSecurity.validQrKey(qrcodeKey)) { "二维码已失效，请刷新" }
        Diagnostics.registerSecret(qrcodeKey)
        val base = PublicWeb.url("https://passport.bilibili.com/x/passport-login/web/qrcode/poll")
        val url = base.newBuilder().addQueryParameter("qrcode_key", qrcodeKey).build()
        var cookieSecret: String? = null
        val obj = wire.use(builder(url).build(), RequestSafety.ReadOnly) { response ->
            if (response.code in 300..399) throw IOException("B 站请求发生跳转，已拒绝")
            if (!response.isSuccessful) throw IOException("B 站服务暂时不可用")
            cookieSecret = BilibiliSecurity.extractSessdataFromSetCookie(response.headers("Set-Cookie"))
            cookieSecret?.let { Diagnostics.registerSecret(it) }
            val bytes = PublicWebTransport.bytes(response, 64L * 1024)
            try {
                JSONObject(String(bytes, Charsets.UTF_8))
            } catch (_: Exception) {
                throw IOException("B 站返回数据格式异常")
            }
        }
        val topCode = obj.optInt("code", -1)
        if (topCode != 0) {
            return when (topCode) {
                86101 -> BilibiliQrPollResult.Waiting
                86090 -> BilibiliQrPollResult.Scanned
                86038 -> BilibiliQrPollResult.Expired
                else -> BilibiliQrPollResult.Error(topCode, "二维码状态异常，请刷新重试")
            }
        }
        val data = obj.optJSONObject("data")
        val status = data?.optInt("code", 0) ?: 0
        return when (status) {
            86101 -> BilibiliQrPollResult.Waiting
            86090 -> BilibiliQrPollResult.Scanned
            86038 -> BilibiliQrPollResult.Expired
            0 -> {
                val fromUrl = data?.optString("url")?.let(BilibiliSecurity::extractSessdataFromUrl)
                val sessdata = cookieSecret ?: fromUrl
                if (sessdata != null && BilibiliSecurity.validSessdata(sessdata)) {
                    Diagnostics.registerSecret(sessdata)
                    BilibiliQrPollResult.Success(sessdata)
                } else {
                    BilibiliQrPollResult.Error(-1, "登录响应缺少有效凭据，请刷新二维码")
                }
            }
            else -> BilibiliQrPollResult.Error(status, "二维码状态异常，请刷新重试")
        }
    }

    open suspend fun nav(sessdata: String): BilibiliNavResult {
        if (!BilibiliSecurity.validSessdata(sessdata)) return BilibiliNavResult.Failed("登录凭据格式异常，请重新扫码")
        Diagnostics.registerSecret(sessdata)
        val url = PublicWeb.url("https://api.bilibili.com/x/web-interface/nav")
        if (!BilibiliSecurity.validAuthedUrl(url)) return BilibiliNavResult.Failed("登录校验地址异常")
        val request = builder(url).header("Cookie", "SESSDATA=$sessdata").build()
        return try {
            wire.use(request, RequestSafety.ReadOnly) { response ->
                if (response.code in 300..399) throw IOException("B 站认证请求发生跳转，已拒绝")
                if (!response.isSuccessful) {
                    return@use BilibiliNavResult.Failed("B 站暂时限制了登录校验，请稍后再试")
                }
                val bytes = PublicWebTransport.bytes(response, 64L * 1024)
                val obj = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) {
                    return@use BilibiliNavResult.Failed("登录校验返回格式异常，请重新扫码")
                }
                val code = obj.optInt("code", Int.MIN_VALUE)
                if (code == -101) return@use BilibiliNavResult.Expired
                if (code != 0) return@use BilibiliNavResult.Failed("登录校验未通过，请重新扫码")
                val data = obj.optJSONObject("data")
                    ?: return@use BilibiliNavResult.Failed("登录校验未通过，请重新扫码")
                if (!BilibiliSecurity.isLoginTrue(data)) {
                    return@use BilibiliNavResult.Failed("登录状态未生效，请重新扫码")
                }
                val wbi = data.optJSONObject("wbi_img")
                val imgKey = BilibiliWbi.extractKey(wbi?.optString("img_url").orEmpty())
                val subKey = BilibiliWbi.extractKey(wbi?.optString("sub_url").orEmpty())
                BilibiliNavResult.Ok(
                    BilibiliSecurity.sanitizeNickname(data.optString("uname")),
                    imgKey,
                    subKey,
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            BilibiliNavResult.Failed("网络未连接，请稍后重试")
        }
    }

    companion object {
        @Volatile
        internal var factory: () -> BilibiliQrClient = { BilibiliQrClient() }
    }
}
