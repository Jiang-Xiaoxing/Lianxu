package app.lianxu.independent

import kotlinx.coroutines.CompletableDeferred

/** The transcript contains only bubbles acknowledged by the page, never a generated tail. */
internal class ReplyDelivery {
    private val earlier = mutableListOf<String>()
    private var current = emptyList<String>()
    private var shown = 0
    private var finished = false
    private var stickerFinalized = false
    private var stopped = false
    private var restored = emptyList<String>()
    val completed = CompletableDeferred<Unit>()
    val bubbles get() = earlier + current
    val visible get() = earlier.size + shown
    val spoken get() = (earlier + current.take(shown)).joinToString("\n\n")

    fun restore(text:String) {
        check(earlier.isEmpty()&&current.isEmpty())
        restored = ChatBubbleSegments.split(text)
        earlier += restored
    }

    /** The ledger restored the already shown prefix before the durable tail becomes displayable. */
    fun restoreFinal(bubbles:List<String>){
        check(current.isEmpty()&&!finished&&!stopped)
        val transcript=earlier.joinToString("\n\n")
        val count=(0..bubbles.size).firstOrNull{bubbles.take(it).joinToString("\n\n")==transcript}
            ?:error("stored_reply_prefix_mismatch")
        earlier.clear()
        earlier+=bubbles.take(count)
        current=bubbles.drop(count)
        finished=true
        settle()
    }

    fun update(text: String, final: Boolean = false) {
        if (stopped) return
        val raw = ChatBubbleSegments.split(text)
        var repeated=0
        while(repeated<minOf(raw.size,restored.size)&&raw[repeated]==restored[repeated])repeated++
        val parts = raw.drop(repeated)
        // A tool can start another response. What was already shown still belongs to the chat.
        if (current.take(shown) != parts.take(shown)) nextResponse()
        current = if (final) parts else parts.take((ChatBubbleSegments.closedWhileStreaming(text)-repeated).coerceAtLeast(0))
        finished = final
        settle()
    }
    /** Keep the current response's prose when it already started showing or only adds a sticker. */
    fun finishOrdered(parts: List<ReplyPart>, sameResponseSpoken: List<String> = emptyList()): List<ReplyPart>? {
        if(stopped) return null
        val sticker=parts.firstOrNull { it.sticker }
        val keepSpoken=sticker!=null && sameResponseSpoken.isNotEmpty() && (shown>0 || parts.size==1)
        val chosen=if(keepSpoken) sameResponseSpoken.map { ReplyPart(it,false) } + requireNotNull(sticker) else parts
        if (!keepSpoken && shown>0 && sticker!=null) nextResponse()
        fun matchesPublished(text:String,part:ReplyPart,index:Int):Boolean {
            if (text==part.text) return true
            if (!keepSpoken || part.sticker) return false
            // Final HTTP content is trimmed. Match its edges without changing stored text.
            val start=if(index==0) text.trimStart() else text
            return (if(index==sameResponseSpoken.lastIndex) start.trimEnd() else start)==part.text
        }
        var repeated=0
        while(repeated<minOf(restored.size,chosen.size) && matchesPublished(restored[repeated],chosen[repeated],repeated)) repeated++
        val planned = chosen.drop(repeated)
        // Prose from this response already accounts for shown bubbles in current.
        val previousRoundSize = if(keepSpoken) 0 else earlier.size - restored.size
        val overlap = (minOf(planned.size, previousRoundSize) downTo 1).firstOrNull { count ->
            earlier.takeLast(count) == planned.take(count).map { it.text }
        } ?: 0
        val tail = planned.drop(overlap)
        val published=current.take(shown)
        if(tail.size<published.size || published.indices.any { !matchesPublished(published[it],tail[it],repeated+it) })return null
        val finalTail=if(keepSpoken) published.map { ReplyPart(it,false) } + tail.drop(shown) else tail
        val finalParts=earlier.dropLast(overlap).map { ReplyPart(it,false) } + if(keepSpoken) finalTail else planned
        if(sticker!=null && OrderedChatReply.body(finalParts).length>16000)return null
        // Only text can have streamed. Structured media is published with the final transaction.
        current=finalTail.filterNot { it.sticker }.map { it.text }
        finished=true
        stickerFinalized=sticker!=null
        settle()
        return finalParts
    }

    fun nextResponse() {
        if (stopped) return
        earlier += current.take(shown)
        current = emptyList(); shown = 0; finished = false
    }
    fun acknowledge(count: Int) {
        if (stopped || stickerFinalized) return
        shown = maxOf(shown, (count - earlier.size).coerceIn(0, current.size))
        settle()
    }
    fun stop(): String { stopped = true; return spoken }
    private fun settle() { if (finished && shown == current.size) completed.complete(Unit) }
}
