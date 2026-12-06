package app.lianxu.independent

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.net.URI

private enum class ReceiptIcon { Recall, Write, Source, Chevron }

@Composable private fun ReceiptGlyph(kind:ReceiptIcon,ink:Color,modifier:Modifier=Modifier) {
    Canvas(modifier.size(if(kind==ReceiptIcon.Chevron)12.dp else 15.dp)) {
        scale(size.width/24f, size.height/24f, Offset.Zero) {
            fun stroke(vararg points:Pair<Int,Int>) {
                val path=Path().apply {
                    moveTo(points.first().first.toFloat(),points.first().second.toFloat())
                    points.drop(1).forEach { (x,y)->lineTo(x.toFloat(),y.toFloat()) }
                }
                drawPath(path,ink,style=Stroke(1.7f,cap=StrokeCap.Round,join=StrokeJoin.Round))
            }
            when(kind) {
                ReceiptIcon.Recall -> { stroke(10 to 4,12 to 10,18 to 12,12 to 14,10 to 20,8 to 14,2 to 12,8 to 10,10 to 4);stroke(18 to 3,18 to 8);stroke(16 to 5,21 to 5) }
                ReceiptIcon.Write -> { stroke(4 to 19,5 to 14,16 to 3,20 to 7,9 to 18,4 to 19);stroke(14 to 5,18 to 9) }
                ReceiptIcon.Source -> stroke(6 to 3,18 to 3,18 to 21,12 to 17,6 to 21,6 to 3)
                ReceiptIcon.Chevron -> stroke(5 to 9,12 to 16,19 to 9)
            }
        }
    }
}

private fun recallTitle(group:RecallReceiptGroup):String {
    val hits=group.items.flatMap{it.recallRefs.orEmpty()}.filterNotNull().distinctBy{it.kind to it.id}
    return if(group.succeeded && hits.isNotEmpty()) "想起了 "+hits.size+" 段回忆" else group.label()
}

private sealed class Receipt(val tag:String,val text:String,val icon:ReceiptIcon,val opens:Boolean=true) {
    class Recall(val group:RecallReceiptGroup):Receipt("recall-toggle-"+group.id,recallTitle(group),ReceiptIcon.Recall)
    class Write(val item:ChatToolActivity):Receipt("tool-receipt-toggle-"+item.id,if(item.canOpenMemory)"记下了 1 件事" else item.label(),ReceiptIcon.Write,item.canOpenMemory || item.detail.isNotBlank())
    class Batch(val pill:MemoryPill,canOpen:Boolean=pill.savedCount>0):Receipt("memory-pill-box-"+pill.batchId,pill.text,ReceiptIcon.Write,canOpen)
    class Sources(val items:List<ResearchEvidence>):Receipt("research-receipt-done",if(items.size==1)items.first().title else items.first().title.substringBefore(" · ")+"等 "+items.size+" 处来源",ReceiptIcon.Source)
}

internal fun ChatToolActivity.belowReply() = state !in setOf("running","staged",ChatToolActivity.SUPERSEDED) &&
    (tool in ChatToolActivity.RECALL_TOOLS || tool=="agent_memory_update")

@Composable internal fun HistoricalBatchChip(pill:MemoryPill,onClick:(()->Unit)?) {
    val reduced=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor==0f
    ReceiptChip(Receipt.Batch(pill,onClick!=null && pill.savedCount>0),false,reduced){onClick?.invoke()}
}

@Composable private fun ReceiptChip(receipt:Receipt,open:Boolean,reduced:Boolean,toggle:()->Unit) {
    val interaction=remember{MutableInteractionSource()}
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if(pressed && !reduced).97f else 1f,if(reduced)snap() else spring(stiffness=460f),label="轻按")
    val rotation by animateFloatAsState(if(open)180f else 0f,if(reduced)snap() else tween(200),label="回执箭头")
    val dark=Paper.luminance()<.5f
    val ink=if(dark)Color(0xFFD8CEC4) else Color(0xFF574B41)
    val fill=if(dark){if(pressed||open)Color(0xFF453D36) else Color(0xFF3A332D)}else{if(pressed||open)Color(0xFFDFD5C8) else Color(0xFFE8E0D6)}
    val action=if(receipt.opens) Modifier.clickable(interactionSource=interaction,indication=null,role=Role.Button,onClick=toggle)
        .semantics{stateDescription=if(open)"已展开" else "已收起"} else Modifier
    Row(Modifier.scale(scale).clip(RoundedCornerShape(50)).background(fill).then(action).testTag(receipt.tag)
        .padding(horizontal=10.dp,vertical=5.dp),horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically){
        ReceiptGlyph(receipt.icon,ink)
        Text(receipt.text,Modifier.weight(1f,fill=false),color=ink,style=MaterialTheme.typography.labelMedium,maxLines=if(receipt is Receipt.Sources)2 else Int.MAX_VALUE,overflow=TextOverflow.Ellipsis)
        if(receipt.opens) ReceiptGlyph(ReceiptIcon.Chevron,ink,Modifier.rotate(rotation))
    }
}

