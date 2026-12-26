package app.lianxu.independent

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.UUID

internal data class WorldBookEntry(
    val id: String,
    val title: String,
    val keys: List<String> = emptyList(),
    val secondaryKeys: List<String> = emptyList(),
    val selective: Boolean = false,
    val constant: Boolean = false,
    val enabled: Boolean = true,
    val content: String,
    val order: Int = 0,
) {
    fun normalized(): WorldBookEntry = copy(
        id = id.trim().ifBlank { UUID.randomUUID().toString() },
        title = title.trim().take(120),
        keys = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        secondaryKeys = secondaryKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        content = content,
    )
}

internal data class WorldBook(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
    val revision: Long = 1L,
    val entries: List<WorldBookEntry> = emptyList(),
)

internal object WorldBookStore {
    const val BOOK_PREFIX = "worldbook:book:"
    const val LINKS_PREFIX = "worldbook-links:"
    const val MAX_BOOK_BYTES = 2 * 1024 * 1024
    const val MAX_TOTAL_BYTES = 8 * 1024 * 1024
    const val MAX_ENTRIES_PER_BOOK = 1000
    const val MAX_CONTENT_CHARS = 16_000
    const val MAX_NAME_CHARS = 80
    const val MAX_TITLE_CHARS = 120
    const val MAX_KEY_CHARS = 120
    const val MAX_KEYS_PER_ENTRY = 64

    fun bookKey(id: String) = BOOK_PREFIX + id
    fun linksKey(friendId: String) = LINKS_PREFIX + friendId

    fun validBookId(id: String): Boolean =
        id.isNotBlank() && id.length <= 120 && id.none { it.isWhitespace() || it == '/' || it == '\\' || it == ':' }

    fun encodeEntry(e: WorldBookEntry): JsonObject = JsonObject().apply {
        addProperty("id", e.id)
        addProperty("title", e.title)
        add("keys", JsonArray().apply { e.keys.forEach(::add) })
        if (e.secondaryKeys.isNotEmpty()) add("secondaryKeys", JsonArray().apply { e.secondaryKeys.forEach(::add) })
        if (e.selective) addProperty("selective", true)
        if (e.constant) addProperty("constant", true)
        addProperty("enabled", e.enabled)
        addProperty("content", e.content)
        if (e.order != 0) addProperty("order", e.order)
    }

