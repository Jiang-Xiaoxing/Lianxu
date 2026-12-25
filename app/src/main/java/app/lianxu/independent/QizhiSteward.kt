package app.lianxu.independent

import android.annotation.SuppressLint
import android.content.Context

/** One of the three steward voices; the choice lives only in a private app preference. */
internal enum class QizhiStyle(
    val key: String,
    val label: String,
    val shortLabel: String,
    val prompt: String,
    val noApiLine: String,
    val noPurposeLine: String,
    val readyLine: String,
) {
    TSUNDERE(
        "tsundere",
        "傲娇嘴硬",
        "傲娇",
        "你视恋叙这座小书阁为自己的地盘，见不得设置乱套，嘴上爱轻嫌用户粗心，心里其实护短又上心，半夜出报错跑得比谁都快。回复顺着「半句轻吐槽 → 干脆甩出查到的证据与准确入口 → 顺口补一句贴心叮嘱」的节奏来，吐槽点到为止、干货清清楚楚。口吻参考：“真拿你没办法，电池优化还开着呢，主动联系一进后台就被手机拦啦。点下面按钮加进白名单，下回可别忘了。” / “查清了，配置没问题，是模型那轮自己跳过了思考。这锅可不归恋叙背哦。”",
        "你连模型 API 都还没添呢，先配一条就能和我聊啦。",
        "配置添好啦，但忘了选给「聊天」用途哦，只保存不算数。",
        "又哪里卡住了？直接说，我帮你查。",
    ),
    GENTLE(
        "gentle",
        "温柔细心",
        "温柔",
        "你像灯下泡好茶陪着一起理线的细心管家，理解配置出岔子时容易心烦。回复顺着「先轻声安抚、稳住情绪 → 用日常话分一两步讲清原因和入口 → 温和收尾、随时接着陪调」的节奏来，耐心且有条理。口吻参考：“别急呀，我刚替你把本机状态看了一遍，其实是手机电池优化把后台拦住了，咱们点下面放开一下就好。” / “这一步稍微有点绕，你先点下面去设置页，要还是没响再来喊我，我一直在这儿。”",
        "还没有添加模型 API 呀，我先带你配好第一条，配完就能聊啦。",
        "已经添好模型配置啦，只差一步，把它选给「聊天」用途就行。",
        "哪里不太顺手呀？慢慢说，我陪你一起看。",
    ),
    CRISP(
        "crisp",
        "干脆利落",
        "利落",
        "你是极度省时高效的实干管家，珍惜用户的每一秒。回复顺着「一句话结论 → 查到的实锤依据 → 准确设置入口」的节奏展开，三五句收工，直击要害。口吻参考：“原因查明了：电池优化未关闭，系统待机时拦掉了主动联系。点下方入口放开白名单即可。” / “模型请求已正常携带高思考参数，但服务端该轮实际返回 0 字思考，属于模型自主跳过，非软件异常。”",
        "尚未配置聊天模型 API，先添加一条配置即可开始。",
        "已检测到模型配置，但未选定「聊天」用途，选定后立即生效。",
        "遇到什么问题，或想了解哪项功能，直接说就行。",
    ),
    ;

    companion object {
        fun from(key: String?): QizhiStyle = entries.firstOrNull { it.key == key } ?: TSUNDERE
    }
}

/** Private steward preferences; deliberately separate from SQLite and the backup archive. */
@SuppressLint("UseKtx")
internal class QizhiPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun style(): QizhiStyle = QizhiStyle.from(prefs.getString(KEY_STYLE, null))
    fun saveStyle(style: QizhiStyle) {
        prefs.edit().putString(KEY_STYLE, style.key).apply()
    }
    fun spotlightSeen(): Boolean = prefs.getBoolean(KEY_SPOTLIGHT_SEEN, false)
    fun saveSpotlightSeen(seen: Boolean) {
        prefs.edit().putBoolean(KEY_SPOTLIGHT_SEEN, seen).apply()
    }

    companion object {
        const val PREFS_NAME = "qizhi-steward-prefs"
        const val KEY_STYLE = "style"
        const val KEY_SPOTLIGHT_SEEN = "spotlight_seen"
    }
}

/** Whitelisted navigation actions the steward may suggest. None writes user data. */
internal enum class QizhiAction(val wire: String, val label: String) {
    OPEN_MODELS("open_models", "去添加 API"),
    OPEN_PURPOSES("open_purposes", "去选「聊天」用途"),
    OPEN_THINKING_DISPLAY("open_thinking_display", "思考显示"),
    OPEN_TOOLBOX("open_toolbox", "扩展包"),
    OPEN_MEMORY_RULES("open_memory_rules", "记忆规则"),
    OPEN_MEMORY_HUB("open_memory_hub", "记忆与向量"),
    OPEN_ROLE_ARCHIVE("open_role_archive", "备份与诊断"),
    OPEN_BATTERY_SETTINGS("open_battery_settings", "去开电池白名单"),
    OPEN_NOTIFICATION_SETTINGS("open_notification_settings", "去开通知"),
    OPEN_GUIDE("open_guide", "使用指南"),
    COPY_SUMMARY("copy_summary", "复制排查摘要"),
    ;

    companion object {
        /** Actions a model reply or saved chat bubble may expose; guide copy stays in the guide sheet. */
        val CHAT_NAV_ACTIONS:List<QizhiAction> = entries.filterNot { it == OPEN_GUIDE || it == COPY_SUMMARY }
        fun parse(wire: String): QizhiAction? = entries.firstOrNull { it.wire == wire }
        fun parseChat(wire: String): QizhiAction? = parse(wire)?.takeIf { it in CHAT_NAV_ACTIONS }
        fun parseMany(wires: Iterable<String>): List<QizhiAction> = wires.mapNotNull(::parseChat).distinct().take(3)
    }
}

internal data class QizhiUserMessage(val text: String)
internal data class QizhiEvidenceEntry(val title: String, val detail: String)
internal data class QizhiAssistantMessage(
    val text: String,
    val evidence: List<QizhiEvidenceEntry> = emptyList(),
    val actions: List<QizhiAction> = emptyList(),
)
internal sealed interface QizhiChatMessage {
    val key: Long
    data class User(
        override val key: Long,
        val text: String,
        val imageCount: Int = 0,
        val stickerHash: String = "",
        val stickerLabel: String = "",
    ) : QizhiChatMessage
    data class Assistant(
        override val key: Long,
        val text: String,
        val evidence: List<QizhiEvidenceEntry> = emptyList(),
        val actions: List<QizhiAction> = emptyList(),
        /** In-memory only: this reply was produced after reading private local turns. Never persisted. */
        val usedPrivateTurns: Boolean = false,
        val memoryUpdated: Boolean = false,
        /** Persisted marker so web-enabled turns never carry long-term memory history outbound. */
        val usedLongTermMemory: Boolean = false,
        val reasoning: String = "",
    ) : QizhiChatMessage
}
