package app.lianxu.independent

import com.google.gson.JsonObject
import org.json.JSONObject

internal object SendSticker {
    const val NAME="send_sticker"
    val definition = schema(false, VoiceDirectorConfig())
    private val withVoice = schema(true, VoiceDirectorConfig())
    fun definition(voice: Boolean, director: VoiceDirectorConfig = VoiceDirectorConfig(), withQuotes: Boolean = false) =
        if (voice || withQuotes) schema(voice, director, withQuotes) else definition
    private fun schema(voice: Boolean, director: VoiceDirectorConfig, withQuotes: Boolean = false): Map<String, Any> {
        val string=mapOf("type" to "string")
        val segmentProperties=linkedMapOf<String,Any>(
            "type" to mapOf("type" to "string","enum" to if (voice) listOf("text","sticker","voice") else listOf("text","sticker")),
            "text" to string,"label" to string)
        if(voice) segmentProperties.putAll(voiceDirectorSchemaProperties(director))
        if(withQuotes) segmentProperties["quote"] = mapOf("type" to "string","description" to "可选，引用对方发过的某条原话里的连续原文片段")
        val segment=mapOf("type" to "object","additionalProperties" to false,"required" to listOf("type"),
            "properties" to segmentProperties)
        return mapOf("type" to "function","function" to mapOf("name" to NAME,
            "description" to ("用一枚目录里的表情配合本轮回复。图文一起发时，按发送顺序把每条独立文字气泡分别放进一个 type=text（或用空行隔开）并同表情（type=sticker，label 填目录里的表情标签）一并放入 segments，一次即可直接发出；仅当本轮只想单发一枚表情时，设置 sticker_only=true 且 segments 只填表情。"+
                (if (voice) "这组里含语音时，整轮所有文字（包括动作、场景叙述，填 type=text）、口语台词（填 type=voice）和表情（填 type=sticker）按实际顺序全部交替放入这同一次调用的 segments 里一次发出。文字段与语音段前后顺着往下接话，各自承担不同的句子，合起来构成这一轮完整的一遍回复。" else "")+
                "开启短时追问时可一并填 followup_minutes。"),
            "parameters" to mapOf("type" to "object","additionalProperties" to false,"required" to listOf("segments"),
                "properties" to mapOf(
                    "segments" to mapOf("type" to "array","minItems" to 1,"maxItems" to 128,"items" to segment),
                    "sticker_only" to mapOf("type" to "boolean","default" to false),
                    FollowupTail.TOOL_PARAM_NAME to FollowupTail.TOOL_PARAM))))
    }
    fun candidateGuide(offer:StickerCandidates):String {
        return offer.labels.joinToString(",",prefix="\n\n[可用表情目录]\n以下标签仅作图片说明：[",postfix="]"){ label ->
            // Keep the JSON array on one physical line even with Unicode line separators in a label.
            JSONObject.quote(label)
                .replace("\u0085","\\u0085").replace("\u2028","\\u2028").replace("\u2029","\\u2029")
        }
    }
    data class Selection(val parts:List<ReplyPart>,val snapshot:StickerSnapshot?,val followMinutes:Int?,val stickerOnly:Boolean=false)
    /** Normalized presentation plan preserving original tool-call IDs for protocol receipts. */
    data class PresentationPlan(val rawCallIds:Set<String>,val merged:ChatToolCall,val voiceStickerFallback:Boolean=false)

    private fun voiceCallCarriesSticker(call:ChatToolCall):Boolean {
        if(call.name!=OrderedChatReply.TOOL_NAME)return false
        return runCatching{
            val raw=call.arguments
            require(raw.length<=32000 && Charsets.UTF_8.newEncoder().canEncode(raw))
            val obj=RoleArchive.parse(raw.toByteArray(Charsets.UTF_8))
            if(obj.has("sticker_only"))return@runCatching false
            val arr=obj.get("segments")?.takeIf{it.isJsonArray}?.asJsonArray ?: return@runCatching false
            arr.any{ seg ->
                seg.isJsonObject &&
                    seg.asJsonObject.get("type")?.takeIf{it.isJsonPrimitive&&it.asJsonPrimitive.isString}?.asString=="sticker"
            }
        }.getOrDefault(false)
    }

