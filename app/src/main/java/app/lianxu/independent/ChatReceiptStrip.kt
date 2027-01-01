package app.lianxu.independent

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import kotlinx.coroutines.CancellationException
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.URI

private enum class ReceiptIcon { Recall, Write, Appointment, Plugin, Source, Chevron }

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
                ReceiptIcon.Appointment -> {
                    drawCircle(ink,8.6f,Offset(12f,12f),style=Stroke(1.75f))
                    stroke(12 to 7,12 to 12,16 to 14)
                }
                ReceiptIcon.Plugin -> {
                    stroke(5 to 4,19 to 4,19 to 20,5 to 20,5 to 4)
                    stroke(9 to 9,15 to 9)
                    stroke(9 to 13,15 to 13)
                }
                ReceiptIcon.Source -> stroke(6 to 3,18 to 3,18 to 21,12 to 17,6 to 21,6 to 3)
                ReceiptIcon.Chevron -> stroke(9 to 5,16 to 12,9 to 19)
            }
        }
    }
}

internal fun ChatToolActivity.belowReply() = state !in setOf("running","staged",ChatToolActivity.SUPERSEDED) &&
    (tool in ChatToolActivity.RECALL_TOOLS || tool=="agent_memory_update" ||
        tool==AppointmentTool.NAME || tool==RelationshipRecall.NAME || isPluginTool() ||
        (tool==ResearchRuntime.TOOL && state=="success"))

internal fun visibleReceiptBatches(batches:List<MemoryPill>,hasOtherActivity:Boolean):List<MemoryPill> {
    val positive=batches.filter{it.savedCount>0}.sortedWith(compareBy<MemoryPill>({it.created},{it.batchId}))
    if(positive.isNotEmpty())return positive
    if(hasOtherActivity)return emptyList()
    return batches.take(1)
}

private val appointmentClockPattern = Regex("""时间：(\d{4})-(\d{2})-(\d{2}) (\d{2}:\d{2})""")

private fun appointmentShortTime(detail:String):String? {
    val match=appointmentClockPattern.find(detail)?:return null
    val month=match.groupValues[2].toIntOrNull()?:return null
    val day=match.groupValues[3].toIntOrNull()?:return null
    return "${month}月${day}日 ${match.groupValues[4]}"
}

internal class ReplyReceipt(
    val recalls: List<ChatToolActivity>,
    val writes: List<ChatToolActivity>,
    val batches: List<MemoryPill>,
    val sources: List<ResearchEvidence>,
    val appointments: List<ChatToolActivity> = emptyList(),
    val relations: List<ChatToolActivity> = emptyList(),
    val plugins: List<ChatToolActivity> = emptyList(),
) {
    val recalled = recalls.flatMap { it.recallRefs.orEmpty().filterNotNull() }.distinctBy { it.kind to it.id }.size
    val updatedWrites = writes.count { it.canOpenMemory && it.isMemoryUpdate }
    val addedWrites = writes.count { it.canOpenMemory && !it.isMemoryUpdate }
    val batchSaved = batches.sumOf { it.savedCount }
    val saved = updatedWrites + addedWrites + batchSaved
    val hasMemory = recalls.isNotEmpty() || writes.isNotEmpty() || batches.isNotEmpty()
    val hasAppointment = appointments.isNotEmpty()
    val hasPlugins = plugins.isNotEmpty()
    val hasDetails = recalls.isNotEmpty() || writes.any { it.canOpenMemory || it.detail.isNotBlank() || it.state == ChatToolActivity.RETRACTED } ||
        batches.any { it.savedCount > 0 } || hasAppointment || hasPlugins || relations.isNotEmpty() || sources.isNotEmpty()
    val isEmpty = !hasMemory && !hasAppointment && !hasPlugins && relations.isEmpty() && sources.isEmpty()
    /** 真正执行过的回想：跳过和已停止的记录不算命中，也不算没命中。 */
    private val activeRecalls = recalls.filter { it.state != ChatToolActivity.SKIPPED && it.state != ChatToolActivity.STOPPED }
    internal val recallsFound = activeRecalls.isNotEmpty() &&
        activeRecalls.all { it.state=="success" && !it.recallRefs.isNullOrEmpty() && null !in it.recallRefs }
    private val appointmentsOk = appointments.all { it.state=="success" }
    private val pluginsOk = plugins.all { it.state=="success" }
    private val relationsOk = relations.isNotEmpty() && relations.all { it.state=="success" }
    private val counted = (recalls.isEmpty() || recallsFound) &&
        writes.all { it.canOpenMemory } && batches.all { it.savedCount>0 } && appointmentsOk && pluginsOk &&
        (relations.isEmpty() || relationsOk)

    val summary: String get() {
        if (!hasMemory && !hasAppointment && !hasPlugins) {
            if (sources.isEmpty()) return RecallReceiptGroup(relations).label()
            if (relations.isNotEmpty()) return RecallReceiptGroup(relations).label()+" · 来源"
            return sources.first().title
        }
        if (!hasMemory && !hasAppointment && relations.isEmpty() && sources.isEmpty()) {
            return if (plugins.size == 1) plugins.single().label()
            else if (pluginsOk) "已使用 ${plugins.size} 项扩展"
            else "扩展记录"
        }
        if (!hasMemory && !hasPlugins && sources.isEmpty()) {
            if (appointments.size == 1) {
                val one = appointments.single()
                if (one.state != "success") return one.label()
                val shortTime = appointmentShortTime(one.detail)
                val base = one.label()
                return if (shortTime != null && one.operation != "list") "$base · $shortTime" else base
            }
            return if (appointmentsOk) "安排了 ${appointments.size} 次联系" else "联系安排记录"
        }
        if (sources.isEmpty() && !hasAppointment && !hasPlugins && writes.isEmpty() && batches.isEmpty()) return if (counted)
            "想起了 $recalled 段回忆" else RecallReceiptGroup(recalls).label()
        if (sources.isEmpty() && !hasAppointment && !hasPlugins && recalls.isEmpty() && relations.isEmpty()) {
            if (batches.size==1 && writes.isEmpty()) return batches.single().text
            if (batches.isEmpty() && writes.size==1 && !writes.single().canOpenMemory) return writes.single().label()
            if (counted) return when {
                updatedWrites>0 && addedWrites==0 && batchSaved==0 -> "更新了 $updatedWrites 条记忆"
                updatedWrites==0 -> "记下了 $saved 件事"
                else -> "记忆变动（$saved）"
            }
        }
        val kinds = buildList {
            if (recalls.isNotEmpty() || relations.isNotEmpty()) add("回忆")
            if (writes.isNotEmpty() || batches.isNotEmpty()) add(if (saved>0 && counted) "记下" else "记忆记录")
            if (hasAppointment) add(if (appointmentsOk) "预约" else "联系安排")
            if (hasPlugins) add("扩展")
            if (sources.isNotEmpty()) add("来源")
        }
        return kinds.joinToString(" · ")+(if(counted) "（"+(recalled+saved+appointments.size+plugins.size+relations.size+sources.size)+"）" else "")
    }
}

