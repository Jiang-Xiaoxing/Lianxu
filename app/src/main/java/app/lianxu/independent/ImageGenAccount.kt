package app.lianxu.independent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Explicit API key intent for saving/updating an image-generation service. */
internal enum class ImageGenKeyAction { KEEP, REPLACE, CLEAR, NONE }

/** Explicit secret read outcome: prevents silently downgrading decrypt failures to anonymous requests. */
internal sealed interface ImageGenSecretState {
    data class Key(val value: String) : ImageGenSecretState
    data object Keyless : ImageGenSecretState
    data object Unavailable : ImageGenSecretState
}

/** Open image-generation service metadata (API key lives encrypted under keySlot in ModelVault). */
internal data class ImageGenService(
    val id: String,
    val name: String,
    val baseUrl: String,
    val modelId: String,
    val verified: Boolean = false,
    val revision: String = "",
    val keyGen: String = "",
    val refMode: String = REF_MODE_AUTO,
    val hasKey: Boolean = true,
    val keySlot: String = "",
    val legacyEndpoint: Boolean = false,
) {
    fun vaultId(): String = keySlot.ifBlank { id }

    companion object {
        const val REF_MODE_AUTO = "auto"
        const val REF_MODE_JSON = "json"
        const val REF_MODE_MULTIPART = "multipart"
        val VALID_REF_MODES = setOf(REF_MODE_AUTO, REF_MODE_JSON, REF_MODE_MULTIPART)
        fun normalizeRefMode(raw: String?): String {
            val clean = raw?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
            return if (clean in VALID_REF_MODES) clean else REF_MODE_AUTO
        }
    }
}

/** Per-role binding and default generation settings; preserved across toggle/service changes. */
internal data class RoleImageGenBinding(
    val enabled: Boolean = false,
    val serviceId: String = "",
    val serviceRevision: String = "",
    val size: String = "",
    val count: Int = 1,
    val refImageIds: List<String> = emptyList(),
)

/** Role-scoped local reference image storage under filesDir/image_gen_refs/<friendId>/<uuid>.jpg. */
internal object ImageGenRefFiles {
    const val ROOT_DIR = "image_gen_refs"
    const val MAX_REFS = 3
    const val MAX_LONG_EDGE = 1024
    const val MAX_FILE_BYTES = 1024 * 1024
    private val ID_REGEX = Regex("^[a-f0-9-]{36}$")
    private val FRIEND_REGEX = Regex("^[a-zA-Z0-9_-]{1,120}$")

    fun validId(id: String): Boolean = ID_REGEX.matches(id)
    private fun safeFriendDir(context: Context, friendId: String): File? {
        if (!FRIEND_REGEX.matches(friendId)) return null
        return File(File(context.filesDir, ROOT_DIR), friendId)
    }

    fun fileFor(context: Context, friendId: String, refId: String): File? {
        if (!validId(refId)) return null
        val dir = safeFriendDir(context, friendId) ?: return null
        return File(dir, "$refId.jpg")
    }

