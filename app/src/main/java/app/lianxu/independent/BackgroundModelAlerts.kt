package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal data class BackgroundModelAlert(
    val purpose: ModelPurpose,
    val configId: String,
    val failure: ChatFailure,
    val dismissed: Boolean = false,
    val updatedAt: Long = 0L,
)

/**
 * Transient local notices for 401/402/403/429 failures on MEMORY / REVIEW / EMBEDDING models.
 * Excluded from backups; cleared automatically on config switch, key update, probe success, or call success.
 */
internal object BackgroundModelAlerts {
    const val PREFIX = "bg-model-alert:"
    private val trackedPurposes = setOf(ModelPurpose.MEMORY, ModelPurpose.REVIEW, ModelPurpose.EMBEDDING)
    private val trackedFailures = setOf(
        ChatFailure.UNAUTHORIZED,
        ChatFailure.PAYMENT,
        ChatFailure.FORBIDDEN,
        ChatFailure.RATE_LIMIT,
    )

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun key(purpose: ModelPurpose) = PREFIX + purpose.key

    fun isTracked(purpose: ModelPurpose, failure: ChatFailure): Boolean =
        purpose in trackedPurposes && failure in trackedFailures

    fun fromHttpStatus(status: Int): ChatFailure? = when (status) {
        401 -> ChatFailure.UNAUTHORIZED
        402 -> ChatFailure.PAYMENT
        403 -> ChatFailure.FORBIDDEN
        429 -> ChatFailure.RATE_LIMIT
        else -> null
    }

    fun httpCode(failure: ChatFailure): Int = when (failure) {
        ChatFailure.UNAUTHORIZED -> 401
        ChatFailure.PAYMENT -> 402
        ChatFailure.FORBIDDEN -> 403
        ChatFailure.RATE_LIMIT -> 429
        else -> 0
    }

    fun shortLabel(failure: ChatFailure): String = when (failure) {
        ChatFailure.UNAUTHORIZED -> "密钥失效"
        ChatFailure.PAYMENT -> "余额不足"
        ChatFailure.FORBIDDEN -> "无访问权限"
        ChatFailure.RATE_LIMIT -> "额度已用完"
        else -> "请求异常"
    }

    fun purposeLabel(purpose: ModelPurpose): String = when (purpose) {
        ModelPurpose.MEMORY -> "记忆整理"
        ModelPurpose.REVIEW -> "回顾"
        ModelPurpose.EMBEDDING -> "向量模型"
        else -> "后台模型"
    }

    fun bannerText(alerts: List<BackgroundModelAlert>): String {
        val first = alerts.firstOrNull() ?: return ""
        val sameConfig = alerts.filter { it.configId == first.configId && it.failure == first.failure }
        val subject = when {
            sameConfig.size > 1 -> "后台整理或向量模型"
            first.purpose == ModelPurpose.EMBEDDING -> "向量模型"
            first.purpose == ModelPurpose.REVIEW -> "回顾模型"
            else -> "记忆整理模型"
        }
        val code = httpCode(first.failure)
        return "$subject${shortLabel(first.failure)}" + if (code > 0) "（$code）" else ""
    }

    internal fun encode(alert: BackgroundModelAlert): String = JSONObject()
        .put("purpose", alert.purpose.key)
        .put("configId", alert.configId)
        .put("failure", alert.failure.name)
        .put("dismissed", alert.dismissed)
        .put("updatedAt", alert.updatedAt)
        .toString()

    internal fun decode(raw: String): BackgroundModelAlert? = runCatching {
        val j = JSONObject(raw)
        val purpose = ModelPurpose.entries.firstOrNull { it.key == j.optString("purpose") } ?: return null
        val failure = ChatFailure.entries.firstOrNull { it.name == j.optString("failure") } ?: return null
        val configId = j.optString("configId")
        if (configId.isBlank() || !isTracked(purpose, failure)) return null
        BackgroundModelAlert(purpose, configId, failure, j.optBoolean("dismissed", false), j.optLong("updatedAt", 0L))
    }.getOrNull()