internal fun replyReceiptWrites(finished:List<ChatToolActivity>):List<ChatToolActivity> {
    val rawWrites=finished.filter { it.tool=="agent_memory_update" }
    val landedOps=rawWrites.filter { it.canOpenMemory && !it.retracts && !it.operation.isNullOrBlank() }
        .map { it.attempt to it.operation!! }.toSet()
    val filtered=rawWrites.filterNot { item ->
        item.state=="failed" && !item.retracts && (
            item.operation==ChatToolActivity.PARAM_ERROR_WRITE ||
            item.operation?.startsWith(ChatToolActivity.RETRIED_WRITE_PREFIX)==true &&
                (item.attempt to item.operation.removePrefix(ChatToolActivity.RETRIED_WRITE_PREFIX)) in landedOps
        )
    }
    val preferredRetracts=filtered.filter { it.state==ChatToolActivity.RETRACTED && it.retracts && it.detail.isNotBlank() }
        .map { it.attempt to it.detail.trim() }.toSet()
    val seenRetracted=mutableSetOf<Pair<Int,String>>()
    val retractedDeduped=filtered.filter { item ->
        if(item.state!=ChatToolActivity.RETRACTED)return@filter true
        val norm=item.detail.trim()
        if(norm.isEmpty())return@filter true
        val key=item.attempt to norm
        if(!item.retracts && key in preferredRetracts)return@filter false
        seenRetracted.add(key)
    }
    val chosenByOp=mutableMapOf<Pair<Int,String>,ChatToolActivity>()
    fun terminal(item:ChatToolActivity)=item.canOpenMemory || item.state==ChatToolActivity.RETRACTED
    retractedDeduped.forEach { item ->
        val op=item.operation?.takeIf { it.isNotBlank() } ?: return@forEach
        val key=item.attempt to op
        val prev=chosenByOp[key]
        if(prev==null || (!terminal(prev) && terminal(item))) chosenByOp[key]=item
    }
    val emittedOps=mutableSetOf<Pair<Int,String>>()
    return retractedDeduped.filter { item ->
        val op=item.operation?.takeIf { it.isNotBlank() } ?: return@filter true
        val key=item.attempt to op
        if(chosenByOp[key]!==item)return@filter false
        emittedOps.add(key)
    }
}

internal fun replyReceiptAppointments(finished:List<ChatToolActivity>):List<ChatToolActivity> {
    val raw=finished.filter { it.tool == AppointmentTool.NAME }
    val succeededAttempts=raw.filter { it.state == "success" }.map { it.attempt }.toSet()
    return raw.filterNot { it.state == "failed" && it.attempt in succeededAttempts }
}

