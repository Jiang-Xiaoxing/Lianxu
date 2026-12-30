package app.lianxu.independent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** Derived local semantic vector cache for learning records (L) and inner thoughts (T).
 *  Lives solely in `preferences` under [PREFIX]; never touches `memory_vectors` or `companion_vectors`. */
internal object CompanionSemanticVectors {
    const val PREFIX = "companion-semantic-v1:"
    const val MAX_ITEMS_PER_RUN = 32
    const val MAX_BATCH_ITEMS = 16
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Boolean>() // false = running, true = rerun requested

    internal data class IndexItem(val kind: String, val id: String, val text: String, val fingerprint: String)
    internal data class CachedScores(val learning: Map<String, Double> = emptyMap(), val thoughts: Map<String, Double> = emptyMap())

    fun rolePrefix(role: String): String = "$PREFIX${stableDigest(role).take(16)}:"
    fun itemKey(role: String, kind: String, itemId: String): String = "${rolePrefix(role)}$kind:${stableDigest(itemId).take(24)}"

    fun clearRole(db: SQLiteDatabase, role: String) {
        db.delete("preferences", "key GLOB ?", arrayOf(rolePrefix(role) + "*"))
    }

    fun clearAll(db: SQLiteDatabase) {
        db.delete("preferences", "key GLOB ?", arrayOf(PREFIX + "*"))
    }

    fun learningText(item: RoleLearningState): String = "${item.scope} ${item.content}".trim().take(8000)

    fun learningFingerprint(item: RoleLearningState): String = stableDigest(
        listOf(
            "L", item.id, item.kind, item.version.toString(),
            item.source.turnId.toString(), item.source.version.toString(),
            item.scope, item.content,
            item.supportingResults.sorted().joinToString(","),
        ).joinToString("\u0000"),
    )

    fun thoughtText(event: InnerEvent): String = event.line.trim().take(8000)

    fun thoughtFingerprint(event: InnerEvent): String = stableDigest(
        listOf(
            "T", event.id, event.topic.orEmpty(), event.op, event.line,
            event.evidence.sortedWith(compareBy({ it.ref.turnId }, { it.ref.version }, { it.hash }))
                .joinToString(",") { "${it.ref.turnId}@${it.ref.version}:${it.hash}" },
        ).joinToString("\u0000"),
    )

    private fun encodeVector(values: DoubleArray): String {
        val buf = ByteBuffer.allocate(values.size * 8)
        buf.asDoubleBuffer().put(values)
        return Base64.getEncoder().encodeToString(buf.array())
    }

