package app.lianxu.independent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Standard OpenAI-compatible image generation service metadata (secret lives in ModelVault). */
internal data class ImageGenService(
    val id: String,
    val name: String,
    val baseUrl: String,
    val modelId: String,
    val verified: Boolean = false,
    val revision: String = "",
    val keyGen: String = "",
)

/** Per-role binding; no silent fallback to any other service or default. */
internal data class RoleImageGenBinding(
    val enabled: Boolean = false,
    val serviceId: String = "",
    val serviceRevision: String = "",
)

internal object ImageGenPrefs {
    const val SERVICES_KEY = "image-gen-services-v1"
    const val PURPOSE_SERVICE_KEY = "image-gen-purpose-v1"
    const val ROLE_PREFIX = "image-gen-role-v1:"
    const val JOB_PREFIX = "image-gen-job-v1:"
    const val DESC_PREFIX = "chat-assistant-image-desc:"
    const val SOURCE_PREFIX = "chat-assistant-image-source:"
    const val VAULT_NAMESPACE = "image-gen"

    fun roleKey(friendId: String) = ROLE_PREFIX + friendId
    fun jobKey(jobId: String) = JOB_PREFIX + jobId
    fun descKey(messageId: Long) = DESC_PREFIX + messageId
    fun sourceKey(messageId: Long) = SOURCE_PREFIX + messageId