    fun record(store: Store, purpose: ModelPurpose, configId: String, failure: ChatFailure) {
        if (configId.isBlank() || !isTracked(purpose, failure)) return
        val db = store.writableDatabase
        val existing = readOne(db, purpose)
        // Preserve dismissed state for the exact same (configId, failure) so we never nag repeatedly.
        val dismissed = existing?.configId == configId && existing.failure == failure && existing.dismissed
        val alert = BackgroundModelAlert(purpose, configId, failure, dismissed, System.currentTimeMillis())
        db.insertWithOnConflict(
            "preferences",
            null,
            ContentValues().apply { put("key", key(purpose)); put("value", encode(alert)) },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        _revision.value++
    }

    fun dismiss(store: Store, configId: String, failure: ChatFailure) {
        val db = store.writableDatabase
        var changed = false
        for (purpose in trackedPurposes) {
            val alert = readOne(db, purpose) ?: continue
            if (alert.configId == configId && alert.failure == failure && !alert.dismissed) {
                db.insertWithOnConflict(
                    "preferences",
                    null,
                    ContentValues().apply { put("key", key(purpose)); put("value", encode(alert.copy(dismissed = true))) },
                    SQLiteDatabase.CONFLICT_REPLACE,
                )
                changed = true
            }
        }
        if (changed) _revision.value++
    }

    fun clearPurpose(store: Store, purpose: ModelPurpose) {
        if (purpose !in trackedPurposes) return
        val deleted = store.writableDatabase.delete("preferences", "key=?", arrayOf(key(purpose)))
        if (deleted > 0) _revision.value++
    }

    fun clearConfig(store: Store, configId: String) {
        if (configId.isBlank()) return
        val db = store.writableDatabase
        var changed = false
        for (purpose in trackedPurposes) {
            val alert = readOne(db, purpose) ?: continue
            if (alert.configId == configId) {
                db.delete("preferences", "key=?", arrayOf(key(purpose)))
                changed = true
            }
        }
        if (changed) _revision.value++
    }

    fun clearPurposeAndConfig(store: Store, purpose: ModelPurpose, configId: String) {
        val db = store.writableDatabase
        val alert = readOne(db, purpose) ?: return
        if (alert.configId == configId) {
            db.delete("preferences", "key=?", arrayOf(key(purpose)))
            _revision.value++
        }
    }

    fun list(store: Store): List<BackgroundModelAlert> = readAll(store.readableDatabase)

    fun activeBanner(store: Store): List<BackgroundModelAlert> {
        val visible = list(store).filterNot { it.dismissed }
        val first = visible.firstOrNull() ?: return emptyList()
        return visible.filter { it.configId == first.configId && it.failure == first.failure }
    }

    fun forPurpose(store: Store, purpose: ModelPurpose): BackgroundModelAlert? =
        readOne(store.readableDatabase, purpose)

    fun forPurposeMap(store: Store): Map<ModelPurpose, BackgroundModelAlert> =
        list(store).associateBy { it.purpose }

    private fun readOne(db: SQLiteDatabase, purpose: ModelPurpose): BackgroundModelAlert? =
        db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(key(purpose)))
            .use { if (it.moveToFirst()) decode(it.getString(0)) else null }

    private fun readAll(db: SQLiteDatabase): List<BackgroundModelAlert> =
        db.rawQuery("SELECT value FROM preferences WHERE key GLOB ? ORDER BY key", arrayOf("$PREFIX*")).use { c ->
            buildList {
                while (c.moveToNext()) decode(c.getString(0))?.let(this::add)
            }.sortedByDescending { it.updatedAt }
        }
}

internal class EmbeddingHttpException(val statusCode: Int, val failure: ChatFailure?) :
    RuntimeException("embedding_http_$statusCode")
