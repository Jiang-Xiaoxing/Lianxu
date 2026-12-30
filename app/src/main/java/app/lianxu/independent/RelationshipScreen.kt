package app.lianxu.independent

import androidx.compose.foundation.background
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.TextUnit
import android.provider.Settings
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

/** 点滴的句子：固定句式拼，不调模型。有原话就带上「你说……」。 */
internal object RelationMomentText {
    private val withQuote=mapOf("warm" to "她心里暖了一下","happy" to "她挺开心","moved" to "她被感动到了","closer" to "她觉得跟你更亲近了",
        "promise" to "你们约好了，她很期待","fulfilled" to "你说到做到，她更信任你了","explained" to "她好受多了","apology" to "她心里松了一些",
        "repaired" to "那个心结松了一半","gap" to "她有点失落","broken" to "她有点失望","broken_big" to "她很失望，心里结了个疙瘩","boundary" to "她觉得被冒犯了")
    private val alone=mapOf("warm" to "你们聊得很好，她心里暖了一下","happy" to "你们聊得很开心","moved" to "她被你感动到了","closer" to "她觉得跟你更亲近了",
        "promise" to "你们约好了一件事，她很期待","fulfilled" to "你说到做到，她更信任你了","explained" to "你解释过了，她好受多了","apology" to "你道了歉，她心里松了一些",
        "repaired" to "你把那件事补上了，她心里的结松了一半","gap" to "事情没照她期待的来，她有点失落","broken" to "约好的事没做到，她有点失望",
        "broken_big" to "约好的事没做到，她心里结了个疙瘩","boundary" to "她觉得被冒犯了","ignored" to "她主动找你没等到回复，有点失落")
    fun sentence(moment:RelationMoment,quote:String?):String {
        val q=quote?.replace('\n',' ')?.trim()?.takeIf{it.isNotEmpty()&&moment.reaction in withQuote}
            ?:return alone[moment.reaction]?:(if(moment.positive)"她对你的感觉好了一点" else "她心里有点不舒服")
        val short=if(q.length>10)q.take(10)+"…" else q
        return "你说「$short」，${withQuote.getValue(moment.reaction)}"
    }
}