    private fun cosine(a: DoubleArray, b: DoubleArray): Double {
        if (a.size != b.size || a.isEmpty()) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            if (!x.isFinite() || !y.isFinite()) return 0.0
            dot += x * y
            na += x * x
            nb += y * y
        }
        val denom = sqrt(na * nb)
        return if (denom <= 0.0 || !denom.isFinite()) 0.0 else (dot / denom).coerceIn(0.0, 1.0)
    }

    private fun collectItems(db: SQLiteDatabase, companion: CompanionRepository, role: String, now: Long): Pair<Long, List<IndexItem>> {
        val stateEpoch = db.rawQuery("SELECT epoch FROM companion_state WHERE role=?", arrayOf(role)).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
        val roleCtx = companion.roleContext(db, role, innerReview = true)
        val learningItems = roleCtx.learning
            .filter { item ->
                item.state != "paused" && item.state != "faded" &&
                    roleCtx.learningControls[item.id]?.let { !it.paused && !it.deleted } != false
            }
            .mapNotNull { item ->
                val text = learningText(item)
                if (text.isBlank()) null else IndexItem("L", item.id, text, learningFingerprint(item))
            }
        val thoughtItems = InnerEvents.view(db, role, InnerPurpose.CHAT, now).thoughts
            .mapNotNull { ev ->
                val text = thoughtText(ev)
                if (text.isBlank()) null else IndexItem("T", ev.id, text, thoughtFingerprint(ev))
            }
        return stateEpoch to (learningItems + thoughtItems)
    }

    private fun readSavedMeta(db: SQLiteDatabase, role: String): Map<String, Pair<String, String>> {
        val prefix = rolePrefix(role)
        return db.rawQuery("SELECT key,value FROM preferences WHERE key GLOB ?", arrayOf(prefix + "*")).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val k = c.getString(0)
                    val parsed = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                    val model = parsed.optString("model")
                    val fp = parsed.optString("fingerprint")
                    put(k, model to fp)
                }
            }
        }
    }

    fun scoreRole(
        db: SQLiteDatabase,
        role: String,
        spaceKey: String,
        queryVector: DoubleArray?,
        learning: List<RoleLearningState>,
        thoughts: List<InnerEvent>,
    ): CachedScores {
        if (queryVector == null || !MemoryVectorIndex.valid(queryVector)) return CachedScores()
        val expectedLearning = learning.associate { itemKey(role, "L", it.id) to (it.id to learningFingerprint(it)) }
        val expectedThoughts = thoughts.associate { itemKey(role, "T", it.id) to (it.id to thoughtFingerprint(it)) }
        if (expectedLearning.isEmpty() && expectedThoughts.isEmpty()) return CachedScores()
        val prefix = rolePrefix(role)
        val learnScores = mutableMapOf<String, Double>()
        val thoughtScores = mutableMapOf<String, Double>()
        db.rawQuery("SELECT key,value FROM preferences WHERE key GLOB ?", arrayOf(prefix + "*")).use { c ->
            while (c.moveToNext()) {
                val k = c.getString(0)
                val targetL = expectedLearning[k]
                val targetT = if (targetL == null) expectedThoughts[k] else null
                if (targetL == null && targetT == null) continue
                val expectedFp = targetL?.second ?: targetT!!.second
                val obj = runCatching { JSONObject(c.getString(1)) }.getOrNull() ?: continue
                if (obj.optString("model") != spaceKey) continue
                if (obj.optInt("dimension", -1) != queryVector.size) continue
                if (obj.optString("fingerprint") != expectedFp) continue
                val rawVec = obj.optString("vector")
                val vec = MemoryVectorStore.decodeVector(rawVec) ?: continue
                if (vec.size != queryVector.size) continue
                val sim = cosine(queryVector, vec)
                if (targetL != null) learnScores[targetL.first] = sim else thoughtScores[targetT!!.first] = sim
            }
        }
        return CachedScores(learnScores, thoughtScores)
    }

    fun scheduleIndex(
        appContext: Context,
        databaseName: String,
        vaultNamespace: String,
        role: String,
        clientOverride: MemoryEmbeddingClient? = null,
    ) {
        val coalesceKey = "$databaseName\u0000$role"
        if (inFlight.putIfAbsent(coalesceKey, false) != null) {
            inFlight[coalesceKey] = true
            return
        }
        val safeCtx = appContext.applicationContext
        bgScope.launch {
            try {
                while (true) {
                    inFlight[coalesceKey] = false
                    var ownedStore: Store? = null
                    try {
                        ownedStore = Store(safeCtx, databaseName)
                        val access = ModelAccess(ModelVault(safeCtx, vaultNamespace, ownedStore))
                        indexNow(ownedStore, access, clientOverride ?: HttpsMemoryEmbeddingClient(), role)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Diagnostics.failure("companion.semantic.index_skipped", e, mapOf("character" to role))
                    } finally {
                        runCatching { ownedStore?.close() }
                    }
                    if (!inFlight.replace(coalesceKey, true, false)) break
                }
            } finally {
                inFlight.remove(coalesceKey)
            }
        }
    }

    internal suspend fun indexNow(
        store: Store,
        access: ModelAccess,
        client: MemoryEmbeddingClient,
        role: String,
        maxItems: Int = MAX_ITEMS_PER_RUN,
        clock: () -> Long = AppServices.companionClock,
    ): Int {
        val credential = access.credential(ModelPurpose.EMBEDDING) ?: return 0
        val config = credential.config
        val spaceKey = embeddingSpaceKey(config)
        val limits = MemoryEmbeddingLimits.of(config)
        val repo = ProcessingRepository(store)
        val companion = CompanionRepository(store, clock)
        val now = clock()
        val (exists, stateEpoch, items, saved) = repo.read { db ->
            val ok = db.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(role)).use { it.moveToFirst() }
            if (!ok) return@read Quad(false, 0L, emptyList<IndexItem>(), emptyMap<String, Pair<String, String>>())
            val (ep, projected) = collectItems(db, companion, role, now)
            val existing = readSavedMeta(db, role)
            Quad(true, ep, projected, existing)
        }
        if (!exists) return 0
        val validKeys = items.mapTo(hashSetOf()) { itemKey(role, it.kind, it.id) }
        val staleKeys = saved.keys.filterNot { it in validKeys }
        val missing = items.filter { item ->
            val k = itemKey(role, item.kind, item.id)
            val meta = saved[k]
            (meta == null || meta.first != spaceKey || meta.second != item.fingerprint) && limits.accepts(config, item.text)
        }.take(maxItems)

        var written = 0
        val batches = if (missing.isEmpty()) emptyList() else {
            val byText = missing.groupBy { it.text }
            val uniqueTexts = byText.keys.toList()
            limits.batches(config, uniqueTexts).flatMap { it.chunked(minOf(limits.items, MAX_BATCH_ITEMS)) }
                .map { texts -> texts to texts.flatMap { byText.getValue(it) } }
        }
        for ((_, batchItems) in batches) {
            currentCoroutineContext().ensureActive()
            val activeBatch = repo.read { db ->
                val ok = db.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(role)).use { it.moveToFirst() }
                if (!ok || !access.current(ModelPurpose.EMBEDDING, credential.stamp) || embeddingSpaceKey(credential.config) != spaceKey) {
                    null
                } else {
                    val (curEpoch, curItems) = collectItems(db, companion, role, now)
                    if (curEpoch != stateEpoch) null
                    else {
                        val curByKey = curItems.associateBy { itemKey(role, it.kind, it.id) }
                        batchItems.filter { item ->
                            curByKey[itemKey(role, item.kind, item.id)]?.fingerprint == item.fingerprint
                        }
                    }
                }
            } ?: return written
            if (activeBatch.isEmpty()) continue
            val activeTexts = activeBatch.map { it.text }.distinct()
            val vectors = try {
                client.embed(credential, activeTexts, 15_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.failure("companion.semantic.embed_failed", e, mapOf("character" to role))
                return written
            }
            if (vectors.size != activeTexts.size || !vectors.all(MemoryVectorIndex::valid)) return written
            val vecByText = activeTexts.zip(vectors).toMap()
            val batchResult = repo.tx { db ->
                val ok = db.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(role)).use { it.moveToFirst() }
                if (!ok || !access.current(ModelPurpose.EMBEDDING, credential.stamp) || embeddingSpaceKey(credential.config) != spaceKey) return@tx -1
                val (curEpoch, curItems) = collectItems(db, companion, role, now)
                if (curEpoch != stateEpoch) return@tx -1
                val curByKey = curItems.associateBy { itemKey(role, it.kind, it.id) }
                var count = 0
                for (item in activeBatch) {
                    val k = itemKey(role, item.kind, item.id)
                    val latest = curByKey[k] ?: continue
                    if (latest.fingerprint != item.fingerprint) continue
                    val vec = vecByText[item.text] ?: continue
                    val payload = JSONObject()
                        .put("model", spaceKey)
                        .put("dimension", vec.size)
                        .put("fingerprint", item.fingerprint)
                        .put("vector", encodeVector(vec))
                        .toString()
                    db.insertWithOnConflict("preferences", null, ContentValues().apply {
                        put("key", k)
                        put("value", payload)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    count++
                }
                count
            }
            if (batchResult < 0) return written
            written += batchResult
        }
        if (staleKeys.isNotEmpty()) {
            repo.tx { db ->
                val ok = db.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(role)).use { it.moveToFirst() }
                if (!ok) return@tx
                val (curEpoch, curItems) = collectItems(db, companion, role, now)
                if (curEpoch != stateEpoch) return@tx
                val curValid = curItems.mapTo(hashSetOf()) { itemKey(role, it.kind, it.id) }
                for (k in staleKeys) {
                    if (k !in curValid) db.delete("preferences", "key=?", arrayOf(k))
                }
            }
        }
        return written
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
