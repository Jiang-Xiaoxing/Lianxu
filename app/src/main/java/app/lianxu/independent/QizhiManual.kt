package app.lianxu.independent

internal data class QizhiManualSection(val heading: String, val body: String)
internal data class QizhiManualTopic(
    val id: String,
    val title: String,
    val summary: String,
    val sections: List<QizhiManualSection>,
) {
    fun asText(): String = buildString {
        append("【").append(title).append("】\n")
        sections.forEach { section ->
            if (section.heading.isNotBlank()) append(section.heading).append("：")
            append(section.body).append('\n')
        }
    }.trimEnd()
}

/** Offline manual shared by the steward UI and its `read_help_topic` tool. */
internal object QizhiManual {
    val topics: List<QizhiManualTopic> = listOf(
        QizhiManualTopic(
            "api", "添加 API 配置", "在设置里添加一个可用的聊天模型配置，并确认服务地址、模型与密钥。",
            listOf(
                QizhiManualSection("入口", "设置 → 聊天与陪伴 → 大模型配置。点「添加」选择服务商，或选择自定义协议填写 HTTPS 服务地址。"),
                QizhiManualSection("填写", "依次填写配置名称、服务商、服务地址、模型 ID 和 API Key。不确定时先保持默认思考方式与回复方式。"),
                QizhiManualSection("保存", "点保存只写入本机加密配置，不会自动发请求。可先用连接测试确认地址、模型和密钥都可用。"),
                QizhiManualSection("返回刷新", "从配置页返回后，栖枝会自动重新检查是否就绪。"),
            ),
        ),
        QizhiManualTopic(
            "purposes", "指定模型用途", "聊天用途是栖枝和日常聊天必需的；其他用途可按需选择。",
            listOf(
                QizhiManualSection("入口", "设置 → 聊天与陪伴 → 模型用途，或在新建/编辑模型配置时直接选择用途。"),
                QizhiManualSection("聊天", "「聊天」用途必须指定给一个非向量配置。指定后返回栖枝即可对话。"),
                QizhiManualSection("记忆", "「总结记忆」未单独指定时沿用聊天模型；需要更强记忆模型时可单独选择。"),
                QizhiManualSection("向量", "「记忆向量」用于按意思搜索、星图和相似回忆，需要选择一个支持文本向量的配置；不配不影响普通聊天。"),
                QizhiManualSection("其他", "栖枝模型可单独指定（默认沿用聊天模型，主聊天配错时仍可进栖枝排查）；辅助看图、查资料与联网、心情与学习回顾也都是可选用途。"),
            ),
        ),
        QizhiManualTopic(
            "thinking-display", "思考显示", "决定聊天里如何呈现模型思考，只改变本机显示，不影响模型是否思考。",
            listOf(
                QizhiManualSection("入口", "设置 → 聊天与陪伴 → 思考显示，点开底部托盘选择档位并保存。"),
                QizhiManualSection("思考时展开", "思考过程中展开正文，开口回复后自动收起为「思考内容 ›」，仍可手动点开。"),
                QizhiManualSection("始终收起", "思考中与回复后都保持「思考内容 ›」折叠，想查看时手动点开。"),
                QizhiManualSection("隐藏", "不显示思考正文与「思考内容」入口，工具回执照常展示。"),
                QizhiManualSection("静置", "系统关闭动画或开启减弱动画时，演示卡停在清晰静置态，不闪烁。"),
            ),
        ),
        QizhiManualTopic(
            "toolbox", "扩展包", "集中管理联网、表情包、图片与视频理解、记忆工具、主动联系和外接插件。",
            listOf(
                QizhiManualSection("入口", "设置 → 聊天与陪伴 → 扩展包。"),
                QizhiManualSection("联网", "在「联网」卡片里开关网页搜索、读正文与浏览器，并配置搜索服务密钥。栖枝也会按这里的开关只读搜索公开资料或读取公开网页，只记录来源域名与读取状态。"),
                QizhiManualSection("互动", "表情包、图片理解、视频理解、记忆工具与主动联系都在内建卡片中，点开即可设置。"),
                QizhiManualSection("外部插件", "可添加只读 HTTPS MCP 或内置的哔哩哔哩只读插件；长按卡片可拖动排序，排序会保存。"),
            ),
        ),
        QizhiManualTopic(
            "voice", "语音回复与音色", "语音回复需要先连接 BreezeBlue 并给角色绑定音色。",
            listOf(
                QizhiManualSection("入口", "角色资料页 → 角色聊天设置 → 语音；或在聊天工具栏的语音开关按引导直达。"),
                QizhiManualSection("连接", "进入音色库连接 BreezeBlue，填写 API Key 并刷新可用音色。"),
                QizhiManualSection("绑定", "为角色选择一个音色，并打开「允许发语音」；可继续开启语气导演并调节导演词与戏感力度。"),
                QizhiManualSection("播放", "语音合成完成后会以气泡或语音条呈现；长按角色文字气泡也可手动朗读。"),
            ),
        ),
        QizhiManualTopic(
            "contact", "主动联系与后台", "主动联系依赖通知权限与系统后台白名单。",
            listOf(
                QizhiManualSection("入口", "设置 → 扩展包 → 主动联系，或在聊天右上角工具面板里打开主动联系。"),
                QizhiManualSection("开启", "为角色打开主动联系，按需设置夜间免打扰、每日上限与具体预约时间。"),
                QizhiManualSection("后台", "在应用信息里允许后台活动、关闭电池优化，并打开系统通知权限。"),
                QizhiManualSection("频道", "如果总通知开着但收不到消息，检查通知设置里「角色消息」与「聊天进行中」频道是否被关闭。"),
            ),
        ),
        QizhiManualTopic(
            "memory", "记忆与向量", "聊天记录、记忆列表、星图和本地向量库各自负责不同内容。",
            listOf(
                QizhiManualSection("入口", "设置 → 聊天与陪伴 → 记忆与向量，可选择角色进入「记忆 / ✦ 星图 / 向量」。"),
                QizhiManualSection("规则", "设置 → 聊天与陪伴 → 记忆规则，可调整近期保留轮数、每批总结轮数、主动回想与当场写记忆。"),
                QizhiManualSection("列表", "记忆页可按全部、核心、她记下的、我写的筛选，也支持左右滑动切换四个分组和实时搜索。"),
                QizhiManualSection("向量", "在「记忆向量」指定支持文本向量的模型后，可在向量页分批补建，用于按意思搜索、相似回忆与星图。"),
                QizhiManualSection("相似", "记忆详情底部和星图伴星会展示本地已建档向量中意思相近的回忆，结果在本次会话内复用并按记忆与模型变化自动失效。"),
            ),
        ),
        QizhiManualTopic(
            "stickers", "表情包与备注", "表情包可以单独发送，也可以和文字或语音附发。",
            listOf(
                QizhiManualSection("入口", "聊天输入框的表情图标，或设置 → 聊天与陪伴 → 扩展包 → 表情包。"),
                QizhiManualSection("收藏", "在表情包页面添加静图或 GIF，给表情写清晰标签；标签会帮助模型选用。"),
                QizhiManualSection("发送", "用户发送表情包会标明发送者与资料；角色附发或单独发送表情包时，历史记录会以「[历史记录]」备注标签，避免误当原话。"),
                QizhiManualSection("文字模型", "若聊天模型不接收图片，可开启「只用文字标签」模式，让模型通过标签理解表情。"),
            ),
        ),
        QizhiManualTopic(
            "bilibili", "哔哩哔哩只读", "内置只读 B 站查询；扫码登录后可在小号权限内读取字幕。",
            listOf(
                QizhiManualSection("入口", "设置 → 聊天与陪伴 → 扩展包 → 外部插件中的「哔哩哔哩」页面。"),
                QizhiManualSection("匿名查询", "可直接搜索公开视频、查看热门、读取标题简介与公开字幕。"),
                QizhiManualSection("扫码登录", "在页面点扫码登录，用 B 站小号扫码授权；应用只保存加密后的 SESSDATA，不随备份导出，退出或备份恢复会自动清理。"),
                QizhiManualSection("字幕", "登录后仅向固定 B 站只读接口通过 WBI 读取人工与 AI 字幕；遇到风控或字幕不可用时会自动降级为标题与简介。"),
            ),
        ),
        QizhiManualTopic(
            "backup", "备份与诊断", "覆盖升级前建议先导出完整备份；排查问题时可导出不含密钥的基础摘要。",
            listOf(
                QizhiManualSection("入口", "设置 → 帮助与数据 → 备份与诊断。"),
                QizhiManualSection("完整备份", "支持导出全部资料；包含 API 密钥时必须设置至少 8 位备份密码，导入时输入同一密码。"),
                QizhiManualSection("覆盖安装", "保持原应用直接覆盖安装，不要先卸载；当前数据库为 SQLite v28，直接升级无须重装。"),
                QizhiManualSection("诊断", "基础导出只含受限白名单字段；详细诊断包含原文，请只在需要排查且确认隐私后再开启或导出。"),
                QizhiManualSection("栖枝摘要", "「复制排查摘要」只含配置数量、开关、计数与错误码，不含 API 密钥、SESSDATA、聊天正文或记忆原文。"),
                QizhiManualSection("栖枝记录", "栖枝的答疑记录与纯文本长期记忆均单独保存在本机私有区域，不进角色列表与备份；在栖枝右上角「•••」设置页可随时切模型、改语气、编辑长期记忆或开启新对话（新对话保留长期记忆与栖枝模型，全库覆盖恢复时会一并清理）。"),
            ),
        ),
        QizhiManualTopic(
            "errors", "常见错误码", "把模型服务返回的常见报错翻译成下一步检查。",
            listOf(
                QizhiManualSection("401 / 403", "密钥无效、权限不足或服务商/地域不匹配。检查 API Key、模型权限与服务商选择。"),
                QizhiManualSection("402", "服务账户余额不足。充值或更换服务商配置。"),
                QizhiManualSection("429", "请求太频繁或服务商限流。稍后再手动重试，避免连续点击。"),
                QizhiManualSection("超时 / 网络失败", "检查网络连接、代理与服务地址；请求超时不会自动重试。"),
                QizhiManualSection("上下文 / 容量不足", "在记忆规则中调整近期轮数与相关条数，或选择上下文容量更大的模型。"),
                QizhiManualSection("格式 / 流解析失败", "检查模型 ID 与协议是否匹配；切换配置后手动重试原消息。"),
            ),
        ),
    )

    fun find(id: String): QizhiManualTopic? = topics.firstOrNull { it.id == id.trim().lowercase() }
    fun read(id: String): String? = find(id)?.asText()
    fun indexText(): String = topics.joinToString("\n") { "- ${it.id}：${it.title}" }
    fun indexForPrompt(): String = topics.joinToString("\n") { "${it.id} · ${it.title}" }
}