@Composable internal fun rememberReplyReceipt(activities:List<ChatToolActivity>,research:ResearchTask?,batches:List<MemoryPill>) =
    remember(activities,research,batches) {
        val finished = activities.filter { it.belowReply() }
        val recalls=finished.filter { it.tool in ChatToolActivity.RECALL_TOOLS && it.operation!=ChatToolActivity.RETRACTED_ONLY_RECALL && it.state!="unknown" }
        val relations=finished.filter { it.tool==RelationshipRecall.NAME && it.state!="unknown" }
        val writes=replyReceiptWrites(finished)
        val appointments=replyReceiptAppointments(finished)
        val plugins=finished.filter { it.isPluginTool() }
        val sources=if (research?.state=="done") ResearchEvidence.decode(research.evidence) else emptyList()
        ReplyReceipt(recalls,writes,
            visibleReceiptBatches(batches,recalls.isNotEmpty()||relations.isNotEmpty()||writes.isNotEmpty()||appointments.isNotEmpty()||plugins.isNotEmpty()||sources.isNotEmpty()),sources,appointments,relations,plugins)
    }

@Composable internal fun ReceiptChip(receipt:ReplyReceipt,tag:String,modifier:Modifier=Modifier,onClick:(()->Unit)?) {
    if(receipt.isEmpty)return
    val interaction=remember{MutableInteractionSource()}
    val pressed by interaction.collectIsPressedAsState()
    val reduced=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor==0f
    val scale by animateFloatAsState(if(pressed && !reduced).97f else 1f,if(reduced)snap() else spring(stiffness=460f),label="轻按")
    val dark=Paper.luminance()<.5f
    val ink=if(dark)Color(0xFFD8CEC4) else Color(0xFF574B41)
    val fill=if(dark){if(pressed)Color(0xFF453D36) else Color(0xFF3A332D)}else{if(pressed)Color(0xFFDFD5C8) else Color(0xFFE8E0D6)}
    val icon=when {
        receipt.recalls.isNotEmpty()||receipt.relations.isNotEmpty()->ReceiptIcon.Recall
        receipt.hasMemory->ReceiptIcon.Write
        receipt.hasAppointment->ReceiptIcon.Appointment
        receipt.hasPlugins->ReceiptIcon.Plugin
        else->ReceiptIcon.Source
    }
    val action=onClick?.takeIf { receipt.hasDetails }
    Row(modifier.scale(scale).clip(RoundedCornerShape(50)).background(fill).then(
        if(action!=null) Modifier.clickable(interactionSource=interaction,indication=null,role=Role.Button,onClick=action) else Modifier
    ).testTag(tag).padding(horizontal=10.dp,vertical=5.dp),horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically) {
        ReceiptGlyph(icon,ink)
        Text(receipt.summary,Modifier.weight(1f,fill=false),color=ink,style=MaterialTheme.typography.labelMedium,
            maxLines=if(receipt.sources.isNotEmpty())1 else Int.MAX_VALUE,overflow=TextOverflow.Ellipsis)
        if (!receipt.hasMemory && !receipt.hasAppointment && receipt.sources.size > 1) {
            Text("· 等 ${receipt.sources.size} 处来源", color=ink, style=MaterialTheme.typography.labelMedium,
                maxLines=1, softWrap=false, overflow=TextOverflow.Ellipsis)
        }
        if(action!=null) ReceiptGlyph(ReceiptIcon.Chevron,ink)
    }
}