    fun saveFromStream(context: Context, friendId: String, open: () -> InputStream): String {
        val dir = safeFriendDir(context, friendId) ?: throw IllegalArgumentException("角色标识无效")
        dir.mkdirs()
        val prepared = WholeImageDelivery.prepareTemporary(dir, open)
        val id = UUID.randomUUID().toString()
        val target = File(dir, "$id.jpg")
        try {
            val info = ChatImages.inspect(ImageSource(prepared.file))
            var bmp = ImagePixels.oriented(
                android.graphics.BitmapFactory.decodeFile(
                    prepared.file.path,
                    android.graphics.BitmapFactory.Options().apply {
                        inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
                    },
                ) ?: error("无法读取参考图"),
                info.orientation,
            )
            try {
                val edge = maxOf(bmp.width, bmp.height)
                if (edge > MAX_LONG_EDGE) {
                    val scale = MAX_LONG_EDGE.toFloat() / edge.toFloat()
                    val w = maxOf(1, (bmp.width * scale).toInt())
                    val h = maxOf(1, (bmp.height * scale).toInt())
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true)
                    if (scaled !== bmp) bmp.recycle()
                    bmp = scaled
                }
                var quality = 88
                while (true) {
                    target.outputStream().use { out ->
                        check(bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)) { "参考图压缩失败" }
                    }
                    if (target.length() <= MAX_FILE_BYTES) break
                    if (quality > 60) {
                        quality -= 8
                        continue
                    }
                    val scale = kotlin.math.sqrt(MAX_FILE_BYTES.toDouble() / target.length().toDouble()).toFloat() * 0.9f
                    if (bmp.width <= 64 && bmp.height <= 64) error("参考图超过 1 MB 上限")
                    val w = maxOf(1, (bmp.width * scale).toInt())
                    val h = maxOf(1, (bmp.height * scale).toInt())
                    val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true)
                    if (scaled !== bmp) bmp.recycle()
                    bmp = scaled
                    quality = 86
                }
            } finally {
                bmp.recycle()
            }
            require(target.length() in 1L..MAX_FILE_BYTES.toLong()) { "参考图超过 1 MB 上限" }
            return id
        } catch (e: Throwable) {
            runCatching { target.delete() }
            throw e
        } finally {
            runCatching { prepared.file.delete() }
        }
    }

    fun loadInputs(context: Context, friendId: String, refIds: List<String>): List<ImageGenRefInput>? {
        val result = mutableListOf<ImageGenRefInput>()
        for (refId in refIds) {
            val f = fileFor(context, friendId, refId) ?: return null
            if (!f.isFile || f.length() !in 1L..MAX_FILE_BYTES.toLong()) return null
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
            if (bytes.isEmpty() || bytes.size > MAX_FILE_BYTES) return null
            result += ImageGenRefInput("image/jpeg", bytes, "$refId.jpg")
        }
        return result
    }

    fun pruneOrphans(context: Context, friendId: String, keepIds: Collection<String>) {
        val dir = safeFriendDir(context, friendId) ?: return
        if (!dir.isDirectory) return
        val keep = keepIds.toSet()
        dir.listFiles().orEmpty().forEach { f ->
            if (f.isFile && f.extension == "jpg") {
                val id = f.nameWithoutExtension
                if (id !in keep) runCatching { f.delete() }
            }
        }
        if (dir.listFiles().isNullOrEmpty()) runCatching { dir.delete() }
    }

    fun clearRole(context: Context, friendId: String) {
        val dir = safeFriendDir(context, friendId) ?: return
        runCatching { dir.deleteRecursively() }
    }

    fun clearAll(context: Context) {
        val root = File(context.filesDir, ROOT_DIR)
        runCatching { root.deleteRecursively() }
    }
}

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
                                refMode = ImageGenService.normalizeRefMode(o.optString("refMode", ImageGenService.REF_MODE_AUTO)),
                                hasKey = if (o.has("hasKey")) o.optBoolean("hasKey", true) else true,
                                keySlot = o.optString("keySlot", ""),
                                legacyEndpoint = if (o.has("legacyEndpoint")) o.optBoolean("legacyEndpoint", false) else true,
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
                    .put("keyGen", s.keyGen)
                    .put("refMode", ImageGenService.normalizeRefMode(s.refMode))
                    .put("hasKey", s.hasKey)
                    .put("keySlot", s.keySlot)
                    .put("legacyEndpoint", s.legacyEndpoint),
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
            val refsArr = o.optJSONArray("refImageIds")
            val refs = buildList {
                if (refsArr != null) {
                    for (i in 0 until refsArr.length()) {
                        val id = refsArr.optString(i, "").trim()
                        if (ImageGenRefFiles.validId(id) && id !in this) add(id)
                        if (size >= ImageGenRefFiles.MAX_REFS) break
                    }
                }
            }
            RoleImageGenBinding(
                enabled = o.optBoolean("enabled", false),
                serviceId = o.optString("serviceId", ""),
                serviceRevision = o.optString("serviceRevision", ""),
                size = o.optString("size", "").trim().take(40),
                count = o.optInt("count", 1).coerceIn(1, 4),
                refImageIds = refs,
            )
        }.getOrDefault(RoleImageGenBinding())
    }

    fun writeRoleBinding(db: SQLiteDatabase, friendId: String, binding: RoleImageGenBinding) {
        val cleanSize = binding.size.trim().take(40)
        val cleanCount = binding.count.coerceIn(1, 4)
        val cleanRefs = binding.refImageIds.filter(ImageGenRefFiles::validId).distinct().take(ImageGenRefFiles.MAX_REFS)
        if (!binding.enabled && binding.serviceId.isBlank() && cleanSize.isEmpty() && cleanCount == 1 && cleanRefs.isEmpty()) {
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
                        .put("size", cleanSize)
                        .put("count", cleanCount)
                        .put("refImageIds", JSONArray(cleanRefs))
                        .toString(),
                )
            },
        )
    }

    /** Clears role binding, jobs, and standalone desc/source prefs; optionally preserves source prefs on pure persona overwrite. */
    fun clearRole(db: SQLiteDatabase, friendId: String, clearMessageSources: Boolean = true) {
        db.delete("preferences", "key=?", arrayOf(roleKey(friendId)))
        ImageGenJobs.deleteByRole(db, friendId)
        if (clearMessageSources) {
            db.delete(
                "preferences",
                "key IN (SELECT ? || id FROM messages WHERE friend_id=?) OR key IN (SELECT ? || id FROM messages WHERE friend_id=?)",
                arrayOf(DESC_PREFIX, friendId, SOURCE_PREFIX, friendId),
            )
        }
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

    /** Detaches deleted service from role bindings while preserving role size/count/refImageIds. */
    fun clearServiceBindings(db: SQLiteDatabase, serviceId: String) {
        val updates = db.rawQuery("SELECT key, value FROM preferences WHERE key LIKE ?", arrayOf("$ROLE_PREFIX%"))
            .use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val key = c.getString(0)
                        val parsed = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                        if (parsed.optString("serviceId") == serviceId) {
                            val friendId = key.removePrefix(ROLE_PREFIX)
                            add(friendId to readRoleBinding(db, friendId).copy(serviceId = "", serviceRevision = ""))
                        }
                    }
                }
            }
        updates.forEach { (friendId, binding) -> writeRoleBinding(db, friendId, binding) }
    }
}

