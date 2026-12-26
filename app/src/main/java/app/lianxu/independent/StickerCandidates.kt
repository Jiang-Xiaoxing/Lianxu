package app.lianxu.independent

import java.util.Locale

/** One immutable label-only offer per chat attempt. Labels are normalized and deduplicated without short IDs. */
internal class StickerCandidates private constructor(
    val labels: List<String>,
    val entries: Map<String, StickerEntry>,
    val byLabel: Map<String, StickerEntry>,
) {
    val guide:String by lazy { SendSticker.candidateGuide(this) }

    /** Resolves an exact normalized label (or single outer `[...]` / `［...］`) without truncating caller input. */
    fun resolveLabel(raw:String):StickerEntry? {
        val normalized=normalizeLabel(raw)
        if(normalized.isEmpty())return null
        byLabel[normalized.lowercase(Locale.ROOT)]?.let{return it}
        val closed=normalized.length>=3 && (
            (normalized.startsWith('[') && normalized.endsWith(']')) ||
                (normalized.startsWith('［') && normalized.endsWith('］'))
            )
        if(!closed)return null
        val inner=normalized.substring(1,normalized.length-1)
        if(inner.any{it=='[' || it==']' || it=='［' || it=='］'})return null
        val unwrapped=normalizeLabel(inner)
        if(unwrapped.isEmpty())return null
        return byLabel[unwrapped.lowercase(Locale.ROOT)]
    }

    companion object {
        const val MAX_LABEL_CODE_POINTS = 64

        fun normalizeLabel(raw:String):String {
            val out=StringBuilder(raw.length)
            var pendingSpace=false
            for(ch in raw){
                if(ch.isWhitespace() || ch=='\u0085' || ch=='\u2028' || ch=='\u2029'){
                    if(out.isNotEmpty())pendingSpace=true
                } else {
                    if(pendingSpace){
                        out.append(' ')
                        pendingSpace=false
                    }
                    out.append(ch)
                }
            }
            return out.toString()
        }

        fun displayLabel(raw:String):String {
            val normalized=normalizeLabel(raw)
            if(normalized.isEmpty())return ""
            if(normalized.codePointCount(0,normalized.length)<=MAX_LABEL_CODE_POINTS)return normalized
            val end=normalized.offsetByCodePoints(0,MAX_LABEL_CODE_POINTS)
            return normalized.substring(0,end).trim()
        }

        fun lookupKey(raw:String):String = normalizeLabel(raw).lowercase(Locale.ROOT)

        fun select(library:List<StickerEntry>,valid:(StickerEntry)->Boolean = { true }):StickerCandidates? {
            val labels=mutableListOf<String>()
            val entries=linkedMapOf<String,StickerEntry>()
            val seenKeys=hashSetOf<String>()
            for(item in library){
                if(item.label.isBlank() || !valid(item))continue
                val display=displayLabel(item.label)
                if(display.isEmpty())continue
                val displayKey=display.lowercase(Locale.ROOT)
                if(!seenKeys.add(displayKey))continue
                labels+=display
                entries[display]=item
            }
            if(entries.isEmpty())return null
            val byLabel=linkedMapOf<String,StickerEntry>()
            for((display,winner) in entries){
                byLabel[display.lowercase(Locale.ROOT)]=winner
            }
            for(winner in entries.values){
                byLabel.putIfAbsent(lookupKey(winner.label),winner)
            }
            return StickerCandidates(labels,entries,byLabel)
        }

        fun load(store:Store):StickerCandidates? =
            select(Stickers.list(store.readableDatabase)){Stickers.file(store,it.hash).isFile}
    }
}