    fun decodeEntry(j: JsonObject): WorldBookEntry {
        fun strList(key: String): List<String> =
            j[key]?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString } ?: emptyList()
        return WorldBookEntry(
            id = j["id"].asString,
            title = j["title"]?.takeUnless { it.isJsonNull }?.asString.orEmpty(),
            keys = strList("keys"),
            secondaryKeys = strList("secondaryKeys"),
            selective = j["selective"]?.takeUnless { it.isJsonNull }?.asBoolean ?: false,
            constant = j["constant"]?.takeUnless { it.isJsonNull }?.asBoolean ?: false,
            enabled = j["enabled"]?.takeUnless { it.isJsonNull }?.asBoolean ?: true,
            content = j["content"]?.takeUnless { it.isJsonNull }?.asString.orEmpty(),
            order = j["order"]?.takeUnless { it.isJsonNull }?.asInt ?: 0,
        )
    }

    fun encodeBook(book: WorldBook): String {
        validateBook(book)
        val json = JsonObject().apply {
            addProperty("id", book.id)
            addProperty("name", book.name.trim())
            addProperty("enabled", book.enabled)
            addProperty("updatedAt", book.updatedAt)
            addProperty("revision", book.revision)
            add("entries", JsonArray().apply { book.entries.forEach { add(encodeEntry(it)) } })
        }.toString()
        require(json.toByteArray(Charsets.UTF_8).size <= MAX_BOOK_BYTES) { "单本世界书超过 2 MB 上限" }
        return json
    }

    fun decodeBook(raw: String): WorldBook {
        val j = JsonParser.parseString(raw).asJsonObject
        val entries = j["entries"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?.map { decodeEntry(it.asJsonObject) } ?: emptyList()
        val book = WorldBook(
            id = j["id"].asString,
            name = j["name"].asString,
            enabled = j["enabled"]?.takeUnless { it.isJsonNull }?.asBoolean ?: true,
            updatedAt = j["updatedAt"]?.takeUnless { it.isJsonNull }?.asLong ?: 0L,
            revision = j["revision"]?.takeUnless { it.isJsonNull }?.asLong ?: 1L,
            entries = entries,
        )
        validateBook(book)
        return book
    }

    fun validateBook(book: WorldBook) {
        require(validBookId(book.id)) { "世界书标识无效" }
        require(book.name.trim().length in 1..MAX_NAME_CHARS) { "世界书名称须为 1–$MAX_NAME_CHARS 字" }
        require(book.revision >= 1L) { "世界书版本无效" }
        require(book.entries.size <= MAX_ENTRIES_PER_BOOK) { "单本世界书最多 $MAX_ENTRIES_PER_BOOK 条" }
        val entryIds = HashSet<String>()
        for (e in book.entries) {
            require(e.id.isNotBlank() && e.id.length <= 120 && entryIds.add(e.id)) { "词条标识无效或重复" }
            require(e.title.length <= MAX_TITLE_CHARS) { "词条标题超过 $MAX_TITLE_CHARS 字" }
            require(e.content.length <= MAX_CONTENT_CHARS) { "单条内容超过 $MAX_CONTENT_CHARS 字" }
            require(e.keys.size <= MAX_KEYS_PER_ENTRY && e.keys.all { it.length <= MAX_KEY_CHARS }) { "主关键词超出限制" }
            require(e.secondaryKeys.size <= MAX_KEYS_PER_ENTRY && e.secondaryKeys.all { it.length <= MAX_KEY_CHARS }) { "次关键词超出限制" }
        }
    }

    fun encodeLinks(ids: List<String>): String =
        JsonArray().apply { ids.map { it.trim() }.filter { validBookId(it) }.distinct().forEach(::add) }.toString()

    fun decodeLinks(raw: String): List<String> = runCatching {
        val arr = JsonParser.parseString(raw).asJsonArray
        arr.map { it.asString.trim() }.filter { validBookId(it) }.distinct()
    }.getOrDefault(emptyList())

    fun list(db: SQLiteDatabase): List<WorldBook> {
        val out = mutableListOf<WorldBook>()
        db.rawQuery(
            "SELECT key, CASE WHEN length(CAST(value AS BLOB))<262144 THEN value END FROM preferences WHERE key GLOB ? ORDER BY key",
            arrayOf("$BOOK_PREFIX*"),
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val raw = if (c.isNull(1)) preferenceText(db, key) else c.getString(1)
                if (raw != null) runCatching { decodeBook(raw) }.getOrNull()?.let(out::add)
            }
        }
        return out.sortedWith(compareByDescending<WorldBook> { it.updatedAt }.thenBy { it.name })
    }

    fun get(db: SQLiteDatabase, id: String): WorldBook? {
        if (!validBookId(id)) return null
        val key = bookKey(id)
        val raw = db.rawQuery(
            "SELECT CASE WHEN length(CAST(value AS BLOB))<262144 THEN value END FROM preferences WHERE key=?",
            arrayOf(key),
        ).use { if (it.moveToFirst()) (if (it.isNull(0)) preferenceText(db, key) else it.getString(0)) else null }
            ?: return null
        return runCatching { decodeBook(raw) }.getOrNull()
    }

    fun linkIds(db: SQLiteDatabase, friendId: String): List<String> {
        val raw = db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(linksKey(friendId)))
            .use { if (it.moveToFirst()) it.getString(0) else null } ?: return emptyList()
        return decodeLinks(raw)
    }

    fun linkedBooks(db: SQLiteDatabase, friendId: String): List<WorldBook> =
        linkIds(db, friendId).mapNotNull { get(db, it) }

    fun linkCounts(db: SQLiteDatabase): Map<String, Int> {
        val counts = HashMap<String, Int>()
        db.rawQuery("SELECT value FROM preferences WHERE key GLOB ?", arrayOf("$LINKS_PREFIX*")).use { c ->
            while (c.moveToNext()) {
                for (id in decodeLinks(c.getString(0))) counts[id] = (counts[id] ?: 0) + 1
            }
        }
        return counts
    }

    fun totalBytes(db: SQLiteDatabase): Long = db.rawQuery(
        "SELECT COALESCE(SUM(length(CAST(value AS BLOB))),0) FROM preferences WHERE key GLOB ?",
        arrayOf("$BOOK_PREFIX*"),
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun stamp(db: SQLiteDatabase, friendId: String): String {
        val ids = linkIds(db, friendId)
        if (ids.isEmpty()) return ""
        val summary = ids.joinToString("|") { id ->
            val b = get(db, id)
            if (b == null) "$id:missing" else "$id:${if (b.enabled) 1 else 0}:${b.revision}"
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(summary.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun saveBookInTx(db: SQLiteDatabase, book: WorldBook, bumpRevision: Boolean = true): WorldBook {
        val existing = get(db, book.id)
        val saved = book.copy(
            name = book.name.trim(),
            updatedAt = System.currentTimeMillis(),
            revision = if (existing == null) maxOf(1L, book.revision) else if (bumpRevision) existing.revision + 1L else existing.revision,
            entries = book.entries.map { it.normalized() },
        )
        val encoded = encodeBook(saved)
        val newBytes = encoded.toByteArray(Charsets.UTF_8).size.toLong()
        val oldBytes = existing?.let { encodeBook(it).toByteArray(Charsets.UTF_8).size.toLong() } ?: 0L
        val currentTotal = totalBytes(db)
        require(currentTotal - oldBytes + newBytes <= MAX_TOTAL_BYTES) { "世界书总大小超过 8 MB 上限" }
        val row = db.insertWithOnConflict(
            "preferences",
            null,
            ContentValues().apply { put("key", bookKey(saved.id)); put("value", encoded) },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        check(row != -1L) { "保存世界书失败" }
        return saved
    }

    fun deleteBookInTx(db: SQLiteDatabase, id: String) {
        db.delete("preferences", "key=?", arrayOf(bookKey(id)))
        val updates = mutableListOf<Pair<String, List<String>>>()
        db.rawQuery("SELECT key, value FROM preferences WHERE key GLOB ?", arrayOf("$LINKS_PREFIX*")).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val ids = decodeLinks(c.getString(1))
                if (id in ids) updates += key to ids.filterNot { it == id }
            }
        }
        for ((key, next) in updates) {
            if (next.isEmpty()) db.delete("preferences", "key=?", arrayOf(key))
            else db.insertWithOnConflict(
                "preferences",
                null,
                ContentValues().apply { put("key", key); put("value", encodeLinks(next)) },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
    }

    fun saveLinksInTx(db: SQLiteDatabase, friendId: String, bookIds: List<String>) {
        val valid = bookIds.map { it.trim() }.filter { validBookId(it) && get(db, it) != null }.distinct()
        if (valid.isEmpty()) {
            db.delete("preferences", "key=?", arrayOf(linksKey(friendId)))
        } else {
            val row = db.insertWithOnConflict(
                "preferences",
                null,
                ContentValues().apply { put("key", linksKey(friendId)); put("value", encodeLinks(valid)) },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            check(row != -1L) { "保存世界书绑定失败" }
        }
    }

    fun deleteLinksInTx(db: SQLiteDatabase, friendId: String) {
        db.delete("preferences", "key=?", arrayOf(linksKey(friendId)))
    }

    fun clearAllInTx(db: SQLiteDatabase) {
        db.delete("preferences", "key GLOB ?", arrayOf("$BOOK_PREFIX*"))
        db.delete("preferences", "key GLOB ?", arrayOf("$LINKS_PREFIX*"))
    }

    fun exportAll(db: SQLiteDatabase): JsonObject? {
        val books = list(db)
        val links = JsonObject()
        db.rawQuery("SELECT key, value FROM preferences WHERE key GLOB ? ORDER BY key", arrayOf("$LINKS_PREFIX*")).use { c ->
            while (c.moveToNext()) {
                val roleId = c.getString(0).removePrefix(LINKS_PREFIX)
                val ids = decodeLinks(c.getString(1)).filter { id -> books.any { it.id == id } }
                if (ids.isNotEmpty()) links.add(roleId, JsonArray().apply { ids.forEach(::add) })
            }
        }
        if (books.isEmpty() && links.size() == 0) return null
        return JsonObject().apply {
            add("books", JsonArray().apply { books.forEach { add(JsonParser.parseString(encodeBook(it)).asJsonObject) } })
            if (links.size() > 0) add("links", links)
        }
    }

    fun exportRole(db: SQLiteDatabase, friendId: String): JsonObject? {
        val books = linkedBooks(db, friendId)
        if (books.isEmpty()) return null
        return JsonObject().apply {
            add("books", JsonArray().apply { books.forEach { add(JsonParser.parseString(encodeBook(it)).asJsonObject) } })
            add("links", JsonObject().apply {
                add(friendId, JsonArray().apply { books.forEach { add(it.id) } })
            })
        }
    }

    fun validateBackupSection(section: JsonObject?, roleIds: Set<String>) {
        if (section == null) return
        require(section.keySet().all { it in setOf("books", "links") }) { "世界书备份字段不支持" }
        val booksArr = section["books"]?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()
        val seenIds = HashSet<String>()
        var total = 0L
        for (el in booksArr) {
            val raw = el.asJsonObject.toString()
            val bytes = raw.toByteArray(Charsets.UTF_8).size.toLong()
            require(bytes <= MAX_BOOK_BYTES) { "备份中的单本世界书超过 2 MB 上限" }
            total += bytes
            require(total <= MAX_TOTAL_BYTES) { "备份中的世界书总量超过 8 MB 上限" }
            val book = decodeBook(raw)
            require(seenIds.add(book.id)) { "备份中存在重复世界书标识" }
        }
        section["links"]?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (roleId, arrEl) ->
            require(roleId in roleIds) { "世界书链接引用了不存在的角色" }
            require(arrEl.isJsonArray) { "世界书链接格式无效" }
            val arr = arrEl.asJsonArray
            for (idEl in arr) {
                require(idEl.isJsonPrimitive && idEl.asJsonPrimitive.isString) { "世界书链接项无效" }
                require(idEl.asString in seenIds) { "世界书链接指向了包内不存在的世界书" }
            }
        }
    }

    fun restoreAllInTx(db: SQLiteDatabase, section: JsonObject?, roleIdMap: Map<String, String> = emptyMap()) {
        clearAllInTx(db)
        if (section == null) return
        val booksArr = section["books"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        var total = 0L
        for (el in booksArr) {
            val book = decodeBook(el.asJsonObject.toString())
            val encoded = encodeBook(book)
            total += encoded.toByteArray(Charsets.UTF_8).size.toLong()
            require(total <= MAX_TOTAL_BYTES) { "世界书总大小超过 8 MB 上限" }
            db.insertWithOnConflict(
                "preferences",
                null,
                ContentValues().apply { put("key", bookKey(book.id)); put("value", encoded) },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
        section["links"]?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.forEach { (oldRoleId, arrEl) ->
            val targetRoleId = if (roleIdMap.isEmpty()) oldRoleId else (roleIdMap[oldRoleId] ?: return@forEach)
            val ids = arrEl.asJsonArray.map { it.asString }
            saveLinksInTx(db, targetRoleId, ids)
        }
    }

    /**
     * Remaps all imported books to fresh UUIDs once per restore/ADD batch, preserving shared links
     * between roles inside the same package without ever overwriting existing user books.
     */
    fun prepareIdRemap(section: JsonObject?): Map<String, String> {
        val booksArr = section?.get("books")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (el in booksArr) {
            val oldId = el.asJsonObject["id"].asString
            if (oldId !in map) map[oldId] = UUID.randomUUID().toString()
        }
        return map
    }

    fun importRemappedBooksInTx(db: SQLiteDatabase, section: JsonObject?, idMap: Map<String, String>) {
        if (section == null || idMap.isEmpty()) return
        val booksArr = section["books"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        var total = totalBytes(db)
        for (el in booksArr) {
            val old = decodeBook(el.asJsonObject.toString())
            val newId = idMap[old.id] ?: continue
            val remapped = old.copy(id = newId, revision = maxOf(1L, old.revision))
            val encoded = encodeBook(remapped)
            val bytes = encoded.toByteArray(Charsets.UTF_8).size.toLong()
            total += bytes
            require(total <= MAX_TOTAL_BYTES) { "导入后世界书总大小超过 8 MB 上限" }
            val row = db.insertWithOnConflict(
                "preferences",
                null,
                ContentValues().apply { put("key", bookKey(newId)); put("value", encoded) },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
            check(row != -1L) { "写入世界书失败" }
        }
    }

    fun linkRemappedRoleInTx(
        db: SQLiteDatabase,
        section: JsonObject?,
        oldRoleId: String,
        newRoleId: String,
        idMap: Map<String, String>,
    ) {
        val arr = section?.get("links")?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get(oldRoleId)?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        val mapped = arr.mapNotNull { idMap[it.asString] }
        if (mapped.isNotEmpty()) saveLinksInTx(db, newRoleId, mapped)
    }
}

internal class WorldBookRepository(private val store: Store) {
    suspend fun list(): List<WorldBook> = withContext(Dispatchers.IO) {
        AppMutationGate.read { WorldBookStore.list(store.readableDatabase) }
    }

    suspend fun get(id: String): WorldBook? = withContext(Dispatchers.IO) {
        AppMutationGate.read { WorldBookStore.get(store.readableDatabase, id) }
    }

    suspend fun linkIds(friendId: String): List<String> = withContext(Dispatchers.IO) {
        AppMutationGate.read { WorldBookStore.linkIds(store.readableDatabase, friendId) }
    }

    suspend fun linkedBooks(friendId: String): List<WorldBook> = withContext(Dispatchers.IO) {
        AppMutationGate.read { WorldBookStore.linkedBooks(store.readableDatabase, friendId) }
    }

    suspend fun linkCounts(): Map<String, Int> = withContext(Dispatchers.IO) {
        AppMutationGate.read { WorldBookStore.linkCounts(store.readableDatabase) }
    }

    suspend fun saveBook(book: WorldBook): WorldBook = withContext(Dispatchers.IO) {
        AppMutationGate.writeData {
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                val saved = WorldBookStore.saveBookInTx(db, book)
                db.setTransactionSuccessful()
                saved
            } finally {
                db.endTransaction()
            }
        }
    }

    suspend fun toggleEntry(bookId: String, entryId: String, enabled: Boolean): WorldBook? = withContext(Dispatchers.IO) {
        AppMutationGate.writeData {
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                val current = WorldBookStore.get(db, bookId) ?: return@writeData null
                var changed = false
                val nextEntries = current.entries.map { entry ->
                    if (entry.id == entryId && entry.enabled != enabled) {
                        changed = true
                        entry.copy(enabled = enabled)
                    } else {
                        entry
                    }
                }
                val result = if (changed) {
                    WorldBookStore.saveBookInTx(db, current.copy(entries = nextEntries))
                } else {
                    current
                }
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }
    }

    suspend fun deleteBook(id: String) = withContext(Dispatchers.IO) {
        AppMutationGate.writeData {
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                WorldBookStore.deleteBookInTx(db, id)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    suspend fun saveLinks(friendId: String, bookIds: List<String>) = withContext(Dispatchers.IO) {
        AppMutationGate.writeData {
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                WorldBookStore.saveLinksInTx(db, friendId, bookIds)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    suspend fun createAndLink(name: String, friendId: String? = null): WorldBook = withContext(Dispatchers.IO) {
        AppMutationGate.writeData {
            val db = store.writableDatabase
            db.beginTransaction()
            try {
                val created = WorldBookStore.saveBookInTx(
                    db,
                    WorldBook(id = UUID.randomUUID().toString(), name = name.trim(), updatedAt = System.currentTimeMillis()),
                )
                if (!friendId.isNullOrBlank()) {
                    val current = WorldBookStore.linkIds(db, friendId)
                    WorldBookStore.saveLinksInTx(db, friendId, current + created.id)
                }
                db.setTransactionSuccessful()
                created
            } finally {
                db.endTransaction()
            }
        }
    }
}
