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

internal data class ExternalTool(val id:String, val name:String, val endpoint:String, val status:String, val tools:List<String>)
internal data class ToolSettings(val search:Boolean, val read:Boolean, val browser:Boolean, val provider:String,
    val keyed:Set<String>, val plugins:List<ExternalTool>)
internal data class ResearchTarget(val id:String,val label:String,val revision:String)

internal class ToolRegistry(private val store:Store) {
    private val repo = ProcessingRepository(store)

    companion object {
        // Device-local. Full restore retains this row and neither kind of backup exports it.
        const val PREF = "tool-registry-local-v1"
        @Volatile var network: ToolboxApi = ToolboxNetwork()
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
        private fun plugin(row:JSONObject):ExternalTool {
            val names = row.getJSONArray("tools")
            val status = row.getString("status").let { if(it == "connecting" && row.optString("owner") != process) "failed" else it }
            return ExternalTool(row.getString("id"),row.getString("name"),row.getString("endpoint"),status,(0 until names.length()).map(names::getString))
        }
        private fun targets(doc:JSONObject):List<ResearchTarget> = buildList {
            val provider = doc.optString("provider","bocha")
            if (doc.optBoolean("search") && doc.has("key-"+provider)) add(ResearchTarget("search","搜索公开网页（只返回摘要）",doc.optString("rev-search")+":"+if(doc.optBoolean("read")) doc.getString("rev-read") else "off"))
            if (doc.optBoolean("read")) add(ResearchTarget("read","读取指定 HTTPS 网页正文，问题栏填写网页地址",doc.getString("rev-read")))
            for (row in plugins(doc)) {
                val plugin = plugin(row)
                if (plugin.status == "connected") for(tool in plugin.tools){
                    val action = if(tool.startsWith("read")) "读取指定公开网址" else "搜索公开资料"
                    add(ResearchTarget(plugin.id+"."+tool,plugin.name+"（"+action+"）",row.getString("rev")))
                }
            }
        }
    }
    fun targets() = targets(document(store.readableDatabase))
    fun snapshot():ToolSettings {
        val doc = document(store.readableDatabase)
        return ToolSettings(doc.optBoolean("search"),doc.optBoolean("read"),doc.optBoolean("browser"),doc.optString("provider","bocha"),
            providers.filterTo(mutableSetOf()) { doc.has("key-"+it) },plugins(doc).map(::plugin))
    }

    private suspend fun <T> mutate(edit:(JSONObject)->T):T {
        val (value, cancelled) = repo.tx { db ->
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
            result to ids
        }
        ResearchRuntime.revoked(store,cancelled)
        return value
    }
    suspend fun setSwitch(id:String,enabled:Boolean) {
        require(id in setOf("search","read","browser"))
        mutate { doc -> if(doc.optBoolean(id)!=enabled){doc.put(id,enabled);doc.put("rev-"+id,newRevision())}; Unit }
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
            require(list.size<16 && list.none{it.getString("endpoint")==endpoint}){"地址已添加或插件数量已达上限"}
            val row=JSONObject().put("id",newRevision()).put("name",display).put("endpoint",endpoint)
                .put("tools",JSONArray(names)).put("status","connected").put("rev",newRevision())
            doc.put("plugins",JSONArray(list+row))
            plugin(row)
        }
    }
    private fun row(doc:JSONObject,id:String)=plugins(doc).firstOrNull{it.getString("id")==id} ?: error("工具已移除")
    suspend fun reconnect(id:String) {
        val rev=newRevision()
        val endpoint=mutate { doc->row(doc,id).run{put("status","connecting");put("rev",rev);put("owner",process); getString("endpoint")} }
        try {
            val names=network.inspectMcp(endpoint)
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
        if(enabled)reconnect(id) else mutate { doc->row(doc,id).apply{put("status","disabled");put("rev",newRevision())};Unit }
    }
    suspend fun removePlugin(id:String) { mutate{doc->doc.put("plugins",JSONArray(plugins(doc).filterNot{it.getString("id")==id}));Unit} }
    suspend fun reorderPlugins(ids:List<String>) {
        mutate { doc->val list=plugins(doc).associateBy{it.getString("id")};require(ids.size==list.size && ids.toSet()==list.keys)
            doc.put("plugins",JSONArray(ids.map(list::getValue)));Unit }
    }

    suspend fun read(target:ResearchTarget,question:String):List<ResearchEvidence> {
        val doc=repo.read { db-> document(db).also{check(target in targets(it)){"工具配置已变化"}} }
        val rows=when(target.id){
            "search" -> withContext(Dispatchers.IO) {
                val provider=doc.optString("provider","bocha")
                network.search(provider,searchKey(doc,provider),question)
            }
            "read" -> network.read(question)
            else -> { val plugin=row(doc,target.id.substringBefore('.'));network.queryMcp(plugin.getString("endpoint"),target.id.substringAfter('.'),question) }
        }
        check(repo.read { target in targets(document(it)) }){"工具配置已变化"}
        return rows
    }
}
