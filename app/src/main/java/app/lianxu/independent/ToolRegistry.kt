package app.lianxu.independent

import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ExternalTool(val id:String, val name:String, val endpoint:String, val status:String, val tools:List<String>) {
    val builtIn get() = id == ToolRegistry.BILIBILI

    fun target(tool: String, revision: String): ResearchTarget {
        val acceptsQuery = if (builtIn) tool == "bilibili_search_videos" else McpContract.acceptsQuery(tool)
        val action = when {
            !builtIn -> if (acceptsQuery) "搜索公开资料" else "读取指定公开网址"
            tool == "bilibili_get_video_info" -> "仅查询标题、简介、作者或数据时使用，不检查字幕。question 只填 BV 号或视频链接"
            tool == "bilibili_get_video_subtitles" -> "用户问字幕、视频内容或要求确认有无字幕时选此项，包含同一视频的标题与公开资料，并尝试读取公开字幕。question 只填 BV 号或视频链接"
            else -> ToolRegistry.capabilityLabel(tool)
        }
        return ResearchTarget(id+"."+tool, name+"（"+action+"）", revision, acceptsQuery)
    }
}
internal data class ToolSettings(val search:Boolean, val read:Boolean, val browser:Boolean, val provider:String,
    val keyed:Set<String>, val plugins:List<ExternalTool>, val browserMaxPages:Int=1, val browserAutoRepair:Boolean=true)
internal data class ResearchTarget(val id:String,val label:String,val revision:String,val acceptsQuery:Boolean=true) {
    fun followUpQuestion(review: String): String? = followUpQuestions(review).firstOrNull()

    fun followUpQuestions(review: String): Sequence<String> {
        if (!acceptsQuery) return emptySequence()
        return review.lineSequence().mapNotNull { line ->
            val trimmed = line.trim()
            val candidate = when {
                trimmed.startsWith("追查：") -> trimmed.removePrefix("追查：").trim()
                trimmed.startsWith("追查:") -> trimmed.removePrefix("追查:").trim()
                else -> null
            }
            candidate?.takeIf { it.length in 1..480 }
        }
    }
}

internal class ToolRegistry(private val store:Store) {
    private val repo = ProcessingRepository(store)

    companion object {
        // Device-local. Full restore retains this row and neither kind of backup exports it.
        const val PREF = "tool-registry-local-v1"
        const val BILIBILI = "bilibili"
        const val BILIBILI_BACKUP = "builtin-bilibili-v1"
        @Volatile var network: ToolboxApi = ToolboxNetwork()
        @Volatile var bilibili: BilibiliApi = BilibiliAdapter()
        fun capabilityLabel(tool: String) = when (tool) {
            "bilibili_search_videos" -> "按关键词搜索公开视频"
            "bilibili_get_video_info" -> "按 BV 号或 B 站链接读视频资料"
            "bilibili_get_video_subtitles" -> "按 BV 号或 B 站链接读公开字幕，仅限文字"
            "bilibili_get_popular" -> "查看当前热门视频"
            else -> tool
        }
        private val providers = setOf("bocha","tavily")
        private val process = UUID.randomUUID().toString()
        private fun newRevision() = UUID.randomUUID().toString()
        private fun document(db:SQLiteDatabase) = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(PREF)).use {
            if (it.moveToFirst()) JSONObject(it.getString(0)) else JSONObject()
        }
        private fun plugins(doc:JSONObject):List<JSONObject> {
            val array = doc.optJSONArray("plugins") ?: return emptyList()
            return (0 until array.length()).map { array.getJSONObject(it) }
        }
        private fun builtinRow(status: String) = JSONObject().put("id", BILIBILI)
            .put("name", "哔哩哔哩").put("endpoint", "").put("status", status)
            .put("tools", JSONArray(BilibiliAdapter.tools)).put("rev", newRevision())
        private fun clearBilibiliAuthFields(row: JSONObject): String? {
            val oldKey = row.optString("auth_key_gen").takeIf { it.isNotBlank() }
            row.remove("auth_cipher")
            row.remove("auth_key_gen")
            row.remove("auth_name")
            row.put("auth_state", "none")
            row.put("auth_gen", newRevision())
            return oldKey
        }