internal enum class ReceiptTab(val key:String) { WRITE("write"), RECALL("recall"), RECORD("record"), APPOINTMENT("appointment"), PLUGIN("plugin"), SOURCE("source") }
private data class ReceiptSection(val tab:ReceiptTab,val tabLabel:String,val count:Int?=null)

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ReplyReceiptSheet(receipt:ReplyReceipt,
    loadRecall:suspend(List<ChatToolActivity>)->List<RecallContentPart>,loadMemory:suspend(String)->StoredMemory?,
    loadBatch:suspend(String)->MemoryPillDetails,ownerId:Any?=null,onDismiss:()->Unit) {
    val windowHeight=with(LocalDensity.current){LocalWindowInfo.current.containerSize.height.toDp()}
    val title=when {
        receipt.recalls.isEmpty() && receipt.relations.isNotEmpty() && !receipt.hasMemory && !receipt.hasAppointment && !receipt.hasPlugins && receipt.sources.isEmpty() -> "这条回复的回想记录"
        !receipt.hasMemory && !receipt.hasAppointment && !receipt.hasPlugins && receipt.relations.isEmpty() -> "参考来源（"+receipt.sources.size+"）"
        !receipt.hasMemory && !receipt.hasAppointment && receipt.relations.isEmpty() && receipt.sources.isEmpty() -> "这条回复的扩展记录"
        !receipt.hasMemory && !receipt.hasPlugins && receipt.sources.isEmpty() && receipt.relations.isEmpty() -> "这条回复的联系安排"
        receipt.sources.isEmpty() && !receipt.hasAppointment && !receipt.hasPlugins && receipt.relations.isEmpty() -> "这条回复的记忆记录"
        receipt.sources.isEmpty() && !receipt.hasPlugins && receipt.relations.isEmpty() -> "这条回复的记忆与安排"
        else -> "这条回复的记录与来源"
    }
    val hasMemoryGroup=receipt.writes.isNotEmpty()||receipt.batches.isNotEmpty()
    val writesDone=hasMemoryGroup&&receipt.saved>0&&receipt.writes.all{it.canOpenMemory}
    val hasMemoryChanges=receipt.writes.any{it.canOpenMemory||it.state==ChatToolActivity.RETRACTED}||receipt.batches.any{it.savedCount>0}
    val recordCount=receipt.writes.count{it.canOpenMemory||it.state==ChatToolActivity.RETRACTED}+receipt.batches.sumOf{it.savedCount}
    val recallsDone=receipt.recalled>0&&receipt.recallsFound
    val recallsAllOk=recallsDone&&receipt.relations.all{it.state=="success"}
    val sections=buildList {
        if(hasMemoryGroup)add(
            if(writesDone){
                val label=when{
                    receipt.updatedWrites>0 && receipt.addedWrites==0 && receipt.batchSaved==0 -> "刚更新"
                    receipt.updatedWrites>0 -> "记忆变动"
                    else -> "刚记下"
                }
                ReceiptSection(ReceiptTab.WRITE,label,receipt.saved)
            }
            else ReceiptSection(ReceiptTab.RECORD,if(hasMemoryChanges)"记忆变动" else "记忆记录",recordCount.takeIf{hasMemoryChanges&&it>0})
        )
        if(receipt.recalls.isNotEmpty()||receipt.relations.isNotEmpty())add(
            ReceiptSection(ReceiptTab.RECALL,if(recallsAllOk)"想起的回忆" else "回想记录",receipt.recalled.takeIf{recallsAllOk})
        )
        if(receipt.hasAppointment)add(ReceiptSection(ReceiptTab.APPOINTMENT,"联系安排",receipt.appointments.size))
        if(receipt.hasPlugins)add(ReceiptSection(ReceiptTab.PLUGIN,"扩展",receipt.plugins.size))
        if(receipt.sources.isNotEmpty())add(ReceiptSection(ReceiptTab.SOURCE,"参考来源",receipt.sources.size))
    }
    val defaultTab=when {
        sections.any{it.tab==ReceiptTab.WRITE}->ReceiptTab.WRITE
        sections.any{it.tab==ReceiptTab.RECALL}->ReceiptTab.RECALL
        sections.any{it.tab==ReceiptTab.RECORD}->ReceiptTab.RECORD
        sections.any{it.tab==ReceiptTab.APPOINTMENT}->ReceiptTab.APPOINTMENT
        sections.any{it.tab==ReceiptTab.PLUGIN}->ReceiptTab.PLUGIN
        else->ReceiptTab.SOURCE
    }
    var selectedTab by remember(ownerId,sections.map{it.tab}) { mutableStateOf(defaultTab) }
    val activeTab=if(sections.any{it.tab==selectedTab})selectedTab else defaultTab
    val showTabs=sections.size>=2
    val singleSectionCount=if(!showTabs) sections.singleOrNull()?.takeIf{it.tab!=ReceiptTab.SOURCE}?.count?.takeIf{it>0} else null
    ModalBottomSheet(onDismissRequest=onDismiss,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
        containerColor=ChatBarBackground,shape=RoundedCornerShape(topStart=22.dp,topEnd=22.dp),
        dragHandle=null,modifier=Modifier.testTag("receipt-sheet")) {
        Column(Modifier.fillMaxWidth().heightIn(max=windowHeight*.7f).padding(horizontal=18.dp)) {
            Spacer(Modifier.align(Alignment.CenterHorizontally).padding(top=10.dp).size(34.dp,4.dp)
                .background(Muted.copy(alpha=.35f),RoundedCornerShape(50)))
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp),
                ) {
                    Text(title,Modifier.weight(1f,fill=false),style=MaterialTheme.typography.titleMedium,color=Ink,
                        maxLines=1,overflow=TextOverflow.Ellipsis)
                    if(singleSectionCount!=null) {
                        Text("共 $singleSectionCount 条",Modifier.testTag("receipt-total-count"),
                            style=MaterialTheme.typography.labelMedium,color=Muted,maxLines=1,softWrap=false)
                    }
                }
                SoftIconButton(onClick=onDismiss,modifier=Modifier.testTag("receipt-close").semantics{contentDescription="关闭详情"}) {
                    Box(Modifier.size(26.dp).background(Accent,RoundedCornerShape(50)),contentAlignment=Alignment.Center){Text("×",color=Ink,style=MaterialTheme.typography.titleMedium)}
                }
            }
            if(showTabs) ReceiptTabBar(sections,activeTab,onSelect={selectedTab=it})
            key(ownerId,activeTab){
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(top=if(showTabs)14.dp else 8.dp,bottom=20.dp),
                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    if(activeTab==ReceiptTab.RECALL&&(receipt.recalls.isNotEmpty()||receipt.relations.isNotEmpty())) {
                        if (receipt.recalls.isNotEmpty()) {
                            val parts by key(receipt.recalls,loadRecall) { produceState<List<RecallContentPart>?>(null) {
                                value=try { loadRecall(receipt.recalls) } catch(e:CancellationException){throw e}
                                catch(_:Exception){unavailableRecallContents(receipt.recalls)}
                            } }
                            if(parts==null) Box(Modifier.padding(vertical=8.dp)){ DetailText("正在读取…") }
                            else RecallThreadList(parts.orEmpty())
                        }
                        if (receipt.relations.isNotEmpty()) {
                            SectionLabel("关系回想")
                            DetailCard { DetailText(RecallReceiptGroup(receipt.relations).label()) }
                        }
                    }
                    if((activeTab==ReceiptTab.WRITE||activeTab==ReceiptTab.RECORD)&&hasMemoryGroup) {
                        MemoryChangesCard(receipt.writes,receipt.batches,loadMemory,loadBatch)
                    }
                    if(activeTab==ReceiptTab.APPOINTMENT&&receipt.hasAppointment) {
                        receipt.appointments.forEach { item -> DetailCard {
                            Text(item.label(),style=MaterialTheme.typography.titleSmall,color=Ink)
                            DetailText(item.detail.ifBlank { "已记录本次联系安排" })
                        } }
                    }
                    if(activeTab==ReceiptTab.PLUGIN&&receipt.hasPlugins) {
                        receipt.plugins.forEach { item -> DetailCard {
                            Text(item.label(),style=MaterialTheme.typography.titleSmall,color=Ink)
                            if(item.detail.isNotBlank()) DetailText(item.detail)
                        } }
                    }
                    if(activeTab==ReceiptTab.SOURCE&&receipt.sources.isNotEmpty()) {
                        Column(Modifier.fillMaxWidth().testTag("research-sources"),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            receipt.sources.forEachIndexed { index, source -> key(source.url) { SourceDetailCard(source, index) } }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun ReceiptTabBar(sections:List<ReceiptSection>,activeTab:ReceiptTab,onSelect:(ReceiptTab)->Unit){
    val density=LocalDensity.current
    val reduced=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor==0f
    val positions=remember(sections.map{it.tab}){mutableStateMapOf<ReceiptTab,Pair<Float,Float>>()}
    val activePos=positions[activeTab]
    val targetX=if(activePos!=null) with(density){ (activePos.first+activePos.second/2f).toDp()-12.dp } else 0.dp
    val indicatorX by animateDpAsState(
        targetValue=targetX,
        animationSpec=if(reduced||activePos==null)snap() else tween(220,easing=CubicBezierEasing(.23f,1f,.32f,1f)),
        label="回执页签指示线",
    )
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
            Row(horizontalArrangement=Arrangement.spacedBy(20.dp),verticalAlignment=Alignment.CenterVertically) {
                sections.forEach{section->
                    val active=section.tab==activeTab
                    val interaction=remember{MutableInteractionSource()}
                    Row(
                        Modifier.onGloballyPositioned{coords->
                            positions[section.tab]=coords.positionInParent().x to coords.size.width.toFloat()
                        }
                            .clickable(interactionSource=interaction,indication=null,role=Role.Tab){onSelect(section.tab)}
                            .testTag("receipt-tab-${section.tab.key}")
                            .padding(top=6.dp,bottom=10.dp),
                        verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            section.tabLabel,
                            style=MaterialTheme.typography.titleSmall,
                            fontWeight=if(active)FontWeight.SemiBold else FontWeight.Normal,
                            color=if(active)Ink else Muted,
                            maxLines=1,
                        )
                        section.count?.let{count->
                            Text(
                                count.toString(),
                                style=MaterialTheme.typography.labelSmall,
                                color=Muted.copy(alpha=.78f),
                                maxLines=1,
                            )
                        }
                    }
                }
            }
            if(activePos!=null){
                Box(
                    Modifier.align(Alignment.BottomStart)
                        .offset(x=indicatorX)
                        .size(width=24.dp,height=2.dp)
                        .background(GreenText,RoundedCornerShape(50)),
                )
            }
        }
        HorizontalDivider(thickness=.5.dp,color=Line.copy(alpha=.65f))
    }
}