/** Resolved active configuration verified for one role turn or background job. */
internal data class ResolvedImageGen(
    val service: ImageGenService,
    val binding: RoleImageGenBinding,
    val secret: String,
)

/** Manages multiple open image-generation services, explicit key slots, and per-role bindings/refs. */
internal class ImageGenAccount(
    private val context: Context,
    private val store: Store,
    private val namespace: String = ImageGenPrefs.VAULT_NAMESPACE,
    private val secretReader: ((String) -> String)? = null,
    private val secretWriter: ((ModelConfig, String) -> Unit)? = null,
    private val secretDeleter: ((String) -> Unit)? = null,
) {
    private val vault get() = ModelVault(context.applicationContext, namespace, store)

    private fun readVault(slotId: String): String = secretReader?.invoke(slotId) ?: vault.secret(slotId)
    private fun writeVault(cfg: ModelConfig, key: String) {
        if (secretWriter != null) secretWriter.invoke(cfg, key) else vault.save(cfg, key)
    }
    private fun deleteVault(slotId: String) {
        if (secretDeleter != null) secretDeleter.invoke(slotId) else runCatching { vault.delete(slotId) }
    }

    fun listServices(): List<ImageGenService> = AppMutationGate.read {
        ImageGenPrefs.readServices(store.readableDatabase)
    }

    fun service(id: String): ImageGenService? = listServices().firstOrNull { it.id == id }

    fun secretState(service: ImageGenService): ImageGenSecretState = AppMutationGate.read {
        if (!service.hasKey) return@read ImageGenSecretState.Keyless
        try {
            val raw = readVault(service.vaultId())
            if (raw.isBlank()) ImageGenSecretState.Unavailable
            else ImageGenSecretState.Key(raw)
        } catch (_: Exception) {
            ImageGenSecretState.Unavailable
        }
    }

    /** Atomically matches exact (serviceId, revision, keyGen) and reads its credential under one AppMutationGate lock. */
    fun secretForExact(serviceId: String, serviceRevision: String, keyGen: String): Pair<ImageGenService, String>? = AppMutationGate.read {
        val svc = ImageGenPrefs.readServices(store.readableDatabase).firstOrNull {
            it.id == serviceId && it.revision == serviceRevision && it.keyGen == keyGen
        } ?: return@read null
        val key = when (val st = secretState(svc)) {
            is ImageGenSecretState.Key -> st.value
            is ImageGenSecretState.Keyless -> ""
            is ImageGenSecretState.Unavailable -> return@read null
        }
        svc to key
    }

    fun secret(id: String): String = AppMutationGate.read {
        val svc = ImageGenPrefs.readServices(store.readableDatabase).firstOrNull { it.id == id } ?: return@read ""
        when (val st = secretState(svc)) {
            is ImageGenSecretState.Key -> st.value
            else -> ""
        }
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

    /** Returns non-null when role enabled image gen and global selected service is intact (keyless allowed; decrypt fail blocked). */
    fun resolveForRole(friendId: String): ResolvedImageGen? = AppMutationGate.read {
        val db = store.readableDatabase
        val binding = ImageGenPrefs.readRoleBinding(db, friendId)
        if (!binding.enabled) return@read null
        val svc = ImageGenPrefs.effectiveSelectedService(db) ?: return@read null
        val key = when (val st = secretState(svc)) {
            is ImageGenSecretState.Key -> st.value
            is ImageGenSecretState.Keyless -> ""
            is ImageGenSecretState.Unavailable -> return@read null
        }
        ResolvedImageGen(svc, binding.copy(serviceId = svc.id, serviceRevision = svc.revision), key)
    }

    fun isServiceReady(svc: ImageGenService?): Boolean {
        if (svc == null) return false
        return secretState(svc) !is ImageGenSecretState.Unavailable
    }

    /** Saves or updates a service with explicit 4-state key semantics and atomic keySlot swap. */
    fun saveService(
        id: String?,
        name: String,
        baseUrl: String,
        modelId: String,
        enteredKey: String,
        verified: Boolean? = null,
        refMode: String = ImageGenService.REF_MODE_AUTO,
        keyAction: ImageGenKeyAction? = null,
    ): Pair<ImageGenService, Boolean> = AppMutationGate.write {
        val cleanName = name.trim()
        val cleanBase = baseUrl.trim().trimEnd('/')
        val cleanModel = modelId.trim()
        val cleanRefMode = ImageGenService.normalizeRefMode(refMode)
        val trimmedKey = enteredKey.trim()
        require(cleanName.isNotEmpty()) { "请输入服务名称。" }
        require(cleanName.length <= 40) { "服务名称不能超过 40 字。" }
        ImageGenClient.urlError(cleanBase)?.let { throw IllegalArgumentException(it) }
        require(cleanModel.isNotEmpty()) { "请输入模型 ID。" }
        require(cleanModel.length <= 160) { "模型 ID 过长。" }

        val svcId = id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val db = store.writableDatabase
        val existingList = ImageGenPrefs.readServices(db)
        val old = existingList.firstOrNull { it.id == svcId }
        val action = keyAction ?: when {
            old == null -> if (trimmedKey.isNotEmpty()) ImageGenKeyAction.REPLACE else ImageGenKeyAction.NONE
            trimmedKey.isNotEmpty() -> ImageGenKeyAction.REPLACE
            old.hasKey -> ImageGenKeyAction.KEEP
            else -> ImageGenKeyAction.NONE
        }

        val originChanged = old != null && !ImageGenClient.sameOrigin(old.baseUrl, cleanBase)
        val nextHasKey: Boolean
        val nextKeySlot: String
        val finalKey: String
        val oldSlotToDelete: String?

        when (action) {
            ImageGenKeyAction.NONE -> {
                nextHasKey = false
                nextKeySlot = ""
                finalKey = ""
                oldSlotToDelete = old?.takeIf { it.hasKey }?.vaultId()
            }
            ImageGenKeyAction.CLEAR -> {
                nextHasKey = false
                nextKeySlot = ""
                finalKey = ""
                oldSlotToDelete = old?.takeIf { it.hasKey }?.vaultId()
            }
            ImageGenKeyAction.KEEP -> {
                require(old != null) { "未找到原画图服务。" }
                if (!old.hasKey) {
                    nextHasKey = false
                    nextKeySlot = ""
                    finalKey = ""
                    oldSlotToDelete = null
                } else {
                    if (originChanged) {
                        throw IllegalArgumentException("服务地址已变更，请重新填写 API Key 或清除密钥。")
                    }
                    val existingState = secretState(old)
                    if (existingState !is ImageGenSecretState.Key) {
                        throw IllegalArgumentException("原 API Key 无法读取，请重新填写或清除密钥。")
                    }
                    nextHasKey = true
                    nextKeySlot = old.vaultId()
                    finalKey = existingState.value
                    oldSlotToDelete = null
                }
            }
            ImageGenKeyAction.REPLACE -> {
                require(trimmedKey.isNotEmpty()) { "请输入 API Key。" }
                require(trimmedKey.length <= 4096 && trimmedKey.none { it.isWhitespace() || it.code < 32 }) { "API Key 格式无效。" }
                nextHasKey = true
                nextKeySlot = UUID.randomUUID().toString()
                finalKey = trimmedKey
                oldSlotToDelete = old?.takeIf { it.hasKey }?.vaultId()
            }
        }

        if (finalKey.isNotEmpty()) Diagnostics.registerSecret(finalKey)

        val keyChanged = old == null ||
            old.hasKey != nextHasKey ||
            action == ImageGenKeyAction.REPLACE ||
            action == ImageGenKeyAction.CLEAR
        val nextLegacyEndpoint = old != null && old.legacyEndpoint && old.baseUrl == cleanBase
        val oldGenEndpoint = old?.let { ImageGenClient.generationEndpoint(it.baseUrl, it.legacyEndpoint) }
        val nextGenEndpoint = ImageGenClient.generationEndpoint(cleanBase, nextLegacyEndpoint)
        val endpointOrModelChanged = old == null ||
            old.baseUrl != cleanBase ||
            old.legacyEndpoint != nextLegacyEndpoint ||
            oldGenEndpoint != nextGenEndpoint ||
            old.modelId != cleanModel ||
            old.refMode != cleanRefMode
        val materialChanged = keyChanged || endpointOrModelChanged
        val nextRevision = if (materialChanged) UUID.randomUUID().toString() else old!!.revision
        val nextKeyGen = if (keyChanged) UUID.randomUUID().toString() else old!!.keyGen
        val nextVerified = verified ?: if (materialChanged) false else old!!.verified

        if (action == ImageGenKeyAction.REPLACE) {
            // Isolate ModelVault slot metadata from free image-gen URLs (query HTTPS / loopback HTTP).
            val cfg = ModelConfig(
                id = nextKeySlot,
                name = "ImageGen Slot",
                providerId = "custom",
                baseUrl = "https://image-gen.invalid",
                modelId = "slot",
                contextTokens = 16384,
                outputTokens = 1024,
            )
            writeVault(cfg, finalKey)
        }

        val saved = ImageGenService(
            id = svcId,
            name = cleanName,
            baseUrl = cleanBase,
            modelId = cleanModel,
            verified = nextVerified,
            revision = nextRevision,
            keyGen = nextKeyGen,
            refMode = cleanRefMode,
            hasKey = nextHasKey,
            keySlot = nextKeySlot,
            legacyEndpoint = nextLegacyEndpoint,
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
        } catch (e: Throwable) {
            if (action == ImageGenKeyAction.REPLACE && nextKeySlot != oldSlotToDelete) {
                runCatching { deleteVault(nextKeySlot) }
            }
            throw e
        } finally {
            db.endTransaction()
        }
        if (oldSlotToDelete != null && oldSlotToDelete != nextKeySlot) {
            runCatching { deleteVault(oldSlotToDelete) }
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
        val oldSvc = ImageGenPrefs.readServices(db).firstOrNull { it.id == id }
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
        if (oldSvc != null && oldSvc.hasKey) runCatching { deleteVault(oldSvc.vaultId()) }
        else runCatching { deleteVault(id) }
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

    fun updateRoleSettings(
        friendId: String,
        enabled: Boolean? = null,
        size: String? = null,
        count: Int? = null,
        refImageIds: List<String>? = null,
    ): RoleImageGenBinding = AppMutationGate.write {
        val db = store.writableDatabase
        val cur = ImageGenPrefs.readRoleBinding(db, friendId)
        val activeSvc = ImageGenPrefs.effectiveSelectedService(db)
        val nextEnabled = enabled ?: cur.enabled
        val next = cur.copy(
            enabled = nextEnabled,
            serviceId = if (nextEnabled && activeSvc != null) activeSvc.id else cur.serviceId,
            serviceRevision = if (nextEnabled && activeSvc != null) activeSvc.revision else cur.serviceRevision,
            size = (size ?: cur.size).trim().take(40),
            count = (count ?: cur.count).coerceIn(1, 4),
            refImageIds = (refImageIds ?: cur.refImageIds).filter(ImageGenRefFiles::validId).distinct().take(ImageGenRefFiles.MAX_REFS),
        )
        val removedRefIds = cur.refImageIds.toSet() - next.refImageIds.toSet()
        db.beginTransaction()
        try {
            ImageGenPrefs.writeRoleBinding(db, friendId, next)
            if (enabled == false) ImageGenJobs.invalidateByRole(db, friendId)
            if (removedRefIds.isNotEmpty()) ImageGenJobs.invalidateByRefIds(db, friendId, removedRefIds)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        ImageGenRefFiles.pruneOrphans(context, friendId, next.refImageIds)
        next
    }

    fun setRoleBinding(friendId: String, enabled: Boolean, serviceId: String) = AppMutationGate.write {
        val db = store.writableDatabase
        val cur = ImageGenPrefs.readRoleBinding(db, friendId)
        if (serviceId.isBlank()) {
            require(!enabled) { "请先选择画图服务" }
            ImageGenPrefs.writeRoleBinding(db, friendId, cur.copy(enabled = false, serviceId = "", serviceRevision = ""))
            ImageGenJobs.invalidateByRole(db, friendId)
            return@write
        }
        val svc = ImageGenPrefs.readServices(db).firstOrNull { it.id == serviceId }
            ?: throw IllegalArgumentException("所选画图服务已不存在")
        ImageGenPrefs.writeRoleBinding(
            db,
            friendId,
            cur.copy(enabled = enabled, serviceId = svc.id, serviceRevision = svc.revision),
        )
        if (!enabled) ImageGenJobs.invalidateByRole(db, friendId)
    }

    fun clearAll() = AppMutationGate.write {
        val db = store.writableDatabase
        val existing = ImageGenPrefs.readServices(db)
        existing.forEach { if (it.hasKey) runCatching { deleteVault(it.vaultId()) } }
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
        ImageGenRefFiles.clearAll(context)
    }
}
