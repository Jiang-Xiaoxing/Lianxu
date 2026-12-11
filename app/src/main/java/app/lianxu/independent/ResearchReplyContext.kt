package app.lianxu.independent

/**
 * 查资料最终回复的上下文装配。
 *
 * 主聊天怎么装，这里就怎么装：同一份现役未总结对话、同一套记忆规则、同一份相关记忆与完整人设，
 * 再把幕后蒸馏出的干净要点放进 system 背景参考区。容量不够时从最老的旧轮次往前逐轮裁剪，
 * 必要时再让出非核心的可选回忆，绝不因为装不下就报错或逼对方去做总结。
 */
internal object ResearchPoints {
    private val url = Regex("""https?://\S+""")
    private val directive = Regex("""^(读原文|追查)[：:].*$""")
    private val bullet = Regex("""^\s*(?:[-*•·—–]|\d+[.、)]|[（(]\d+[）)])\s*""")
    private val header = Regex("""^\s*#{1,6}\s*""")

    /** 单条要点上限，够放下时间、数字与主体，又不至于把网页原文搬进提示词。 */
    const val LINE_LIMIT = 200
    /** 最多保留几条，3~5 条之外的碎句直接丢掉。 */
    const val MAX_POINTS = 5

    fun clean(line: String): String = line
        .replace(header, "")
        .replace(bullet, "")
        .replace(url, "")
        .replace(Regex("""\s+"""), " ")
        .trim(' ', '·', '•', '-', '—', ':', '：', '#', '\t')

    /** 整理步的干净事实要点；整理为空时退回精简后的干净摘录，不搬原始 title+url+excerpt。 */
    fun distill(review: String, evidence: List<ResearchEvidence>, fresh: List<ResearchEvidence> = emptyList()): List<String> {
        val fromReview = review.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .filterNot { it.matches(directive) }
            .map(::clean)
            .filter { it.length >= 4 }
            .take(MAX_POINTS)
            .map { it.take(LINE_LIMIT) }
            .toList()
        if (fromReview.isNotEmpty()) {
            // 整理之后又点开核对过一页，这一页的内容整理里还没有，补一条进去。
            val extra = fresh.mapNotNull(::brief).distinct().filter { line ->
                fromReview.none { it.contains(line.take(24)) }
            }
            return (fromReview + extra).take(MAX_POINTS)
        }
        return evidence.take(3).mapNotNull(::brief)
    }

    private fun brief(item: ResearchEvidence): String? {
        val title = clean(item.title)
        val excerpt = clean(item.excerpt.removePrefix("搜索结果：").removePrefix("搜索结果:"))
        return when {
            title.isBlank() && excerpt.isBlank() -> null
            title.isBlank() -> excerpt.take(LINE_LIMIT)
            excerpt.isBlank() -> title.take(LINE_LIMIT)
            else -> "$title：$excerpt".take(LINE_LIMIT)
        }
    }
}

internal object ResearchReply {
    /** 背景参考区的分节标题：刚查到的公开资料。 */
    const val POINTS = "[刚查到的公开资料]"
    /** 这次没查成时的背景参考区标题。 */
    const val MISS = "[这次没查成]"
    /** 翻过资料但没有对得上的内容时的背景参考区标题。 */
    const val EMPTY = "[这次没找到]"

    fun pointsBlock(points: List<String>): String = buildString {
        append(POINTS).append('\n')
        append("这是你刚才顺手帮对方查到的公开信息。顺着刚才聊的话头，挑对方最在意或最有趣的两三点，")
        append("像平时发微信那样拆成几句轻松的话直接跟对方说；参考来源卡片会自动附在这几条下面。")
        points.take(ResearchPoints.MAX_POINTS).forEachIndexed { index, point ->
            append('\n').append(index + 1).append(". ").append(point)
        }
    }

