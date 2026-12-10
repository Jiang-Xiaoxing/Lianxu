package app.lianxu.independent

import com.google.gson.JsonObject
import org.json.JSONObject

internal object SendSticker {
    const val NAME="send_sticker"
    val definition:Map<String,Any> = run {
        val string=mapOf("type" to "string")
        val segment=mapOf("type" to "object","additionalProperties" to false,"required" to listOf("type"),
            "properties" to mapOf("type" to mapOf("type" to "string","enum" to listOf("text","sticker")),
                "text" to string,"id" to string))
        mapOf("type" to "function","function" to mapOf("name" to NAME,
            "description" to "只在合适时用一枚表情结束本轮。想在正文结尾配一张表情时，直接正常发正文，并在 segments 里只放一枚表情(type=sticker,id)；想先发表情或插在两句话之间时，再在 segments 里按顺序放文字(type=text,text)与一枚表情。id 只能填可用表情目录中实际列出的编号。开启短时追问时可一并填 followup_minutes。",
            "parameters" to mapOf("type" to "object","additionalProperties" to false,"required" to listOf("segments"),
                "properties" to mapOf(
                    "segments" to mapOf("type" to "array","minItems" to 1,"maxItems" to 128,"items" to segment),
                    FollowupTail.TOOL_PARAM_NAME to FollowupTail.TOOL_PARAM))))
    }
    fun candidateGuide(offer:StickerCandidates):String {
        return offer.entries.entries.joinToString(",",prefix="\n\n[可用表情目录]\n以下标签仅作图片说明：{",postfix="}"){
            (id,item)->
            // Keep the JSON on one physical line even with Unicode line separators in a label.
            val label=JSONObject.quote(item.label.trim().take(64))
                .replace("\u0085","\\u0085").replace("\u2028","\\u2028").replace("\u2029","\\u2029")
            "${JSONObject.quote(id)}:$label"
        }
    }
    data class Selection(val parts:List<ReplyPart>,val snapshot:StickerSnapshot,val followMinutes:Int?)
    private fun JsonObject.stringField(name: String): String =
        get(name).asJsonPrimitive.let { require(it.isString); it.asString }

    fun parse(raw:String,offer:StickerCandidates,resolve:(StickerEntry)->StickerSnapshot?):Selection? = runCatching {
        require(raw.length<=32000 && Charsets.UTF_8.newEncoder().canEncode(raw))
        val obj=RoleArchive.parse(raw.toByteArray(Charsets.UTF_8))
        require(obj.has("segments") && obj.keySet().all { it == "segments" || it == FollowupTail.TOOL_PARAM_NAME })
        val explicitFollowMinutes=FollowupTail.parseToolMinutes(obj.get(FollowupTail.TOOL_PARAM_NAME))
        val arr=obj.getAsJsonArray("segments")
        require(arr.size() in 1..128)
        var selected:StickerEntry?=null
        var followMinutes:Int?=null
        val parts=arr.map { segment ->
            val item=segment.asJsonObject
            require(item.size()==2)
            when(item.stringField("type")) {
                "text" -> {
                    val (text,minutes)=FollowupTail.read(item.stringField("text"))
                    followMinutes=minutes
                    require(text.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(text) &&
                        text.none { it.isISOControl() && it!='\n' && it!='\t' })
                    ReplyPart(text,false)
                }
                "sticker" -> {
                    require(selected==null)
                    selected=offer.entries.getValue(item.stringField("id"))
                    ReplyPart("",false,true)
                }
                else -> error("invalid segment")
            }
        }
        require(OrderedChatReply.body(parts).length<=16000)
        val bubbles=parts.flatMap { part ->
            if (part.sticker) listOf(part) else ChatBubbleSegments.split(part.text).also { require(it.isNotEmpty()) }
                .map { ReplyPart(it,false) }
        }
        Selection(bubbles,requireNotNull(resolve(requireNotNull(selected))),explicitFollowMinutes ?: followMinutes)
    }.getOrNull()
}
