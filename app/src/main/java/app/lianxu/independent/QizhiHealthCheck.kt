package app.lianxu.independent

import android.app.NotificationManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

internal enum class QizhiReadiness(val label: String) {
    NEEDS_API("需要添加 API"),
    NEEDS_PURPOSE("需要指定聊天用途"),
    READY("已就绪"),
}

internal enum class QizhiHealthTone { OK, INFO, WARN }

internal data class QizhiHealthItem(
    val id: String,
    val label: String,
    val summary: String,
    val tone: QizhiHealthTone,
    val action: QizhiAction? = null,
    val actionLabel: String = "",
)

internal data class QizhiHealthReport(
    val readiness: QizhiReadiness,
    val configCount: Int,
    val chatCapableCount: Int,
    val embeddingCount: Int,
    val chatPurposeSelected: Boolean,
    val chatKeyPresent: Boolean,
    val vaultReadError: Boolean,
    val purposes: Map<ModelPurpose, Boolean>,
    val protocols: List<String>,
    val thinkingModes: List<String>,
    val background: BackgroundAccessState,
    val messageChannelBlocked: Boolean?,
    val roles: Int,
    val activeMemories: Int,
    val indexedVectors: Int,
    val memoryRecall: Boolean,
    val immediateWrite: Boolean,
    val searchEnabled: Boolean,
    val readEnabled: Boolean,
    val browserEnabled: Boolean,
    val voiceConfigured: Boolean,
    val bilibiliLoggedIn: Boolean,
    val recentErrors: Map<String, Int>,
    val processExits: Map<String, Int>,
    val items: List<QizhiHealthItem>,
    val warningCount: Int,
    val qizhiPurposeSelected: Boolean = false,
    val qizhiKeyPresent: Boolean = false,
) {
    fun summaryText(versionLabel: String? = null): String = QizhiHealthSummary.render(this, versionLabel)
}

/** Shared readiness routing: prioritize the active target model so unrelated corrupt configs never lock Qizhi out. */
internal fun qizhiReadiness(
    readError: Boolean,
    chatCapableCount: Int,
    chatSelected: Boolean,
    keyPresent: Boolean,
    qizhiSelected: Boolean = false,
    qizhiKeyPresent: Boolean = false,
): QizhiReadiness = when {
    qizhiSelected && qizhiKeyPresent -> QizhiReadiness.READY
    !qizhiSelected && chatSelected && keyPresent -> QizhiReadiness.READY
    chatCapableCount == 0 -> QizhiReadiness.NEEDS_API
    qizhiSelected -> QizhiReadiness.NEEDS_API
    chatSelected -> QizhiReadiness.NEEDS_API
    readError -> QizhiReadiness.NEEDS_API
    else -> QizhiReadiness.NEEDS_PURPOSE
}

