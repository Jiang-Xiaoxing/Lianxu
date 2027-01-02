package app.lianxu.independent

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class PluginChatRow(
    val id: Long,
    val mine: Boolean,
    val text: String,
    val created: Long,
    val hasImage: Boolean = false,
    val stickerLabel: String? = null,
)

internal data class PluginMemoryRow(
    val id: String,
    val category: String,
    val text: String,
    val tags: List<String> = emptyList(),
    val eventDate: String? = null,
    val dueDate: String? = null,
    val life: String = "ACTIVE",
)

internal data class PluginProfileSnapshot(
    val roleId: String,
    val roleName: String,
    val roleIntro: String,
    val roleBirthday: String,
    val roleAge: Int?,
    val userCalledName: String,
    val userBirthday: String,
    val userAge: Int?,
)

internal data class PluginInnerSnapshot(
    val atmosphere: String?,
    val thoughts: List<String>,
    val learning: List<String>,
)

internal data class PluginWorldBookRow(
    val title: String,
    val entries: List<Pair<String, String>>, // (entryTitle, conciseSummary)
)

internal interface PluginDataSource {
    fun roleExists(roleId: String): Boolean
    fun visibleChat(roleId: String, startMs: Long?, endMs: Long?): List<PluginChatRow>
    fun visibleChatMessage(roleId: String, messageId: Long): PluginChatRow?
    fun usableMemories(roleId: String): List<PluginMemoryRow>
    fun profile(roleId: String, today: LocalDate): PluginProfileSnapshot?
    fun inner(roleId: String, nowMs: Long): PluginInnerSnapshot
    fun enabledWorldBooks(roleId: String): List<PluginWorldBookRow>
}

internal class SqlitePluginDataSource(
    private val store: Store,
    private val clock: () -> Long = AppServices.companionClock,
) : PluginDataSource {
    private val repo = ProcessingRepository(store)
    private val companion = CompanionRepository(store, clock)

    private fun cleanBody(msg: Message, speaker: String): String {
        val stripped = if (!msg.mine && msg.text.isNotEmpty()) {
            StickerBracketFallback.stripLegacyHistoryStickerLines(msg.text, speaker).first
        } else msg.text
        return FollowupTail.parse(stripped).first.trim()
    }

    private fun toChatRow(msg: Message, speaker: String): PluginChatRow = PluginChatRow(
        id = msg.id,
        mine = msg.mine,
        text = cleanBody(msg, speaker),
        created = msg.created,
        hasImage = msg.image != null,
        stickerLabel = msg.sticker?.label?.takeIf { it.isNotBlank() },
    )

    override fun roleExists(roleId: String): Boolean = AppMutationGate.read {
        store.readableDatabase.rawQuery("SELECT 1 FROM friends WHERE id=?", arrayOf(roleId)).use { it.moveToFirst() }
    }

    override fun visibleChat(roleId: String, startMs: Long?, endMs: Long?): List<PluginChatRow> = AppMutationGate.read {
        val db = store.readableDatabase
        val speaker = db.rawQuery("SELECT name FROM friends WHERE id=?", arrayOf(roleId)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
        }
        val rows = ChatLedger(store).completedWithOrphans(db, roleId).first
        rows.asSequence()
            .filter { startMs == null || it.created >= startMs }
            .filter { endMs == null || it.created < endMs }
            .map { toChatRow(it, speaker) }
            .filter { it.text.isNotBlank() || it.hasImage || it.stickerLabel != null }
            .toList()
    }

    override fun visibleChatMessage(roleId: String, messageId: Long): PluginChatRow? = AppMutationGate.read {
        val db = store.readableDatabase
        val speaker = db.rawQuery("SELECT name FROM friends WHERE id=?", arrayOf(roleId)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
        }
        val msg = ChatLedger(store).completedWithOrphans(db, roleId).first.firstOrNull { it.id == messageId } ?: return@read null
        toChatRow(msg, speaker).takeIf { it.text.isNotBlank() || it.hasImage || it.stickerLabel != null }
    }

    override fun usableMemories(roleId: String): List<PluginMemoryRow> = AppMutationGate.read {
        val db = store.readableDatabase
        val all = repo.usableMemories(db, roleId)
        val byId = repo.usableMemoriesByIds(db, roleId, all.map { it.id })
        byId.values
            .sortedBy { it.id }
            .map { m ->
                PluginMemoryRow(
                    id = m.id,
                    category = MemoryFacets.categoryLabel(m),
                    text = MemoryDates.display(m.text, m.eventDate),
                    tags = m.tags,
                    eventDate = m.eventDate,
                    dueDate = m.dueDate,
                    life = m.life.name,
                )
            }
    }

    override fun profile(roleId: String, today: LocalDate): PluginProfileSnapshot? = AppMutationGate.read {
        val db = store.readableDatabase
        val friend = db.rawQuery("SELECT id,name,bio FROM friends WHERE id=?", arrayOf(roleId)).use {
            if (!it.moveToFirst()) null else Triple(it.getString(0), it.getString(1).orEmpty(), it.getString(2).orEmpty())
        } ?: return@read null
        val prompts = preferenceText(db, RolePromptStore.key(roleId))?.let {
            runCatching { RolePromptStore.decode(it) }.getOrNull()
        } ?: RolePrompts()
        val personaRaw = preferenceText(db, UserPersona.KEY).orEmpty()
        val persona = runCatching { UserPersona.decode(personaRaw) }.getOrDefault(UserPersona())
        // User profile strictly exposes only public display/called name and birthday/age.
        PluginProfileSnapshot(
            roleId = friend.first,
            roleName = friend.second,
            roleIntro = friend.third.take(400),
            roleBirthday = prompts.birthday,
            roleAge = ProfileBirthday.ageOn(prompts.birthday, today),
            userCalledName = persona.addressee(),
            userBirthday = persona.birthday,
            userAge = ProfileBirthday.ageOn(persona.birthday, today),
        )
    }

    override fun inner(roleId: String, nowMs: Long): PluginInnerSnapshot = AppMutationGate.read {
        val db = store.readableDatabase
        val view = InnerEvents.view(db, roleId, InnerPurpose.NOW, nowMs)
        val roleCtx = companion.roleContext(db, roleId, SourceRef(roleId, 0L, 0L), innerReview = true).visibleLearning()
        val atmosphere = view.atmosphere?.line?.take(240)
        val thoughts = view.thoughts.take(12).map { it.line.take(240) }
        val learning = roleCtx.learning
            .filter { it.eligible }
            .sortedWith(compareByDescending<RoleLearningState> { it.pinned }.thenByDescending { it.source.turnId }.thenBy { it.id })
            .take(16)
            .map { it.content.take(240) }
        PluginInnerSnapshot(atmosphere, thoughts, learning)
    }

    override fun enabledWorldBooks(roleId: String): List<PluginWorldBookRow> = AppMutationGate.read {
        val db = store.readableDatabase
        WorldBookStore.linkedBooks(db, roleId)
            .filter { it.enabled }
            .take(8)
            .map { book ->
                val entries = book.entries
                    .filter { it.enabled }
                    .sortedBy { it.order }
                    .take(30)
                    .map { e -> e.title.take(80) to e.content.trim().take(240) }
                PluginWorldBookRow(book.name.take(80), entries)
            }
    }
}