    fun missBlock(reason: String?): String = buildString {
        append(MISS).append('\n')
        append("这次没查成，是查资料的工具或网络一时连不上。像平时那样顺口跟对方说一声就好，用你自己的口吻。")
        reason?.trim()?.takeIf { it.isNotEmpty() }?.let { append('\n').append(it.take(120)) }
    }

    fun emptyBlock(reason: String?): String = buildString {
        append(EMPTY).append('\n')
        append("这次翻过公开资料，没有找到跟这个问题对得上的内容。像平时那样顺口跟对方说一声，用你自己的口吻。")
        reason?.trim()?.takeIf { it.isNotEmpty() }?.let { append('\n').append(it.take(120)) }
    }

    /** 一轮对话从对方发来的消息开始，后面的回复都跟着这一轮走。 */
    fun rounds(messages: List<Message>): List<List<Message>> {
        val out = mutableListOf<MutableList<Message>>()
        for (message in messages) {
            if (message.mine || out.isEmpty()) out += mutableListOf(message) else out.last() += message
        }
        return out
    }

    /**
     * 历史里的图片和视频在这里没有发送快照，直接带进请求会被三条 wire 拒收。
     * 换成一句如实的中性描述：这一轮发过什么，就当聊过什么。
     */
    fun stripMedia(messages: List<Message>): List<Message> = messages.map { message ->
        val ref = message.image ?: return@map message
        if (message.text.isNotBlank()) message.copy(image = null)
        else message.copy(
            image = null,
            text = if (VideoPolicy.isVideo(ref.mime)) "[之前发过一段视频]" else "[之前发过一张图片]",
        )
    }

    /** 单轮也可能长得放不下：先裁成空，人设与核心记忆还要再试一次。 */
    fun withoutOldestRound(messages: List<Message>): List<Message> {
        val groups = rounds(messages)
        return if (groups.size <= 1) emptyList() else messages.drop(groups.first().size)
    }

    /** 把要点放在最后一句对方的话之前，紧跟人设与历史，后面才是本轮的时间与思考节奏。 */
    fun insert(request: TextChatRequest, block: String): TextChatRequest {
        val messages = request.messages.toMutableList()
        val at = messages.indexOfLast { it.role == "user" }
        messages.add(if (at < 0) messages.size else at, WireMessage("system", block))
        return request.copy(messages = messages)
    }

    fun minimal(block: String, input: String, outputLimit: Int) = TextChatRequest(
        listOf(WireMessage("system", block), WireMessage("user", input)),
        outputLimit = outputLimit,
    )

    /** 按预算截短：先按比例估，再逐步收紧，保证结果真的落在预算内。 */
    private fun truncate(text: String, tokens: Int): String {
        if (text.isEmpty()) return text
        val current = ConservativeTokens.tokens(text)
        if (current <= tokens) return text
        if (tokens <= 0) return ""
        var chars = (text.length.toLong() * tokens / current).toInt().coerceIn(1, text.length)
        while (chars > 1 && ConservativeTokens.tokens(text.take(chars)) > tokens) chars = chars * 4 / 5
        while (chars < text.length && ConservativeTokens.tokens(text.take(chars + 1)) <= tokens) chars++
        return text.take(chars).trimEnd()
    }

    /** 预算紧时先留标题和要点，引导句最后才补；要点从后往前丢。 */
    private fun compactBlock(block: String, budget: Int): String {
        if (ConservativeTokens.tokens(block) <= budget) return block
        val lines = block.lines()
        val header = lines.firstOrNull()?.takeIf { it.startsWith("[") }
        val body = if (header == null) lines else lines.drop(1)
        val points = body.filter { it.matches(Regex("""^\d+\.\s.*""")) }
        val intro = body.filterNot { it.matches(Regex("""^\d+\.\s.*""")) }
        val kept = mutableListOf<String>()
        header?.let { kept += it }
        kept += points
        while (kept.size > 1 && ConservativeTokens.tokens(kept.joinToString("\n")) > budget) kept.removeAt(kept.lastIndex)
        if (ConservativeTokens.tokens(kept.joinToString("\n")) <= budget) {
            for (line in intro) {
                if (ConservativeTokens.tokens((kept + line).joinToString("\n")) > budget) break
                kept += line
            }
        }
        return truncate(kept.joinToString("\n"), budget)
    }

