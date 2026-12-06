package app.lianxu.independent

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun visibleResearch(rows:List<ResearchTask>,role:String):ResearchTask? {
    val latest=rows.lastOrNull{it.role==role && it.running} ?: rows.lastOrNull{it.role==role}
    val duration=when(latest?.state){"done"->1500L;"failed"->4000L;"cancelled"->1000L;else->0L}
    val end=(latest?.updated ?: 0L)+duration
    var visible by remember(latest?.id,latest?.state,end){mutableStateOf(latest?.running==true || end>System.currentTimeMillis())}
    LaunchedEffect(latest?.id,end,latest?.state){
        if(latest?.running!=true){delay((end-System.currentTimeMillis()).coerceAtLeast(0));visible=false}
    }
    return latest?.takeIf{visible}
}
private fun label(t:ResearchTask)=when(t.state){
    "done" -> "✓ 查好了 · "+ResearchEvidence.decode(t.evidence).size+" 条来源"
    "failed" -> "⚠ 没查到"
    "cancelled" -> "已取消"
    "ready" -> "查好了 · 正在整理"
    else -> "正在查资料…"
}

@Composable internal fun ResearchOverlayHost(task:ResearchTask?, vm:AppState, modifier:Modifier) {
    var last by remember(vm.activeId){mutableStateOf<ResearchTask?>(null)}
    SideEffect { if(task!=null) last=task }
    AnimatedVisibility(task!=null,modifier=modifier,enter=fadeIn(),exit=fadeOut(androidx.compose.animation.core.tween(150))) {
        (task?:last)?.let { ResearchOverlay(it,vm) }
    }
}

@Composable private fun ResearchOverlay(t:ResearchTask,vm:AppState,modifier:Modifier=Modifier) {
    var open by rememberSaveable(t.id,t.running){mutableStateOf(false)}
    Column(modifier.padding(horizontal=12.dp,vertical=8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        val shape=RoundedCornerShape(50)
        Surface(shape=shape,color=Paper,shadowElevation=3.dp,modifier=Modifier.border(.5.dp,Line,shape)){
            Row(Modifier.heightIn(min=28.dp),verticalAlignment=Alignment.CenterVertically) {
                Row(Modifier.clickable(enabled=t.running){open=!open}.testTag("research-capsule").padding(horizontal=10.dp,vertical=4.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                    if(t.running){
                        ResearchBusyLabel(label(t))
                    }else Text(label(t),color=Ink,style=MaterialTheme.typography.labelMedium)
                }
                if(t.running) Text("×",Modifier.clickable{vm.cancelResearch(t.id)}.semantics{contentDescription="取消查询"}
                    .padding(horizontal=10.dp,vertical=4.dp),color=Muted)
            }
        }
        AnimatedVisibility(open && t.running,enter=fadeIn(),exit=fadeOut()){
            Surface(Modifier.padding(top=6.dp).widthIn(max=320.dp).fillMaxWidth().testTag("research-process"),shape=RoundedCornerShape(18.dp),color=Paper,shadowElevation=4.dp){
                Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)){
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                        Text("她在做的事",style=MaterialTheme.typography.labelLarge,color=Ink)
                        Text("不影响你们聊天",style=MaterialTheme.typography.labelSmall,color=Muted)
                    }
                    Text(t.question,style=MaterialTheme.typography.bodyMedium,color=Ink,maxLines=2,overflow=TextOverflow.Ellipsis)
                    listOf("查找资料","核对来源","整理回复").forEachIndexed{index,text->
                        val step=(t.steps-1).coerceIn(0,2)
                        Text((if(index<step)"✓  " else if(index==step)"●  " else "○  ")+text,color=when{index<step->GreenText;index==step->Ink;else->Muted},style=MaterialTheme.typography.bodySmall)
                    }
                    HorizontalDivider(color=Line)
                    Row(verticalAlignment=Alignment.CenterVertically){
                        Text("结果会回到这段对话",Modifier.weight(1f),color=Muted,style=MaterialTheme.typography.labelSmall)
                        TextButton({vm.cancelResearch(t.id)}){Text("取消这次查询")}
                    }
                }
            }
        }
    }
}

@Composable internal fun ResearchReceipt(t:ResearchTask,vm:AppState){
    var open by rememberSaveable(t.id){mutableStateOf(false)}
    val shape=RoundedCornerShape(14.dp)
    Column(Modifier.padding(bottom=4.dp)){
        Row(verticalAlignment=Alignment.CenterVertically){
            Text(label(t),Modifier.clickable{open=!open}.testTag("research-receipt-"+t.state)
                .padding(vertical=6.dp,horizontal=8.dp),color=Ink,style=MaterialTheme.typography.labelLarge)
            if(t.state=="failed" && t.steps<4 && vm.researchRows.none{it.turn==t.turn && it.attempt>t.attempt})
                TextButton({vm.retryResearch(t.id)},Modifier.testTag("research-retry")){Text("重试")}
        }
        AnimatedVisibility(open,enter=fadeIn(),exit=fadeOut()){
            Surface(Modifier.widthIn(max=284.dp).testTag("research-sources"),color=Paper,shape=shape){
                Column(Modifier.border(.5.dp,Line,shape).padding(12.dp),verticalArrangement=Arrangement.spacedBy(5.dp)){
                    val origin=vm.messages.firstOrNull{it.id==t.source && it.friendId==t.role}
                    if(origin!=null) {
                        Text("最初的提问 · "+origin.text,Modifier.clickable{vm.showResearchQuestion(t.role,t.source)}
                            .testTag("research-origin"),maxLines=2,overflow=TextOverflow.Ellipsis,color=Muted,style=MaterialTheme.typography.labelMedium)
                    }
                    ResearchEvidence.decode(t.evidence).forEach{ item ->
                        Text(item.title,color=Ink,style=MaterialTheme.typography.titleSmall)
                        Text(item.excerpt,color=Ink,style=MaterialTheme.typography.bodySmall)
                        Text(item.url,color=Muted,style=MaterialTheme.typography.labelSmall)
                    }
                    if(t.state!="done") Text(t.answer,color=Ink,style=MaterialTheme.typography.bodySmall)
                    if(t.state=="failed" && t.steps>=4) Text("这次已用完四步。重新发送问题可以发起新查询。",color=Muted,style=MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable internal fun ResearchBusyLabel(text:String){
    val reduced=rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor==0f
    val alpha=if(reduced) rememberUpdatedState(1f) else rememberInfiniteTransition(label="查资料").animateFloat(
        .45f,1f,infiniteRepeatable(tween(900),RepeatMode.Reverse),label="呼吸光点")
    Row(Modifier.testTag("research-busy-label"),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically){
        Spacer(Modifier.size(6.dp).graphicsLayer{this.alpha=alpha.value}.background(GreenText,RoundedCornerShape(50)))
        TypingLabel(Modifier,MaterialTheme.typography.labelMedium,text)
    }
}