/** Strictly isolated, read-only, bounded IO data bridge for v2 plugins. */
internal class PluginDataBridge(
    private val source: PluginDataSource,
    private val epochProvider: () -> Long = AppMutationGate::dataEpoch,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    companion object {
        const val MAX_CHAT_PAGE = 100
        const val MAX_CHAT_BYTES = 128 * 1024
        const val MAX_MEMORY_PAGE = 50
        const val MAX_MEMORY_BYTES = 96 * 1024
        private val gson = Gson()
    }

    private inline fun <T> guarded(
        roleId: String?,
        permitted: Boolean,
        guard: () -> Boolean,
        crossinline block: (String) -> T,
    ): Result<T> {
        if (!permitted) return Result.failure(IllegalStateException("permission_denied"))
        if (roleId.isNullOrBlank()) return Result.failure(IllegalStateException("role_required"))
        val startEpoch = epochProvider()
        if (!guard()) return Result.failure(IllegalStateException("plugin_revoked"))
        if (!source.roleExists(roleId)) return Result.failure(IllegalStateException("role_not_found"))
        val value = try {
            block(roleId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        if (epochProvider() != startEpoch || !guard()) {
            return Result.failure(IllegalStateException("plugin_revoked"))
        }
        return Result.success(value)
    }

    suspend fun readChat(
        plugin: InstalledPlugin,
        roleId: String?,
        startMs: Long?,
        endMs: Long?,
        cursor: Long?,
        limit: Int,
        guard: () -> Boolean,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        guarded(roleId, plugin.approvedPermissions.dataChat, guard) { rid ->
            val maxItems = limit.coerceIn(1, MAX_CHAT_PAGE)
            val eligible = source.visibleChat(rid, startMs, endMs)
                .filter { cursor == null || it.id > cursor }
                .sortedBy { it.id }
            val items = JsonArray()
            var usedBytes = 0
            var lastId: Long? = null
            var hasMore = false
            for (row in eligible) {
                if (items.size() >= maxItems) {
                    hasMore = true
                    break
                }
                val obj = JsonObject().apply {
                    addProperty("id", row.id)
                    addProperty("mine", row.mine)
                    addProperty("text", row.text)
                    addProperty("created", row.created)
                    if (row.hasImage) addProperty("hasImage", true)
                    if (row.stickerLabel != null) addProperty("stickerLabel", row.stickerLabel)
                }
                val itemBytes = gson.toJson(obj).toByteArray(Charsets.UTF_8).size
                if (items.size() > 0 && usedBytes + itemBytes > MAX_CHAT_BYTES) {
                    hasMore = true
                    break
                }
                usedBytes += itemBytes
                items.add(obj)
                lastId = row.id
            }
            JsonObject().apply {
                add("messages", items)
                if (hasMore && lastId != null) addProperty("nextCursor", lastId) else add("nextCursor", com.google.gson.JsonNull.INSTANCE)
                addProperty("hasMore", hasMore)
            }
        }
    }

    suspend fun getChatMessage(
        plugin: InstalledPlugin,
        roleId: String?,
        messageId: Long,
        guard: () -> Boolean,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        guarded(roleId, plugin.approvedPermissions.dataChat, guard) { rid ->
            val row = source.visibleChatMessage(rid, messageId)
                ?: throw IllegalStateException("message_not_found")
            JsonObject().apply {
                addProperty("id", row.id)
                addProperty("mine", row.mine)
                addProperty("text", row.text)
                addProperty("created", row.created)
                if (row.hasImage) addProperty("hasImage", true)
                if (row.stickerLabel != null) addProperty("stickerLabel", row.stickerLabel)
            }
        }
    }

    suspend fun readMemory(
        plugin: InstalledPlugin,
        roleId: String?,
        cursor: Int?,
        limit: Int,
        guard: () -> Boolean,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        guarded(roleId, plugin.approvedPermissions.dataMemory, guard) { rid ->
            val maxItems = limit.coerceIn(1, MAX_MEMORY_PAGE)
            val start = (cursor ?: 0).coerceAtLeast(0)
            val all = source.usableMemories(rid)
            val items = JsonArray()
            var usedBytes = 0
            var idx = start
            while (idx < all.size && items.size() < maxItems) {
                val m = all[idx]
                val obj = JsonObject().apply {
                    addProperty("id", m.id)
                    addProperty("category", m.category)
                    addProperty("text", m.text.take(600))
                    if (m.tags.isNotEmpty()) add("tags", gson.toJsonTree(m.tags.take(8)))
                    m.eventDate?.let { addProperty("eventDate", it) }
                    m.dueDate?.let { addProperty("dueDate", it) }
                    addProperty("life", m.life)
                }
                val itemBytes = gson.toJson(obj).toByteArray(Charsets.UTF_8).size
                if (items.size() > 0 && usedBytes + itemBytes > MAX_MEMORY_BYTES) break
                usedBytes += itemBytes
                items.add(obj)
                idx++
            }
            val hasMore = idx < all.size
            JsonObject().apply {
                add("memories", items)
                if (hasMore) addProperty("nextCursor", idx) else add("nextCursor", com.google.gson.JsonNull.INSTANCE)
                addProperty("hasMore", hasMore)
            }
        }
    }

    suspend fun readProfile(
        plugin: InstalledPlugin,
        roleId: String?,
        guard: () -> Boolean,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        guarded(roleId, plugin.approvedPermissions.dataProfile, guard) { rid ->
            val today = Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDate()
            val snap = source.profile(rid, today) ?: throw IllegalStateException("role_not_found")
            JsonObject().apply {
                add("role", JsonObject().apply {
                    addProperty("id", snap.roleId)
                    addProperty("name", snap.roleName)
                    addProperty("intro", snap.roleIntro)
                    if (snap.roleBirthday.isNotBlank()) addProperty("birthday", snap.roleBirthday)
                    if (snap.roleAge != null) addProperty("age", snap.roleAge)
                })
                add("user", JsonObject().apply {
                    addProperty("calledName", snap.userCalledName)
                    if (snap.userBirthday.isNotBlank()) addProperty("birthday", snap.userBirthday)
                    if (snap.userAge != null) addProperty("age", snap.userAge)
                })
            }
        }
    }

    suspend fun readInner(
        plugin: InstalledPlugin,
        roleId: String?,
        guard: () -> Boolean,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        guarded(roleId, plugin.approvedPermissions.dataInner, guard) { rid ->
            val snap = source.inner(rid, clock())
            JsonObject().apply {
                if (snap.atmosphere != null) addProperty("atmosphere", snap.atmosphere)
                add("thoughts", gson.toJsonTree(snap.thoughts))
                add("learning", gson.toJsonTree(snap.learning))
            }
        }
    }

    suspend fun readWorldBook(
        plugin: InstalledPlugin,
        roleId: String?,
        guard: () -> Boolean,
    ): Result<JsonObject> = withContext(Dispatchers.IO) {
        guarded(roleId, plugin.approvedPermissions.dataWorldBook, guard) { rid ->
            val books = source.enabledWorldBooks(rid)
            JsonObject().apply {
                add("books", JsonArray().apply {
                    for (book in books) {
                        add(JsonObject().apply {
                            addProperty("title", book.title)
                            add("entries", JsonArray().apply {
                                for ((title, summary) in book.entries) {
                                    add(JsonObject().apply {
                                        addProperty("title", title)
                                        addProperty("summary", summary)
                                    })
                                }
                            })
                        })
                    }
                })
            }
        }
    }
}