    /**
     * 容量小到连人设加这一问都放不下时的保底：角色身份、要点、这一问一起按预算截短，
     * 每段都单独测过，加起来天然不超过 limit，不会再原样透传超预算请求。
     */
    private fun budgeted(
        persona: String,
        block: String,
        input: String,
        tail: String,
        limit: Int,
        outputLimit: Int,
    ): TextChatRequest {
        val usable = (limit - 24).coerceAtLeast(48)
        val tailBudget = minOf(ConservativeTokens.tokens(tail), usable / 8)
        var personaBudget = minOf(ConservativeTokens.tokens(persona), usable * 55 / 100)
        var blockBudget = minOf(ConservativeTokens.tokens(block), usable * 30 / 100)
        var inputBudget = usable - personaBudget - blockBudget - tailBudget
        if (inputBudget < usable / 10) {
            val give = (usable / 10 - inputBudget).coerceAtMost(blockBudget).coerceAtLeast(0)
            blockBudget -= give
            inputBudget += give
        }
        if (personaBudget < 16) personaBudget = minOf(16, usable / 8)
        blockBudget = blockBudget.coerceAtLeast(16)
        inputBudget = inputBudget.coerceAtLeast(16)
        val messages = mutableListOf<WireMessage>()
        if (persona.isNotBlank()) messages += WireMessage("system", truncate(persona, personaBudget))
        messages += WireMessage("system", compactBlock(block, blockBudget))
        messages += WireMessage("user", truncate(input, inputBudget))
        if (tail.isNotBlank() && tailBudget >= 16) {
            messages += WireMessage("system", truncate(tail, tailBudget), turnContext = true)
        }
        return TextChatRequest(messages, outputLimit = outputLimit)
    }

    /**
     * 先按现役上下文装一次；装不下就丢最老的一轮重来，再到可选回忆；
     * 最后仍超预算时按预算截短人设、要点与这一问，永远不把超预算请求交给客户端。
     * [build] 是注入点，测试里可以换成不碰数据库的构造器。
     */
    fun fit(
        block: String,
        input: String,
        recent: List<Message>,
        references: List<PromptReference>,
        capacity: Int,
        outputLimit: Int,
        fallbackPersona: String = "",
        build: (List<Message>, List<PromptReference>) -> PromptBuild,
    ): TextChatRequest {
        val limit = AdaptiveContext.inputLimit(capacity, outputLimit)
        val blockCost = ConservativeTokens.tokens(block) + 16
        var history = recent
        var refs = references
        var lastReady: TextChatRequest? = null
        while (true) {
            val attempt = build(history, refs)
            if (attempt is PromptBuild.Ready) {
                lastReady = attempt.request
                if (attempt.estimatedInputTokens + blockCost <= limit) return insert(attempt.request, block)
            }
            val trimmed = withoutOldestRound(history)
            if (trimmed.size < history.size) {
                history = trimmed
                continue
            }
            val optional = refs.filterNot { it.mandatory }
            if (optional.isNotEmpty()) {
                refs = refs - optional.last()
                continue
            }
            val ready = lastReady
            if (ready != null) {
                val tail = ready.messages.lastOrNull { it.role == "system" && it.turnContext }?.content.orEmpty()
                val persona = ready.messages.firstOrNull { it.role == "system" }?.content.orEmpty()
                return budgeted(persona, block, input, tail, limit, outputLimit)
            }
            return if (fallbackPersona.isNotBlank()) {
                budgeted(fallbackPersona, block, input, "", limit, outputLimit)
            } else minimal(block, input, outputLimit)
        }
    }
}