    fun readSource(db: SQLiteDatabase, messageId: Long): Pair<Long, Long>? {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(sourceKey(messageId)))
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
        if (raw.isBlank()) return null
        val parts = raw.split(':')
        if (parts.size != 2) return null
        val userId = parts[0].toLongOrNull() ?: return null
        val rev = parts[1].toLongOrNull() ?: return null
        return userId to rev
    }

    fun writeSource(db: SQLiteDatabase, messageId: Long, sourceUserMessageId: Long, sourceRevision: Long) {
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", sourceKey(messageId))
                put("value", "$sourceUserMessageId:$sourceRevision")
            },
        )
    }

    fun readSelectedServiceIdRaw(db: SQLiteDatabase): String? =
        db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(PURPOSE_SERVICE_KEY))
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else null }

    fun writeSelectedServiceId(db: SQLiteDatabase, serviceId: String) {
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", PURPOSE_SERVICE_KEY)
                put("value", serviceId.trim())
            },
        )
    }

    /** Effective global selected service ID; falls back to a valid legacy enabled role binding only before PURPOSE_SERVICE_KEY is ever written. */
    fun effectiveSelectedServiceId(db: SQLiteDatabase): String {
        val services = readServices(db)
        if (services.isEmpty()) return ""
        val validIds = services.mapTo(hashSetOf()) { it.id }
        val raw = readSelectedServiceIdRaw(db)
        if (raw != null) return raw.takeIf { it in validIds }.orEmpty()
        return db.rawQuery("SELECT value FROM preferences WHERE key LIKE ?", arrayOf("$ROLE_PREFIX%"))
            .use { c ->
                while (c.moveToNext()) {
                    val o = runCatching { JSONObject(c.getString(0)) }.getOrNull() ?: continue
                    val enabled = o.optBoolean("enabled", false)
                    val svcId = o.optString("serviceId", "")
                    if (enabled && svcId in validIds) return@use svcId
                }
                ""
            }
    }

    fun effectiveSelectedService(db: SQLiteDatabase): ImageGenService? {
        val id = effectiveSelectedServiceId(db)
        if (id.isEmpty()) return null
        return readServices(db).firstOrNull { it.id == id }
    }

    fun readDesc(db: SQLiteDatabase, messageId: Long): String =
        db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(descKey(messageId)))
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }

    fun writeDesc(db: SQLiteDatabase, messageId: Long, desc: String) {
        val clean = normalizeDesc(desc)
        if (clean.isEmpty()) {
            db.delete("preferences", "key=?", arrayOf(descKey(messageId)))
            return
        }
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", descKey(messageId))
                put("value", clean)
            },
        )
    }

    fun normalizeDesc(raw: String): String =
        raw.lineSequence().firstOrNull().orEmpty().trim().take(80)

    fun readServices(db: SQLiteDatabase): List<ImageGenService> {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(SERVICES_KEY))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").trim()
                    val name = o.optString("name", "").trim()
                    val base = o.optString("baseUrl", "").trim().trimEnd('/')
                    val model = o.optString("modelId", "").trim()
                    if (id.matches(Regex("[a-zA-Z0-9-]{1,80}")) && name.isNotEmpty() && base.isNotEmpty() && model.isNotEmpty()) {
                        add(
                            ImageGenService(
                                id = id,
                                name = name,
                                baseUrl = base,
                                modelId = model,
                                verified = o.optBoolean("verified", false),
                                revision = o.optString("revision", "").ifBlank { "1" },
                                keyGen = o.optString("keyGen", "").ifBlank { "1" },
                            ),
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun writeServices(db: SQLiteDatabase, services: List<ImageGenService>) {
        if (services.isEmpty()) {
            db.delete("preferences", "key=?", arrayOf(SERVICES_KEY))
            return
        }
        val arr = JSONArray()
        for (s in services) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("baseUrl", s.baseUrl.trimEnd('/'))
                    .put("modelId", s.modelId)
                    .put("verified", s.verified)
                    .put("revision", s.revision)
                    .put("keyGen", s.keyGen),
            )
        }
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", SERVICES_KEY)
                put("value", arr.toString())
            },
        )
    }

    fun readRoleBinding(db: SQLiteDatabase, friendId: String): RoleImageGenBinding {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(roleKey(friendId)))
            .use { if (it.moveToFirst()) it.getString(0) else null }
        if (raw.isNullOrBlank()) return RoleImageGenBinding()
        return runCatching {
            val o = JSONObject(raw)
            RoleImageGenBinding(
                enabled = o.optBoolean("enabled", false),
                serviceId = o.optString("serviceId", ""),
                serviceRevision = o.optString("serviceRevision", ""),
            )
        }.getOrDefault(RoleImageGenBinding())
    }

    fun writeRoleBinding(db: SQLiteDatabase, friendId: String, binding: RoleImageGenBinding) {
        if (!binding.enabled && binding.serviceId.isBlank()) {
            db.delete("preferences", "key=?", arrayOf(roleKey(friendId)))
            return
        }
        db.replaceOrThrow(
            "preferences",
            null,
            ContentValues().apply {
                put("key", roleKey(friendId))
                put(
                    "value",
                    JSONObject()
                        .put("enabled", binding.enabled)
                        .put("serviceId", binding.serviceId)
                        .put("serviceRevision", binding.serviceRevision)
                        .toString(),
                )
            },
        )
    }

    fun clearRole(db: SQLiteDatabase, friendId: String) {
        db.delete("preferences", "key=?", arrayOf(roleKey(friendId)))
        ImageGenJobs.deleteByRole(db, friendId)
        db.delete(
            "preferences",
            "key IN (SELECT ? || id FROM messages WHERE friend_id=?) OR key IN (SELECT ? || id FROM messages WHERE friend_id=?)",
            arrayOf(DESC_PREFIX, friendId, SOURCE_PREFIX, friendId),
        )
    }

    fun rebindRevision(binding: RoleImageGenBinding, serviceId: String, nextRevision: String): RoleImageGenBinding =
        if (binding.serviceId == serviceId) binding.copy(serviceRevision = nextRevision) else binding

    fun updateServiceBindingRevision(db: SQLiteDatabase, serviceId: String, nextRevision: String) {
        val updates = db.rawQuery("SELECT key, value FROM preferences WHERE key LIKE ?", arrayOf("$ROLE_PREFIX%"))
            .use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val key = c.getString(0)
                        val parsed = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                        if (parsed.optString("serviceId") == serviceId) {
                            parsed.put("serviceRevision", nextRevision)
                            add(key to parsed.toString())
                        }
                    }
                }
            }
        updates.forEach { (key, value) ->
            db.replaceOrThrow(
                "preferences",
                null,
                ContentValues().apply {
                    put("key", key)
                    put("value", value)
                },
            )
        }
    }

    fun clearServiceBindings(db: SQLiteDatabase, serviceId: String) {
        val keys = db.rawQuery("SELECT key, value FROM preferences WHERE key LIKE ?", arrayOf("$ROLE_PREFIX%"))
            .use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val parsed = runCatching { JSONObject(c.getString(1)) }.getOrNull()
                        if (parsed?.optString("serviceId") == serviceId) add(c.getString(0))
                    }
                }
            }
        keys.forEach { db.delete("preferences", "key=?", arrayOf(it)) }
    }
}

