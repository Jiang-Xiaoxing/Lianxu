package app.lianxu.independent

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ChatTurnControls(vm:AppState,turn:ChatTurn,sticker:StickerSnapshot?,sendBlocked:Boolean){
    if(turn.state !in setOf(TurnState.FAILED,TurnState.INTERRUPTED))return
    val context=LocalActivity.current?:LocalContext.current
    val reveal=remember(turn.id){BringIntoViewRequester()}
    val latest=vm.turns.lastOrNull{it.friendId==turn.friendId}?.id==turn.id
    val hasReply=turn.assistantMessageId!=null
    val canShowDetail=turn.state==TurnState.FAILED || hasReply
    val showLabelRetry=latest && turn.state==TurnState.FAILED && !hasReply && sticker!=null && sticker.label.isNotBlank() && !sticker.textOnly
    var reason by remember(turn.id,turn.attempt){mutableStateOf(false)}
    LaunchedEffect(turn.id,turn.attempt,turn.state,latest){
        if(latest&&turn.state==TurnState.FAILED){
            withFrameNanos{}
            reveal.bringIntoView()
        }
    }
    val dark=Paper.luminance()<.5f
    Column(Modifier.widthIn(max=292.dp).bringIntoViewRequester(reveal).testTag("turn-state-${turn.id}")){
        ChatFailureBubble(
            title=if(hasReply || turn.state==TurnState.INTERRUPTED)"回复中断了" else "未能收到回复",
            summary=ChatFailureGuidance.inlineSummary(turn.failure,turn.failureDetail,turn.failureMeta),
            dark=dark,
            modifier=Modifier.testTag("turn-failure-bubble-${turn.id}"),
            onClick=if(canShowDetail){{reason=true}} else null,
        )
        if(latest || canShowDetail){
            Spacer(Modifier.height(2.dp))
            ChatFailureToolbar(
                turnId=turn.id,
                dark=dark,
                showRetry=latest,
                retryLabel=if(hasReply)"续答" else "重试",
                canRetry=!vm.chatSending,
                showLabelRetry=showLabelRetry,
                labelEnabled=!vm.chatSending && !sendBlocked,
                showDetail=canShowDetail,
                onRetry={vm.retryChat(turn)},
                onRetryLabel={vm.retryStickerLabel(turn)},
                onDetail={reason=true},
            )
        }
        if(reason && canShowDetail){
            val background=remember(turn.id,turn.attempt,reason){DiagnosticEnvironment.backgroundState(context)}
            val guidance=remember(turn.failure,turn.failureDetail,turn.failureMeta,background){ChatFailureGuidance.build(turn.failure,turn.failureDetail,background,turn.failureMeta)}
            ChatFailureDialog(
                text=ChatFailureText.full(turn.failure,turn.failureDetail,turn.failureMeta),
                guidance=guidance,
                onAction={action->
                    reason=false
                    when(action){
                        FailureGuidanceAction.OPEN_APP_BACKGROUND_SETTINGS->openBackgroundAccessSettings(context)
                        FailureGuidanceAction.OPEN_NOTIFICATION_SETTINGS->openChatNotificationSettings(context)
                        FailureGuidanceAction.OPEN_MODEL_CONFIG->{
                            val isAux=turn.failureMeta?.route=="aux_vision"||
                                turn.failure==ChatFailure.MISSING_VISION_MODEL||
                                (turn.failureMeta==null&&turn.failureDetail.contains("阶段：辅助看图"))
                            val targetConfigId=turn.failureMeta?.modelConfigId.orEmpty().ifBlank{
                                if(isAux) "" else turn.configId
                            }
                            val targetPurpose=if(isAux) ModelPurpose.AUX_VISION else ModelPurpose.CHAT
                            vm.openModelsFromChat(turn.friendId,targetConfigId,targetPurpose)
                        }
                    }
                },
                dismiss={reason=false}
            )
        }
    }
}