/** Offline, read-only local status aggregation; it never returns secrets, chat text or memory text. */
internal object QizhiHealthCheck {
    suspend fun inspect(
        context: Context,
        vault: ModelVault,
        store: Store,
        diagnosticsDirectory: File = File(context.filesDir, "diagnostics/${AppServices.vaultNamespace}"),
    ): QizhiHealthReport = withContext(Dispatchers.IO) {
        val loaded = runCatching { vault.list() }
        val configs = loaded.getOrDefault(emptyList())
        val readError = loaded.isFailure || runCatching { vault.hasReadError() }.getOrDefault(false)
        val chatCapable = configs.filter { !it.embedding }
        val embedding = configs.filter { it.embedding }
        val purposeSelections = runCatching { ModelPurpose.entries.associateWith { vault.purposeId(it) } }
            .getOrDefault(emptyMap())
        val chatId = purposeSelections[ModelPurpose.CHAT].orEmpty()
        val chat = chatCapable.firstOrNull { it.id == chatId }
        val keyPresent = chat != null && runCatching { vault.hasNonEmptyKey(chat.id) }.getOrDefault(false)
        val qizhiId = purposeSelections[ModelPurpose.QIZHI].orEmpty()
        val qizhi = qizhiId.takeIf { it.isNotEmpty() }?.let { id -> chatCapable.firstOrNull { it.id == id } }
        val qizhiKeyPresent = qizhi != null && runCatching { vault.hasNonEmptyKey(qizhi.id) }.getOrDefault(false)
        val readiness = qizhiReadiness(readError, chatCapable.size, chat != null, keyPresent, qizhiId.isNotEmpty(), qizhiKeyPresent)
        val protocols = chatCapable.map { ChatWireProtocol.of(it).name }.distinct().sorted()
        val thinking = chatCapable.map { ThinkingFields.effectiveMode(it).label }.distinct().sorted()
        val background = DiagnosticEnvironment.backgroundState(context)
        val channel = runCatching {
            context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CompanionNotifications.CHANNEL)
        }.getOrNull()
        val messageBlocked = channel?.let { it.importance == NotificationManager.IMPORTANCE_NONE }
        val dbData = readDatabaseMetadata(store.readableDatabase)
        val voice = runCatching {
            val prefs = context.getSharedPreferences("breezeblue-roles", Context.MODE_PRIVATE)
            prefs.getString("account", "").orEmpty().isNotEmpty() && prefs.getBoolean("ready", false)
        }.getOrDefault(false)
        val recentErrors = QizhiDiagnostics.errorCounts(diagnosticsDirectory)
        val processExits = QizhiDiagnostics.processExitCounts(diagnosticsDirectory)
        val base = QizhiHealthReport(
            readiness = readiness,
            configCount = configs.size,
            chatCapableCount = chatCapable.size,
            embeddingCount = embedding.size,
            chatPurposeSelected = chat != null,
            chatKeyPresent = keyPresent,
            vaultReadError = readError,
            purposes = ModelPurpose.entries.associateWith { purposeSelections[it].orEmpty().isNotEmpty() },
            protocols = protocols,
            thinkingModes = thinking,
            background = background,
            messageChannelBlocked = messageBlocked,
            roles = dbData.roles,
            activeMemories = dbData.activeMemories,
            indexedVectors = dbData.indexedVectors,
            memoryRecall = dbData.memoryRecall,
            immediateWrite = dbData.immediateWrite,
            searchEnabled = dbData.searchEnabled,
            readEnabled = dbData.readEnabled,
            browserEnabled = dbData.browserEnabled,
            voiceConfigured = voice,
            bilibiliLoggedIn = dbData.bilibiliLoggedIn,
            recentErrors = recentErrors,
            processExits = processExits,
            items = emptyList(),
            warningCount = 0,
            qizhiPurposeSelected = qizhiId.isNotEmpty(),
            qizhiKeyPresent = qizhiKeyPresent,
        )
        val items = buildItems(base)
        base.copy(items = items, warningCount = items.count { it.tone == QizhiHealthTone.WARN })
    }

    private data class DbMetadata(
        val roles: Int, val activeMemories: Int, val indexedVectors: Int,
        val memoryRecall: Boolean, val immediateWrite: Boolean,
        val searchEnabled: Boolean, val readEnabled: Boolean, val browserEnabled: Boolean,
        val bilibiliLoggedIn: Boolean,
    )

    private fun readDatabaseMetadata(db: SQLiteDatabase): DbMetadata {
        fun count(sql: String) = runCatching { db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else 0 } }.getOrDefault(0)
        val roles = count("SELECT COUNT(*) FROM friends")
        val activeMemories = count("SELECT COUNT(*) FROM memory_current WHERE valid=1")
        val vectors = count("SELECT COUNT(*) FROM memory_vectors")
        val rules = runCatching {
            db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(MemoryRules.KEY)).use { c ->
                if (c.moveToFirst()) MemoryRules.from(JSONObject(c.getString(0))) else MemoryRules()
            }
        }.getOrDefault(MemoryRules())
        val tools = runCatching {
            db.rawQuery("SELECT value FROM preferences WHERE key=?", arrayOf(ToolRegistry.PREF)).use { c ->
                if (c.moveToFirst()) JSONObject(c.getString(0)) else JSONObject()
            }
        }.getOrDefault(JSONObject())
        val plugins = tools.optJSONArray("plugins")
        val bili = if (plugins == null) null else (0 until plugins.length()).mapNotNull { runCatching { plugins.getJSONObject(it) }.getOrNull() }.firstOrNull { it.optString("id") == ToolRegistry.BILIBILI }
        val biliLogged = bili != null && bili.optString("status") != "disabled" && bili.optString("auth_state") == "active" &&
            bili.optString("auth_cipher").isNotBlank() && bili.optString("auth_key_gen").isNotBlank()
        return DbMetadata(
            roles, activeMemories, vectors, rules.proactiveRecall, rules.immediateWrite,
            tools.optBoolean("search", false), tools.optBoolean("read", false), tools.optBoolean("browser-enabled-v1", false), biliLogged,
        )
    }

    private fun buildItems(r: QizhiHealthReport): List<QizhiHealthItem> {
        val items = mutableListOf<QizhiHealthItem>()
        items += when (r.readiness) {
            QizhiReadiness.NEEDS_API -> QizhiHealthItem(
                "model", "聊天模型", "还没有可用的聊天模型配置" + if (r.vaultReadError) "（密钥库有不可读记录）" else "",
                QizhiHealthTone.WARN, QizhiAction.OPEN_MODELS, "去添加 ›",
            )
            QizhiReadiness.NEEDS_PURPOSE -> QizhiHealthItem(
                "model", "聊天模型", "已添加配置，还差指定「聊天」用途",
                QizhiHealthTone.WARN, QizhiAction.OPEN_PURPOSES, "选用途 ›",
            )
            QizhiReadiness.READY -> QizhiHealthItem(
                "model", if (r.qizhiPurposeSelected) "模型（含栖枝专属）" else "聊天模型",
                "已就绪 · 配置 ${r.configCount} 个（聊天 ${r.chatCapableCount} · 向量 ${r.embeddingCount}）" +
                    if (r.qizhiPurposeSelected) " · 栖枝专属已选" else "",
                QizhiHealthTone.OK,
            )
        }
        if (r.readiness == QizhiReadiness.READY && r.vaultReadError) {
            items += QizhiHealthItem(
                "vault-warning", "密钥库", "部分其他模型配置读取异常",
                QizhiHealthTone.WARN, QizhiAction.OPEN_MODELS, "去检查 ›",
            )
        }
        val batteryTone = if (r.background.needsBackgroundSettings) QizhiHealthTone.WARN else if (r.background.ignoringBatteryOptimizations == null) QizhiHealthTone.INFO else QizhiHealthTone.OK
        items += QizhiHealthItem(
            "background", "后台运行",
            when {
                r.background.backgroundRestricted == true -> "系统限制了后台活动，主动联系可能延迟"
                r.background.ignoringBatteryOptimizations == false -> "未加入电池优化白名单，后台可能被系统拦截"
                r.background.ignoringBatteryOptimizations == null -> "暂时无法读取电池优化状态"
                else -> "已允许后台运行" + if (r.background.powerSaveMode == true) "（当前开启省电模式）" else ""
            },
            batteryTone,
            if (batteryTone == QizhiHealthTone.WARN) QizhiAction.OPEN_BATTERY_SETTINGS else null,
            if (batteryTone == QizhiHealthTone.WARN) "去设置 ›" else "",
        )
        val notificationWarn = r.background.notificationsEnabled == false || r.background.chatChannelBlocked == true || r.messageChannelBlocked == true
        items += QizhiHealthItem(
            "notifications", "通知权限",
            when {
                r.background.notificationsEnabled == false -> "总通知权限未开启，后台消息无法提醒"
                r.background.chatChannelBlocked == true -> "「聊天进行中」通知频道已关闭"
                r.messageChannelBlocked == true -> "「角色消息」通知频道已关闭，回复完成时可能收不到提醒"
                r.messageChannelBlocked == null -> "尚未创建「角色消息」通知频道，首次使用时系统会创建"
                else -> "通知权限与频道正常"
            },
            if (notificationWarn) QizhiHealthTone.WARN else if (r.messageChannelBlocked == null) QizhiHealthTone.INFO else QizhiHealthTone.OK,
            if (notificationWarn) QizhiAction.OPEN_NOTIFICATION_SETTINGS else null,
            if (notificationWarn) "去设置 ›" else "",
        )
        items += QizhiHealthItem(
            "memory", "记忆与向量",
            "角色 ${r.roles} 位 · 有效记忆 ${r.activeMemories} 条 · 已建向量 ${r.indexedVectors} 条 · 回查${if (r.memoryRecall) "开" else "关"} · 当场写${if (r.immediateWrite) "开" else "关"}",
            QizhiHealthTone.INFO,
        )
        items += QizhiHealthItem(
            "toolbox", "扩展包",
            "搜索${if (r.searchEnabled) "开" else "关"} · 读正文${if (r.readEnabled) "开" else "关"} · 浏览器${if (r.browserEnabled) "开" else "关"} · 语音${if (r.voiceConfigured) "已配置" else "未配置"} · B 站${if (r.bilibiliLoggedIn) "已登录" else "未登录"}",
            QizhiHealthTone.INFO,
        )
        if (r.recentErrors.isNotEmpty() || r.processExits.isNotEmpty()) {
            val errorSummary = (r.recentErrors.entries + r.processExits.entries).joinToString(" · ") { "${it.key}×${it.value}" }.take(80)
            items += QizhiHealthItem(
                "recent-errors", "近期记录", "发现可留意的错误或退出记录：$errorSummary",
                QizhiHealthTone.WARN, QizhiAction.OPEN_ROLE_ARCHIVE, "去查看 ›",
            )
        }
        return items
    }
}