        /** After a committed restore: wipe all local Bilibili keys, bump rev, cancel in-flight work. */
        suspend fun purgeBilibiliAuthKeysAfterRestore(store: Store) {
            val repo = ProcessingRepository(store)
            val cancelled = repo.tx { db ->
                val doc = document(db)
                val row = plugins(doc).find { it.optString("id") == BILIBILI }
                if (row != null) {
                    clearBilibiliAuthFields(row)
                    row.put("rev", newRevision())
                    db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)", arrayOf(PREF, doc.toString()))
                }
                val ids = mutableListOf<String>()
                db.rawQuery(
                    "SELECT id FROM research_tasks WHERE backend LIKE ? AND state IN ('queued','working','ready') AND message_id IS NULL",
                    arrayOf(BILIBILI + ".%"),
                ).use { c -> while (c.moveToNext()) ids += c.getString(0) }
                for (id in ids) {
                    db.execSQL(
                        "UPDATE research_tasks SET state='cancelled',answer='已取消',evidence='[]',updated=? WHERE id=?",
                        arrayOf<Any>(System.currentTimeMillis(), id),
                    )
                }
                ids
            }
            BilibiliAuthVault.deleteAllForStore(store.databaseName)
            if (cancelled.isNotEmpty()) ResearchRuntime.revoked(store, cancelled)
        }

        // Only the installation and usage preference travel. A connection on another phone
        // says nothing about reachability on this one, so restored tools wait for a fresh probe.
        fun portableBuiltin(db: SQLiteDatabase): String? =
            plugins(document(db)).find { it.getString("id") == BILIBILI }?.let {
                if (it.getString("status") == "disabled") "disabled" else "enabled"
            }

        fun restoreBuiltin(db: SQLiteDatabase, setting: String?) {
            require(setting == null || setting in setOf("disabled", "enabled"))
            val doc = document(db)
            val previous = plugins(doc)
            val position = previous.indexOfFirst { it.getString("id") == BILIBILI }
            if (position < 0 && setting == null) return
            val rows = previous.filterNot { it.getString("id") == BILIBILI }.toMutableList()
            if (setting != null) rows.add(if (position < 0) rows.size else position,
                builtinRow(if (setting == "disabled") "disabled" else "unverified"))
            doc.put("plugins", JSONArray(rows))
            db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)", arrayOf(PREF, doc.toString()))
        }
        private fun plugin(row:JSONObject):ExternalTool {
            val names = row.getJSONArray("tools")
            val status = row.getString("status").let { if(it == "connecting" && row.optString("owner") != process) "failed" else it }
            return ExternalTool(row.getString("id"),row.getString("name"),row.getString("endpoint"),status,(0 until names.length()).map(names::getString))
        }
        // The phase 2 placeholder used "browser". Only a fresh explicit choice can enable rendering.
        private const val BROWSER = "browser-enabled-v1"
        private fun targets(doc:JSONObject):List<ResearchTarget> = buildList {
            val provider = doc.optString("provider","bocha")
            if (doc.optBoolean("search") && doc.has("key-"+provider)) add(ResearchTarget("search","搜索公开网页（只返回摘要）",doc.optString("rev-search")+":"+if(doc.optBoolean("read")) doc.getString("rev-read") else "off"))
            if (doc.optBoolean("read")) add(ResearchTarget("read","读取指定 HTTPS 网页正文，问题栏填写网页地址",doc.getString("rev-read"), acceptsQuery=false))
            if (doc.optBoolean(BROWSER)) add(ResearchTarget("browser","仅在需要浏览器渲染的公开网页使用，问题栏只填完整 HTTPS 地址",doc.getString("rev-browser"), acceptsQuery=false))
            for (row in plugins(doc)) {
                val plugin = plugin(row)
                if (plugin.status == "connected") for(tool in plugin.tools) add(plugin.target(tool, row.getString("rev")))
            }
        }
    }
    fun targets() = targets(document(store.readableDatabase))
    fun snapshot():ToolSettings {
        val doc = document(store.readableDatabase)
        return ToolSettings(doc.optBoolean("search"),doc.optBoolean("read"),doc.optBoolean(BROWSER),doc.optString("provider","bocha"),
            providers.filterTo(mutableSetOf()) { doc.has("key-"+it) },plugins(doc).map(::plugin),
            doc.optInt("browser-max-pages",1).coerceIn(1,3),doc.optBoolean("browser-auto-repair",true))
    }

    private suspend fun <T> mutate(edit:(JSONObject)->T):T {
        val (value, cancelled, revoked) = repo.tx { db ->
            val doc = document(db)
            val old = targets(doc)
            val result = edit(doc)
            val revoked = old - targets(doc).toSet()
            val ids = mutableListOf<String>()
            for(target in revoked) {
                db.rawQuery("SELECT id FROM research_tasks WHERE backend=? AND state IN ('queued','working','ready') AND message_id IS NULL",arrayOf(target.id)).use {
                    while (it.moveToNext()) ids.add(it.getString(0))
                }
                db.execSQL("UPDATE research_tasks SET state='cancelled',answer='已取消',evidence='[]',updated=? WHERE backend=? AND state IN ('queued','working','ready') AND message_id IS NULL",
                    arrayOf<Any>(System.currentTimeMillis(),target.id))
            }
            db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)",arrayOf(PREF,doc.toString()))
            Triple(result, ids, revoked.toList())
        }
        QizhiWebRevocationRegistry.revoke(revoked)
        ResearchRuntime.revoked(store,cancelled)
        return value
    }
    suspend fun setSwitch(id:String,enabled:Boolean) {
        require(id in setOf("search","read","browser"))
        val key=if(id=="browser") BROWSER else id
        mutate { doc ->
            if (id=="browser") doc.remove("browser")
            if(doc.optBoolean(key)!=enabled){doc.put(key,enabled);doc.put("rev-"+id,newRevision())}
            Unit
        }
        if (id=="browser" && !enabled) OnDemandBrowser.closeAll()
    }
    suspend fun setBrowserMaxPages(value:Int) {
        require(value in 1..3)
        mutate { it.put("browser-max-pages",value); Unit }
        OnDemandBrowser.setLimit(snapshot().browserMaxPages)
    }
    suspend fun setBrowserAutoRepair(value:Boolean) {
        mutate { it.put("browser-auto-repair",value); Unit }
    }

    // ---- Bilibili read-only B account credential lifecycle (local-only, Keystore AES-GCM) ----
    suspend fun bilibiliAuth(): BilibiliAuthSnapshot = withContext(Dispatchers.IO) {
        val doc = repo.read { document(it) }
        val row = plugins(doc).find { it.optString("id") == BILIBILI }
            ?: return@withContext BilibiliAuthSnapshot()
        val enabled = row.optString("status") != "disabled"
        val rawState = row.optString("auth_state", "none").let { if (it in setOf("none", "active", "expired")) it else "none" }
        var state = rawState
        var sessdata: String? = null
        if (rawState == "active") {
            val keyGen = row.optString("auth_key_gen")
            val cipher = row.optString("auth_cipher")
            sessdata = if (keyGen.isNotBlank() && cipher.isNotBlank())
                BilibiliAuthVault.decrypt(store.databaseName, keyGen, cipher) else null
            if (sessdata != null) Diagnostics.registerSecret(sessdata) else state = "expired"
        }
        val name = row.optString("auth_name").let(BilibiliSecurity::sanitizeNickname)
        BilibiliAuthSnapshot(
            enabled = enabled,
            present = true,
            state = state,
            name = name,
            gen = row.optString("auth_gen"),
            rev = row.optString("rev"),
            sessdata = sessdata,
        )
    }

    private fun bilibiliAuthContext(doc: JSONObject): BilibiliAuthContext {
        val row = plugins(doc).find { it.optString("id") == BILIBILI }
        val gen = row?.optString("auth_gen").orEmpty()
        val state = row?.optString("auth_state", "none") ?: "none"
        var sessdata: String? = null
        if (state == "active" && row != null) {
            val keyGen = row.optString("auth_key_gen")
            val cipher = row.optString("auth_cipher")
            if (keyGen.isNotBlank() && cipher.isNotBlank()) {
                sessdata = BilibiliAuthVault.decrypt(store.databaseName, keyGen, cipher)
                sessdata?.let { Diagnostics.registerSecret(it) }
            }
        }
        return BilibiliAuthContext(
            storeKey = store.databaseName,
            sessdata = sessdata,
            state = if (state == "active" && sessdata == null) "expired" else state,
            authGen = gen,
            expire = { markBilibiliExpired(gen) },
        )
    }

    /** Atomically marks the matching auth generation expired without touching rev or cancelling the current query. */
    private suspend fun markBilibiliExpired(expectedGen: String): Boolean {
        if (expectedGen.isBlank()) return false
        var keyGen: String? = null
        val changed = repo.tx { db ->
            val doc = document(db)
            val row = plugins(doc).find { it.optString("id") == BILIBILI } ?: return@tx false
            if (row.optString("auth_gen") != expectedGen || row.optString("auth_state") != "active") return@tx false
            keyGen = row.optString("auth_key_gen").takeIf { it.isNotBlank() }
            row.put("auth_state", "expired")
            row.remove("auth_cipher")
            row.remove("auth_name")
            db.execSQL("INSERT OR REPLACE INTO preferences(key,value) VALUES(?,?)", arrayOf(PREF, doc.toString()))
            true
        }
        if (changed) keyGen?.let { BilibiliAuthVault.delete(store.databaseName, it) }
        return changed
    }

    /** Saves only after nav succeeded; the transaction verifies auth token, plugin rev and enabled state. */
    suspend fun saveBilibiliLogin(
        expectedRev: String,
        sessdata: String,
        rawName: String,
        token: BilibiliLoginToken = BilibiliLoginToken(),
    ): Boolean {
        if (!BilibiliSecurity.validSessdata(sessdata)) return false
        if (token.isRevoked()) return false
        Diagnostics.registerSecret(sessdata)
        val name = BilibiliSecurity.sanitizeNickname(rawName).ifBlank { "B 站小号" }
        val keyGen = newRevision()
        val cipher = runCatching { BilibiliAuthVault.encrypt(store.databaseName, keyGen, sessdata) }.getOrNull()
            ?: return false
        var oldKey: String? = null
        val saved = try {
            mutate { doc ->
                check(token.commitAtomically {
                    val row = plugins(doc).find { it.optString("id") == BILIBILI }
                        ?: error("请先添加 B 站插件")
                    check(row.optString("status") != "disabled") { "B 站插件已关闭，请开启后重新扫码" }
                    check(row.optString("rev") == expectedRev) { "插件状态已变化，请重新扫码" }
                    oldKey = row.optString("auth_key_gen").takeIf { it.isNotBlank() }
                    row.put("rev", newRevision())
                    row.put("auth_gen", newRevision())
                    row.put("auth_key_gen", keyGen)
                    row.put("auth_cipher", cipher)
                    row.put("auth_name", name)
                    row.put("auth_state", "active")
                }) { "登录已取消" }
                Unit
            }
            true
        } catch (e: CancellationException) {
            if (!token.isCommitted()) BilibiliAuthVault.delete(store.databaseName, keyGen)
            throw e
        } catch (_: Exception) {
            false
        }
        if (!saved) {
            // A cancelled/aborted transaction never published the new key; a committed token that
            // still failed SQLite has no active credential either. Only a published commit keeps it.
            if (!token.isCommitted()) BilibiliAuthVault.delete(store.databaseName, keyGen)
            return false
        }
        // Only remove the replaced old key generation after the new one has committed.
        oldKey?.takeIf { it != keyGen }?.let { BilibiliAuthVault.delete(store.databaseName, it) }
        return true
    }

    /** Logout clears ciphertext/name in a transaction, rotates rev (cancelling tasks), then deletes its key. */
    suspend fun logoutBilibili() {
        var oldKey: String? = null
        mutate { doc ->
            val row = plugins(doc).find { it.optString("id") == BILIBILI }
            if (row != null) {
                oldKey = clearBilibiliAuthFields(row)
                row.put("rev", newRevision())
            }
            Unit
        }
        oldKey?.let { BilibiliAuthVault.delete(store.databaseName, it) }
    }

    private fun cipher(provider:String, value:String, encrypt:Boolean):String {
        val alias = "lianxu.search."+stableDigest(store.databaseName)+"."+provider
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = vault.getKey(alias,null) as? SecretKey ?: run {
            check(encrypt) { "请重新填写搜索密钥" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            }.generateKey()
        }
        val aes=Cipher.getInstance("AES/GCM/NoPadding")
        return if(encrypt) {
            aes.init(Cipher.ENCRYPT_MODE,key)
            Base64.encodeToString(aes.iv+aes.doFinal(value.toByteArray(Charsets.UTF_8)),Base64.NO_WRAP)
        } else {
            val data=Base64.decode(value,Base64.NO_WRAP)
            aes.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data,0,12))
            String(aes.doFinal(data,12,data.size-12),Charsets.UTF_8)
        }
    }
    suspend fun configure(provider:String,key:String?) {
        require(provider in providers)
        if(key!=null)require(key.length<=4096 && key.all{it.code in 33..126}) { "请检查搜索密钥" }
        mutate { doc ->
            if(key!=null || provider!=doc.optString("provider","bocha"))doc.put("rev-search",newRevision())
            doc.put("provider",provider)
            if(key!=null){if(key.isEmpty())doc.remove("key-"+provider) else doc.put("key-"+provider,cipher(provider,key,true))}
            Unit
        }
    }
    private fun searchKey(doc:JSONObject,provider:String):String {
        require(doc.has("key-"+provider)){"请先保存服务商密钥"}
        return cipher(provider,doc.getString("key-"+provider),false)
    }
    suspend fun testSearch():List<ResearchEvidence> {
        val (provider,secret,rev)=repo.read { db ->
            val doc=document(db);val provider=doc.optString("provider","bocha")
            Triple(provider,searchKey(doc,provider),doc.optString("rev-search"))
        }
        val result=network.search(provider,secret,"开放获取")
        check(repo.read { document(it).optString("rev-search")==rev }){"配置已变化，请重新测试"}
        return result
    }

    suspend fun addPlugin(name:String,endpoint:String):ExternalTool {
        val uri=URI(endpoint)
        require(uri.scheme=="https" && !uri.host.isNullOrBlank() && uri.userInfo==null && uri.rawQuery==null && uri.fragment==null && endpoint.length<=2048){"请填写不含凭据的 HTTPS 服务地址"}
        val display=name.trim().ifEmpty{uri.host}
        require(display.length<=60 && display.none{it.isISOControl()})
        val names=network.inspectMcp(endpoint).distinct()
        require(names.isNotEmpty()){"没有可安全使用的公开只读工具"}
        return mutate { doc ->
            val list=plugins(doc)
            require(list.count{it.getString("id")!=BILIBILI}<16 && list.none{it.getString("endpoint")==endpoint}){"地址已添加或插件数量已达上限"}
            val row=JSONObject().put("id",newRevision()).put("name",display).put("endpoint",endpoint)
                .put("tools",JSONArray(names)).put("status","connected").put("rev",newRevision())
            doc.put("plugins",JSONArray(list+row))
            plugin(row)
        }
    }
    private fun row(doc:JSONObject,id:String)=plugins(doc).firstOrNull{it.getString("id")==id} ?: error("工具已移除")
    suspend fun addBilibili(): ExternalTool {
        bilibili.probe()
        return mutate { doc ->
            val rows = plugins(doc)
            val existing = rows.find { it.getString("id") == BILIBILI }
            if (existing != null) plugin(existing) else {
                val added = builtinRow("connected")
                doc.put("plugins", JSONArray(rows + added))
                plugin(added)
            }
        }
    }
    suspend fun reconnect(id:String) {
        val rev=newRevision()
        val endpoint=mutate { doc->row(doc,id).run{put("status","connecting");put("rev",rev);put("owner",process); getString("endpoint")} }
        try {
            val names=if(id==BILIBILI){bilibili.probe(); BilibiliAdapter.tools} else network.inspectMcp(endpoint)
            require(names.isNotEmpty()){"没有可用的公开只读能力"}
            mutate { doc->row(doc,id).run{check(getString("rev")==rev);put("status","connected");put("tools",JSONArray(names.distinct()))};Unit }
        } catch(e:Exception){
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable){
                mutate { doc->plugins(doc).find{it.getString("id")==id && it.getString("rev")==rev}?.put("status","failed");Unit }
            }
            if(e is CancellationException)throw e
            throw IllegalStateException("连接失败，请检查服务地址")
        }
    }
    suspend fun enablePlugin(id:String,enabled:Boolean) {
        if(enabled)reconnect(id)
        else if(id==BILIBILI){
            var oldKey: String? = null
            mutate { doc ->
                row(doc,id).run{
                    oldKey = clearBilibiliAuthFields(this)
                    put("status","disabled")
                    put("rev",newRevision())
                }
                Unit
            }
            oldKey?.let { BilibiliAuthVault.delete(store.databaseName, it) }
        } else {
            mutate { doc->row(doc,id).apply{put("status","disabled");put("rev",newRevision())};Unit }
        }
    }
    suspend fun checkDisabledBilibili() {
        fun revision(db: SQLiteDatabase) = row(document(db), BILIBILI).run {
            check(getString("status") == "disabled")
            getString("rev")
        }
        val expected = repo.read(::revision)
        bilibili.probe()
        check(expected == repo.read(::revision)) { "插件状态已变化" }
    }
    suspend fun removePlugin(id:String) {
        var oldKey: String? = null
        mutate { doc ->
            val rows = plugins(doc)
            if (id == BILIBILI) rows.find { it.optString("id") == BILIBILI }?.let {
                oldKey = it.optString("auth_key_gen").takeIf { key -> key.isNotBlank() }
            }
            doc.put("plugins", JSONArray(rows.filterNot { it.getString("id") == id }))
            Unit
        }
        oldKey?.let { BilibiliAuthVault.delete(store.databaseName, it) }
    }
    suspend fun reorderPlugins(ids:List<String>) {
        mutate { doc->val list=plugins(doc).associateBy{it.getString("id")};require(ids.size==list.size && ids.toSet()==list.keys)
            doc.put("plugins",JSONArray(ids.map(list::getValue)));Unit }
    }

    suspend fun read(target:ResearchTarget,question:String, render:(suspend (String)->ResearchEvidence)?=null):List<ResearchEvidence> {
        val doc=repo.read { db-> document(db).also{check(target in targets(it)){"工具配置已变化"}} }
        val rows=when(target.id){
            "search" -> withContext(Dispatchers.IO) {
                val provider=doc.optString("provider","bocha")
                network.search(provider,searchKey(doc,provider),question)
            }
            "browser", "read" -> {
                suspend fun dynamic(url:String) = listOf(render?.invoke(url)
                    ?: throw BrowserReadUnavailable("网页需要动态渲染，本次未读取正文。"))
                if (target.id == "browser" && !doc.optBoolean("read")) dynamic(question)
                else try { network.read(question) } catch (shell: StaticPageNeedsBrowser) { dynamic(shell.url) }
            }
            else -> {
                val id = target.id.substringBefore('.')
                val tool = target.id.substringAfter('.')
                if (id == BILIBILI) {
                    val context = withContext(Dispatchers.IO) { bilibiliAuthContext(doc) }
                    bilibili.query(tool, question, context)
                } else {
                    network.queryMcp(row(doc,id).getString("endpoint"),tool,question)
                }
            }
        }
        check(repo.read { target in targets(document(it)) }){"工具配置已变化"}
        return rows
    }
}