@Composable private fun RecallThreadList(parts:List<RecallContentPart>){
    val dark=Paper.luminance()<.5f
    val beadFill=Paper
    val lineColor=if(dark)Color(0xFF564B41) else Color(0xFFD2C5B6)
    val beadStroke=if(dark)Color(0xFFD0B9A3) else Color(0xFF8D7661)
    val haloColor=beadStroke.copy(alpha=.14f)
    Column(Modifier.fillMaxWidth()) {
        parts.forEachIndexed{index,part->
            val isFirst=index==0
            val isLast=index==parts.lastIndex
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                Canvas(Modifier.width(20.dp).fillMaxHeight()) {
                    val cx=size.width/2f
                    val cy=11.dp.toPx()
                    val beadR=3.5.dp.toPx()
                    val lineW=1.5.dp.toPx()
                    if(!isFirst) drawLine(lineColor,Offset(cx,0f),Offset(cx,(cy-beadR-1.5.dp.toPx()).coerceAtLeast(0f)),strokeWidth=lineW)
                    if(!isLast) drawLine(lineColor,Offset(cx,cy+beadR+1.5.dp.toPx()),Offset(cx,size.height),strokeWidth=lineW)
                    drawCircle(haloColor,radius=beadR+3.dp.toPx(),center=Offset(cx,cy))
                    drawCircle(beadFill,radius=beadR,center=Offset(cx,cy))
                    drawCircle(beadStroke,radius=beadR,center=Offset(cx,cy),style=Stroke(width=1.8.dp.toPx()))
                }
                Column(Modifier.weight(1f).padding(start=10.dp,bottom=if(isLast)2.dp else 15.dp),
                    verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    when(part) {
                        is RecallContentPart.Text -> FoldableRecallText(part.value,index)
                        is RecallContentPart.Status -> { DetailText(part.value);if(part.detail.isNotBlank())DetailText(part.detail) }
                        RecallContentPart.Deleted -> DetailText("内容已删除")
                        RecallContentPart.Unavailable -> DetailText("详情不可用")
                    }
                }
            }
        }
    }
}