@Composable private fun ChatFailureBubble(
    title:String,
    summary:String,
    dark:Boolean,
    modifier:Modifier=Modifier,
    onClick:(()->Unit)?,
){
    val shape=RoundedCornerShape(topStart=17.dp,topEnd=17.dp,bottomEnd=17.dp,bottomStart=5.dp)
    val bg=if(dark)Color(0xFF231F1C) else Color(0xFFFFFDF9)
    val border=if(dark)Color(0xFF352F2A) else Color(0xFFE6DDD1)
    val iconInk=if(dark)Color(0xFFE28576) else Color(0xFFBF5645)
    val titleInk=if(dark)Color(0xFFF2EBE1) else Color(0xFF2B2521)
    val subInk=if(dark)Color(0xFFA1978C) else Color(0xFF82786E)
    val clickMod=if(onClick!=null) Modifier.clickable(role=Role.Button,onClick=onClick) else Modifier
    Surface(
        modifier=modifier.widthIn(max=264.dp).clip(shape).then(clickMod),
        shape=shape,
        color=bg,
        border=BorderStroke(0.75.dp,border),
    ){
        Row(
            Modifier.padding(horizontal=14.dp,vertical=11.dp),
            horizontalArrangement=Arrangement.spacedBy(9.dp),
            verticalAlignment=Alignment.Top,
        ){
            FailureAlertIcon(iconInk,Modifier.padding(top=2.dp).size(16.dp))
            Column(verticalArrangement=Arrangement.spacedBy(3.dp)){
                Text(
                    title,
                    fontSize=13.5.sp,
                    lineHeight=18.sp,
                    fontWeight=FontWeight.SemiBold,
                    color=titleInk,
                )
                Text(
                    summary,
                    fontSize=12.sp,
                    lineHeight=17.5.sp,
                    color=subInk,
                    maxLines=2,
                    overflow=TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun ChatFailureToolbar(
    turnId:String,
    dark:Boolean,
    showRetry:Boolean,
    retryLabel:String,
    canRetry:Boolean,
    showLabelRetry:Boolean,
    labelEnabled:Boolean,
    showDetail:Boolean,
    onRetry:()->Unit,
    onRetryLabel:()->Unit,
    onDetail:()->Unit,
){
    val detailInk=if(dark)Color(0xFFA3998E) else Color(0xFF776D64)
    FlowRow(
        horizontalArrangement=Arrangement.spacedBy(8.dp),
        verticalArrangement=Arrangement.spacedBy(2.dp),
    ){
        if(showRetry){
            FailureChipButton(
                label=retryLabel,
                dark=dark,
                enabled=canRetry,
                withRetryIcon=true,
                modifier=Modifier.testTag("retry-turn-$turnId"),
                onClick=onRetry,
            )
        }
        if(showLabelRetry){
            FailureChipButton(
                label="改用标签发送",
                dark=dark,
                enabled=labelEnabled,
                withRetryIcon=false,
                modifier=Modifier.testTag("retry-sticker-label-$turnId"),
                onClick=onRetryLabel,
            )
        }
        if(showDetail){
            Box(
                modifier=Modifier.heightIn(min=48.dp)
                    .clickable(
                        interactionSource=remember{MutableInteractionSource()},
                        indication=null,
                        role=Role.Button,
                        onClick=onDetail,
                    )
                    .padding(horizontal=8.dp)
                    .testTag("turn-failure-$turnId"),
                contentAlignment=Alignment.Center,
            ){
                Text(
                    "查看详情",
                    fontSize=12.5.sp,
                    fontWeight=FontWeight.Medium,
                    color=detailInk,
                    maxLines=1,
                    softWrap=false,
                )
            }
        }
    }
}

@Composable private fun FailureChipButton(
    label:String,
    dark:Boolean,
    enabled:Boolean,
    withRetryIcon:Boolean,
    modifier:Modifier=Modifier,
    onClick:()->Unit,
){
    val shape=RoundedCornerShape(10.dp)
    val bg=if(dark)Color(0xFF28231F) else Color(0xFFFFFDF9)
    val border=if(dark)Color(0xFF3B342E) else Color(0xFFDDD3C5)
    val ink=if(dark)Color(0xFFF2EBE1) else Color(0xFF2B2521)
    val contentAlpha=if(enabled) 1f else .45f
    Box(
        modifier=modifier.heightIn(min=48.dp)
            .clickable(
                enabled=enabled,
                interactionSource=remember{MutableInteractionSource()},
                indication=null,
                role=Role.Button,
                onClick=onClick,
            ),
        contentAlignment=Alignment.Center,
    ){
        Surface(
            modifier=Modifier.heightIn(min=34.dp),
            shape=shape,
            color=bg.copy(alpha=contentAlpha),
            border=BorderStroke(0.75.dp,border.copy(alpha=contentAlpha)),
            shadowElevation=if(enabled) 1.5.dp else 0.dp,
        ){
            Row(
                Modifier.padding(horizontal=13.dp,vertical=6.dp),
                verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(5.dp),
            ){
                if(withRetryIcon){
                    RetryArcIcon(ink.copy(alpha=contentAlpha),Modifier.size(13.dp))
                }
                Text(
                    label,
                    fontSize=12.5.sp,
                    fontWeight=FontWeight.Medium,
                    color=ink.copy(alpha=contentAlpha),
                    maxLines=1,
                    softWrap=false,
                )
            }
        }
    }
}

@Composable private fun FailureAlertIcon(color:Color,modifier:Modifier=Modifier){
    Canvas(modifier){
        val s=size.minDimension
        val stroke=s*(1.9f/24f)
        drawCircle(color=color,radius=s*(9f/24f),style=Stroke(width=stroke))
        drawLine(
            color=color,
            start=Offset(size.width*0.5f,size.height*(8f/24f)),
            end=Offset(size.width*0.5f,size.height*(12.5f/24f)),
            strokeWidth=stroke,
            cap=StrokeCap.Round,
        )
        drawCircle(
            color=color,
            radius=s*(1.05f/24f),
            center=Offset(size.width*0.5f,size.height*(16.2f/24f)),
        )
    }
}

@Composable private fun RetryArcIcon(color:Color,modifier:Modifier=Modifier){
    Canvas(modifier){
        val s=size.minDimension
        val stroke=s*(2f/24f)
        val pad=s*(3f/24f)
        drawArc(
            color=color,
            startAngle=-45f,
            sweepAngle=315f,
            useCenter=false,
            topLeft=Offset(pad,pad),
            size=Size(size.width-pad*2f,size.height-pad*2f),
            style=Stroke(width=stroke,cap=StrokeCap.Round),
        )
        val arrow=Path().apply{
            moveTo(size.width*(21f/24f),size.height*(3f/24f))
            lineTo(size.width*(21f/24f),size.height*(9f/24f))
            lineTo(size.width*(15f/24f),size.height*(9f/24f))
        }
        drawPath(
            path=arrow,
            color=color,
            style=Stroke(width=stroke,cap=StrokeCap.Round,join=StrokeJoin.Round),
        )
    }
}

/** The full reason for a failed turn: our one-line explanation, optional stage context, then what the service actually returned. */
internal object ChatFailureText {
    fun full(failure:ChatFailure?,detail:String,meta:ChatFailureMeta?=null)=buildString{
        val headline=if(failure==ChatFailure.CONNECTION_INTERRUPTED&&(meta?.stage=="connect_or_write"||(meta==null&&detail.contains("发送请求时")))){
            "发送请求时连接中断了，本次没有采用；原消息保留，可手动重试。"
        } else failure?.display?:"回复未完成。"
        append(headline)
        val stageLine=meta?.summaryLine().orEmpty()
        if(stageLine.isNotBlank())append("\n\n失败阶段：\n").append(stageLine)
        // Label as provider raw text only for real non-2xx HTTP responses; local HTTP-2xx parse/stream notes stay "详细原因" even for legacy records without detailSource.
        val legacyHttpStatus=if(detail.startsWith("HTTP ")) detail.substring(5).takeWhile{it.isDigit()}.toIntOrNull() else null
        val isProviderBody=when(meta?.detailSource){
            "provider_http"->true
            "local"->false
            else->legacyHttpStatus!=null&&legacyHttpStatus !in 200..299
        }
        if(detail.isNotBlank())append(if(isProviderBody)"\n\n服务返回的原文：\n" else "\n\n详细原因：\n").append(detail)
    }
}

@Composable internal fun ChatFailureDialog(text:String,dismiss:()->Unit){
    ChatFailureDialog(text=text,guidance=null,onAction=null,dismiss=dismiss)
}

@Composable internal fun ChatFailureDialog(
    text:String,
    guidance:FailureGuidance?,
    onAction:((FailureGuidanceAction)->Unit)?,
    dismiss:()->Unit,
){
    val clipboard=LocalClipboardManager.current
    val safe=remember(text){Diagnostics.redact(text)}
    var expanded by remember(text){mutableStateOf(false)}
    var copyReceipt by remember(text){mutableIntStateOf(0)}
    LaunchedEffect(copyReceipt){if(copyReceipt!=0){delay(1800);copyReceipt=0}}
    val action=guidance?.action
    val showAction=action!=null && onAction!=null && guidance.actionLabel.isNotBlank()
    val dark=Paper.luminance()<.5f
    val dlgBg=if(dark)Color(0xFF221E1B) else Color(0xFFFFFDF9)
    val dlgBorder=if(dark)Color(0xFF352F2A) else Color(0xFFE5DDD2)
    val badgeBg=if(dark)Color(0xFF332320) else Color(0xFFFAF0ED)
    val badgeInk=if(dark)Color(0xFFE28576) else Color(0xFFB85242)
    val titleInk=if(dark)Color(0xFFF2EBE1) else Color(0xFF2B2521)
    val summaryInk=if(dark)Color(0xFFA49A8F) else Color(0xFF786E65)
    val utilLine=if(dark)Color(0xFF322C27) else Color(0xFFEFE8DE)
    val utilInk=if(dark)Color(0xFF9F958B) else Color(0xFF7D736A)
    val rawBg=if(dark)Color(0xFF181513) else Color(0xFFF5F1EB)
    val rawInk=if(dark)Color(0xFFCFC6BB) else Color(0xFF4D453F)
    val footLine=if(dark)Color(0xFF332D28) else Color(0xFFEAE2D7)
    val cancelInk=if(dark)Color(0xFFA0968C) else Color(0xFF776D64)
    val primaryInk=if(dark)Color(0xFFE8D5BA) else Color(0xFF59493E)

    Dialog(
        onDismissRequest=dismiss,
        properties=DialogProperties(usePlatformDefaultWidth=false),
    ){
        Surface(
            modifier=Modifier.padding(horizontal=24.dp,vertical=20.dp)
                .widthIn(max=312.dp)
                .fillMaxWidth()
                .testTag("turn-failure-dialog"),
            shape=RoundedCornerShape(20.dp),
            color=dlgBg,
            border=BorderStroke(0.5.dp,dlgBorder),
            shadowElevation=10.dp,
        ){
            Column(Modifier.fillMaxWidth()){
                Column(
                    modifier=Modifier.weight(1f,fill=false)
                        .verticalScroll(rememberScrollState())
                        .padding(start=20.dp,end=20.dp,top=20.dp,bottom=12.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,
                ){
                    Box(
                        Modifier.size(34.dp).background(badgeBg,CircleShape),
                        contentAlignment=Alignment.Center,
                    ){
                        FailureAlertIcon(badgeInk,Modifier.size(17.dp))
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        guidance?.title?:"未能收到回复",
                        fontSize=15.5.sp,
                        fontWeight=FontWeight.SemiBold,
                        color=titleInk,
                        textAlign=TextAlign.Center,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        guidance?.summary?:"可以查看下面的详细原因，再决定是否重试。",
                        modifier=Modifier.testTag("turn-failure-guidance-summary"),
                        fontSize=13.sp,
                        lineHeight=20.sp,
                        color=summaryInk,
                        textAlign=TextAlign.Center,
                    )
                    Spacer(Modifier.height(14.dp))
                    HorizontalDivider(thickness=0.5.dp,color=utilLine)
                    Row(
                        Modifier.fillMaxWidth().padding(top=2.dp),
                        horizontalArrangement=Arrangement.SpaceBetween,
                        verticalAlignment=Alignment.CenterVertically,
                    ){
                        Box(
                            Modifier.heightIn(min=38.dp)
                                .clickable(
                                    interactionSource=remember{MutableInteractionSource()},
                                    indication=null,
                                    role=Role.Button,
                                ){expanded=!expanded}
                                .padding(end=8.dp)
                                .testTag("turn-failure-detail-toggle"),
                            contentAlignment=Alignment.CenterStart,
                        ){
                            Text(
                                if(expanded)"收起详情 ▴" else "查看技术详情 ▾",
                                fontSize=12.sp,
                                color=utilInk,
                            )
                        }
                        Box(
                            Modifier.heightIn(min=38.dp)
                                .clickable(
                                    interactionSource=remember{MutableInteractionSource()},
                                    indication=null,
                                    role=Role.Button,
                                ){
                                    clipboard.setText(AnnotatedString(safe))
                                    copyReceipt++
                                }
                                .padding(start=8.dp)
                                .testTag("turn-failure-copy"),
                            contentAlignment=Alignment.CenterEnd,
                        ){
                            Box(contentAlignment=Alignment.CenterEnd){
                                Text("✓ 已复制",Modifier.alpha(0f).clearAndSetSemantics{},fontSize=12.sp)
                                Crossfade(copyReceipt!=0,label="failure-copy"){done->
                                    Text(
                                        if(done)"✓ 已复制" else "复制原文",
                                        fontSize=12.sp,
                                        color=if(done)ConfigSuccess else utilInk,
                                    )
                                }
                            }
                        }
                    }
                    AnimatedVisibility(expanded){
                        SelectionContainer(
                            Modifier.fillMaxWidth()
                                .padding(top=6.dp,bottom=2.dp)
                                .testTag("turn-failure-detail"),
                        ){
                            Box(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(rawBg)
                                    .padding(10.dp),
                            ){
                                Text(
                                    safe,
                                    Modifier.heightIn(max=160.dp).verticalScroll(rememberScrollState()),
                                    fontSize=11.sp,
                                    lineHeight=16.sp,
                                    fontFamily=FontFamily.Monospace,
                                    color=rawInk,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(thickness=0.5.dp,color=footLine)
                if(showAction){
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).heightIn(min=46.dp)){
                        Box(
                            Modifier.weight(1f).fillMaxHeight().heightIn(min=46.dp)
                                .clickable(role=Role.Button,onClick=dismiss)
                                .testTag("turn-failure-dismiss"),
                            contentAlignment=Alignment.Center,
                        ){
                            Text("暂不",fontSize=13.5.sp,color=cancelInk,maxLines=1)
                        }
                        Box(Modifier.width(0.5.dp).fillMaxHeight().background(footLine))
                        Box(
                            Modifier.weight(1f).fillMaxHeight().heightIn(min=46.dp)
                                .clickable(role=Role.Button){onAction(action)}
                                .testTag("turn-failure-action"),
                            contentAlignment=Alignment.Center,
                        ){
                            Text(
                                guidance.actionLabel,
                                fontSize=13.5.sp,
                                fontWeight=FontWeight.SemiBold,
                                color=primaryInk,
                                maxLines=1,
                            )
                        }
                    }
                } else {
                    Box(
                        Modifier.fillMaxWidth().heightIn(min=46.dp)
                            .clickable(role=Role.Button,onClick=dismiss)
                            .testTag("turn-failure-dismiss"),
                        contentAlignment=Alignment.Center,
                    ){
                        Text("关闭",fontSize=13.5.sp,color=cancelInk,maxLines=1)
                    }
                }
            }
        }
    }
}