@Composable internal fun ChatReceiptStrip(activities:List<ChatToolActivity>,research:ResearchTask?,batches:List<MemoryPill>,
    loadRecall:suspend(List<ChatToolActivity>)->List<RecallContentPart>,loadMemory:suspend(String)->StoredMemory?,
    loadBatch:suspend(String)->MemoryPillDetails,modifier:Modifier=Modifier) {
    val entries=remember(activities,research,batches) { buildList {
        val receipts=activities.filter{it.belowReply()}
        val groups=recallReceiptGroups(receipts)
        for(item in receipts) {
            val group=groups[item.id]
            if(group?.id==item.id)add(Receipt.Recall(group))
            if(item.tool=="agent_memory_update")add(Receipt.Write(item))
        }
        batches.forEach{add(Receipt.Batch(it))}
        if(research?.state=="done") ResearchEvidence.decode(research.evidence).takeIf{it.isNotEmpty()}?.let{add(Receipt.Sources(it))}
    } }
    if(entries.isEmpty())return
    var selected by remember{mutableStateOf<String?>(null)}
    val reduced=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor==0f
    Column(modifier.padding(top=6.dp), verticalArrangement=Arrangement.spacedBy(6.dp)) {
        entries.forEach { entry -> key(entry.tag) {
            val open = selected == entry.tag
            val tag = when(entry) {
                is Receipt.Recall -> "tool-result-" + entry.group.id
                is Receipt.Write -> "tool-result-" + entry.item.id
                is Receipt.Batch -> "memory-pill-" + entry.pill.batchId
                is Receipt.Sources -> "research-source-chip"
            }
            Column {
                Box(Modifier.testTag(tag)) {
                    ReceiptChip(entry, open, reduced) { selected = if (open) null else entry.tag }
                }
                val drawer = updateTransition(open, label="展开回执")
                val anchor = remember { BringIntoViewRequester() }
                LaunchedEffect(open, drawer.currentState, drawer.isRunning) {
                    if (open && drawer.currentState && !drawer.isRunning) {
                        withFrameNanos { }
                        anchor.bringIntoView()
                    }
                }
                val resize = if (reduced) snap() else spring<IntSize>(dampingRatio=.92f, stiffness=500f)
                drawer.AnimatedVisibility(
                    visible={it},
                    enter=expandVertically(resize, expandFrom=Alignment.Top) + fadeIn(if (reduced) snap() else tween(120)),
                    exit=if (selected != null) ExitTransition.None else shrinkVertically(resize, shrinkTowards=Alignment.Top)
                ) {
                    Column(Modifier.padding(top=6.dp).bringIntoViewRequester(anchor).testTag("receipt-detail-" + entry.tag)
                        .widthIn(max=290.dp).clip(RoundedCornerShape(14.dp)).background(Paper)
                        .heightIn(max=220.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                        verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        ReceiptDetails(entry, loadRecall, loadMemory, loadBatch)
                    }
                }
            }
        } }
    }
}

@Composable private fun ReceiptDetails(
    entry: Receipt,
    loadRecall: suspend (List<ChatToolActivity>) -> List<RecallContentPart>,
    loadMemory: suspend (String) -> StoredMemory?,
    loadBatch: suspend (String) -> MemoryPillDetails
) {
    when(entry){
        is Receipt.Sources->{
            val uri=LocalUriHandler.current
            Column(Modifier.testTag("research-sources"),verticalArrangement=Arrangement.spacedBy(6.dp)){
                entry.items.forEach { source ->
                    Text(source.title,style=MaterialTheme.typography.titleSmall,color=Ink)
                    Text(source.excerpt,style=MaterialTheme.typography.bodySmall,color=Ink)
                    Text(URI(source.url).host+" ↗",Modifier.clip(RoundedCornerShape(50)).background(ChatBarBackground)
                        .clickable{runCatching{uri.openUri(source.url)}}.padding(horizontal=8.dp,vertical=3.dp),style=MaterialTheme.typography.labelSmall,color=Muted)
                }
            }
        }
        is Receipt.Recall->{
            val parts by produceState<List<RecallContentPart>?>(null,entry.group.items,loadRecall){
                value=try{loadRecall(entry.group.items)}catch(e:kotlinx.coroutines.CancellationException){throw e}catch(_:Exception){unavailableRecallContents(entry.group.items)}
            }
            Column(Modifier.testTag("recall-results-"+entry.group.id),verticalArrangement=Arrangement.spacedBy(4.dp)){
                if(parts==null) DetailText("正在读取…")
                parts.orEmpty().forEach{part->when(part){
                    is RecallContentPart.Text->DetailText(part.value)
                    is RecallContentPart.Status->{DetailText(part.value);if(part.detail.isNotBlank())DetailText(part.detail)}
                    RecallContentPart.Deleted->DetailText("内容已删除")
                    RecallContentPart.Unavailable->DetailText("详情不可用")
                }}
            }
        }
        is Receipt.Write->{
            val item=entry.item
            if(!item.canOpenMemory) DetailText(item.detail)
            else {
                val value by produceState<ChatMemoryPeek>(ChatMemoryPeek.Loading,item.memoryId,loadMemory){
                    value=try{memoryPeekOf(loadMemory(requireNotNull(item.memoryId)))}catch(e:kotlinx.coroutines.CancellationException){throw e}catch(_:Exception){ChatMemoryPeek.Unreadable}
                }
                val text=when(val peek=value){ChatMemoryPeek.Loading->"正在读取…";ChatMemoryPeek.Deleted->"这条记忆已删除";ChatMemoryPeek.Unreadable->"暂时读不到这条记忆";is ChatMemoryPeek.Saved->peek.text}
                Text(text,Modifier.testTag("memory-peek-"+item.id),color=Ink,style=MaterialTheme.typography.bodyMedium)
            }
        }
        is Receipt.Batch->{
            val details by produceState<MemoryPillDetails?>(null,entry.pill.batchId,loadBatch){value=loadBatch(entry.pill.batchId)}
            when(val result=details){null->DetailText("正在读取…");MemoryPillDetails.Unavailable->DetailText("详情不可用")
                is MemoryPillDetails.Available->if(result.items.isEmpty())DetailText("暂无可查看的记忆") else result.items.forEach{DetailText((it.text?:"已删除")+if(it.updated)"（已更新）" else "")}}
        }
    }
}
@Composable private fun DetailText(text:String){ Text(text,style=MaterialTheme.typography.bodyMedium,color=Ink) }
