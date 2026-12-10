package app.lianxu.independent

/** Only an unquoted, standalone protocol line outside a Markdown fence is reserved. */
internal class FollowupTail {
    companion object {
        private const val STEM="[[lx-followup"
        private const val PREFIX=STEM+":"
        const val INSTRUCTION="每次最终文字回复末行单独写 [[lx-followup:N]]。需再聊填 5 至 180 分钟，道别、去忙、晚安或无需追问填 0。标记会自动剥离，用户不可见。"
        fun parse(text:String):Pair<String,Int> = read(text).let { (body, minutes) -> body to (minutes ?: 0) }

        /** Null keeps an omitted instruction distinct from a terminal instruction to schedule nothing. */
        fun read(text:String):Pair<String,Int?> {
            val tail=FollowupTail()
            val body=tail.append(text)+tail.finish()
            return body to tail.decision.takeIf { body.isNotBlank() }
        }
    }
    private val prefix=StringBuilder()
    private var separator=""
    private var ordinary=false
    private var control=false
    private var closeAt=0
    private var seen=false
    private var fence:Char?=null
    private var start=true
    private var fenceRun=0
    private var fenceChar=' '
    private var fenceWidth=0
    private var fenceInfo=false
    private var cr=false
    private var decision:Int?=null
    val minutes get()=decision ?: 0
    private fun newline(out:StringBuilder,sep:String){
        if(control){
            val tag=prefix.toString().trimEnd()
            val n=tag.removePrefix(PREFIX).removeSuffix("]]").trim()
            decision=if(!seen && tag.startsWith(PREFIX) && tag.endsWith("]]") && n.length in 1..3 && n.all(Char::isDigit))n.toInt().takeIf{it in 5..180}?:0 else 0
            seen=true
        }else{
            if(!ordinary){
                out.append(separator).append(prefix)
                if(prefix.isEmpty() && separator.isNotEmpty()){out.append(sep);separator=""}else separator=sep
            }else separator=sep
        }
        if(fenceRun>=3 && (fence==null || fenceChar==fence && fenceRun>=fenceWidth && !fenceInfo)){
            if(fence==null){fence=fenceChar;fenceWidth=fenceRun}else fence=null
        }
        prefix.clear();closeAt=0;control=false;ordinary=false;start=true;fenceRun=0;fenceInfo=false
    }
    fun append(chunk:String):String=buildString {
        for(c in chunk){
            if(cr){cr=false;newline(this,if(c=='\n')"\r\n" else "\r");if(c=='\n')continue}
            if(c=='\r'){cr=true;continue}
            if(c=='\n'){newline(this,"\n");continue}
            if(start){
                if(c==' ' && fenceRun==0)Unit
                else if((c=='`'||c=='~') && (fenceRun==0 || c==fenceChar)){fenceChar=c;fenceRun++}
                else start=false
            }
            if(!start && fenceRun>=3 && !c.isWhitespace())fenceInfo=true
            if(control){
                prefix.append(c)
                if(closeAt==0 && c==']' && prefix[prefix.length-2]==']')closeAt=prefix.length
                else if(closeAt>0 && !c.isWhitespace()){
                    append(separator).append(prefix,closeAt,prefix.length)
                    prefix.clear();separator="";control=false;ordinary=true;seen=true;decision=null
                }
                continue
            }
            if(ordinary){append(c);continue}
            prefix.append(c)
            if(fence==null && STEM.startsWith(prefix)){
                if(prefix.length==STEM.length)control=true
            }else{
                decision=null
                append(separator).append(prefix);separator="";prefix.clear();ordinary=true
            }
        }
    }
    fun finish():String=buildString {
        if(cr){cr=false;newline(this,"\r")}
        if(control){newline(this,"");separator=""}
        else if(!ordinary){
            if(!(seen && prefix.isEmpty()) && (prefix.length<3 || !STEM.startsWith(prefix)))append(separator).append(prefix)
            if(prefix.isNotEmpty())decision=null
        }
    }
}