@Composable private fun RetractedMemoryBadge(modifier:Modifier=Modifier){
    val dark=Paper.luminance()<.5f
    val fill=if(dark)Color(0x2ED46A5C) else Color(0xFFF7E8E5)
    val ink=if(dark)Color(0xFFE99285) else Color(0xFFA94438)
    val dot=if(dark)Color(0xFFE68B7E) else Color(0xFFC45344)
    Row(modifier.clip(RoundedCornerShape(50)).background(fill).padding(horizontal=8.dp,vertical=2.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(5.dp).background(dot,CircleShape))
        Text("已删除记忆",color=ink,style=MaterialTheme.typography.labelSmall,maxLines=1)
    }
}

@Composable private fun UpdatedMemoryBadge(modifier:Modifier=Modifier){
    val dark=Paper.luminance()<.5f
    val fill=if(dark)Color(0x2E72B288) else Color(0xFFE8F1EB)
    val ink=if(dark)Color(0xFF8CC9A1) else Color(0xFF3B6B4D)
    val dot=if(dark)Color(0xFF8CC9A1) else Color(0xFF4C7E5D)
    Row(modifier.clip(RoundedCornerShape(50)).background(fill).padding(horizontal=8.dp,vertical=2.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(5.dp).background(dot,CircleShape))
        Text("已更新旧记忆",color=ink,style=MaterialTheme.typography.labelSmall,maxLines=1)
    }
}

@Composable private fun AddedMemoryBadge(modifier:Modifier=Modifier){
    val dark=Paper.luminance()<.5f
    val fill=if(dark)Color(0x24C4B6A6) else Color(0xFFF1EBE2)
    val ink=if(dark)Color(0xFFBFB3A5) else Color(0xFF6E6256)
    val dot=if(dark)Color(0xFFA89C8E) else Color(0xFF9C8E80)
    Row(modifier.clip(RoundedCornerShape(50)).background(fill).padding(horizontal=8.dp,vertical=2.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(5.dp).background(dot,CircleShape))
        Text("新记下",color=ink,style=MaterialTheme.typography.labelSmall,maxLines=1)
    }
}

@Composable private fun MemoryChangeIndexRow(index:Int,content:@Composable ColumnScope.()->Unit){
    val dark=Paper.luminance()<.5f
    val idxColor=if(dark)Color(0xFF867C71) else Color(0xFFA09487)
    Row(
        Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=12.dp),
        horizontalArrangement=Arrangement.spacedBy(10.dp),
        verticalAlignment=Alignment.Top,
    ) {
        Text(
            index.toString(),
            Modifier.widthIn(min=22.dp).padding(top=2.dp).testTag("memory-change-index-$index"),
            textAlign=TextAlign.Center,
            style=MaterialTheme.typography.labelSmall.copy(
                fontSize=11.5.sp,
                fontWeight=FontWeight.SemiBold,
                fontFeatureSettings="tnum",
            ),
            color=idxColor,
            maxLines=1,
            softWrap=false,
        )
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp),content=content)
    }
}