/** Resolved active configuration verified for one role turn or background job. */
internal data class ResolvedImageGen(
    val service: ImageGenService,
    val binding: RoleImageGenBinding,
    val secret: String,
)

/** Manages multiple OpenAI-compatible image-generation services and per-role bindings. */
internal class ImageGenAccount(
    private val context: Context,
    private val store: Store,
    private val namespace: String = ImageGenPrefs.VAULT_NAMESPACE,
) {
    private val vault get() = ModelVault(context.applicationContext, namespace, store)

    fun listServices(): List<ImageGenService> = AppMutationGate.read {
        ImageGenPrefs.readServices(store.readableDatabase)
    }

    fun service(id: String): ImageGenService? = listServices().firstOrNull { it.id == id }

    fun secret(id: String): String = AppMutationGate.read {
        runCatching { vault.secret(id) }.getOrDefault("")
    }

    fun roleBinding(friendId: String): RoleImageGenBinding = AppMutationGate.read {
        ImageGenPrefs.readRoleBinding(store.readableDatabase, friendId)
    }

    fun selectedServiceId(): String = AppMutationGate.read {
        ImageGenPrefs.effectiveSelectedServiceId(store.readableDatabase)
    }

    fun selectedService(): ImageGenService? = AppMutationGate.read {
        ImageGenPrefs.effectiveSelectedService(store.readableDatabase)
    }

    fun setSelectedService(serviceId: String): String = AppMutationGate.write {
        val db = store.writableDatabase
        val prev = ImageGenPrefs.effectiveSelectedServiceId(db)
        val clean = serviceId.trim()
        if (clean.isEmpty()) {
            db.beginTransaction()
            try {
                ImageGenPrefs.writeSelectedServiceId(db, "")
                ImageGenJobs.invalidateAll(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return@write prev
        }
        ImageGenPrefs.readServices(db).firstOrNull { it.id == clean }
            ?: throw IllegalArgumentException("所选画图服务已不存在")
        db.beginTransaction()
        try {
            ImageGenPrefs.writeSelectedServiceId(db, clean)
            if (prev.isNotEmpty() && prev != clean) ImageGenJobs.invalidateByService(db, prev)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        prev
    }

    /** Returns non-null strictly when role enabled image gen and global selected service + key are intact. */
    fun resolveForRole(friendId: String): ResolvedImageGen? = AppMutationGate.read {
        val db = store.readableDatabase
        val binding = ImageGenPrefs.readRoleBinding(db, friendId)
        if (!binding.enabled) return@read null
        val svc = ImageGenPrefs.effectiveSelectedService(db) ?: return@read null
        val key = runCatching { vault.secret(svc.id) }.getOrDefault("")
        if (key.isBlank()) return@read null
        ResolvedImageGen(svc, binding.copy(serviceId = svc.id, serviceRevision = svc.revision), key)
    }

    /** Saves or updates a service; returns (savedService, changedEndpointOrModelOrKey). */
    fun saveService(
        id: String?,
        name: String,
        baseUrl: String,
        modelId: String,
        enteredKey: String,
        verified: Boolean? = null,
    ): Pair<ImageGenService, Boolean> = AppMutationGate.write {
        val cleanName = name.trim()
        val cleanBase = baseUrl.trim().trimEnd('/')
        val cleanModel = modelId.trim()
        val svcId = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val db = store.writableDatabase
        val existingList = ImageGenPrefs.readServices(db)
        val old = existingList.firstOrNull { it.id == svcId }
        val oldKey = if (old != null) runCatching { vault.secret(svcId) }.getOrDefault("") else ""
        val finalKey = enteredKey.trim().ifEmpty { oldKey }
        val validationError = ConfigRules.validate(cleanName, cleanBase, cleanModel, finalKey)
        require(validationError == null) { validationError ?: "配置无效" }
        Diagnostics.registerSecret(finalKey)

        val keyChanged = old == null || oldKey != finalKey
        val endpointOrModelChanged = old == null || old.baseUrl != cleanBase || old.modelId != cleanModel
        val materialChanged = keyChanged || endpointOrModelChanged
        val nextRevision = if (materialChanged) UUID.randomUUID().toString() else old!!.revision
        val nextKeyGen = if (keyChanged) UUID.randomUUID().toString() else old!!.keyGen
        val nextVerified = verified ?: if (materialChanged) false else old!!.verified

        val cfg = ModelConfig(
            id = svcId,
            name = cleanName,
            providerId = "custom",
            baseUrl = cleanBase,
            modelId = cleanModel,
            contextTokens = 16384,
            outputTokens = 1024,
        )
        vault.save(cfg, finalKey)

        val saved = ImageGenService(
            id = svcId,
            name = cleanName,
            baseUrl = cleanBase,
            modelId = cleanModel,
            verified = nextVerified,
            revision = nextRevision,
            keyGen = nextKeyGen,
        )
        val nextList = existingList.filterNot { it.id == svcId } + saved
        db.beginTransaction()
        try {
            ImageGenPrefs.writeServices(db, nextList)
            if (materialChanged && old != null) {
                ImageGenJobs.invalidateByService(db, svcId)
                ImageGenPrefs.updateServiceBindingRevision(db, svcId, nextRevision)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        saved to (materialChanged && old != null)
    }

    fun markVerified(id: String, ok: Boolean) = AppMutationGate.write {
        val db = store.writableDatabase
        val list = ImageGenPrefs.readServices(db)
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return@write
        val updated = list.toMutableList().apply { set(idx, list[idx].copy(verified = ok)) }
        ImageGenPrefs.writeServices(db, updated)
    }

    fun deleteService(id: String) = AppMutationGate.write {
        val db = store.writableDatabase
        db.beginTransaction()
        try {
            val selectedNow = ImageGenPrefs.effectiveSelectedServiceId(db)
            ImageGenJobs.invalidateByService(db, id)
            ImageGenPrefs.clearServiceBindings(db, id)
            if (selectedNow == id) ImageGenPrefs.writeSelectedServiceId(db, "")
            ImageGenPrefs.writeServices(db, ImageGenPrefs.readServices(db).filterNot { it.id == id })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        runCatching { vault.delete(id) }
    }

    fun setRoleEnabled(friendId: String, enabled: Boolean) = AppMutationGate.write {
        val db = store.writableDatabase
        val current = ImageGenPrefs.readRoleBinding(db, friendId)
        val activeSvc = ImageGenPrefs.effectiveSelectedService(db)
        val next = if (enabled && activeSvc != null) {
            current.copy(enabled = true, serviceId = activeSvc.id, serviceRevision = activeSvc.revision)
        } else {
            current.copy(enabled = enabled)
        }
        ImageGenPrefs.writeRoleBinding(db, friendId, next)
        if (!enabled) ImageGenJobs.invalidateByRole(db, friendId)
    }

    fun setRoleBinding(friendId: String, enabled: Boolean, serviceId: String) = AppMutationGate.write {
        val db = store.writableDatabase
        if (serviceId.isBlank()) {
            require(!enabled) { "请先选择画图服务" }
            ImageGenPrefs.writeRoleBinding(db, friendId, RoleImageGenBinding(enabled = false))
            ImageGenJobs.invalidateByRole(db, friendId)
            return@write
        }
        val svc = ImageGenPrefs.readServices(db).firstOrNull { it.id == serviceId }
            ?: throw IllegalArgumentException("所选画图服务已不存在")
        ImageGenPrefs.writeRoleBinding(
            db,
            friendId,
            RoleImageGenBinding(enabled = enabled, serviceId = svc.id, serviceRevision = svc.revision),
        )
        if (!enabled) ImageGenJobs.invalidateByRole(db, friendId)
    }

    fun clearAll() = AppMutationGate.write {
        val db = store.writableDatabase
        val existing = ImageGenPrefs.readServices(db)
        existing.forEach { runCatching { vault.delete(it.id) } }
        db.delete(
            "preferences",
            "key=? OR key=? OR key LIKE ? OR key LIKE ? OR key LIKE ?",
            arrayOf(
                ImageGenPrefs.SERVICES_KEY,
                ImageGenPrefs.PURPOSE_SERVICE_KEY,
                "${ImageGenPrefs.ROLE_PREFIX}%",
                "${ImageGenPrefs.JOB_PREFIX}%",
                "${ImageGenPrefs.SOURCE_PREFIX}%",
            ),
        )
    }
}