@Composable internal fun RelationshipScreen(vm:AppState,sky:MoodSky?=null,animateWeather:Boolean=false){
    val role=vm.activeId
    val scope=rememberCoroutineScope()
    var diary by remember(role){mutableStateOf<InnerDiary?>(null)}
    var status by remember(role){mutableStateOf<ReplyAccounting.Status?>(null)}
    var refresh by remember(role){mutableIntStateOf(0)}
    var failed by remember(role){mutableStateOf(false)}
    var reviewing by remember(role){mutableStateOf(false)}
    var reviewFailed by remember(role){mutableStateOf(false)}
    val revision by CompanionRuntime.revision.collectAsState()
    LaunchedEffect(role,revision,vm.processingRevision,refresh){
        try{
            diary=vm.companion.diary(role)
            status=vm.reviewStatus(role)
            failed=false
        }catch(e:CancellationException){throw e}catch(_:Exception){failed=true}
    }
    val current=diary
    val expiry=current?.let{
        listOfNotNull(it.atmosphere?.event?.at?.plus(InnerEvents.DAY))+
            it.thoughts.mapNotNull{row->
                when(row.event.topic){
                    "spark"->row.event.at+2*InnerEvents.DAY
                    "care"->row.event.at+InnerEvents.CARE_FADE_MS
                    else->null
                }
            }
    }?.minOrNull()
    LaunchedEffect(expiry){expiry?.let{kotlinx.coroutines.delay((it-AppServices.companionClock()).coerceAtLeast(1));refresh++}}
    var expanded by rememberSaveable(role){mutableStateOf<String?>(null)}
    val now=AppServices.companionClock()
    suspend fun edit(id:String,op:String):Boolean{
        return try{vm.companion.editInner(role,id,op).also{expanded=null;refresh++}}
        catch(e:CancellationException){throw e}catch(_:Exception){failed=true;false}
    }
    Column(Modifier.fillMaxSize().background(Chrome).testTag("relationship-page")){
        if(failed)SoftTextButton({refresh++}){Text("暂时无法读取或保存，点击重试")}
        if(current==null)return@Column
        val rows=current.thoughts
        LazyColumn(Modifier.weight(1f).fillMaxWidth(),contentPadding=PaddingValues(bottom=14.dp)){
            item("hero"){MoodHero(current.atmosphere,sky,status?.lastReviewedAt,now,animateWeather,::edit)}
            item("section-head"){
                Row(Modifier.fillMaxWidth().padding(start=20.dp,end=20.dp,top=14.dp,bottom=4.dp),
                    verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.SpaceBetween){
                    Text("此刻",color=Ink,fontWeight=FontWeight.SemiBold,fontSize=15.sp)
                    Text("${rows.size} 件",color=Muted,fontSize=12.sp)
                }
            }
            if(rows.isEmpty())item("empty"){Text("心里暂时没有挂着的事",
                Modifier.padding(horizontal=22.dp,vertical=16.dp),color=Muted,style=MaterialTheme.typography.bodySmall)}
            items(rows,key={it.event.id}){entry->DiaryRow(entry,expanded,now,{expanded=it},::edit,Modifier.animateItem())}
        }
        val pending=status?.pendingRounds?:0
        if(pending>0){
            Column(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=8.dp),horizontalAlignment=Alignment.CenterHorizontally){
                if(reviewing)Text("正在整理刚才的对话…",Modifier.padding(vertical=10.dp),color=Muted,style=MaterialTheme.typography.bodySmall)
                else Row(verticalAlignment=Alignment.CenterVertically){
                    Text(if(reviewFailed)"暂时未能整理，请检查网络或模型后重试" else "刚才有 ${pending} 轮新对话待回味 ·",
                        Modifier.weight(1f,fill=false),color=Muted,style=MaterialTheme.typography.bodySmall)
                    SoftTextButton({if(!reviewing){
                        reviewing=true;reviewFailed=false
                        scope.launch{
                            try{reviewFailed=!vm.reviewNow(role);status=vm.reviewStatus(role)}
                            catch(e:CancellationException){throw e}catch(_:Exception){reviewFailed=true}
                            finally{refresh++;reviewing=false}
                        }
                    }},Modifier.testTag("review-now-button"),contentPadding=PaddingValues(horizontal=4.dp)){
                        Text("现在整理",color=ContactTone.Sage.ink,fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable internal fun DiaryQuotes(quotes:List<DiaryQuote>,now:Long){
    quotes.forEach{quote->
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(vertical=4.dp)){
            Spacer(Modifier.fillMaxHeight().width(1.dp).background(Line))
            Column(Modifier.padding(start=10.dp)){
                Text("你说 · "+reviewTimeLabel(quote.at,now,ZoneId.systemDefault()),style=MaterialTheme.typography.labelSmall,color=Muted)
                Text(quote.text,style=MaterialTheme.typography.bodyMedium,color=Ink)
            }
        }
    }
}

@Composable internal fun DiaryInk(entry:DiaryEntry,onEdit:suspend (String,String)->Boolean,
    content:@Composable (text:@Composable (TextUnit)->Unit,act:(String)->Unit,enabled:Boolean)->Unit){
    val progress=remember(entry.event.id){Animatable(0f)}
    var op by remember(entry.event.id){mutableStateOf<String?>(null)}
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    val red=if(Paper.luminance()<.3f)Color(0xFFD98A7E)else Color(0xFFA2564B)
    val color=if(op=="correct")red else ContactTone.Sage.ink
    var layout by remember{mutableStateOf<TextLayoutResult?>(null)}
    content({size->
        Text(entry.line,Modifier.fillMaxWidth().drawWithContent{
            drawContent()
            layout?.let{lines->
                for(i in 0 until lines.lineCount){
                    val fraction=(progress.value*lines.lineCount-i).coerceIn(0f,1f)
                    if(fraction==0f)break
                    val x=lines.getLineLeft(i)
                    val y=(lines.getLineTop(i)+lines.getLineBottom(i))/2
                    drawLine(color,Offset(x,y),Offset(x+(lines.getLineRight(i)-x)*fraction,y),1.5.dp.toPx())
                }
            }
        },color=Ink.copy(alpha=1f-.58f*progress.value),fontFamily=FontFamily.Serif,fontSize=size,lineHeight=size*1.52f,
            onTextLayout={layout=it})
    },{action->
        if(op==null){
            op=action
            scope.launch{
                if(Settings.Global.getFloat(context.contentResolver,Settings.Global.ANIMATOR_DURATION_SCALE,1f)>0f){
                    progress.animateTo(1f,tween(260,easing=CubicBezierEasing(.23f,1f,.32f,1f)))
                    kotlinx.coroutines.delay(160)
                }
                if(!onEdit(entry.event.id,action)){progress.snapTo(0f);op=null}
            }
        }
    },op==null)
}

@Composable private fun DiaryRow(entry:DiaryEntry,expanded:String?,now:Long,open:(String?)->Unit,onEdit:suspend (String,String)->Boolean,modifier:Modifier){
    val e=entry.event
    val selected=expanded==e.id
    var quotes by remember(selected){mutableStateOf(false)}
    val spark=e.topic=="spark"
    val warm=e.touches>=2 && !spark
    val shape=RoundedCornerShape(18.dp)
    val date=reviewTimeLabel(e.at,now,ZoneId.systemDefault())
    val meta=when{
        spark->"闪念 · $date"
        warm->"$date · 反复惦记"
        e.topic=="promise"->"$date · 约定"
        e.topic=="knot"->"$date · 心结"
        else->date
    }
    val sage=ContactTone.Sage.ink
    val red=if(Paper.luminance()<.3f)Color(0xFFD98A7E)else Color(0xFFA2564B)
    val opacity by animateFloatAsState(if(expanded!=null && !selected).45f else 1f,label="便签展开")
    Column(modifier.fillMaxWidth().padding(horizontal=16.dp).animateContentSize().alpha(opacity)){
        if(selected){
            Column(Modifier.fillMaxWidth().padding(vertical=6.dp).shadow(2.dp,shape).background(Paper,shape)
                .border(.5.dp,Line,shape).padding(16.dp).testTag("diary-open"),verticalArrangement=Arrangement.spacedBy(8.dp)){
                DiaryInk(entry,onEdit){body,act,enabled->
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Text(meta,Modifier.weight(1f),color=Muted,style=MaterialTheme.typography.labelSmall)
                        Text("收起",Modifier.clickable(enabled){open(null)}.padding(6.dp),color=Muted,style=MaterialTheme.typography.bodySmall)
                    }
                    body(19.sp)
                    HorizontalDivider(thickness=.5.dp,color=Line)
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Text("源自 ${entry.quotes.size} 句原话 "+if(quotes)"▴" else "▾",
                            Modifier.weight(1f).clickable(enabled){quotes=!quotes}.padding(vertical=10.dp).testTag("diary-origin"),
                            style=MaterialTheme.typography.bodySmall,color=Muted)
                        Text("记错了",Modifier.clickable(enabled){act("correct")}.padding(8.dp),color=red,style=MaterialTheme.typography.bodySmall)
                        Text("已了却",Modifier.background(ContactTone.Sage.fill,CircleShape).clickable(enabled){act("settle")}
                            .padding(horizontal=12.dp,vertical=7.dp),color=sage,fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.bodySmall)
                    }
                    if(quotes)DiaryQuotes(entry.quotes,now)
                }
            }
        }else{
            Row(Modifier.fillMaxWidth().clickable{open(e.id)}.padding(horizontal=4.dp,vertical=13.dp),
                horizontalArrangement=Arrangement.spacedBy(11.dp),verticalAlignment=Alignment.Top){
                Spacer(Modifier.padding(top=7.dp).size(6.dp).then(when{
                    warm->Modifier.background(sage,CircleShape)
                    spark->Modifier.border(1.dp,Muted.copy(alpha=.6f),CircleShape)
                    else->Modifier.background(Muted.copy(alpha=.75f),CircleShape)
                }))
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)){
                    Text(entry.line,color=if(spark)Muted else Ink,style=MaterialTheme.typography.bodyLarge.copy(fontSize=14.5.sp,lineHeight=22.sp))
                    Text(meta,style=MaterialTheme.typography.labelSmall,color=Muted)
                }
                Text("›",color=Muted.copy(alpha=.5f))
            }
            HorizontalDivider(color=Line,thickness=.5.dp)
        }
    }
}