    /**
     * Build a presentation plan with optional send_short_voice(type=sticker) fallback strictly gated on
     * both send_sticker and send_short_voice being offered in this hop. Never mutates caller's calls.
     */
    fun presentationPlan(calls:List<ChatToolCall>,stickers:Boolean,voice:Boolean,quotes:Boolean=false):PresentationPlan? {
        if(calls.isEmpty()||calls.size>8)return null
        val anyVoiceSticker=calls.any(::voiceCallCarriesSticker)
        if(anyVoiceSticker && (!stickers || !voice))return null
        val effective=if(anyVoiceSticker && calls.none{it.name==NAME}){
            var promoted=false
            calls.map{ c ->
                if(!promoted && voiceCallCarriesSticker(c)){
                    promoted=true
                    c.copy(name=NAME)
                }else c
            }
        }else calls
        val merged=presentation(effective,stickers,voice,quotes) ?: return null
        return PresentationPlan(calls.map{it.id}.toSet(),merged,voiceStickerFallback=anyVoiceSticker)
    }

    /** 有的模型把同一组气泡拆成多次发送。仅合并本次提供的表达工具，按服务端顺序过原有整组校验。 */
    fun presentation(calls: List<ChatToolCall>, stickers: Boolean, voice: Boolean, quotes: Boolean = false): ChatToolCall? {
        if (calls.isEmpty() || calls.size > 8 || calls.any {
            when (it.name) {
                NAME -> !stickers
                OrderedChatReply.TOOL_NAME -> !voice
                AssistantReplyQuotes.TOOL_NAME -> !quotes
                else -> true
            }
        }) return null
        if (calls.size == 1) {
            val only=calls.first()
            if(only.name!=NAME){
                if(only.name==OrderedChatReply.TOOL_NAME && runCatching{
                        Charsets.UTF_8.newEncoder().canEncode(only.arguments) &&
                            RoleArchive.parse(only.arguments.toByteArray(Charsets.UTF_8)).has("sticker_only")
                    }.getOrDefault(false))return null
                return only
            }
            return runCatching{
                val raw=only.arguments
                require(Charsets.UTF_8.newEncoder().canEncode(raw))
                val obj=RoleArchive.parse(raw.toByteArray(Charsets.UTF_8))
                if(obj.has("sticker_only")){
                    val flag=obj.get("sticker_only")
                    require(flag.isJsonPrimitive && flag.asJsonPrimitive.isBoolean)
                    if(flag.asBoolean){
                        val batch=obj.getAsJsonArray("segments")
                        require(batch.size() in 1..128)
                        require(batch.all{ segment ->
                            segment.isJsonObject && segment.asJsonObject.get("type")?.takeIf{it.isJsonPrimitive&&it.asJsonPrimitive.isString}?.asString=="sticker"
                        })
                    }
                }
                only
            }.getOrNull()
        }
        if (calls.count { it.name == NAME } > 1 || calls.sumOf { it.arguments.length.toLong() } > 32000L) return null
        return runCatching {
            val segments = com.google.gson.JsonArray()
            val group = JsonObject()
            val timer = FollowupTail.TOOL_PARAM_NAME
            var explicitStickerOnly = false
            var hasStickerSeg = false
            var hasVoiceSeg = false
            for (call in calls) {
                val raw = call.arguments
                require(Charsets.UTF_8.newEncoder().canEncode(raw))
                val obj = RoleArchive.parse(raw.toByteArray(Charsets.UTF_8))
                require(obj.keySet().all { it == "segments" || it == timer || it == "text" || it == "sticker_only" })
                require(!obj.has("sticker_only") || call.name == NAME)
                if (obj.has("sticker_only")) {
                    require(!group.has("sticker_only"))
                    val flag = obj.get("sticker_only")
                    require(flag.isJsonPrimitive && flag.asJsonPrimitive.isBoolean)
                    explicitStickerOnly = flag.asBoolean
                    if (explicitStickerOnly) group.addProperty("sticker_only", true)
                }
                if (obj.has(timer)) {
                    require(!group.has(timer))
                    group.add(timer, obj.get(timer))
                }
                if (call.name == AssistantReplyQuotes.TOOL_NAME) {
                    requireNotNull(AssistantReplyQuotes.parse(raw))
                    require(!obj.has("text"))
                    val batch = obj.getAsJsonArray("segments")
                    require(batch.size() in 1..128)
                    for (entry in batch) {
                        val src = entry.asJsonObject
                        segments.add(JsonObject().apply {
                            addProperty("type", "text")
                            add("text", src.get("text"))
                            if (src.has("quote") && !src.get("quote").isJsonNull) add("quote", src.get("quote"))
                        })
                    }
                    continue
                }
                if (call.name == OrderedChatReply.TOOL_NAME) {
                    requireNotNull(OrderedChatReply.parse(raw))
                    if (!obj.has("segments")) {
                        hasVoiceSeg = true
                        segments.add(JsonObject().apply {
                            addProperty("type", "voice")
                            add("text", obj.get("text"))
                        })
                        continue
                    }
                }
                require(!obj.has("text"))
                val batch = obj.getAsJsonArray("segments")
                require(batch.size() in 1..128)
                for (entry in batch) {
                    val segType = entry.asJsonObject.get("type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
                    if (segType == "sticker") hasStickerSeg = true
                    if (segType == "voice") hasVoiceSeg = true
                    segments.add(entry)
                }
            }
            require(segments.size() in 1..128)
            if (explicitStickerOnly) {
                require(segments.all { segment ->
                    segment.isJsonObject && segment.asJsonObject.get("type")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString == "sticker"
                })
            }
            val targetName = when {
                hasStickerSeg || calls.any { it.name == NAME } -> NAME
                hasVoiceSeg || calls.any { it.name == OrderedChatReply.TOOL_NAME } -> OrderedChatReply.TOOL_NAME
                else -> AssistantReplyQuotes.TOOL_NAME
            }
            val outSegments = if (targetName == AssistantReplyQuotes.TOOL_NAME) {
                com.google.gson.JsonArray().apply {
                    for (entry in segments) {
                        val src = entry.asJsonObject
                        add(JsonObject().apply {
                            add("text", src.get("text"))
                            if (src.has("quote") && !src.get("quote").isJsonNull) add("quote", src.get("quote"))
                        })
                    }
                }
            } else segments
            group.add("segments", outSegments)
            val first = calls.firstOrNull { it.name == targetName } ?: calls.first()
            first.copy(name = targetName, arguments = group.toString())
        }.getOrNull()
    }
    private fun JsonObject.stringField(name: String): String =
        get(name).asJsonPrimitive.let { require(it.isString); it.asString }
    private fun JsonObject.rawField(name: String): Any? {
        val value = get(name) ?: return null
        if (value.isJsonNull || !value.isJsonPrimitive) return null
        val primitive = value.asJsonPrimitive
        return when {
            primitive.isString -> primitive.asString
            primitive.isNumber -> primitive.asNumber
            primitive.isBoolean -> primitive.asBoolean
            else -> null
        }
    }

    /** schema 给两种段都列了 text 和 label；当前 type 用不到的键只容许省略、JSON null 或空串。 */
    private fun JsonObject.unusedKeyOk(name: String): Boolean {
        val value = get(name) ?: return true
        return value.isJsonNull || value.isJsonPrimitive && value.asJsonPrimitive.isString &&
            value.asJsonPrimitive.asString.isEmpty()
    }

    fun parse(
        raw: String, offer: StickerCandidates, allowVoice: Boolean = false,
        keepContentIfMissing: Boolean = false, resolve: (StickerEntry) -> StickerSnapshot?
    ): Selection? = runCatching {
        require(raw.length<=32000 && Charsets.UTF_8.newEncoder().canEncode(raw))
        val obj=RoleArchive.parse(raw.toByteArray(Charsets.UTF_8))
        require(obj.has("segments") && obj.keySet().all { it == "segments" || it == FollowupTail.TOOL_PARAM_NAME || it == "sticker_only" })
        val stickerOnly=if(obj.has("sticker_only")){
            val flag=obj.get("sticker_only")
            require(flag.isJsonPrimitive && flag.asJsonPrimitive.isBoolean)
            flag.asBoolean
        }else false
        val explicitFollowMinutes=FollowupTail.parseToolMinutes(obj.get(FollowupTail.TOOL_PARAM_NAME))
        val arr=obj.getAsJsonArray("segments")
        require(arr.size() in 1..128)
        var stickerLabel: String? = null
        var followMinutes:Int?=null
        val parts=arr.map { segment ->
            val item=segment.asJsonObject
            val type=item.stringField("type")
            require(item.keySet().all { it=="type" || it=="text" || it=="label" || it=="tone" || it=="guidance" || it=="quote" })
            require(item.unusedKeyOk(if (type == "sticker") "text" else "label"))
            val quoteText = if (item.has("quote")) AssistantReplyQuotes.sanitizeGsonQuote(item.get("quote")) else null
            when(type) {
                "text", "voice" -> {
                    val spoken = type == "voice"
                    val (spokenRaw,minutes)=FollowupTail.read(item.stringField("text"))
                    followMinutes=minutes
                    // 只在工具输入层把口语换行折成一个空格；写进正文的原话与历史解码保持原样。
                    val text=if (spoken) OrderedChatReply.foldSpoken(spokenRaw) else spokenRaw
                    require(text.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(text) &&
                        text.none { it.isISOControl() && (spoken || it!='\n' && it!='\t') })
                    if (spoken) require(allowVoice && text.codePointCount(0, text.length) <= 300)
                    ReplyPart(
                        text, spoken,
                        voiceTone = if (spoken) sanitizeVoiceToneModifier(item.rawField("tone")) else null,
                        voiceGuidance = if (spoken) sanitizeVoiceGuidanceModifier(item.rawField("guidance")) else null,
                        quoteText = quoteText,
                    )
                }
                "sticker" -> {
                    require(stickerLabel == null)
                    stickerLabel = item.stringField("label")
                    ReplyPart("",false,true, quoteText = quoteText)
                }
                else -> error("invalid segment")
            }
        }
        require(OrderedChatReply.body(parts).length<=16000)
        require(parts.filter { it.voice }.sumOf { it.text.codePointCount(0, it.text.length) } <= 2400)
        val bubbles=parts.flatMap { part ->
            if (part.sticker || part.voice) listOf(part) else ChatBubbleSegments.split(part.text).also { require(it.isNotEmpty()) }
                .mapIndexed { idx, seg -> if (idx == 0) part.copy(text = seg) else ReplyPart(seg, false) }
        }
        // 整组格式和权限已核过。标签失效或实体不可用时仍保留合法的文字与语音，绝不猜另一张图。
        val label = requireNotNull(stickerLabel)
        val snapshot = offer.resolveLabel(label)?.let(resolve)
        val accepted = if (snapshot != null) bubbles else {
            require(keepContentIfMissing && label.isNotBlank())
            bubbles.filterNot { it.sticker }.also { require(it.isNotEmpty()) }
        }
        Selection(accepted, snapshot, explicitFollowMinutes ?: followMinutes, stickerOnly)
    }.getOrNull()
}
