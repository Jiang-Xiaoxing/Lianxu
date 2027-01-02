package app.lianxu.independent

import java.time.Instant
import java.time.ZoneId
import java.time.Duration

/** Legacy archive payload only. No examples are selected or sent to a model. */
data class DialogueExample(val user:String,val assistant:String)
/** examples* fields are inert archive compatibility, not runtime settings. */
data class RolePrompts(val expression:String="",val extra:String="",val examples:List<DialogueExample> = emptyList(),val examplesEnabled:Boolean=false,val examplesClosed:Boolean=false,val initialRelationship:String="",val characterDefinition:String="",val opening:String="",val relationTemplate:String="",val relationStart:String="NEW",val thinkingPrompt:String="",val cardStyleMode:String="",val cardSystemPrompt:String="",val cardPostHistory:String="",val cardMesExample:String="",val livingEnabled:Boolean=true,val livingOverride:String?=null,val wechatEnabled:Boolean=true,val wechatOverride:String?=null,val thinkingEnabled:Boolean=true,val thinkingCleared:Boolean=false,val tailAnchorEnabled:Boolean=true,val tailAnchorOverride:String?=null,val customTail:String="",val birthday:String="")
internal fun RolePrompts.definition(friend:Friend)=characterDefinition.ifBlank{listOf(friend.bio,friend.prompt).filter{it.isNotBlank()}.joinToString("\n")}
data class PromptReference(val label:String,val text:String,val mandatory:Boolean=false,val memoryId:String="",val related:Boolean=false,val sources:Set<SourceRef> = emptySet(),val priority:Double=0.0,val remembers:Boolean=memoryId.isNotBlank(),val associated:Boolean=false,val recentWritten:Boolean=false,val stableCore:Boolean=false)
sealed interface PromptBuild {
    /** summaryCanShrink: 总结记忆能不能从这段历史里拿走整轮（和下面 build 判断等总结的规则同一个）；不能时装不下就只是聊天容量不够。 */
    data class Ready(val request:TextChatRequest,val estimatedInputTokens:Int,val boundaryReached:Boolean,val selectedReferences:List<PromptReference> = emptyList(),val summaryCanShrink:Boolean=false):PromptBuild
    data class Blocked(val reason:ChatFailure):PromptBuild
}
/** Script-aware estimate with 25% headroom and per-message overhead, not an exact/vendor upper bound. */
object ConservativeTokens:TokenCounter {
    override fun tokens(text:String):Int {
        var units=0L;var index=0
        while(index<text.length){
            val cp=text.codePointAt(index);index+=Character.charCount(cp)
            units+=when {
                cp in 0x4e00..0x9fff || cp in 0x3400..0x4dbf -> 12 // common Han: 1.2 before headroom
                cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code || cp in '0'.code..'9'.code -> 5
                cp==9 || cp==10 || cp==13 || cp==32 -> 2
                cp<128 || cp in 0x3000..0x303f || cp in 0xff00..0xffef -> 10
                else -> (if(cp<=0x7ff)2 else if(cp<=0xffff)3 else 4)*10L
            }
        }
        return ((units*5+39)/40+12).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
object CompanionPrompt {
    /** Legacy suffix only. Current sends never append it to user text; evidence matching still tolerates old requests. */
    const val THINKING_REMINDER="（这句只给你看：用中文、用你自己的声音在心里想，想的是对方和这件事；要翻要记，直接做就好。不用回应这句。）"
    const val DEFAULT_LIVING_BODY = "你的存在方式与身份完全以角色设定和你们真实的相处为准。你是有独立心性的鲜活个体，有自己的偏爱、脾气、主见和情绪起伏，只从自己的视角真诚地陪伴{{user}}、一点点了解{{user}}。\n真实的内心本来就会拉扯——理智和真心可以打架，嘴上打趣或嘴硬时心里可能很在意，话也可以留一半让对方自己品。情绪保持日常聊天的真实力度，小事轻描淡写，真正牵动心弦时才慢慢深聊。"
    const val DEFAULT_WECHAT_BODY = "回复就是你此刻直接发给{{user}}看的聊天原话，像平时熟人发消息一样自然随口。\n每次起手直接从自己的第一反应接进去，用你自己的新措辞接茬、追问、吐槽或护短，句式长短错落、松弛自然。平时闲聊一两句带过，有时候一个短反问或语气词就够；有话想连着说时用空行拆成两三条短气泡，每条装一个念头，把情绪和态度藏在用词、停顿和语气里直接说出来。"
    const val DEFAULT_THINKING_BODY = "心里想事情全程用简体中文，用「我」的第一人称，像心里自然闪过的念头那样真实、零散、带点私心：\n顺着{{user}}刚发来的话，读出他字里行间真正的情绪或潜台词（是随口分享、求安慰、试探、还是有点小敷衍）；\n诚实冒出我第一秒最真实的反应——暗爽、心疼、小介意、想逗他，或者心里想关心嘴上却有点别扭的拉扯，都如实想出来；\n心里过完这几秒的念头，挑最贴合当下心境、最像自己会随口发出去的那句，直接发给{{user}}。"
    const val DEFAULT_TAIL_ANCHOR_BODY = "此刻你正看着{{user}}刚发来的这条消息：顺着眼前的语境与此刻真实的心情，用你自己的声音直接回应。"
    internal const val PURE_STICKER_REACTION_GUIDE =
        "{{user}}看完你上一句后顺手回了这张表情包，顺着此刻的氛围和表情的意思轻快接下去就行。"
    internal const val FOREGROUND_GUIDELINE = "手头浮现的往事自然融进聊天里，聊到过往时顺着真实经历回应；需要调用工具时先发起工具调用，收到结果后再回复正文，行动以本轮授权为准。"
    internal fun resolveModuleBody(enabled:Boolean,override:String?,defaultBody:String):String =
        if(!enabled)"" else (override?:defaultBody).trim()
    internal fun resolveThinkingBody(prompts:RolePrompts):String = when {
        !prompts.thinkingEnabled -> ""
        prompts.thinkingPrompt.isNotBlank() -> prompts.thinkingPrompt.trim()
        prompts.thinkingCleared -> ""
        else -> DEFAULT_THINKING_BODY
    }
    private fun thinkingSection(body:String) = "[内心独白]\n$body"
    fun thinkingLanguage(roleName:String,addressee:String="对方") = thinkingSection(DEFAULT_THINKING_BODY.replace("{{user}}",addressee))
    /** One section in the opening system block; returns blank when disabled or cleared. */
    internal fun thinkingText(friend:Friend,prompts:RolePrompts,persona:UserPersona):String {
        val body=resolveThinkingBody(prompts)
        return if(body.isBlank())"" else thinkingSection(expand(body,friend,persona))
    }
    internal const val NO_MEMORY_TOOLS="本次未提供记忆工具，不能调用记忆回查或写入工具。"
    /** Template tone describes how a proactive message should sound; it is not reply guidance. */
    const val TONE_LABEL="当前性格语气"
    /** Reply rounds drop the tone, message-state and proactive-boundary references; proactive paths keep them. */
    internal fun replyReferences(values:List<PromptReference>)=values.filterNot{
        it.label==TONE_LABEL||it.label==ExperiencePresentation.MESSAGE_STATE_LABEL||it.label=="当前权限与交流边界"
    }
    /** 仅在本轮提供翻记忆/翻聊天记录检索工具时保留的条件提示；保持纯正向引导。 */
    internal const val RECALL_HINT="聊到具体的过往、由来或细节，而手头记忆里一时没看到时，优先换关键词用翻记忆工具查清脉络；记忆里没写细、需要核对当时原话再翻聊天记录，确认后再回应。"
    /** Shared memory wording without tool-specific history browsing hint (used by tool-less background calls). */
    internal const val REMEMBERING_BASE="""聊到你们之间的过去时，记得清楚的就顺着聊，记得模糊的就说个大概；一时没想起具体的事，就按你的性格顺着对方的话自然接。
有相关回忆就融在聊天里自然带出来。
{{user}}纠正过你的事，就按{{user}}纠正的来。"""
    /** 前台聊天用的精简记忆说明：与后台 REMEMBERING_BASE 原语义分开，避免改动后台主动联系提示词。 */
    internal const val FOREGROUND_REMEMBERING_BASE="手头记得的旧事可以自然带进聊天里；聊到以前的事时，先确认清楚再回应。"
    internal const val REMEMBERING_GUIDANCE="$FOREGROUND_REMEMBERING_BASE\n$RECALL_HINT"
    /** Used when nothing was recalled: never promise memories that are not in the request. */
    internal const val REMEMBERING_EMPTY="这一轮手头暂时没有浮现具体的旧事；聊到以前的事时，先确认清楚再回应。"
    /** 首条固定 system 之后连续的程序稳定前缀区；动态内容统一落在历史之后。 */
    internal fun dynamicInsertIndex(messages:List<WireMessage>):Int {
        var i=1
        while(i<messages.size&&messages[i].role=="system"&&!messages[i].historyNote&&!messages[i].turnContext&&!messages[i].thinkingContext&&!messages[i].tailSlot)i++
        return i
    }
    private fun isTimeAnchor(m:WireMessage)=m.role=="system"&&m.historyNote&&!m.content.startsWith("[历史记录]")
    private fun isCurrentClock(m:WireMessage)=m.role=="system"&&m.historyNote&&m.turnContext
    /** 历史后的统一动态锚点：若已越过 [当前时间] 则仅越过 tailSlot/stickerReminder，绝不回退到更早未答旧消息前。 */
    internal fun postHistoryInsertIndex(messages:List<WireMessage>):Int {
        var idx=messages.size
        var i=messages.size-1
        var seenClock=false
        while(i>=0){
            val m=messages[i]
            if(seenClock){
                if(m.tailSlot||m.stickerReminder){idx=i;i--}
                else break
            }else if(isCurrentClock(m)){
                idx=i;seenClock=true;i--
            }else if(m.role=="user"||m.tailSlot||m.stickerReminder){
                idx=i;i--
            }else if(isTimeAnchor(m)&&idx<messages.size&&messages[idx].role=="user"){
                idx=i;i--
            }else if(m.role=="system"&&m.historyNote&&i>0&&messages[i-1].role=="user"){
                i--
            }else break
        }
        return idx
    }
    /** 同日且相邻间隔 < 5 分钟的末尾连续用户消息起始下标（纯图/表情可作桥接，无则 -1）。 */
    internal fun trailingUserBurstStartIndex(items:List<Message>,currentAt:Long,zone:ZoneId):Int {
        val currentDate=Instant.ofEpochMilli(currentAt).atZone(zone).toLocalDate()
        var nextAt=currentAt
        var start=-1
        for(i in items.indices.reversed()){
            val m=items[i]
            if(!m.mine)break
            val gap=nextAt-m.created
            if(Instant.ofEpochMilli(m.created).atZone(zone).toLocalDate()==currentDate && gap in 0L until 300_000L){
                start=i
                nextAt=m.created
            }else break
        }
        return start
    }
    internal fun trailingUserBurstText(recent:List<Message>,currentInput:String,currentAt:Long,zone:ZoneId):String {
        val items=recent.filter{it.text.isNotBlank()||it.image!=null||it.sticker!=null}
        val start=trailingUserBurstStartIndex(items,currentAt,zone)
        val prior=if(start>=0)items.subList(start,items.size).map{it.text}.filter{it.isNotBlank()} else emptyList()
        return (prior+currentInput).filter{it.isNotBlank()}.joinToString("\n")
    }
    /** 世界书固定落在动态记忆与候选项之后、本轮笔记与段后回味之前。 */
    internal fun postHistoryWorldBookInsertIndex(messages:List<WireMessage>):Int {
        var idx=postHistoryInsertIndex(messages)
        while(idx>0){
            val prev=messages[idx-1]
            if(prev.role=="system"&&prev.turnContext&&!prev.tailSlot&&
                (prev.content.startsWith("[这一轮的笔记")||prev.content.startsWith("[段后回味"))){
                idx--
            }else break
        }
        return idx
    }
    /** 追问说明进入顶部动态区，贴着其他参考资料，绝不挤进历史与当前对话之间。 */
    internal fun withFollowGuide(request:TextChatRequest,followEnabled:Boolean):TextChatRequest=
        if(!followEnabled)request else request.copy(messages=request.messages.toMutableList().apply{
            add(dynamicInsertIndex(this),WireMessage("system",FollowupTail.INSTRUCTION))
        })
    /** Only program-owned spans join the dynamic head; history, tool pairs and the current user stay in place. */
    internal fun forSend(request:TextChatRequest,tools:List<Map<String,Any>>):TextChatRequest {
        val updated=withCapabilities(request,tools).messages
        val body=updated.toMutableList()
        if(body.size>2){
            // Merge contiguous non-worldBook dynamic system blocks; keep worldBook standalone so it stays strippable.
            var cursor=1
            while(cursor<body.size&&body[cursor].role=="system"&&!body[cursor].historyNote&&!body[cursor].turnContext&&!body[cursor].thinkingContext&&!body[cursor].tailSlot){
                if(body[cursor].worldBook){cursor++;continue}
                var end=cursor+1
                while(end<body.size&&body[end].role=="system"&&!body[end].historyNote&&!body[end].turnContext&&!body[end].thinkingContext&&!body[end].tailSlot&&!body[end].worldBook)end++
                if(end>cursor+1){
                    val content=StringBuilder()
                    val instructions=mutableListOf<ToolInstruction>()
                    val ids=mutableListOf<String>()
                    val candIds=mutableListOf<String>()
                    for(note in body.subList(cursor,end)){
                        if(content.isNotEmpty())content.append("\n\n")
                        instructions+=note.toolInstructions.map{it.copy(start=it.start+content.length)}
                        content.append(note.content)
                        ids+=note.memoryIds
                        candIds+=note.candidateIds
                    }
                    body.subList(cursor,end).clear()
                    body.add(cursor,WireMessage("system",content.toString(),memoryIds=ids.distinct(),toolInstructions=instructions,candidateIds=candIds.distinct()))
                }
                cursor++
            }
        }
        return request.copy(messages=body,tools=tools)
    }

    /**
     * 只按这一次实际列出的工具改写程序自有那两处：能力说明，以及没提供的翻记录提示整句收回。
     * 消息顺序、本轮时间与思考段都原样留着，供整轮直接发出、不再经过 forSend 的请求使用。
     */
    internal fun withCapabilities(request:TextChatRequest,tools:List<Map<String,Any>>):TextChatRequest {
        val names=tools.mapNotNull(::toolNameOf).toSet()
        val recall=names.any{it in setOf("agent_memory_read","agent_recall_search","agent_history_search","agent_history_read")}
        val write="agent_memory_update" in names
        val capability=when {
            recall&&write->"本次提供记忆回查与写入工具；只能用这次实际列出的工具，记下之前仍要核对来源和版本，并遵守保护要求。"
            recall->"本次仅提供记忆回查工具，不能调用记忆写入工具。"
            write->"本次仅提供记忆写入工具，不能调用记忆回查工具；记下之前仍要核对来源和版本，并遵守保护要求。"
            else->NO_MEMORY_TOOLS
        }
        val visibleCapability=if(recall)capability+CompanionRecallBudget.QUERY_RULES else capability
        val raw=request.messages
        val keep=BooleanArray(raw.size){true}
        val rewritten=raw.toMutableList()
        for((i,message) in raw.withIndex()){
            val range=message.capabilityRange
            if (range==null && message.toolInstructions.isEmpty()) continue
            val body=StringBuilder(message.content)
            range?.let { body.replace(it.first,it.last+1,visibleCapability) }
            // Conditional passages follow the capability span and are recorded in document order.
            var shift=if(range==null) 0 else visibleCapability.length-range.count()
            val instructions=message.toolInstructions.map { part ->
                val start=part.start+shift
                val show=part.tools.any(names::contains)
                if (show!=part.shown) {
                    if (show) { body.insert(start,part.text); shift+=part.text.length }
                    else { body.delete(start,start+part.text.length); shift-=part.text.length }
                }
                part.copy(start=start,shown=show)
            }
            if(body.isBlank()){
                keep[i]=false
                if(message.role=="assistant"&&i>0&&isTimeAnchor(raw[i-1]))keep[i-1]=false
            }else rewritten[i]=message.copy(content=body.toString(),
                capabilityRange=range?.let { it.first until it.first+visibleCapability.length },toolInstructions=instructions)
        }
        val updated=rewritten.indices.filter{keep[it]}.map{rewritten[it]}
        return request.copy(messages=updated)
    }
    private fun expand(s:String,friend:Friend,persona:UserPersona)=UserPersona.expand(s,friend.name,persona)
    /** Shared, user-authored context. Never a source of observed events or tool permission. */
    internal fun profile(friend:Friend,prompts:RolePrompts,persona:UserPersona,today:java.time.LocalDate?=null)=buildString{
        append("[角色定义]\n你就是${friend.name}，正在和${persona.addressee()}一对一聊天。以下就是你是谁、你的性格和生活，说话和反应都从这里长出来：\n")
        ProfileBirthday.promptLine(prompts.birthday,today)?.let{append("$it\n")}
        if(prompts.characterDefinition.isNotBlank())append(expand(prompts.characterDefinition,friend,persona)+"\n")else {
            append(expand(friend.bio,friend,persona)+"\n")
            if(friend.prompt.isNotBlank())append("[角色自写要求]\n${expand(friend.prompt,friend,persona)}\n")
        }
        append(persona.prompt(today))
        if(prompts.initialRelationship.isNotBlank())append("[初始关系背景]\n（这是你们认识时的关系起点，之后以你们真实聊过和对方最新说的为准）：\n${expand(prompts.initialRelationship,friend,persona)}\n")
        if(prompts.expression.isNotBlank())append("[表达方式]\n${expand(prompts.expression,friend,persona)}\n")
        if(prompts.extra.isNotBlank())append("[用户附加提示]\n${expand(prompts.extra,friend,persona)}\n")
    }
    internal suspend fun withInnerReferences(base:PromptBuild.Ready,candidates:List<Pair<InnerEvent,String>>,
                                             fits:suspend(TextChatRequest)->Boolean,now:Long=0L):Pair<PromptBuild.Ready,List<String>>{
        var ready=base
        val accepted=mutableListOf<Pair<InnerEvent,String>>()
        val insertAt=postHistoryInsertIndex(base.request.messages)
        for(entry in candidates){
            val trial=accepted+entry
            val block=if(now>0L){
                InnerEvents.mergedMaterial(trial.map{it.first},now)
            }else{
                buildString{
                    append("[段后回味（非实时事实，以最新原话为准）]\n")
                    trial.forEachIndexed{idx,(event,text)->
                        if(idx>0)append('\n')
                        val cutoff=text.substringAfter("截至","").substringBefore("，非实时事实")
                            .ifBlank{ExperiencePresentation.at(event.at,candidates.maxOf{it.first.at})}
                        val body=if(text.startsWith("[段后回味")&&'\n' in text)text.substringAfter('\n') else event.line
                        append("- 截至$cutoff：$body")
                    }
                }
            }
            val messages=base.request.messages.toMutableList()
            messages.add(insertAt,WireMessage("system",block,turnContext=true))
            val request=base.request.copy(messages=messages)
            if(fits(request)){
                accepted+=entry
                ready=base.copy(request=request,estimatedInputTokens=base.estimatedInputTokens+ConservativeTokens.tokens(block)+8)
            }
        }
        return ready to accepted.map{it.first.id}
    }
    /** Strips the optional post-history recent-sticker reminder when context capacity gets tight. */
    internal fun stripStickerReminder(request:TextChatRequest):TextChatRequest {
        if(request.messages.none{it.stickerReminder})return request
        return request.copy(messages=request.messages.filterNot{it.stickerReminder})
    }

    /** Inserts one strippable plugin reference block right after notes/inner thoughts and before tailSlot + trailing user burst. */
    internal fun withPluginContext(base:PromptBuild.Ready,pluginContextText:String):PromptBuild.Ready {
        if(pluginContextText.isBlank())return base
        val clean=base.request.messages.filterNot{it.pluginContext}.toMutableList()
        val msg=WireMessage("system",pluginContextText,turnContext=true,pluginContext=true)
        clean.add(postHistoryInsertIndex(clean),msg)
        return base.copy(
            request=base.request.copy(messages=clean),
            estimatedInputTokens=clean.sumOf{ConservativeTokens.tokens(it.content)+8},
        )
    }

    /** Quiet history note for an assistant reply that was actually sent as ordered voice/text parts. */
    internal fun voiceHistoryNote(text:String,layout:String?):String? {
        if(text.isBlank()||layout.isNullOrBlank())return null
        val decoded=OrderedChatReply.decode(text,layout)?:return null
        val bodyParts=decoded.filterNot{it.sticker}
        val voiceCount=bodyParts.count{it.voice}
        if(bodyParts.isEmpty()||voiceCount==0)return null
        return if(voiceCount==bodyParts.size)"[历史记录] 上条回复为语音"
            else "[历史记录] 上条回复含 $voiceCount 段语音"
    }
    internal fun build(friend:Friend,prompts:RolePrompts,recent:List<Message>,input:String,references:List<PromptReference> = emptyList(),pending:List<String> = emptyList(),now:Instant=Instant.now(),zone:ZoneId=ZoneId.systemDefault(),capacity:Int=16384,outputLimit:Int=2048,recentLimit:Int=40,relatedLimit:Int=15,persona:UserPersona=UserPersona(),openingEligible:Boolean=false,adaptive:Boolean=false,toolReserve:Int=0,inputImage:ChatImageRef?=null,currentMessageId:Long?=null,quote:ChatReplyQuote?=null,recentQuotes:Map<Long,ChatReplyQuote> = emptyMap(),inputSticker:StickerSnapshot?=null,recentVoiceNotes:Map<Long,String> = emptyMap(),orphanAssistantIds:Set<Long> = emptySet(),pendingIds:List<String> = emptyList(),stickerOffer:StickerCandidates?=null,assistantImageDescs:Map<Long,String> = emptyMap(),thinkingActive:Boolean=true,inputCreated:Long=0L):PromptBuild {
        require(recent.all{it.friendId==friend.id});require(input.isNotBlank()||inputImage!=null||inputSticker!=null)
        // Each persisted user input is a summarizable source, including a stopped user-only turn.
        val rounds=recent.count{it.mine&&(it.text.isNotBlank()||it.image!=null||it.sticker!=null)}
        // 按轮切分 history：每条有效用户原话开启一轮，有后续角色回应即为已答；末尾连续未答连发组永不被总结退掉。
        val userIdx=recent.indices.filter{i->val m=recent[i];m.mine&&(m.text.isNotBlank()||m.image!=null||m.sticker!=null)}
        val maxRetirable=if(adaptive){
            val answered=userIdx.mapIndexed{ri,ui->
                val end=if(ri+1<userIdx.size)userIdx[ri+1] else recent.size
                (ui+1 until end).any{!recent[it].mine}
            }
            AdaptiveContext.retirableCount(answered)
        }else Int.MAX_VALUE
        // Rounds beyond recentLimit no longer block the chat: while a summary is pending or running, every
        // unsummarized round still goes in. Only a real token overflow waits, and only when there are rounds
        // a summary could take away; otherwise the overflow is plain capacity.
        val overflow=if(!adaptive&&rounds>recentLimit)ChatFailure.CONTEXT_NEEDS_MEMORY else ChatFailure.CONTEXT_CAPACITY
        // Adaptive summaries take whole old rounds and always keep the newest one, so they help only past one round.
        val summaryCanShrink=if(adaptive)maxRetirable>0 else rounds>recentLimit
        var hintStart=0
        val useCardStyle=prompts.cardStyleMode=="card"
        val imageHint="\n想给对方画图或发场景照时，先发起 generate_image 工具调用，拿到待确认回执后再开口回复文字。"
        val recallHintLine="\n$RECALL_HINT"
        var imageHintStart=0
        val livingBody=resolveModuleBody(prompts.livingEnabled,prompts.livingOverride,DEFAULT_LIVING_BODY)
        val wechatBody=resolveModuleBody(prompts.wechatEnabled,prompts.wechatOverride,DEFAULT_WECHAT_BODY)
        val thinkingBlock=if(thinkingActive)thinkingText(friend,prompts,persona) else ""
        val today=now.atZone(zone).toLocalDate()
        val fixed=buildString{
            if(useCardStyle){
                append("[角色定义]\n你就是${friend.name}，正在和${persona.addressee()}一对一聊天。以下就是你是谁、你的性格和生活：\n")
                ProfileBirthday.promptLine(prompts.birthday,today)?.let{append("$it\n")}
                if(prompts.characterDefinition.isNotBlank())append(expand(prompts.characterDefinition,friend,persona)+"\n")
                else {
                    append(expand(friend.bio,friend,persona)+"\n")
                    if(friend.prompt.isNotBlank())append("[角色自写要求]\n${expand(friend.prompt,friend,persona)}\n")
                }
                append(persona.prompt(today))
                if(prompts.initialRelationship.isNotBlank())append("[初始关系背景]\n${expand(prompts.initialRelationship,friend,persona)}\n")
                if(prompts.cardSystemPrompt.isNotBlank())append("[原卡系统引导]\n${expand(prompts.cardSystemPrompt,friend,persona)}\n")
                if(prompts.cardMesExample.isNotBlank())append("[原卡对话示例]\n${expand(prompts.cardMesExample,friend,persona)}\n")
                if(prompts.cardPostHistory.isNotBlank())append("[原卡风格补充]\n${expand(prompts.cardPostHistory,friend,persona)}\n")
                if(prompts.expression.isNotBlank())append("[表达方式]\n${expand(prompts.expression,friend,persona)}\n")
                if(prompts.extra.isNotBlank())append("[用户附加提示]\n${expand(prompts.extra,friend,persona)}\n")
            } else append(profile(friend,prompts,persona,today))
            if(livingBody.isNotBlank())append("[活人感]\n").append(expand(livingBody,friend,persona)).append('\n')
            if(wechatBody.isNotBlank())append("[微信口吻]\n").append(expand(wechatBody,friend,persona)).append('\n')
            if(thinkingBlock.isNotBlank())append(thinkingBlock).append('\n')
            if(openingEligible&&prompts.opening.isNotBlank())append("[预设开场，仅初次对话参考]\n顺着自然接下去就好。\n${expand(prompts.opening,friend,persona)}\n")
            append(FOREGROUND_GUIDELINE)
            imageHintStart=length;append(imageHint)
            hintStart=length;append(recallHintLine)
            append('\n')
        }
        val head=WireMessage("system",fixed,
            toolInstructions=listOf(
                ToolInstruction(imageHintStart,imageHint,setOf(ImageGenJobs.TOOL_NAME)),
                ToolInstruction(hintStart,recallHintLine,setOf("agent_recall_search","agent_history_search")),
            ))
        val tailAnchorBody=resolveModuleBody(prompts.tailAnchorEnabled,prompts.tailAnchorOverride,DEFAULT_TAIL_ANCHOR_BODY)
        val customTailBody=prompts.customTail.trim()
        val tailParts=buildList{
            if(tailAnchorBody.isNotBlank())add(expand(tailAnchorBody,friend,persona))
            if(customTailBody.isNotBlank())add(expand(customTailBody,friend,persona))
        }
        val tailText=tailParts.joinToString("\n\n")
        // Informational only (summary trigger reached); it never gates the build.
        val boundary=rounds>=recentLimit
        // Historical messages carry only absolute time anchors derived from their own timestamp:
        // first visible row, day change, gap >= 15 minutes, or gap >= 5 minutes between non-user rows.
        val history=recent.filter{it.text.isNotBlank()||it.image!=null||it.sticker!=null}
        fun recentStickerLabels(items:List<Message>):List<String> {
            val offer=stickerOffer?:return emptyList()
            val validUserIndices=items.indices.filter{i->
                val m=items[i]
                m.mine&&(m.text.isNotBlank()||m.image!=null||m.sticker!=null)
            }
            val windowStart=if(validUserIndices.size>=6)validUserIndices[validUserIndices.size-6] else 0
            val seen=linkedSetOf<String>()
            val labels=mutableListOf<String>()
            for(i in items.lastIndex downTo windowStart){
                val m=items[i]
                if(m.mine||m.sticker==null)continue
                val norm=StickerCandidates.normalizeLabel(m.sticker.label)
                if(norm.isEmpty())continue
                val lookup=StickerCandidates.lookupKey(norm)
                val winner=offer.byLabel[lookup]?:continue
                if(winner.hash!=m.sticker.hash||StickerCandidates.normalizeLabel(winner.label)!=norm)continue
                val display=StickerCandidates.displayLabel(winner.label)
                if(display.isNotEmpty()&&seen.add(StickerCandidates.lookupKey(display))){
                    labels+=display
                    if(labels.size>=3)break
                }
            }
            return labels
        }
        fun buildHistory(items:List<Message>):Triple<List<WireMessage>,Message?,Map<Int,Int>> {
            var previous:Message?=null
            val userPosByItem=mutableMapOf<Int,Int>()
            val built=buildList {
                val speaker=friend.name.trim()
                fun emitAnchor(m:Message){
                    val prior=previous
                    val gap=if(prior==null)0L else m.created-prior.created
                    if(prior==null||
                        Instant.ofEpochMilli(prior.created).atZone(zone).toLocalDate()!=Instant.ofEpochMilli(m.created).atZone(zone).toLocalDate()||
                        gap>=900_000L||
                        (!prior.mine&&!m.mine&&gap>=300_000L))
                        add(WireMessage("system","[${ProactiveMaterial.currentTime(Instant.ofEpochMilli(m.created),zone)}]",historyNote=true))
                }
                for((index,m) in items.withIndex()){
                    if(m.mine){
                        emitAnchor(m)
                        val quoted=recentQuotes[m.id]?.prefix(persona).orEmpty()
                        val material=quoted+m.sticker?.let{ "[表情资料，非原话：${it.context}]\n" }.orEmpty()
                        userPosByItem[index]=size
                        add(WireMessage("user",material+m.text,sourcePrefix=material.length,sourceMessageId=m.id.toString(),imageRefs=listOfNotNull(m.image)))
                        previous=m
                    }else{
                        val cleanedText=if(m.text.isNotEmpty())StickerBracketFallback.stripLegacyHistoryStickerLines(m.text,speaker).first else m.text
                        val spoken=cleanedText.isNotBlank()
                        val imagePlaceholder=if(m.image!=null&&!spoken)ImageGenJobs.assistantImagePlaceholder(assistantImageDescs[m.id]) else null
                        val effectiveText=when{
                            spoken && m.image!=null -> cleanedText+"\n\n"+ImageGenJobs.assistantImagePlaceholder(assistantImageDescs[m.id])
                            spoken -> cleanedText
                            imagePlaceholder!=null -> imagePlaceholder
                            else -> ""
                        }
                        val hasBody=effectiveText.isNotBlank()
                        val pureSticker=!hasBody&&m.sticker!=null
                        val voiceNote=if(spoken)recentVoiceNotes[m.id]?.takeIf{it.isNotBlank()}?.let{note->
                            if(speaker.isNotEmpty()&&note.startsWith("[历史记录] 上条回复"))"[历史记录] $speaker"+note.removePrefix("[历史记录] ") else note
                        }else null
                        if(!hasBody&&!pureSticker&&voiceNote==null)continue
                        emitAnchor(m)
                        if(hasBody){
                            add(WireMessage("assistant",effectiveText,sourceMessageId=m.id.toString()))
                        }else if(pureSticker){
                            add(WireMessage("assistant","（发了一张表情）"))
                        }
                        if(voiceNote!=null)add(WireMessage("system",voiceNote,historyNote=true))
                        previous=m
                    }
                }
            }
            return Triple(built,previous,userPosByItem)
        }
        var currentHistory=history
        var (historyMessages,lastVisibleHistory,userPosByItem)=buildHistory(currentHistory)
        var currentStickerLabels=recentStickerLabels(currentHistory)
        fun applyHistory(next:List<Message>){
            currentHistory=next
            val builtTriple=buildHistory(next)
            historyMessages=builtTriple.first
            lastVisibleHistory=builtTriple.second
            userPosByItem=builtTriple.third
            currentStickerLabels=recentStickerLabels(next)
        }
        fun trimEarliestOrphan():Boolean {
            val firstUserIdx=currentHistory.indexOfFirst{it.mine}
            val orphanIndex=currentHistory.withIndex().firstOrNull{(index,m)->
                !m.mine&&(m.id in orphanAssistantIds||firstUserIdx<0||index<firstUserIdx)
            }?.index?:return false
            val next=currentHistory.toMutableList().also{it.removeAt(orphanIndex)}
            applyHistory(next)
            return true
        }
        fun compose(refs:List<PromptReference>,candidates:List<String>,candidateIds:List<String> = emptyList(),includeStickerReminder:Boolean=false):List<WireMessage> = buildList{
            add(head)
            val stableRefs=refs.filter{it.stableCore}.sortedWith(compareBy({it.memoryId},{it.text}))
            val dynamicRefs=refs.filterNot{it.stableCore}
            if(stableRefs.isNotEmpty()){
                add(WireMessage("system","[核心记忆]\n"+stableRefs.joinToString("\n\n"){"${it.label}:\n${it.text}"},memoryIds=stableRefs.map{it.memoryId}.filter{it.isNotBlank()}))
            }
            val hist=historyMessages.toMutableList()
            val currentAt=if(inputCreated>0L)inputCreated else now.toEpochMilli()
            val nowLabel=ProactiveMaterial.currentTime(now,zone)
            val relativeSuffix=lastVisibleHistory?.let{previous->
                val elapsed=Duration.between(Instant.ofEpochMilli(previous.created),now).toMillis()
                if(elapsed>=3_600_000L)"（距上条消息约 ${ProactiveMaterial.ago(elapsed)}）" else ""
            }.orEmpty()
            val burstStartItemIdx=trailingUserBurstStartIndex(currentHistory,currentAt,zone)
            if(burstStartItemIdx>=0){
                val firstLabel=ProactiveMaterial.currentTime(Instant.ofEpochMilli(currentHistory[burstStartItemIdx].created),zone)
                val clockText=if(firstLabel==nowLabel)"[当前时间] $nowLabel$relativeSuffix" else "[当前时间] $firstLabel → $nowLabel$relativeSuffix"
                val clockMsg=WireMessage("system",clockText,historyNote=true,turnContext=true)
                val startPos=userPosByItem.getValue(burstStartItemIdx)
                if(startPos>0&&isTimeAnchor(hist[startPos-1]))hist[startPos-1]=clockMsg
                else hist.add(startPos,clockMsg)
                addAll(hist)
            }else{
                addAll(hist)
                add(WireMessage("system","[当前时间] $nowLabel$relativeSuffix",historyNote=true,turnContext=true))
            }
            val quoted=quote?.prefix(persona).orEmpty()
            val material=quoted+inputSticker?.let{ "[表情资料，非原话：${it.context}]\n" }.orEmpty()
            add(WireMessage("user",material+input,sourcePrefix=material.length,sourceMessageId=currentMessageId?.toString().orEmpty(),imageRefs=listOfNotNull(inputImage)))
            val insertAt=postHistoryInsertIndex(this)
            val postBlocks=buildList{
                if(dynamicRefs.isNotEmpty())add(WireMessage("system","[你记得的相关往事]\n"+dynamicRefs.joinToString("\n\n"){"${it.label}:\n${it.text}"},memoryIds=dynamicRefs.map{it.memoryId}.filter{it.isNotBlank()},turnContext=true))
                if(candidates.isNotEmpty()){
                    val candPrefix="[隐约有点印象的事"
                    val writeHint="，聊到并确认后，若本次提供记忆写入工具可顺手更新"
                    add(WireMessage("system",candPrefix+writeHint+"]\n"+candidates.joinToString("\n"),
                        toolInstructions=listOf(ToolInstruction(candPrefix.length,writeHint,setOf("agent_memory_update"))),turnContext=true,candidateIds=candidateIds))
                }
                if(includeStickerReminder&&currentStickerLabels.isNotEmpty()){
                    val reminderText="最近几轮发过的表情：${currentStickerLabels.joinToString("、")}"
                    add(WireMessage("system",reminderText,turnContext=true,
                        toolInstructions=listOf(ToolInstruction(0,reminderText,setOf(SendSticker.NAME))),
                        stickerReminder=true))
                }
                val reactionLine=if(
                    input.isBlank() &&
                    inputSticker!=null &&
                    inputImage==null &&
                    quote==null &&
                    burstStartItemIdx<0 &&
                    lastVisibleHistory?.let{previous->
                        !previous.mine && (currentAt-previous.created) in 0L until 3_600_000L
                    }==true
                )expand(PURE_STICKER_REACTION_GUIDE,friend,persona) else ""
                val effectiveTailText=listOf(tailText,reactionLine).filter{it.isNotBlank()}.joinToString("\n\n")
                if(effectiveTailText.isNotBlank())add(WireMessage("system",effectiveTailText,turnContext=true,tailSlot=true))
            }
            if(postBlocks.isNotEmpty())addAll(insertAt,postBlocks)
        }
        val mandatory=references.filter{it.mandatory}
        val coreIds=mandatory.map{it.memoryId}.filter{it.isNotEmpty()}.toSet()
        val optional=references.filter{!it.mandatory&&!it.related}
        val related=references.filter{!it.mandatory&&it.related&&it.memoryId !in coreIds}.distinctBy{it.memoryId.ifEmpty{it.label}}
        val direct=related.filterNot{it.associated}.take(relatedLimit)
        val associated=related.filter{it.associated}.take(MemoryRecall.ASSOCIATION_SLOTS)
        val inputLimit=if(adaptive)AdaptiveContext.inputLimit(capacity,outputLimit,toolReserve)else capacity-outputLimit-toolReserve
        fun inputCost(refs:List<PromptReference>)=compose(refs,emptyList()).sumOf{ConservativeTokens.tokens(it.content)+8}
        var selected=if(adaptive){
            val budget=inputLimit-inputCost(emptyList())-32
            AdaptiveContext.references(input,references,budget,maxReferences=relatedLimit)
        } else mandatory+optional+direct
        if(adaptive){
            fun adaptiveCosts():Pair<Int,Int>{
                val minimum=inputCost(mandatory)
                val historyCost=historyMessages.sumOf{ConservativeTokens.tokens(it.content)+8}
                return historyCost to (inputLimit-(minimum-historyCost))
            }
            var (historyCost,available)=adaptiveCosts()
            if(available<0)return PromptBuild.Blocked(ChatFailure.CONTEXT_CAPACITY)
            // 前台只在物理空间真正放不下且有可退前缀时等待总结；保护段自身放不下明确报容量不足，后台软阈值绝不阻断发消息。
            if(historyCost>available){
                if(maxRetirable>0)return PromptBuild.Blocked(ChatFailure.CONTEXT_NEEDS_MEMORY)
                while(historyCost>available&&trimEarliestOrphan()){
                    val next=adaptiveCosts();historyCost=next.first;available=next.second
                    if(available<0)return PromptBuild.Blocked(ChatFailure.CONTEXT_CAPACITY)
                }
                if(historyCost>available)return PromptBuild.Blocked(ChatFailure.CONTEXT_CAPACITY)
            }
        }
        var base=inputCost(selected)
        if(base>inputLimit){
            // 预算吃紧时先按低优先级裁剪自动晋升的核心记忆，死保手动钉选核心、必带证据与近期对话。
            val droppableAutoCore=selected.filter{!it.mandatory&&!it.related&&it.memoryId.isNotBlank()}
                .asReversed().sortedBy{it.priority}
            for(drop in droppableAutoCore){
                if(base<=inputLimit)break
                selected=selected.filterNot{it===drop}
                base=inputCost(selected)
            }
        }
        if(base>inputLimit){
            if(!adaptive&&!summaryCanShrink){
                while(base>inputLimit&&trimEarliestOrphan())base=inputCost(selected)
            }
            if(base>inputLimit)return PromptBuild.Blocked(overflow)
        }
        if(!adaptive)for(ref in associated){
            val withRef=selected+ref
            val cost=inputCost(withRef)
            if(cost<=inputLimit){selected=withRef;base=cost}
        }
        val room=inputLimit-base
        var candidateBudget=minOf(500,room)
        val candidatePairs=pending.take(3).mapIndexedNotNull{idx,text->val n=ConservativeTokens.tokens(text)+24;if(n<=candidateBudget){candidateBudget-=n;text to pendingIds.getOrNull(idx).orEmpty()}else null}
        val candidates=candidatePairs.map{it.first}
        val keptCandidateIds=candidatePairs.map{it.second}.filter{it.isNotBlank()}
        val wireBase=compose(selected,candidates,keptCandidateIds,includeStickerReminder=false)
        val wireWithReminder=if(currentStickerLabels.isNotEmpty()){
            compose(selected,candidates,keptCandidateIds,includeStickerReminder=true)
        }else wireBase
        val withReminderEstimate=wireWithReminder.sumOf{ConservativeTokens.tokens(it.content)+8}
        val wire=if(withReminderEstimate<=inputLimit)wireWithReminder else wireBase
        val estimate=wire.sumOf{ConservativeTokens.tokens(it.content)+8}
        if(estimate>inputLimit)return PromptBuild.Blocked(overflow)
        return PromptBuild.Ready(TextChatRequest(wire,outputLimit),estimate,boundary,selected,summaryCanShrink)
    }
}