internal object QizhiHealthSummary {
    fun render(r: QizhiHealthReport, versionLabel: String? = null): String = buildString {
        appendLine("恋叙 · 栖枝排查摘要")
        appendLine("版本：${versionLabel?.takeIf { it.isNotBlank() } ?: "未知"}")
        appendLine("就绪：${r.readiness.label}")
        appendLine("模型：配置 ${r.configCount} 个（可聊天 ${r.chatCapableCount}，向量 ${r.embeddingCount}）；聊天用途${if (r.chatPurposeSelected) "已选" else "未选"}；聊天密钥${if (r.chatKeyPresent) "可用" else "不可用"}；栖枝专属${if (r.qizhiPurposeSelected) "已选（密钥${if (r.qizhiKeyPresent) "可用" else "不可用"}）" else "沿用聊天"}；密钥库${if (r.vaultReadError) "有不可读记录" else "正常"}")
        appendLine("协议：${r.protocols.joinToString("、").ifBlank { "无" }}；思考：${r.thinkingModes.joinToString("、").ifBlank { "无" }}")
        appendLine("通知：总通知${tri(r.background.notificationsEnabled)}；聊天进行中频道${if (r.background.chatChannelBlocked == true) "已关闭" else if (r.background.chatChannelBlocked == false) "正常" else "未知"}；角色消息频道${if (r.messageChannelBlocked == true) "已关闭" else if (r.messageChannelBlocked == false) "正常" else "未创建或未知"}")
        appendLine("后台：电池优化${when (r.background.ignoringBatteryOptimizations) { true -> "已豁免"; false -> "未豁免"; null -> "未知" }}；后台受限${tri(r.background.backgroundRestricted)}；省电模式${tri(r.background.powerSaveMode)}")
        appendLine("记忆：角色 ${r.roles} 位；有效记忆 ${r.activeMemories} 条；已建向量 ${r.indexedVectors} 条；回查${if (r.memoryRecall) "开" else "关"}；当场写${if (r.immediateWrite) "开" else "关"}")
        appendLine("扩展包：搜索${if (r.searchEnabled) "开" else "关"}；读正文${if (r.readEnabled) "开" else "关"}；浏览器${if (r.browserEnabled) "开" else "关"}；语音${if (r.voiceConfigured) "已配置" else "未配置"}；B站${if (r.bilibiliLoggedIn) "已登录" else "未登录"}")
        appendLine("近期错误：${r.recentErrors.entries.sortedBy { it.key }.joinToString("、") { "${it.key}×${it.value}" }.ifBlank { "无" }}")
        append("进程退出：${r.processExits.entries.sortedBy { it.key }.joinToString("、") { "${it.key}×${it.value}" }.ifBlank { "无" }}")
    }

    private fun tri(value: Boolean?): String = when (value) { true -> "开"; false -> "关"; null -> "未知" }
}