@Composable private fun MemoryChangesCard(
    writes:List<ChatToolActivity>,
    batches:List<MemoryPill>,
    loadMemory:suspend(String)->StoredMemory?,
    loadBatch:suspend(String)->MemoryPillDetails,
){
    val batchResults=batches.map{pill->
        val details by key(pill.batchId,loadBatch) { produceState<MemoryPillDetails?>(null) {
            value=try{loadBatch(pill.batchId)}catch(e:CancellationException){throw e}catch(_:Exception){MemoryPillDetails.Unavailable}
        } }
        details
    }
    var rowCount=0
    var changeIndex=0
    @Composable fun entryDivider(){
        if(rowCount++>0) HorizontalDivider(thickness=.5.dp,color=Line.copy(alpha=.55f))
    }
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(16.dp),color=Paper,border=BorderStroke(.5.dp,Line)) {
        Column(Modifier.fillMaxWidth()) {
            writes.forEach{item->
                entryDivider()
                MemoryChangeIndexRow(++changeIndex) {
                    when {
                        item.state==ChatToolActivity.RETRACTED->{
                            RetractedMemoryBadge(Modifier.testTag("write-memory-retracted-${item.id}"))
                            val deletedBody=item.detail.trim().takeIf{it.isNotBlank()&&it!=ChatToolActivity.LEGACY_RETRACTED_DETAIL}
                            Text(deletedBody?:"这条不记了",color=Ink.copy(alpha=.84f),style=MaterialTheme.typography.bodyMedium)
                        }
                        !item.canOpenMemory->{
                            DetailText(item.label())
                            if(item.detail.isNotBlank())DetailText(item.detail)
                        }
                        else->{
                            val memory by key(item.memoryId,loadMemory) { produceState<ChatMemoryPeek>(ChatMemoryPeek.Loading) {
                                value=try{memoryPeekOf(loadMemory(requireNotNull(item.memoryId)))}catch(e:CancellationException){throw e}catch(_:Exception){ChatMemoryPeek.Unreadable}
                            } }
                            if(memory is ChatMemoryPeek.Saved){
                                if(item.isMemoryUpdate) UpdatedMemoryBadge(Modifier.testTag("write-memory-updated-${item.id}"))
                                else AddedMemoryBadge(Modifier.testTag("write-memory-added-${item.id}"))
                            }
                            val text=when(val peek=memory) { ChatMemoryPeek.Loading->"正在读取…";ChatMemoryPeek.Deleted->"这条记忆已删除"
                                ChatMemoryPeek.Unreadable->"暂时读不到这条记忆";is ChatMemoryPeek.Saved->peek.text }
                            Text(text,Modifier.testTag("memory-peek-"+item.id),color=Ink,style=MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            batchResults.forEach{details->
                when(details) {
                    null->{ entryDivider(); Box(Modifier.fillMaxWidth().padding(horizontal=15.dp,vertical=13.dp)){ DetailText("正在读取…") } }
                    MemoryPillDetails.Unavailable->{ entryDivider(); Box(Modifier.fillMaxWidth().padding(horizontal=15.dp,vertical=13.dp)){ DetailText("详情不可用") } }
                    is MemoryPillDetails.Available->if(details.items.isEmpty()){
                        entryDivider()
                        Box(Modifier.fillMaxWidth().padding(horizontal=15.dp,vertical=13.dp)){ DetailText("本次没有新增或更新的记忆") }
                    }else details.items.forEach{row->
                        entryDivider()
                        MemoryChangeIndexRow(++changeIndex) {
                            when {
                                row.updated -> UpdatedMemoryBadge(Modifier.testTag("batch-memory-updated-${row.id}"))
                                row.text!=null -> AddedMemoryBadge(Modifier.testTag("batch-memory-added-${row.id}"))
                            }
                            DetailText(row.text?:"已删除")
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun FoldableRecallText(text:String,index:Int){
    var expanded by remember(text){mutableStateOf(false)}
    var overThreeLines by remember(text){mutableStateOf(false)}
    val reduced=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor==0f
    val chevronAngle by animateFloatAsState(
        targetValue=if(expanded)180f else 0f,
        animationSpec=if(reduced)snap() else tween(200,easing=CubicBezierEasing(.23f,1f,.32f,1f)),
        label="回忆展开箭头",
    )
    Column(verticalArrangement=Arrangement.spacedBy(2.dp)){
        Text(text,Modifier.testTag("recall-text-$index"),style=MaterialTheme.typography.bodyMedium,color=Ink,
            maxLines=if(expanded)Int.MAX_VALUE else 3,overflow=TextOverflow.Ellipsis,
            onTextLayout={layout->if(!expanded&&layout.hasVisualOverflow)overThreeLines=true})
        if(overThreeLines){
            Row(
                Modifier.testTag("recall-toggle-$index").clip(RoundedCornerShape(6.dp))
                    .clickable(role=Role.Button){expanded=!expanded}
                    .padding(top=4.dp,bottom=2.dp,end=12.dp),
                verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(4.dp),
            ){
                val chevronColor=Muted
                Text(if(expanded)"收起" else "展开全文",style=MaterialTheme.typography.labelMedium,color=chevronColor)
                Canvas(Modifier.size(11.dp).graphicsLayer{rotationZ=chevronAngle}){
                    val path=Path().apply{
                        moveTo(size.width*.22f,size.height*.36f)
                        lineTo(size.width*.50f,size.height*.66f)
                        lineTo(size.width*.78f,size.height*.36f)
                    }
                    drawPath(path,chevronColor,style=Stroke(1.3.dp.toPx(),cap=StrokeCap.Round,join=StrokeJoin.Round))
                }
            }
        }
    }
}

private val sourceHeading = Regex("""(^|：)[ \t]*#{1,6}[ \t]+""")
private val sourceTableRule = Regex("""\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?""")
private val sourceInline = Regex("""`+([^`]+)`+|(\*\*|__)(?=\S)(.+?)(?<=\S)\2|(?<![a-zA-Z0-9])([*_])(?=\S)(.+?)(?<=\S)\4(?![a-zA-Z0-9])""")

/** Formatting for the receipt sheet only. Stored excerpts, provenance and model inputs keep their original text. */
internal fun sourceDisplayExcerpt(raw: String): String {
    val lines = raw.lineSequence().map(String::trim).toList()
    fun divider(line: String) = '|' in line && sourceTableRule.matches(line)
    var table = false
    return lines.mapIndexedNotNull { index, line ->
        if (divider(line)) {
            table = true
            return@mapIndexedNotNull null
        }
        if ('|' !in line) table = false
        if (line.isEmpty() || line.startsWith("```") && !line.drop(3).contains("```")) return@mapIndexedNotNull null
        val isTableRow = table || line.startsWith('|') || line.endsWith('|') || lines.getOrNull(index+1)?.let(::divider)==true
        val cells = if (isTableRow) line.trim('|').split('|').joinToString(" · ") { it.trim() } else line
        val plain = sourceHeading.replace(cells) { it.groupValues[1] }
        sourceInline.replace(plain) { it.groups[1]?.value ?: it.groups[3]?.value ?: it.groupValues[5] }.replace("`", "")
    }.joinToString("\n")
}

@Composable private fun SourceDetailCard(source: ResearchEvidence, index: Int) {
    val browserLabel="浏览器读正文"
    val browserSource=source.excerpt.startsWith("$browserLabel：")
    val excerpt = remember(source.excerpt) { sourceDisplayExcerpt(source.excerpt.removePrefix("$browserLabel：")) }
    val domain = remember(source.url) { URI(source.url).host.removePrefix("www.") }
    val uri = LocalUriHandler.current
    var expanded by remember(excerpt) { mutableStateOf(false) }
    var overThreeLines by remember(excerpt) { mutableStateOf(false) }
    DetailCard {
        if(browserSource) Text(browserLabel,Modifier.testTag("receipt-browser-source-$index")
            .background(Accent,RoundedCornerShape(50)).padding(horizontal=8.dp,vertical=3.dp),
            color=GreenText,style=MaterialTheme.typography.labelSmall)
        Text(source.title, style=MaterialTheme.typography.titleSmall, color=Ink)
        Text(excerpt, style=MaterialTheme.typography.bodySmall, color=Muted,
            maxLines=if (expanded) Int.MAX_VALUE else 3, overflow=TextOverflow.Ellipsis,
            onTextLayout={ overThreeLines = it.lineCount > 3 || it.hasVisualOverflow })
        Row(Modifier.fillMaxWidth(), verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) {
                Text("$domain ↗", Modifier.clip(RoundedCornerShape(50)).background(Accent)
                    .clickable(role=Role.Button) { runCatching { uri.openUri(source.url) } }
                    .padding(horizontal=8.dp, vertical=3.dp), maxLines=1, overflow=TextOverflow.Ellipsis,
                    style=MaterialTheme.typography.labelSmall, color=MaterialTheme.colorScheme.primary)
            }
            if (overThreeLines) {
                Box(Modifier.testTag("receipt-source-toggle-$index").clip(RoundedCornerShape(50)).clickable(role=Role.Button) { expanded = !expanded }
                    .minimumInteractiveComponentSize().padding(horizontal=4.dp), contentAlignment=Alignment.Center) {
                    Text(if (expanded) "收起" else "展开全文", style=MaterialTheme.typography.labelMedium,
                        color=MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable private fun DetailCard(content:@Composable ColumnScope.()->Unit) {
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(13.dp),color=Paper,border=BorderStroke(.5.dp,Line)) {
        Column(Modifier.padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(4.dp),content=content)
    }
}
@Composable private fun SectionLabel(text:String) { Text(text,Modifier.padding(top=4.dp),style=MaterialTheme.typography.labelLarge,color=Muted) }
@Composable private fun DetailText(text:String) { Text(text,style=MaterialTheme.typography.bodyMedium,color=Ink) }
