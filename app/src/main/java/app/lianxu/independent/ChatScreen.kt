package app.lianxu.independent

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDate
import java.time.format.DateTimeFormatter

internal val LocalChatVoiceFile = staticCompositionLocalOf<(Context, String) -> File> { ChatVoiceDelivery::file }
private class ChatScrollAnchor(val messageId:Long,val offsetPx:Int)

private suspend fun LazyListState.showEndOf(index:Int){
    var info=layoutInfo
    val visible=info.visibleItemsInfo.lastOrNull{it.index==index}
    if(visible!=null){
        val overflow=visible.offset+visible.size-(info.viewportEndOffset-info.afterContentPadding)
        if(overflow>0)scrollBy(overflow.toFloat())
        return
    }
    scrollToItem(index)
    info=layoutInfo
    // On the very first frame the row may not be measured yet; wait one frame and re-read before
    // measuring the overflow, so a long multi-bubble reply still ends flush with the bottom.
    if(info.visibleItemsInfo.none{it.index==index}){
        withFrameNanos{}
        info=layoutInfo
    }
    val item=info.visibleItemsInfo.lastOrNull{it.index==index}?:return
    val overflow=item.offset+item.size-(info.viewportEndOffset-info.afterContentPadding)
    if(overflow>0)scrollBy(overflow.toFloat())
}

/** Centered history state for a committed memory batch; one line, wraps instead of clipping at large font scales. */
@Composable internal fun MemorySummaryPill(pill:MemoryPill,batches:List<MemoryPill> = listOf(pill),onClick:(()->Unit)?=null){
    Row(Modifier.fillMaxWidth().testTag("memory-pill-"+pill.batchId),horizontalArrangement=Arrangement.Center){
        ReceiptChip(rememberReplyReceipt(emptyList(),null,batches),"memory-pill-box-"+pill.batchId,onClick=onClick)
    }
}

@Composable internal fun ObserveVoiceRow(turn:ChatTurn, status:VoiceStatus, reason:VoiceReason?, part:Int?=null, visible:()->Boolean) {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val currentVisible by rememberUpdatedState(visible)
    LaunchedEffect(turn.id,turn.attempt,part,status,reason,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            snapshotFlow { currentVisible() }.first { it }
            ChatVoiceDiagnostics.shown(turn,status,reason,part)
        }
    }
}

/** 微信风：角色每一条独立气泡行 = 左侧 32dp 头像 + 8dp 间距 + 气泡内容（上限 width 不挤压文字）。 */
@Composable internal fun RoleBubbleRow(friend:Friend,width:androidx.compose.ui.unit.Dp,avatarTag:String,content:@Composable ColumnScope.()->Unit){
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top){
        Avatar(friend,32,Modifier.testTag(avatarTag))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f,fill=false).widthIn(max=width),horizontalAlignment=Alignment.Start,verticalArrangement=Arrangement.spacedBy(4.dp),content=content)
    }
}

/** 抽离为独立子组件，将 ChatScreenKt::Chat DEX 寄存器压回安全区。 */
@Composable private fun BackgroundModelAlertBanner(store:Store,onOpenPurposes:()->Unit){
    val bgAlertRev by BackgroundModelAlerts.revision.collectAsState()
    val bgAlerts by produceState(emptyList<BackgroundModelAlert>(),store,bgAlertRev){
        value=withContext(Dispatchers.IO){BackgroundModelAlerts.activeBanner(store)}
    }
    val alertScope=rememberCoroutineScope()
    if(bgAlerts.isEmpty())return
    val first=bgAlerts.first()
    val shape=RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp).clip(shape)
        .background(ContactTone.Amber.fill).border(.5.dp,ContactTone.Amber.ink.copy(alpha=.28f),shape)
        .testTag("chat-bg-quota-alert").padding(start=12.dp,end=4.dp,top=7.dp,bottom=7.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
        Text(BackgroundModelAlerts.bannerText(bgAlerts),Modifier.weight(1f).testTag("chat-bg-quota-text"),
            style=MaterialTheme.typography.bodySmall,color=ContactTone.Amber.ink,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Text("去更换 ›",Modifier.clip(RoundedCornerShape(8.dp)).clickable(role=Role.Button,onClick=onOpenPurposes)
            .testTag("chat-bg-quota-action").padding(horizontal=8.dp,vertical=6.dp),
            style=MaterialTheme.typography.labelMedium,color=ContactTone.Amber.ink,fontWeight=androidx.compose.ui.text.font.FontWeight.SemiBold)
        Box(Modifier.size(32.dp).clip(CircleShape).clickable(role=Role.Button){
            alertScope.launch(Dispatchers.IO){BackgroundModelAlerts.dismiss(store,first.configId,first.failure)}
        }.testTag("chat-bg-quota-dismiss").semantics{contentDescription="关闭提示"},contentAlignment=Alignment.Center){
            Text("×",color=ContactTone.Amber.ink,fontSize=17.sp)
        }
    }
}

/** 微信风用户侧独立气泡行：右侧 32dp 本人头像 + 8dp 间距 + 气泡内容。 */
@Composable internal fun UserBubbleRow(width:androidx.compose.ui.unit.Dp,selfAvatar:ByteArray?,avatarTag:String,content:@Composable ColumnScope.()->Unit){
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End,verticalAlignment=Alignment.Top){
        Column(Modifier.weight(1f,fill=false).widthIn(max=width),horizontalAlignment=Alignment.End,verticalArrangement=Arrangement.spacedBy(4.dp),content=content)
        Spacer(Modifier.width(8.dp))
        SelfAvatar(selfAvatar,32,avatarTag)
    }
}

@OptIn(ExperimentalMaterial3Api::class,androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable internal fun Chat(vm:AppState){
    val friend=vm.friends.find{it.id==vm.activeId}?:return
    var memoryBatch by remember(friend.id){mutableStateOf<String?>(null)}
    var receiptMessage by remember(friend.id){mutableStateOf<Long?>(null)}
    var receiptTurn by remember(friend.id){mutableStateOf<String?>(null)}
    var selection by remember(friend.id){mutableStateOf<Set<ChatSelectionKey>?>(null)}
    val selecting=selection!=null
    val parameterCards=rememberParameterCards(vm,friend.id)
    // Pending prefixes are durable already, but the attempt preview owns their one visible copy.
    val turns=remember(vm.turns,friend.id){vm.turns.filter{it.friendId==friend.id}}
    val byUser=remember(turns){turns.associateBy{it.userMessageId}}
    val byAssistant=remember(turns, vm.researchRows, friend.id) {
        buildMap {
            turns.forEach { turn -> turn.assistantMessageId?.let { putIfAbsent(it,turn) } }
            vm.researchRows.filter { it.role == friend.id }.forEach { task ->
                task.forPlayback()?.let { putIfAbsent(task.message, it) }
            }
        }
    }
    val turnOwnedReplies=remember(turns){turns.mapNotNullTo(HashSet()){it.assistantMessageId}}
    val latestTurn=turns.lastOrNull()
    val openTurn=turns.lastOrNull()?.takeIf{it.state!=TurnState.COMPLETED}
    val previewState=remember(friend.id,openTurn?.id,openTurn?.state,openTurn?.attempt){
        derivedStateOf {
            val raw=vm.chatPreview
            if(raw==null||openTurn?.state!=TurnState.PENDING||raw.turnId!=openTurn.id||raw.attempt!=openTurn.attempt) null else raw.meta()
        }
    }
    // Plain snapshot value: lazy-item lambdas capture it so changed previews still invalidate their content.
    val preview:ChatReplyPreviewMeta?=previewState.value
    val previewTurn=preview?.turnId
    val previewAttempt=preview?.attempt
    var topSlotClearance by remember(friend.id){mutableStateOf(0.dp)}
    val pendingTopTurn=openTurn?.takeIf{it.state==TurnState.PENDING&&it.friendId==friend.id}
    val pendingTopTools=remember(pendingTopTurn?.id,pendingTopTurn?.attempt,pendingTopTurn?.toolActivities,previewTurn,previewAttempt,preview?.tools){
        val t=pendingTopTurn?:return@remember emptyList()
        val live=if(preview?.turnId==t.id&&preview.attempt==t.attempt)preview.tools else emptyList()
        topSlotToolActivities(t.toolActivities+live)
    }
    val pendingBody=remember(turns,previewTurn,previewAttempt){turns.firstOrNull{it.id==previewTurn&&it.attempt==previewAttempt&&it.state==TurnState.PENDING}?.assistantMessageId}
    val deletedIds=remember(vm.messages,friend.id){vm.messages.filter{it.friendId==friend.id&&it.deleted}.mapTo(hashSetOf()){it.id}}
    val messages=remember(vm.messages,friend.id,pendingBody){vm.messages.filter{it.friendId==friend.id&&it.id!=pendingBody&&!it.deleted}}
    val messageById=remember(messages){messages.associateBy{it.id}}
    val pendingIds=remember(turns){turns.filter{it.state==TurnState.PENDING}.flatMap{listOfNotNull(it.userMessageId,it.assistantMessageId)}.toSet()}
    val entrance = remember(friend.id) { ChatBubbleEntranceTracker(messageById.keys) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val thinkingStore=vm.processing.store
    val thinkingRevision by ThinkingDisplay.revision.collectAsState()
    var thinkingDisplay by remember { mutableStateOf(ThinkingDisplay.DEFAULT) }
    LaunchedEffect(lifecycleState,thinkingStore,thinkingRevision){
        if(lifecycleState==Lifecycle.State.RESUMED||thinkingRevision>0L)thinkingDisplay=ThinkingDisplay.current(thinkingStore)
    }
    val latestSettled = vm.latestSettledMessage(friend.id)
    LaunchedEffect(friend.id, latestSettled, lifecycleState) {
        if (vm.isReadingChat(friend.id)) vm.markChatRead(friend.id)
    }
    val pills=remember(vm.memoryPills,friend.id){vm.memoryPills.filter{it.friendId==friend.id}}
    val researchMessages=remember(vm.researchRows,friend.id){vm.researchRows.filter{it.role==friend.id && it.message>0}.associateBy{it.message}}
    val notices=remember(researchMessages){researchMessages.filterValues{it.failed || it.state=="cancelled"}}
    val attached=remember(messages,pills,notices,byUser){
        val replies=messages.filterNot{it.mine}.mapTo(hashSetOf()){it.id}
        pills.mapNotNull{pill->
            val anchor=byUser[pill.afterMessageId]?.assistantMessageId ?: pill.afterMessageId
            if(anchor in replies && anchor !in notices) anchor to pill else null
        }.groupBy({it.first},{it.second})
    }
    val standaloneBatches=remember(pills,attached){
        val placed=attached.values.flatten().toSet()
        pills.filterNot{it in placed}.groupBy{pill->
            if(pill.afterMessageId>0) "anchor-"+pill.afterMessageId else "batch-"+pill.batchId
        }.values.associateBy{it.first().batchId}
    }
    val context=LocalContext.current
    val voiceFileFor=LocalChatVoiceFile.current
    val speechAccount = rememberBreezeAccount()
    val speechFault by speechAccount.speechFaultChanges.collectAsState(initial = speechAccount.speechFaultSnapshot())
    val pendingVoiceByRole by ChatVoiceDelivery.pendingByRole.collectAsState()
    val pendingVoice=pendingVoiceByRole[friend.id].orEmpty()
    val voiceNotices by ChatVoiceDelivery.batchNotices.collectAsState()
    val voiceEvent=voiceNotices[friend.id]
    val persistentVoiceReason=if(!speechFault.ready&&speechFault.code!=null&&speechAccount.enabled(friend.id)) when(speechFault.code){
        "HTTP_401"->VoiceReason.HTTP_401
        "HTTP_403"->VoiceReason.HTTP_403
        else->null
    }else null
    val persistentVoiceNotice=persistentVoiceReason?.let{reason->
        VoiceBatchNotice("speech:${speechFault.account}:${speechFault.generation}:${speechFault.code}",friend.id,ChatVoiceDelivery.voiceFailureMessage(reason)!!,0L)
    }
    val voiceFaultKey=persistentVoiceNotice?.batchId
    var dismissedVoiceFault by remember(friend.id){mutableStateOf<String?>(null)}
    val healthyVoice=speechFault.ready&&speechFault.code==null
    val staleAuthEvent=voiceEvent!=null&&healthyVoice&&(
        voiceEvent.text==ChatVoiceDelivery.voiceFailureMessage(VoiceReason.HTTP_401)||
        voiceEvent.text==ChatVoiceDelivery.voiceFailureMessage(VoiceReason.HTTP_403))
    val voiceNotice=when{
        staleAuthEvent->null
        voiceEvent!=null->voiceEvent
        persistentVoiceNotice!=null&&dismissedVoiceFault!=voiceFaultKey->persistentVoiceNotice
        else->null
    }
    val voiceRevision by ChatVoiceDelivery.revision.collectAsState()
    fun storedVoiceFile(id:String)=voiceFileFor(context,id).isFile
    val voiceStates=remember(messages,byAssistant,deletedIds,pendingVoice,voiceRevision,voiceFileFor,context){
        if(pendingVoice.isEmpty()) emptyMap()
        else {
            val remaining=pendingVoice.toMutableSet()
            buildMap {
                for(message in messages.asReversed()){
                    if(message.mine)continue
                    val turn=byAssistant[message.id] ?: continue
                    val ordered=OrderedChatReply.forMessage(message,turn.replyLayout)
                    if(ordered!=null){
                        var matched=false
                        for((index,part) in ordered.withIndex()){
                            if(!part.voice)continue
                            val id=OrderedChatReply.audioKey(turn,message.text,index,part)
                            if(remaining.remove(id))matched=true
                        }
                        if(matched){
                            val gate=VoiceReveal.ordered(ordered,turn,message.text,pendingVoice){storedVoiceFile(it)}
                            if(gate.gated)put(message.id,gate)
                        }
                    }else{
                        val voiceId=ChatVoiceDelivery.key(friend.id,turn.id,turn.attempt,message.text)
                        if(remaining.remove(voiceId)){
                            val gate=VoiceReveal.single(voiceId,pendingVoice){storedVoiceFile(it)}
                            if(gate.gated)put(message.id,gate)
                        }
                    }
                    if(remaining.isEmpty())break
                }
            }
        }
    }
    val voiceGatedIds=remember(voiceStates){voiceStates.keys}
    val speaking=voiceGatedIds.isNotEmpty()
    val hiddenVoiceMessages=remember(voiceStates,messageById,byAssistant){
        voiceStates.filter{(id,gate)->
            gate.gated && gate.revealedCount==0 && run {
                val message=messageById[id]
                message!=null && !message.mine && !message.hasStoredReasoning && message.displayReasoning.isBlank() &&
                    byAssistant[id]?.toolActivities.isNullOrEmpty()
            }
        }.keys.toSet()
    }
    val visibleMessages=remember(messages,hiddenVoiceMessages){messages.filterNot{it.id in hiddenVoiceMessages}}
    fun revealedBubbleCount(id:Long):Int{
        val message=messageById[id] ?: return 0
        val turn=if(message.mine)null else byAssistant[id]
        val ordered=if(turn!=null)OrderedChatReply.forMessage(message,turn.replyLayout) else null
        val gate=voiceStates[id]
        if(gate?.gated==true)return gate.revealedCount
        if(ordered!=null)return ordered.size
        val segments=if(message.text.isBlank())emptyList() else ChatBubbleSegments.forMessage(message.text,message.mine)
        return segments.size+if(message.sticker!=null)1 else 0
    }
    val timeline=remember(visibleMessages,notices,standaloneBatches,selecting){
        val standalone=if(selecting)visibleMessages.mapTo(hashSetOf()){it.id} else notices.keys
        chatTimeline(visibleMessages,standaloneBatches.values.map{it.first()},standalone)
    }
    val notificationTargetReady=vm.notificationTarget?.let{target->
        timeline.any{it is ChatRow.Group&&it.value.messages.any{m->m.id==target}}
    }==true
    val staticFrames=remember(turns,pills,preview?.turnId){buildMap{
        turns.forEach{turn->if(turn.id!=preview?.turnId && turn.toolActivities.isNotEmpty())putAll(chatCapsuleFrames(turn.toolActivities,emptyList(),turn.id))}
        putAll(chatCapsuleFrames(emptyList(),pills))
    }}
    val capsuleFrames=remember(staticFrames,preview?.turnId,preview?.tools){
        val p=preview
        if(p==null)staticFrames else staticFrames+chatCapsuleFrames(p.tools,emptyList(),p.turnId)
    }
    val capsuleMotion=remember(friend.id){ChatCapsuleMotionTracker(capsuleFrames)}
    val durationScale=rememberCoroutineScope().coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor?:1f
    val capsuleUpdate=capsuleMotion.prepare(capsuleFrames,capsuleMotionNow(),durationScale)
    SideEffect{capsuleMotion.commit(capsuleUpdate)}
    val list=rememberLazyListState()
    val scrollMessageBounds=remember(friend.id){mutableStateMapOf<Long,Rect>()}
    var pendingAnchor by remember(friend.id){mutableStateOf<ChatScrollAnchor?>(null)}
    var anchorRestoring by remember(friend.id){mutableStateOf(false)}
    // Distance still hidden below the viewport. Read before the next frame lays out, it is exactly
    // how far the user had scrolled away when a new bubble arrived.
    val jumpThresholdPx=with(androidx.compose.ui.platform.LocalDensity.current){24.dp.toPx()}
    val awayFromBottom by remember(list,timeline,jumpThresholdPx){derivedStateOf{
        val info=list.layoutInfo
        val last=info.visibleItemsInfo.lastOrNull()
        // An empty conversation (or a first frame with nothing measured yet) is "at the bottom",
        // never "infinitely far away", or the control would sit there on a blank page.
        val distance=if(timeline.isEmpty()||last==null)0f
        else ChatJumpBottom.distanceFromBottom(last.index,timeline.lastIndex,(last.offset+last.size).toFloat(),(info.viewportEndOffset-info.afterContentPadding).toFloat())
        ChatJumpBottom.visible(distance,jumpThresholdPx)
    }}
    // Declared before the scroll bookkeeping: both the entry anchor and the reading-history sync need it.
    var lastSeen by rememberSaveable(friend.id){mutableStateOf<Long?>(null)}
    var readingOlder by remember(friend.id){mutableStateOf(false)}
    val researching=vm.researchRows.any{it.role==friend.id && it.running}
    LaunchedEffect(list,friend.id,researching){
        // Returning to a saved scroll position is not "at the bottom" just because this effect
        // starts with false: sync the real position once the first frame is measured.
        if(lastSeen!=null){withFrameNanos{};readingOlder=list.canScrollForward}
        snapshotFlow{list.isScrollInProgress to list.canScrollForward}.collect{(moving,more)->if(researching || moving || !more)readingOlder=more}
    }
    val jump = remember(friend.id) { vm.memoryChatRequest.consume() }
    var highlighted by remember(friend.id) { mutableStateOf(false) }
    val highlightAlpha by androidx.compose.animation.core.animateFloatAsState(if(highlighted) .22f else 0f, label="memory-highlight")
    val highlightIds = remember(jump,vm.turns) { vm.turns.firstOrNull { it.friendId==friend.id && it.userMessageId==jump?.turnId }?.let { setOf(it.userMessageId,it.assistantMessageId) }.orEmpty() }
    LaunchedEffect(jump){
        if(jump!=null){
            val index=timeline.indexOfFirst{it is ChatRow.Group && it.value.messages.any{m->m.id==jump.turnId}}
            if(index>=0){
                withFrameNanos{}
                list.scrollToItem(index,-(list.layoutInfo.viewportEndOffset/3))
                highlighted=true
                kotlinx.coroutines.delay(1500)
                highlighted=false
            }
        }
    }
    val draftState=rememberSaveable(friend.id,saver=androidx.compose.runtime.saveable.listSaver(
        save={state:ChatDraftState->listOf(state.text.value,state.version.longValue,state.quote.value?.encode().orEmpty())},
        restore={saved->vm.chatDrafts.getOrPut(friend.id){ChatDraftState(saved[0] as String,saved[1] as Long).apply { quote.value=ChatReplyQuote.decode(saved.getOrNull(2) as? String) }}}
    )){vm.chatDrafts.getOrPut(friend.id){ChatDraftState()}}
    var tray by rememberSaveable(friend.id){mutableStateOf(false)}
    var followPanelResize by remember(friend.id){ mutableStateOf<Boolean?>(null) }
    var keyboardHandoff by remember(friend.id){ mutableStateOf(false) }
    fun setTray(open:Boolean, toKeyboard:Boolean=false) {
        followPanelResize = !list.canScrollForward && !list.isScrollInProgress
        keyboardHandoff = toKeyboard
        tray = open
        vm.composerChanged(friend.id,open || draftState.text.value.isNotBlank())
    }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect {
            if(it is androidx.compose.foundation.interaction.DragInteraction.Start) {
                followPanelResize=false
                // A user drag takes ownership immediately and abandons any pending anchor restore.
                if(pendingAnchor!=null){pendingAnchor=null;anchorRestoring=false}
            }
        }
    }
    LaunchedEffect(friend.id,tray,draftState){
        snapshotFlow{tray || draftState.text.value.isNotBlank()}
            .distinctUntilChanged()
            .collect{paused->vm.composerChanged(friend.id,paused)}
    }
    // 顶栏「工具」面板：开合只影响这一屏，进设置或换角色回来是收起的。
    var toolsOpen by remember(friend.id){mutableStateOf(false)}
    var blankSticker by remember(friend.id){mutableStateOf<StickerEntry?>(null)}
    var editSticker by remember(friend.id){mutableStateOf<StickerEntry?>(null)}
    val photo=rememberChatPhotoController(vm,friend.id,draftState)
    var viewedImage by remember(friend.id){mutableStateOf<ChatMediaPreview?>(null)}
    val voicePlayback = rememberChatVoicePlayback()
    val speech = rememberBubbleSpeech(friend.id,speechAccount,voicePlayback)
    LaunchedEffect(vm.page,vm.activeId) { if(vm.page!="chat" || vm.activeId!=friend.id) speech.stop() }
    LaunchedEffect(vm.voiceStopToken) { speech.stop(); voicePlayback.cancelChain() }
    val voiceChainProvider=remember(messages,messageById,byAssistant,deletedIds,voiceFileFor,context){
        VoiceChainProvider { after->
            val next=VoiceReveal.nextVoice(messages,byAssistant,deletedIds,after,
                singleVoice={ message->
                    val turn=byAssistant[message.id]
                    if(turn!=null&&OrderedChatReply.forMessage(message,turn.replyLayout)==null)
                        ChatVoiceDelivery.key(friend.id,turn.id,turn.attempt,message.text) else null
                },pending=pendingVoice,fileExists={storedVoiceFile(it)}) ?: return@VoiceChainProvider null
            val message=messageById[next.messageId] ?: return@VoiceChainProvider null
            val turn=byAssistant[next.messageId] ?: return@VoiceChainProvider null
            val parts=OrderedChatReply.forMessage(message,turn.replyLayout) ?: return@VoiceChainProvider null
            val part=parts.getOrNull(next.segmentIndex)?.takeIf{it.voice} ?: return@VoiceChainProvider null
            val id=OrderedChatReply.audioKey(turn,message.text,next.segmentIndex,part)
            VoiceChainCandidate(next,id,voiceFileFor(context,id))
        }
    }
    val voiceChainValid=remember(messageById,byAssistant,deletedIds){
        { anchor:VoiceAnchor->
            val message=messageById[anchor.messageId]
            val turn=message?.let{byAssistant[it.id]}
            val parts=if(message!=null&&turn!=null)OrderedChatReply.forMessage(message,turn.replyLayout) else null
            message!=null && anchor.messageId !in deletedIds && !message.mine &&
                parts?.getOrNull(anchor.segmentIndex)?.voice==true
        }
    }
    LaunchedEffect(voicePlayback,voiceChainProvider,voiceChainValid){
        voicePlayback.chainProvider=voiceChainProvider
        voicePlayback.chainValid=voiceChainValid
    }
    LaunchedEffect(friend.id,vm.page){ if(vm.page!="chat") voicePlayback.cancelChain() }
    val imageScope=rememberCoroutineScope()
    val inputFocus=remember(friend.id){FocusRequester()}
    var menu by remember(friend.id) { mutableStateOf<BubbleAction?>(null) }
    var notice by remember(friend.id) { mutableStateOf<Pair<Long,String>?>(null) }
    var deletion by remember(friend.id){mutableStateOf<ChatDeletion?>(null)}
    var deleting by remember(friend.id){mutableStateOf(false)}
    var regeneration by remember(friend.id){mutableStateOf<RegenerationPreview?>(null)}
    var regenerating by remember(friend.id){mutableStateOf(false)}
    fun regenerationError(error:Exception):String=when((error as? ProcessingRejected)?.code){
        "LEGACY_BATCH_UNKNOWN"->"旧版记录无法确认合并连发范围，请重新发送这条原话"
        "SOURCE_RETIRED"->"这轮内容已整理进长期记忆，不能再原地重新生成"
        "BATCH_REVIEW_REQUIRED"->"有记忆条目待核对，请先到记忆管理处理后再重新生成"
        "MEMORY_SUMMARIZING"->"正在整理记忆，稍后再重新生成"
        "MISSING_CONFIG"->"请先配置聊天模型"
        "MESSAGE_REPLY_PENDING"->"正在回复中，稍后再重新生成"
        "SUMMARY_BLOCKED"->"请先处理上方整理记忆提示"
        "SOURCE_CHANGED","STALE_TASK"->"这轮对话或记忆已变化，请重新打开菜单"
        else->"重新生成未完成，请重试"
    }
    fun deletionError(error:Exception){
        val label=when((error as? ProcessingRejected)?.code){
            "MESSAGE_REPLY_PENDING"->"正在回复中，稍后再删。"
            "MEMORY_SUMMARIZING"->"正在总结记忆，稍后再删。"
            "SOURCE_CHANGED"->"消息或关联记忆已变化，请重新确认。"
            else->"删除未完成，请重试。"
        }
        notice=System.nanoTime() to label
    }
    fun selectionKeyFor(item:BubbleAction):ChatSelectionKey {
        val message=item.message
        if(message.mine)return ChatSelectionKey(message.id)
        val system=notices[message.id]
        if(system!=null && system.state!="tool_offline")return ChatSelectionKey(message.id)
        val voiceTurn=byAssistant[message.id]
        val ordered=voiceTurn?.let { OrderedChatReply.forMessage(message,it.replyLayout) }
        if(ordered!=null){
            if(ordered.size<=1)return ChatSelectionKey(message.id)
            val part=ordered.getOrNull(item.segmentIndex)?:return ChatSelectionKey(message.id)
            val kind=when {
                part.sticker -> "sticker"
                part.voice -> "voice"
                else -> "text"
            }
            return ChatSelectionKey(message.id,item.segmentIndex,kind)
        }
        if(item.kind=="voice")return ChatSelectionKey(message.id)
        val segments=if(message.text.isBlank()) emptyList() else ChatBubbleSegments.forMessage(message.text,false)
        val total=segments.size + if(message.sticker!=null) 1 else 0
        if(total<=1)return ChatSelectionKey(message.id)
        return if(item.kind=="sticker" && message.sticker!=null) ChatSelectionKey(message.id,0,"sticker")
        else ChatSelectionKey(message.id,item.segmentIndex.coerceIn(0,(segments.size-1).coerceAtLeast(0)),"text")
    }
    fun previewDelete(keys:Set<ChatSelectionKey>,item:BubbleAction?=null){
        if(keys.isEmpty()||deleting)return
        deleting=true
        imageScope.launch {
            try{
                val changes=SourceChanges(vm.processing)
                deletion=if(item==null) changes.previewChatSelectionDeletion(friend.id,keys)
                else changes.previewChatBubbleDeletion(item.message,item.segmentIndex,item.kind,byAssistant[item.message.id]?.replyLayout)
            }
            catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){deletionError(e)}
            finally{deleting=false}
        }
    }
    fun toggleSelected(key:ChatSelectionKey){
        val keys=selection?:return
        if(deleting)return
        if(key.messageId in pendingIds){notice=System.nanoTime() to "正在回复中，稍后再删。";return}
        selection=if(key in keys)keys-key else keys+key
    }
    LaunchedEffect(deletedIds){
        if(draftState.quote.value?.messageId in deletedIds){draftState.quote.value=null;draftState.version.longValue++}
        if(speech.key?.substringBefore(':')?.toLongOrNull() in deletedIds)speech.stop()
        selection=selection?.filterNot{it.messageId in deletedIds}?.toSet()
    }
    var quoteHighlight by remember(friend.id) { mutableStateOf<Long?>(null) }
    var jumpJob by remember(friend.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var viewport by remember{mutableStateOf(Rect.Zero)}
    fun captureScrollAnchor(exclude:Set<Long> = emptySet()):ChatScrollAnchor? {
        val info=list.layoutInfo
        if(timeline.isEmpty()||info.visibleItemsInfo.isEmpty())return null
        val visibleIds=info.visibleItemsInfo.asSequence()
            .mapNotNull{(timeline.getOrNull(it.index) as? ChatRow.Group)?.value?.messages}
            .flatten().mapTo(hashSetOf()){it.id}
        scrollMessageBounds.keys.retainAll(visibleIds)
        fun valid(id:Long)=id in messageById&&id !in exclude
        if(!viewport.isEmpty){
            val measured=scrollMessageBounds.entries.mapNotNull{(id,rect)->
                if(id !in visibleIds||!valid(id)||rect.isEmpty)null else id to rect
            }
            if(measured.isNotEmpty()){
                val visible=measured.filter{(_,rect)->rect.bottom>viewport.top&&rect.top<viewport.bottom}
                    .sortedWith(compareBy<Pair<Long,Rect>>{it.second.top}.thenBy{it.first})
                val chosen=if(visible.isNotEmpty()){
                    if(exclude.isEmpty())visible.first()
                    else visible.minWithOrNull(compareBy<Pair<Long,Rect>>{kotlin.math.abs(it.second.top-viewport.top)}
                        .thenBy{it.second.top}.thenBy{it.first})?:visible.first()
                }else measured.minWithOrNull(compareBy<Pair<Long,Rect>>{
                    when{
                        it.second.top>=viewport.bottom->it.second.top-viewport.bottom
                        it.second.bottom<=viewport.top->viewport.top-it.second.bottom
                        else->0f
                    }
                }.thenBy{it.second.top}.thenBy{it.first})
                if(chosen!=null)return ChatScrollAnchor(chosen.first,kotlin.math.round(chosen.second.top-viewport.top).toInt())
            }
        }
        val rows=info.visibleItemsInfo.sortedBy{it.offset}.mapNotNull{vi->
            val group=(timeline.getOrNull(vi.index) as? ChatRow.Group)?.value?:return@mapNotNull null
            val msg=group.messages.firstOrNull{valid(it.id)}?:return@mapNotNull null
            Triple(msg.id,vi,vi.offset-info.viewportStartOffset)
        }
        if(rows.isNotEmpty()){
            val chosen=if(exclude.isEmpty())rows.first()else rows.minByOrNull{kotlin.math.abs(it.third)}
            return chosen?.let{ChatScrollAnchor(it.first,it.third)}
        }
        // All visible rows are excluded and nothing was measured yet: keep the next surviving neighbor in place.
        val minIndex=info.visibleItemsInfo.minOf{it.index};val maxIndex=info.visibleItemsInfo.maxOf{it.index}
        val ordered=timeline.withIndex().mapNotNull{(index,row)->
            val group=(row as? ChatRow.Group)?.value?:return@mapNotNull null
            val msg=group.messages.firstOrNull{valid(it.id)}?:return@mapNotNull null
            index to msg.id
        }
        ordered.firstOrNull{it.first>maxIndex}?.let{return ChatScrollAnchor(it.second,0)}
        ordered.lastOrNull{it.first<minIndex}?.let{return ChatScrollAnchor(it.second,0)}
        return null
    }
    fun leaveSelection(){if(deleting)return;if(selecting)pendingAnchor=captureScrollAnchor();selection=null}
    val mediaSave=rememberChatMediaSaveController(context,friend.id,vm,imageScope){notice=System.nanoTime() to it}
    LaunchedEffect(notice) { if(notice!=null) { kotlinx.coroutines.delay(1500);notice=null } }
    var focused by remember{mutableStateOf(false)}
    val focusManager=LocalFocusManager.current
    val keyboardController=LocalSoftwareKeyboardController.current
    fun openMedia(source:ImageSource,mime:String,ref:ChatImageRef?=null){
        if(VideoPolicy.isVideo(mime)){focusManager.clearFocus();keyboardController?.hide()}
        viewedImage=ChatMediaPreview(source,mime,ref)
    }
    val density=androidx.compose.ui.platform.LocalDensity.current
    val theaterOn by produceState(false,vm.processing.store,friend.id,vm.page,vm.processingRevision){
        value=runCatching{ToolboxPreferences.theaterEnabled(vm.processing.store)}.getOrDefault(false)
    }
    fun toggleTools(){
        val next=!toolsOpen
        toolsOpen=next
        if(next){focusManager.clearFocus();keyboardController?.hide();if(tray)setTray(false)}
    }
    val imeBottom=WindowInsets.ime.getBottom(density)
    val imeVisible=imeBottom>0
    val keyboardHeight=with(density){ (imeBottom-WindowInsets.navigationBars.getBottom(this)).coerceAtLeast(0).toDp() }
    // The parent already reserves the IME inset. Fill only the remaining panel space.
    val panelHeight=(230.dp-keyboardHeight).coerceAtLeast(0.dp)
    LaunchedEffect(keyboardHandoff,imeBottom) {
        if(keyboardHandoff) {
            // A hardware keyboard can leave the inset at zero.
            kotlinx.coroutines.delay(if(imeVisible) 90L else 450L)
            keyboardHandoff=false
        }
    }
    androidx.activity.compose.BackHandler(tray && menu==null && viewedImage==null && memoryBatch==null && editSticker==null) { setTray(false) }
    androidx.activity.compose.BackHandler(toolsOpen && menu==null && viewedImage==null && memoryBatch==null && editSticker==null) { toolsOpen=false }
    androidx.activity.compose.BackHandler(selecting){leaveSelection()}
    var stickerRows by remember(vm.processing.store,friend.id,vm.page=="chat"){ mutableStateOf<List<StickerEntry>?>(null) }
    var dismissedSuggestionQuery by remember(friend.id){ mutableStateOf<String?>(null) }
    fun clearField(){draftState.text.value="";draftState.selection.value=TextRange(0);draftState.composition.value=null}
    fun updateField(next:TextFieldValue){
        val normalized=normalizeChatField(next)
        val changed=normalized.text!=draftState.text.value
        draftState.text.value=normalized.text;draftState.selection.value=normalized.selection;draftState.composition.value=normalized.composition
        if(changed){draftState.version.longValue++;dismissedSuggestionQuery=null;vm.composerChanged(friend.id,tray||normalized.text.isNotBlank())}
    }
    val summaryRoles by vm.processing.store.memorySummary.roles.collectAsState()
    val catchUps by vm.memory.catchUpRoles.collectAsState()
    val catchingUp = catchUps[friend.id] == true
    val guard = vm.summaryGuard(friend.id, friend.id in summaryRoles || catchingUp, catchingUp)
    var suggestionsVisible by remember(friend.id){mutableStateOf(false)}
    var keyboardWasVisible by remember(friend.id){mutableStateOf(false)}
    LaunchedEffect(imeVisible,draftState.images.value.isNotEmpty()){
        if(imeVisible)keyboardWasVisible=true
        else if(keyboardWasVisible){if(draftState.images.value.isNotEmpty())focusManager.clearFocus();keyboardWasVisible=false}
    }
    val colors=MaterialTheme.colorScheme
    // A receipt's opened card reads the stored row as it is now; it never replays tool arguments or the reply.
    val memoryReader: suspend (String) -> StoredMemory? = remember(vm, friend.id,vm.processingRevision) {
        { id -> vm.processing.read { db -> vm.processing.memory(db, friend.id, id) } }
    }
    val batchReader:suspend(String)->MemoryPillDetails=remember(vm,friend.id,vm.processingRevision){ {batch->vm.processing.memoryPillDetails(friend.id,batch)} }
    val recallReader:suspend(List<ChatToolActivity>)->List<RecallContentPart> = remember(vm,friend.id,vm.processingRevision){
        {items->vm.processing.recallContents(friend.id,items)}
    }
    ChatReceiptHost(
        selected = receiptMessage,
        memoryBatch = memoryBatch,
        receiptTurn = receiptTurn,
        byAssistant = byAssistant,
        turns = turns,
        researchMessages = researchMessages,
        standaloneBatches = standaloneBatches,
        attached = attached,
        recallReader = recallReader,
        memoryReader = memoryReader,
        batchReader = batchReader,
        onDismiss = { receiptMessage = null; memoryBatch = null; receiptTurn = null },
    )
    // 本页会话里新落库的查资料回复逐条冒出来；页面打开时已有的历史回复直接完整显示。
    val researchOpenedAt=remember(friend.id){System.currentTimeMillis()}
    val researchShown=remember(friend.id){mutableStateMapOf<Long,Int>()}
    val researchReduced=rememberReducedMotion()
    // The attempt owns delivered bubbles, so switching pages never releases an unseen tail.
    val pacedTurn=preview?.turnId
    var pacedShown by remember(friend.id,preview?.turnId,preview?.attempt,preview?.sticker,preview?.ordered,preview?.responseGen){mutableIntStateOf(preview?.visible?:0)}
    LaunchedEffect(pacedTurn,preview?.attempt,preview?.responseGen,preview?.bubbles?.size,preview?.visible,pacedShown,lifecycleState,preview?.sticker,preview?.ordered,preview?.lastShownAt){
        val p=preview?:return@LaunchedEffect
        if(pacedShown<p.visible)pacedShown=p.visible
        if(vm.isReadingChat(friend.id)&&pacedShown<p.bubbles.size&&pacedShown<=p.visible){
            kotlinx.coroutines.delay(ReplyPacing.remaining(pacedShown,p.bubbles,p.lastShownAt,android.os.SystemClock.elapsedRealtime()))
            if(vm.isReadingChat(friend.id))pacedShown++
        }
    }
    val typing=vm.chatReplyStarted
    // Snapshot values for lazy-item lambdas; reading the delegates there would not invalidate their content.
    val pacedShownNow=pacedShown
    val viewportNow=viewport
    fun send(){
        val sentText=draftState.text.value
        val version=draftState.version.longValue
        val images=draftState.images.value
        if(guard.sendBlocked||draftState.importing.value||vm.isSaving||!vm.chatInputAvailable||sentText.length>2000||(sentText.isBlank()&&images.isEmpty()))return
        if(!(version>draftState.submittedVersion.longValue||version==draftState.submittedVersion.longValue&&!vm.chatSending&&version>draftState.persistedVersion.longValue))return
        val sentOriginal=draftState.sendOriginal.value
        ChatPhotoDrawerRules.batchProblem(images,sentOriginal)?.let{photo.error=it;return}
        val previous=draftState.submittedVersion.longValue
        val sentQuote=draftState.quote.value
        val sentImages=images
        draftState.images.value=emptyList()
        draftState.quote.value=null
        draftState.submittedVersion.longValue=version
        var restored=false
        val restore={
            if(!restored){
                restored=true
                if(vm.chatDrafts[friend.id]===draftState&&draftState.images.value.isEmpty()&&draftState.text.value.isEmpty()&&draftState.version.longValue==version){
                    draftState.text.value=sentText
                    draftState.selection.value=TextRange(sentText.length)
                    draftState.images.value=sentImages
                    draftState.quote.value=sentQuote
                    draftState.sendOriginal.value=sentOriginal
                    draftState.version.longValue++
                }else sentImages.forEach{runCatching{it.close()}}
            }
        }
        val accepted=vm.sendImages(sentText,sentImages,sentQuote,sentOriginal,onFailed={restore()},onPersisted={
            draftState.persistedVersion.longValue=maxOf(draftState.persistedVersion.longValue,version)
            sentImages.forEach{runCatching{it.close()}}
        })
        if(restored||!accepted){draftState.submittedVersion.longValue=previous;restore();return}
        draftState.sendOriginal.value=false
        if(draftState.version.longValue==version){clearField();vm.composerChanged(friend.id,tray)}
        draftState.submittedAt.longValue=android.os.SystemClock.uptimeMillis()
        speech.stop()
        voicePlayback.cancelChain()
        followPanelResize=true
    }
    LaunchedEffect(messages.lastOrNull()?.id,vm.notificationTarget,notificationTargetReady){
        if(vm.notificationTarget!=null && vm.notificationTarget !in messageById){
            vm.notificationShown()
            return@LaunchedEffect
        }
        if(jump!=null && lastSeen==null){lastSeen=messages.lastOrNull()?.id;return@LaunchedEffect}
        val id=messages.lastOrNull()?.id
        val unread=if(lastSeen==null)vm.companionReceipts.filter{r->r.readAt==null&&r.messageId in messageById}.map{it.messageId} else emptyList()
        val newestUserId=messages.lastOrNull{it.mine}?.id
        when(val anchor=ChatEntry.anchor(vm.notificationTarget,lastSeen,unread,newestUserId)){
            is ChatEntryAnchor.Message->{
                val index=timeline.indexOfFirst{it is ChatRow.Group&&it.value.messages.any{m->m.id==anchor.messageId}}
                if(index>=0){
                    withFrameNanos{}
                    list.scrollToItem(index)
                    vm.notificationShown()
                    lastSeen=id
                }
            }
            ChatEntryAnchor.Bottom->if(id!=null&&id!=lastSeen&&timeline.isNotEmpty()){
                // First open, the user's own message, or resting at the bottom: follow the newest bubble.
                // Only history browsing is spared from being yanked away.
                if(pendingAnchor==null&&(lastSeen==null||messages.lastOrNull()?.mine==true||!readingOlder)){
                    if(messages.lastOrNull()?.mine==true)readingOlder=false
                    list.showEndOf(timeline.lastIndex)
                }
                lastSeen=id
            }
        }
    }
    val cd = object {
        val aByAssistant=byAssistant
        val aByUser=byUser
        val aTurnOwnedReplies=turnOwnedReplies
        val aPendingTopTurn=pendingTopTurn
        val aPendingTopTools=pendingTopTools
        val aPendingBody=pendingBody
        val aDeletedIds=deletedIds
        val aMessageById=messageById
        val aEntrance=entrance
        val aResearchMessages=researchMessages
        val aNotices=notices
        val aAttached=attached
        val aStandaloneBatches=standaloneBatches
        val aVoiceStates=voiceStates
        val aVoiceGatedIds=voiceGatedIds
        val aSpeaking=speaking
        val aTimeline=timeline
        val aScrollMessageBounds=scrollMessageBounds
        val aHighlightIds=highlightIds
        val aHighlightAlpha=highlightAlpha
        val aDraftState=draftState
        val aList=list
        val aPreview=preview
        val aVoiceRevision=voiceRevision
        val aVoiceFileFor=voiceFileFor
        val aContext=context
        val aPacedShownNow=pacedShownNow
        val aViewportNow=viewportNow
        val aPacedTurn=pacedTurn
        val aPacedShown=pacedShown
    }
    Box(Modifier.fillMaxSize()) {
    val openBubble=remember { { item:BubbleAction -> menu=item } }
    CompositionLocalProvider(LocalOpenBubble provides openBubble, LocalFocusedBubble provides menu?.anchor, LocalChatCapsuleMotion provides capsuleUpdate.events, LocalThinkingDisplay provides thinkingDisplay){
    Column(Modifier.fillMaxSize().background(ChatPageBackground)){
        if(selecting)ChatSelectionBar(selection.orEmpty().size){leaveSelection()}
        else ChatTopBar(
            name=friend.name,
            typing=typing,
            theaterEnabled=vm.page=="chat"&&theaterOn,
            toolsOpen=toolsOpen,
            onBack={vm.back()},
            onOpenRole={vm.open("detail",friend.id)},
            onTools={ toggleTools() },
            speaking=cd.aSpeaking,
        ){ modifier-> if(vm.page=="chat") TheaterEntry(vm,friend,modifier){Text("剧场",style=MaterialTheme.typography.labelLarge,color=chatHeaderQuietInk())} }
        val liveRows=remember(vm.researchRows,cd.aDeletedIds){vm.researchRows.filterNot{it.message in cd.aDeletedIds}}
        val recentTask=visibleResearch(liveRows,friend.id)
        var visibleReceipt by remember(recentTask?.id,recentTask?.message){mutableStateOf(false)}
        val research=recentTask?.takeIf{it.running || it.message==0L || (it.failed && it.message==messages.lastOrNull()?.id) || (readingOlder && !visibleReceipt)}
    // 气泡还在一句句冒的时候，时间戳先不出现，避免首帧闪一下。
    fun researchPacingPending(m:Message):Boolean{
        if (cd.aResearchMessages[m.id]?.layout != null) return false
        val total=ResearchPacing.total(m.text)
        val shown=researchShown[m.id]
        if(shown!=null)return shown<total
        return total>1 && ResearchPacing.paced(cd.aResearchMessages[m.id],researchOpenedAt,researchReduced,selecting,ownedByChatTurn=m.id in cd.aTurnOwnedReplies)
    }
        fun receiptBounds(id:Long):Modifier = if(recentTask?.message!=id) Modifier else Modifier.onGloballyPositioned{
            val pos=it.localToWindow(Offset.Zero)
            if(!viewport.isEmpty && Rect(pos,it.size.toSize()).overlaps(viewport))visibleReceipt=true
        }
        val capsuleClearance=topSlotClearance
        // 顶部单槽的实际占位同时裁切历史、留白列表并移动阅读回执视口（淡出期间保持，完全退场才归零）。
        val readViewport=remember(viewport,capsuleClearance,density){
            if(capsuleClearance<=0.dp)viewport else viewport.copy(top=viewport.top+with(density){capsuleClearance.toPx()})
        }

        ChatSummaryBanner(guard, { vm.retryMemory(friend.id) }, { vm.openMaintenance(friend.id) }, { vm.openMemoryModel(friend.id) })
        ChatSummaryCompletionHost(vm.processing.store.memorySummary, friend.id, guard)
        BackgroundModelAlertBanner(thinkingStore) { vm.open("models-purposes") }
        ChatProtectedMemoryOverlay(vm, friend)
        voiceNotice?.let { alert ->
            val shape=RoundedCornerShape(12.dp)
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp).clip(shape)
                .background(MaterialTheme.colorScheme.errorContainer.copy(alpha=.55f)).border(.5.dp,Line,shape)
                .testTag("chat-voice-notice").padding(start=12.dp,end=4.dp,top=8.dp,bottom=8.dp),
                verticalAlignment=Alignment.CenterVertically){
                Text(alert.text,Modifier.weight(1f).testTag("chat-voice-notice-text"),style=MaterialTheme.typography.bodySmall,color=Ink)
                Box(Modifier.size(36.dp).clip(CircleShape).clickable(role=Role.Button){
                    ChatVoiceDelivery.dismissBatchNotice(friend.id)
                    if(persistentVoiceNotice!=null&&(voiceEvent==null||voiceEvent.text==persistentVoiceNotice.text))dismissedVoiceFault=voiceFaultKey
                }.testTag("chat-voice-notice-dismiss").semantics{contentDescription="关闭语音提示"},contentAlignment=Alignment.Center){
                    Text("×",color=Muted,fontSize=18.sp)
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned{val p=it.localToWindow(Offset.Zero);viewport=Rect(p,it.size.toSize())}){
            val width=minOf(320.dp,maxWidth*.78f-32.dp)
            val historyHeight=maxHeight
            // The keyboard can finish opening after the turn state changes. Lazy items outside the shrunken viewport are disposed,
            // so the cd.aList itself keeps the latest unfinished turn's status and retry/cancel control at the bottom edge.
            LaunchedEffect(pendingAnchor){
                val anchor=pendingAnchor?:return@LaunchedEffect
                try{
                    val timeline=cd.aTimeline
                    val index=timeline.indexOfFirst{it is ChatRow.Group&&it.value.messages.any{m->m.id==anchor.messageId}}
                    if(index<0)return@LaunchedEffect
                    anchorRestoring=true
                    cd.aList.scrollToItem(index,-anchor.offsetPx)
                    withFrameNanos{};withFrameNanos{}
                    val desired=viewport.top+anchor.offsetPx
                    val firstRect=cd.aScrollMessageBounds[anchor.messageId]
                    if(firstRect!=null&&!firstRect.isEmpty){
                        val delta=firstRect.top-desired
                        if(kotlin.math.abs(delta)>0.5f)cd.aList.scrollBy(delta)
                    }else{
                        val item=cd.aList.layoutInfo.visibleItemsInfo.firstOrNull{it.index==index}
                        if(item!=null){val delta=(item.offset-cd.aList.layoutInfo.viewportStartOffset-anchor.offsetPx).toFloat();if(kotlin.math.abs(delta)>0.5f)cd.aList.scrollBy(delta)}
                    }
                    withFrameNanos{}
                    val recheck=cd.aScrollMessageBounds[anchor.messageId]
                    if(recheck!=null&&!recheck.isEmpty){
                        val drift=recheck.top-desired
                        if(kotlin.math.abs(drift)>0.5f){cd.aList.scrollBy(drift);withFrameNanos{}}
                    }
                }finally{
                    if(pendingAnchor===anchor){anchorRestoring=false;pendingAnchor=null}
                }
            }
            LaunchedEffect(openTurn?.id,openTurn?.state,openTurn?.attempt,cd.aTimeline.size){
                // A tapped notification owns the scroll position; never steal it for a pending turn.
                if(pendingAnchor==null&&jump==null&&vm.notificationTarget==null&&openTurn!=null&&cd.aTimeline.isNotEmpty()){
                    withFrameNanos{}
                    if(pendingAnchor==null)cd.aList.showEndOf(cd.aTimeline.lastIndex)
                }
            }
            LaunchedEffect(historyHeight) {
                if(pendingAnchor==null&&cd.aTimeline.isNotEmpty() && (followPanelResize ?: (jump==null && openTurn!=null))) {
                    withFrameNanos { }
                    if(pendingAnchor==null&&(followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom))) cd.aList.showEndOf(cd.aTimeline.lastIndex)
                }
            }
            LaunchedEffect(capsuleClearance){
                if(pendingAnchor==null&&cd.aPreview!=null&&jump==null&&vm.notificationTarget==null&&cd.aTimeline.isNotEmpty()&&
                    (followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom))){
                    withFrameNanos{}
                    if(pendingAnchor==null&&(followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom)))cd.aList.showEndOf(cd.aTimeline.lastIndex)
                }
            }
            LaunchedEffect(cd.aPacedTurn,cd.aPacedShown,research?.id){
                // 新回复和进度胶囊会同时改变可用高度。发送后跟随到最后一条，手动上滑则尊重阅读位置。
                if(pendingAnchor==null&&cd.aPacedTurn!=null && jump==null && vm.notificationTarget==null && cd.aTimeline.isNotEmpty() &&
                    (followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom))){
                    withFrameNanos{}
                    if(pendingAnchor==null&&(followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom)))cd.aList.showEndOf(cd.aTimeline.lastIndex)
                }
            }
            val openedVoiceRevision=remember(friend.id){cd.aVoiceRevision}
            var hadVoiceGate by remember(friend.id){mutableStateOf(false)}
            val voiceRevealSignal=remember(cd.aVoiceRevision,cd.aVoiceStates){Triple(cd.aVoiceRevision,cd.aVoiceStates.size,cd.aVoiceStates.values.sumOf{it.revealedCount})}
            LaunchedEffect(voiceRevealSignal,cd.aTimeline.size){
                val active=cd.aSpeaking || hadVoiceGate || cd.aVoiceRevision>openedVoiceRevision
                hadVoiceGate=cd.aSpeaking
                if(active && pendingAnchor==null && jump==null && vm.notificationTarget==null && cd.aTimeline.isNotEmpty() &&
                    (followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom))){
                    withFrameNanos{}
                    if(pendingAnchor==null&&(followPanelResize==true || (!cd.aList.isScrollInProgress&&!awayFromBottom)))cd.aList.showEndOf(cd.aTimeline.lastIndex)
                }
            }
            LazyColumn(Modifier.fillMaxSize().chatFrostBlur(toolsOpen).drawWithContent {
                if(capsuleClearance<=0.dp) drawContent() else clipRect(top=capsuleClearance.toPx()) { this@drawWithContent.drawContent() }
            }.then(if(draftState.images.value.isEmpty())Modifier else Modifier.pointerInput(friend.id){detectTapGestures(onTap={focusManager.clearFocus();keyboardController?.hide()})}).testTag("chat-history"),state=cd.aList,contentPadding=PaddingValues(start=UiSpace.page,end=UiSpace.page,top=if(capsuleClearance>0.dp)capsuleClearance else 20.dp,bottom=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                items(cd.aTimeline,key={it.key}){row->when(row){
                    is ChatRow.Date->{
                        val label=if(row.created==0L){val date=LocalDate.ofEpochDay(row.day);if(date==LocalDate.now())"今天" else date.format(DateTimeFormatter.ofPattern("M月d日"))}else formatChatTimeDivider(row.created)
                        Text(label,Modifier.fillMaxWidth().padding(top=6.dp,bottom=2.dp).testTag("chat-time-${row.firstId}"),style=MaterialTheme.typography.labelSmall,color=Muted,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                    }
                    is ChatRow.Pill->MemorySummaryPill(row.value,cd.aStandaloneBatches.getValue(row.value.batchId)){memoryBatch=row.value.batchId;receiptMessage=null;receiptTurn=null}
                    is ChatRow.Group->{val group=row.value
                        val single=group.messages.singleOrNull()
                        val system=group.messages.singleOrNull()?.let{cd.aNotices[it.id]}
                        val retry=system?.takeIf{task->task.failed && task.steps<ResearchTasks.budgetOf(task) && vm.researchRows.none{it.turn==task.turn && it.attempt>task.attempt}}
                            ?.let{task->{vm.retryResearch(task.id);Unit}}
                        if(system!=null && system.state!="tool_offline") {
                            val message=requireNotNull(single)
                            val key=ChatSelectionKey(message.id)
                            ChatSelectableMessage(message,selection?.contains(key),{toggleSelected(key)}){
                                CompositionLocalProvider(LocalBubbleMessage provides message){
                                    Box(receiptBounds(system.message).bubbleActions(message.text)){ResearchNotice(system,retry)}
                                }
                            }
                            return@items
                        }
                        if(selecting && single!=null && !single.mine) {
                            val voiceTurn=cd.aByAssistant[single.id]
                            val ordered=remember(voiceTurn?.replyLayout,single){ if(voiceTurn!=null) OrderedChatReply.forMessage(single,voiceTurn.replyLayout) else null }
                            val voiceId=if(ordered==null) voiceTurn?.let{ChatVoiceDelivery.key(friend.id,it.id,it.attempt,single.text)} else null
                            val voiceFile=remember(voiceId,cd.aVoiceRevision,cd.aContext,cd.aVoiceFileFor){voiceId?.let{cd.aVoiceFileFor(cd.aContext,it)}?.takeIf{it.isFile}}
                            val voiceGate=cd.aVoiceStates[single.id]
                            val segments=if(single.text.isBlank())emptyList()else ChatBubbleSegments.forMessage(single.text,false)
                            val isMultiOrdered=ordered!=null && voiceTurn!=null && ordered.size>1
                            val isMultiPlain=ordered==null && voiceFile==null && !(voiceId!=null && voiceId in pendingVoice) &&
                                (segments.size + if(single.sticker!=null) 1 else 0) > 1
                            if(isMultiOrdered || isMultiPlain) {
                                CompositionLocalProvider(LocalBubbleMessage provides single) {
                                    val activities=voiceTurn?.toolActivities.orEmpty()
                                    val placed=placedReceipts(activities.filterNot{it.belowReply()},voiceTurn?.attempt)
                                    val reasoning=if(single.hasStoredReasoning) {
                                        val loaded by produceState(single.displayReasoning,single){
                                            value=vm.processing.store.reasoning(friend.id,single.id)
                                        }
                                        loaded
                                    } else ""
                                    val interleaved=placed.isNotEmpty()&&reasoning.isNotBlank()
                                    val outside=if(interleaved)activities.filterNot{it in placed} else activities
                                    val visibleOutside=outside.filterNot{it.belowReply()}
                                    val beforeItems=activities.distinctBy{it.id}.filter{it.before.isNotBlank()}
                                    val shape=RoundedCornerShape(topStart=6.dp,topEnd=18.dp,bottomStart=18.dp,bottomEnd=18.dp)
                                    val bubbleHighlight=colors.primary.copy(alpha=if(single.id==quoteHighlight) .22f else if(single.id in cd.aHighlightIds)cd.aHighlightAlpha else 0f)
                                    val receipt=rememberReplyReceipt(voiceTurn?.toolActivities.orEmpty(),cd.aResearchMessages[single.id],cd.aAttached[single.id].orEmpty())
                                    val showReasoning=reasoning.isNotBlank()&&thinkingDisplay!=ThinkingDisplay.HIDDEN
                                    val showStreamTools=interleaved&&placed.any{it.state!=ChatToolActivity.SUPERSEDED}
                                    Column(Modifier.onGloballyPositioned{position->
                                            val p=position.localToWindow(Offset.Zero)
                                            scrollMessageBounds[single.id]=Rect(p,position.size.toSize())
                                        },verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                        if(visibleOutside.isNotEmpty() || showReasoning || showStreamTools) {
                                            Row(Modifier.fillMaxWidth().padding(start=6.dp,end=6.dp)) {
                                                Spacer(Modifier.width(70.dp))
                                                Column(Modifier.weight(1f,fill=false).widthIn(max=width),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                    CompositionLocalProvider(LocalChatCapsuleOwner provides voiceTurn?.id.orEmpty()){
                                                        if(interleaved)ChatThinkingStream("message-${single.id}",reasoning,false,
                                                            placed.sortedBy{it.reasoningAt}.map{ChatThinkingBreak(it.reasoningAt,it.id)},activities,Modifier.widthIn(max=width),loadMemory=memoryReader,loadRecall=recallReader)
                                                        else if(showReasoning)ChatReasoningPanel("message-${single.id}",reasoning,false,Modifier.widthIn(max=width))
                                                        ChatToolActivities(visibleOutside,Modifier.widthIn(max=width),loadMemory=memoryReader,loadRecall=recallReader,completedReply=true,renderBefore=false)
                                                    }
                                                }
                                            }
                                        }
                                        ChatToolBeforeBubbles(friend,width,beforeItems,"message-${single.id}",Modifier.fillMaxWidth().padding(start = 36.dp, end = 6.dp, top = 4.dp, bottom = 8.dp))
                                        if(ordered!=null && voiceTurn!=null && ordered.size>1) {
                                            ordered.take(voiceGate?.revealedCount ?: ordered.size).forEachIndexed { index, part ->
                                                val kind=when { part.sticker -> "sticker"; part.voice -> "voice"; else -> "text" }
                                                val key=ChatSelectionKey(single.id,index,kind)
                                                val desc=if(part.sticker) single.sticker?.summary.orEmpty() else part.text
                                                val avatarTag=if(index==0) "reply-avatar-${single.id}" else "reply-avatar-${single.id}-$index"
                                                ChatSelectableItem("chat-select-${single.id}-$kind-$index",desc,selection?.contains(key)==true,{toggleSelected(key)}) {
                                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top) {
                                                        Avatar(friend,32,Modifier.testTag(avatarTag))
                                                        Spacer(Modifier.width(8.dp))
                                                        Column(Modifier.weight(1f,fill=false).widthIn(max=width),horizontalAlignment=Alignment.Start) {
                                                            OrderedAssistantBubblePart(part,index,voiceTurn,single.text,voicePlayback,speech,vm.processing.store,single.sticker,
                                                                shape,bubbleHighlight,{},visible={ false })
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            var visualIndex=0
                                            single.sticker?.let { st ->
                                                val bubbleIndex=visualIndex++
                                                val avatarTag=if(bubbleIndex==0) "reply-avatar-${single.id}" else "reply-avatar-${single.id}-$bubbleIndex"
                                                val key=ChatSelectionKey(single.id,0,"sticker")
                                                ChatSelectableItem("chat-select-${single.id}-sticker-0",st.summary,selection?.contains(key)==true,{toggleSelected(key)}) {
                                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top) {
                                                        Avatar(friend,32,Modifier.testTag(avatarTag))
                                                        Spacer(Modifier.width(8.dp))
                                                        StickerArt(vm.processing.store,st.hash,st.summary,Modifier.size(116.dp).clip(RoundedCornerShape(12.dp)),360)
                                                    }
                                                }
                                            }
                                            segments.forEachIndexed { index, segment ->
                                                val bubbleIndex=visualIndex++
                                                val avatarTag=if(bubbleIndex==0) "reply-avatar-${single.id}" else "reply-avatar-${single.id}-$bubbleIndex"
                                                val key=ChatSelectionKey(single.id,index,"text")
                                                ChatSelectableItem("chat-select-${single.id}-text-$index",segment,selection?.contains(key)==true,{toggleSelected(key)}) {
                                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top) {
                                                        Avatar(friend,32,Modifier.testTag(avatarTag))
                                                        Spacer(Modifier.width(8.dp))
                                                        Column(Modifier.weight(1f,fill=false).widthIn(max=width),horizontalAlignment=Alignment.Start) {
                                                            ChatInlineBubbleText(segment,Modifier.widthIn(max=width).clip(shape).background(ChatRoleBubble).background(bubbleHighlight).padding(UiSpace.bubble),ChatRoleText)
                                                            BubbleSpeechPill(speech,"${single.id}:$index")
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if(!receipt.isEmpty && voiceGate?.gated!=true) {
                                            Row(Modifier.fillMaxWidth().padding(start=6.dp,end=6.dp)) {
                                                Spacer(Modifier.width(70.dp))
                                                Column(horizontalAlignment=Alignment.Start,verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                    ReceiptChip(receipt,"reply-receipt-"+single.id,
                                                        Modifier.padding(top=2.dp).widthIn(max=width).then(receiptBounds(single.id))){receiptMessage=single.id;memoryBatch=null;receiptTurn=null}
                                                }
                                            }
                                        }
                                        if(system!=null) Box(receiptBounds(system.message)){ResearchNotice(system,retry)}
                                    }
                                }
                                return@items
                            }
                        }
                        val wholeKey=single?.let{ChatSelectionKey(it.id)}
                        val selected=selection?.let{wholeKey!=null && wholeKey in it}
                        ChatSelectableMessage(single?:group.messages.first(),selected,{wholeKey?.let{toggleSelected(it)}}){
                        Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
                        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)){
                        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)){
                                group.messages.forEach{message->
                                    key(message.id) { CompositionLocalProvider(LocalBubbleMessage provides message) {
                                    Column(horizontalAlignment=if(group.mine)Alignment.End else Alignment.Start,verticalArrangement=Arrangement.spacedBy(4.dp)){
                                    var bounds by remember(message.id){mutableStateOf(Rect.Zero)}
                                    fun recordBounds(rect:Rect){bounds=rect;cd.aScrollMessageBounds[message.id]=rect}
                                    val shape=RoundedCornerShape(topStart=if(!group.mine)6.dp else 18.dp,topEnd=if(group.mine)6.dp else 18.dp,bottomStart=18.dp,bottomEnd=18.dp)
                                    val voiceTurn=if(message.mine)null else cd.aByAssistant[message.id]
                                    val ordered=remember(voiceTurn?.replyLayout,message){ if(voiceTurn!=null) OrderedChatReply.forMessage(message,voiceTurn.replyLayout) else null }
                                    val voiceId=if(ordered==null) voiceTurn?.let{ChatVoiceDelivery.key(friend.id,it.id,it.attempt,message.text)} else null
                                    val voiceFile=remember(voiceId,cd.aVoiceRevision,cd.aContext,cd.aVoiceFileFor){voiceId?.let{cd.aVoiceFileFor(cd.aContext,it)}?.takeIf{it.isFile}}
                                    val voiceGate=cd.aVoiceStates[message.id]
                                    val userSticker=message.mine && message.sticker!=null
                                    val replyQuote=if(message.mine) cd.aByUser[message.id]?.replyQuote else null
                                    val reveal=remember(message.id) { BringIntoViewRequester() }
                                    LaunchedEffect(quoteHighlight) { if(message.id==quoteHighlight) reveal.bringIntoView() }
                                    val quoteFocus=Modifier.bringIntoViewRequester(reveal).then(if(message.id==quoteHighlight) Modifier.background(colors.primary.copy(alpha=.18f),shape) else Modifier)
                                    if(!message.mine){
                                        val turn=cd.aByAssistant[message.id]
                                        val activities=turn?.toolActivities.orEmpty()
                                        // Receipts from the final attempt keep the thinking offset they were
                                        // first shown at; the stored reply carries the same accumulated text,
                                        // so the finished message shows thinking A, receipt, thinking B.
                                        val placed=placedReceipts(activities.filterNot{it.belowReply()},turn?.attempt)
                                        val reasoning=if(message.hasStoredReasoning) {
                                            val loaded by produceState(message.displayReasoning,message){
                                                value=vm.processing.store.reasoning(friend.id,message.id)
                                            }
                                            loaded
                                        } else ""
                                        val interleaved=placed.isNotEmpty()&&reasoning.isNotBlank()
                                        val outside=if(interleaved)activities.filterNot{it in placed} else activities
                                        val visibleOutside=outside.filterNot{it.belowReply()}
                                        val beforeItems=activities.distinctBy{it.id}.filter{it.before.isNotBlank()}
                                        val showReasoning=reasoning.isNotBlank()&&thinkingDisplay!=ThinkingDisplay.HIDDEN
                                        val showStreamTools=interleaved&&placed.any{it.state!=ChatToolActivity.SUPERSEDED}
                                        if(visibleOutside.isNotEmpty() || showReasoning || showStreamTools){
                                            Row(Modifier.fillMaxWidth().padding(start=40.dp),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top){
                                                Column(Modifier.widthIn(max=width),verticalArrangement=Arrangement.spacedBy(4.dp)){
                                                    CompositionLocalProvider(LocalChatCapsuleOwner provides turn?.id.orEmpty()){
                                                        if(interleaved)ChatThinkingStream("message-${message.id}",reasoning,false,
                                                            placed.sortedBy{it.reasoningAt}.map{ChatThinkingBreak(it.reasoningAt,it.id)},activities,Modifier.widthIn(max=width),loadMemory=memoryReader,loadRecall=recallReader)
                                                        else if(showReasoning)ChatReasoningPanel("message-${message.id}",reasoning,false,Modifier.widthIn(max=width))
                                                        ChatToolActivities(visibleOutside,Modifier.widthIn(max=width),loadMemory=memoryReader,loadRecall=recallReader,completedReply=true,renderBefore=false)
                                                    }
                                                }
                                            }
                                        }
                                        ChatToolBeforeBubbles(friend,width,beforeItems,"message-${message.id}",Modifier.fillMaxWidth().padding(bottom = 8.dp))
                                    }
                                    if(ordered!=null && voiceTurn!=null) {
                                        Column(Modifier.fillMaxWidth().then(quoteFocus).onGloballyPositioned{val p=it.localToWindow(Offset.Zero);recordBounds(Rect(p,it.size.toSize()))}.testTag("message-${message.id}"),verticalArrangement=Arrangement.spacedBy(12.dp)){
                                            OrderedAssistantBubbles(ordered.take(voiceGate?.revealedCount ?: ordered.size),voiceTurn,message.text,voicePlayback,speech,vm.processing.store,message.sticker,
                                                shape,colors.primary.copy(alpha=if(message.id==quoteHighlight) .22f else if(message.id in cd.aHighlightIds)cd.aHighlightAlpha else 0f),
                                                {}, motion={ index -> bubbleEntrance(message.id,index) { cd.aEntrance.saved(message,"${voiceTurn.id}-${voiceTurn.attempt}",index) } },
                                                visible={ rect -> vm.isReadingChat(friend.id) && viewedImage==null && menu==null && !rect.isEmpty && rect.overlaps(viewport) },
                                                friend=friend,width=width,messageId=message.id,
                                                assistantQuotes=voiceTurn.assistantQuotes,
                                                resolveQuote={ qid -> resolveAssistantQuote(qid,cd.aMessageById,cd.aDeletedIds) },
                                                onQuoteClick={ qid -> jumpToQuotedMessage(qid,cd.aTimeline,cd.aDeletedIds,cd.aList,imageScope,focusManager,keyboardController,jumpJob,{jumpJob=it},{quoteHighlight=it}){notice=System.nanoTime() to "原消息已删除"} })
                                        }
                                    } else if(voiceFile!=null) {
                                        RoleBubbleRow(friend,width,"reply-avatar-${message.id}"){ Box(Modifier.widthIn(max=width).then(quoteFocus).onGloballyPositioned{val p=it.localToWindow(Offset.Zero);recordBounds(Rect(p,it.size.toSize()))}.testTag("message-${message.id}")){ChatVoiceBubble(voiceFile,message.text,voicePlayback,manage=null,anchor=VoiceAnchor(message.id,0)) { status,reason ->
                                            if(voiceTurn!=null) ObserveVoiceRow(voiceTurn,status,reason){vm.isReadingChat(friend.id) && viewedImage==null && menu==null && !bounds.isEmpty && bounds.overlaps(viewport)}
                                        }} }
                                    } else if(message.mine) {
                                        val segments=if(message.text.isBlank())emptyList()else ChatBubbleSegments.forMessage(message.text,message.mine)
                                        val pacedResearch=ResearchPacing.paced(cd.aResearchMessages[message.id],researchOpenedAt,researchReduced,selecting,ownedByChatTurn=message.id in cd.aTurnOwnedReplies)
                                        val shownSegments=if(pacedResearch)researchShown[message.id]?:ResearchPacing.initial(segments.size) else segments.size
                                        LaunchedEffect(pacedResearch,message.id,shownSegments,segments.size,lifecycleState){
                                            if(!pacedResearch||segments.size<=1)return@LaunchedEffect
                                            if(researchShown[message.id]==null)researchShown[message.id]=shownSegments
                                            if(shownSegments>=segments.size||!vm.isReadingChat(friend.id))return@LaunchedEffect
                                            kotlinx.coroutines.delay(ReplyPacing.waitBefore(shownSegments,segments))
                                            researchShown[message.id]=ResearchPacing.advance(shownSegments,segments.size)
                                        }
                                        if(replyQuote!=null){
                                            // 带引用条的一体气泡保持单一右头像。
                                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End,verticalAlignment=Alignment.Top){
                                                Column(
                                                    Modifier.weight(1f,fill=false).widthIn(max = width).then(quoteFocus)
                                                        .onGloballyPositioned { recordBounds(Rect(it.localToWindow(Offset.Zero), it.size.toSize())) }
                                                        .testTag("message-${message.id}")
                                                        .semantics(mergeDescendants = true) { text = androidx.compose.ui.text.AnnotatedString(message.searchText) }
                                                        .clip(shape).background(ChatUserBubble)
                                                        .background(colors.primary.copy(alpha = if (message.id == quoteHighlight) .22f else if (message.id in cd.aHighlightIds) cd.aHighlightAlpha else 0f))
                                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                                    horizontalAlignment = if(userSticker) Alignment.End else Alignment.Start,
                                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    val quote=replyQuote
                                                    val shownQuote=if(quote.messageId in cd.aDeletedIds)quote.copy(snippet="原消息已删除",mediaKind="text") else quote
                                                    QuoteStrip(shownQuote,friend.name,Modifier.widthIn(max = width).testTag("message-quote-${message.id}"),false) {
                                                        jumpToQuotedMessage(quote.messageId,cd.aTimeline,cd.aDeletedIds,cd.aList,imageScope,focusManager,keyboardController,jumpJob,{jumpJob=it},{quoteHighlight=it}){notice=System.nanoTime() to "原消息已删除"}
                                                    }
                                                    message.sticker?.let{st->StickerArt(vm.processing.store,st.hash,st.summary,Modifier.size(116.dp).clip(RoundedCornerShape(12.dp)).bubbleActions(st.summary,"sticker").testTag("sticker-message-"+message.id),360)}
                                                    message.image?.let{ref->MessagePicture(vm,ref){data->openMedia(data,ref.mime,ref)}}
                                                    segments.take(shownSegments).forEachIndexed{index,segment->
                                                        val motion = bubbleEntrance(message.id,index) {
                                                            cd.aEntrance.saved(message,null,index)
                                                        }
                                                        ChatInlineBubbleText(segment,motion.widthIn(max=width).bubbleActions(segment,segmentIndex=index).clearAndSetSemantics{testTag=if(message.id==quoteHighlight || highlighted && message.id in cd.aHighlightIds)"chat-turn-highlight" else "bubble-${message.id}-$index"},ChatUserText)
                                                        BubbleSpeechPill(speech,"${message.id}:$index")
                                                    }
                                                }
                                                Spacer(Modifier.width(8.dp))
                                                SelfAvatar(vm.userAvatar,32,"self-avatar-${message.id}")
                                            }
                                        } else {
                                            // 无引用合并框：媒体与独立正文各自一行，各配右侧 32dp 头像。
                                            Column(
                                                Modifier.fillMaxWidth().then(quoteFocus)
                                                    .onGloballyPositioned { recordBounds(Rect(it.localToWindow(Offset.Zero), it.size.toSize())) }
                                                    .testTag("message-${message.id}")
                                                    .semantics(mergeDescendants = true) { text = androidx.compose.ui.text.AnnotatedString(message.searchText) },
                                                verticalArrangement = Arrangement.spacedBy(12.dp)
                                            ) {
                                                var bubbleIndex=0
                                                fun nextAvatarTag():String {
                                                    val bubble=bubbleIndex++
                                                    return if(bubble==0) "self-avatar-${message.id}" else "self-avatar-${message.id}-$bubble"
                                                }
                                                message.sticker?.let{st->
                                                    val avatarTag=nextAvatarTag()
                                                    UserBubbleRow(width,vm.userAvatar,avatarTag){
                                                        StickerArt(vm.processing.store,st.hash,st.summary,Modifier.size(116.dp).clip(RoundedCornerShape(12.dp)).bubbleActions(st.summary,"sticker").testTag("sticker-message-"+message.id),360)
                                                    }
                                                }
                                                message.image?.let{ref->
                                                    val avatarTag=nextAvatarTag()
                                                    UserBubbleRow(width,vm.userAvatar,avatarTag){ MessagePicture(vm,ref){data->openMedia(data,ref.mime,ref)} }
                                                }
                                                segments.take(shownSegments).forEachIndexed{index,segment->
                                                    val avatarTag=nextAvatarTag()
                                                    val face = Modifier.clip(shape).background(ChatUserBubble)
                                                        .background(colors.primary.copy(alpha=if(message.id==quoteHighlight) .22f else if(message.id in cd.aHighlightIds)cd.aHighlightAlpha else 0f)).padding(UiSpace.bubble)
                                                    val motion = bubbleEntrance(message.id,index) {
                                                        cd.aEntrance.saved(message,null,index)
                                                    }
                                                    UserBubbleRow(width,vm.userAvatar,avatarTag){
                                                        ChatInlineBubbleText(segment,motion.widthIn(max=width).bubbleActions(segment,segmentIndex=index,shadowShape=shape).then(face).clearAndSetSemantics{testTag=if(message.id==quoteHighlight || highlighted && message.id in cd.aHighlightIds)"chat-turn-highlight" else "bubble-${message.id}-$index"},ChatUserText)
                                                        BubbleSpeechPill(speech,"${message.id}:$index")
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        Column(
                                            Modifier.fillMaxWidth().then(quoteFocus)
                                                .onGloballyPositioned { recordBounds(Rect(it.localToWindow(Offset.Zero), it.size.toSize())) }
                                                .testTag("message-${message.id}")
                                                .semantics(mergeDescendants = true) { text = androidx.compose.ui.text.AnnotatedString(message.searchText) },
                                            verticalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            var bubbleIndex=0
                                            message.sticker?.let{st->
                                                val bubble=bubbleIndex++
                                                val avatarTag=if(bubble==0) "reply-avatar-${message.id}" else "reply-avatar-${message.id}-$bubble"
                                                RoleBubbleRow(friend,width,avatarTag){
                                                    StickerArt(vm.processing.store,st.hash,st.summary,Modifier.size(116.dp).clip(RoundedCornerShape(12.dp)).bubbleActions(st.summary,"sticker").testTag("sticker-message-"+message.id),360)
                                                }
                                            }
                                            message.image?.let{ref->
                                                val bubble=bubbleIndex++
                                                val avatarTag=if(bubble==0) "reply-avatar-${message.id}" else "reply-avatar-${message.id}-$bubble"
                                                RoleBubbleRow(friend,width,avatarTag){ MessagePicture(vm,ref){data->openMedia(data,ref.mime,ref)} }
                                            }
                                            val segments=if(message.text.isBlank())emptyList()else ChatBubbleSegments.forMessage(message.text,false)
                                            val pacedResearch=ResearchPacing.paced(cd.aResearchMessages[message.id],researchOpenedAt,researchReduced,selecting,ownedByChatTurn=message.id in cd.aTurnOwnedReplies)
                                            val shownSegments=if(pacedResearch)researchShown[message.id]?:ResearchPacing.initial(segments.size) else segments.size
                                            LaunchedEffect(pacedResearch,message.id,shownSegments,segments.size,lifecycleState){
                                                if(!pacedResearch||segments.size<=1)return@LaunchedEffect
                                                if(researchShown[message.id]==null)researchShown[message.id]=shownSegments
                                                if(shownSegments>=segments.size||!vm.isReadingChat(friend.id))return@LaunchedEffect
                                                kotlinx.coroutines.delay(ReplyPacing.waitBefore(shownSegments,segments))
                                                researchShown[message.id]=ResearchPacing.advance(shownSegments,segments.size)
                                            }
                                            segments.take(shownSegments).forEachIndexed{index,segment->
                                                val bubble=bubbleIndex++
                                                val avatarTag=if(bubble==0) "reply-avatar-${message.id}" else "reply-avatar-${message.id}-$bubble"
                                                val face = Modifier.clip(shape).background(ChatRoleBubble)
                                                    .background(colors.primary.copy(alpha=if(message.id==quoteHighlight) .22f else if(message.id in cd.aHighlightIds)cd.aHighlightAlpha else 0f)).padding(UiSpace.bubble)
                                                val motion = bubbleEntrance(message.id,index) {
                                                    cd.aEntrance.saved(message,voiceTurn?.let { "${it.id}-${it.attempt}" },index)
                                                }
                                                RoleBubbleRow(friend,width,avatarTag){
                                                    ChatInlineBubbleText(segment,motion.widthIn(max=width).bubbleActions(segment,segmentIndex=index,shadowShape=shape).then(face).clearAndSetSemantics{testTag=if(message.id==quoteHighlight || highlighted && message.id in cd.aHighlightIds)"chat-turn-highlight" else "bubble-${message.id}-$index"},ChatRoleText)
                                                    BubbleSpeechPill(speech,"${message.id}:$index")
                                                }
                                            }
                                        }
                                    }
                                    if(!message.mine) {
                                        val receipt=rememberReplyReceipt(voiceTurn?.toolActivities.orEmpty(),cd.aResearchMessages[message.id],cd.aAttached[message.id].orEmpty())
                                        val paced=ordered==null && ResearchPacing.paced(cd.aResearchMessages[message.id],researchOpenedAt,researchReduced,selecting,ownedByChatTurn=message.id in cd.aTurnOwnedReplies)
                                        val total=ResearchPacing.total(message.text)
                                        val shown=if(paced)researchShown[message.id]?:ResearchPacing.initial(total) else total
                                        if(!receipt.isEmpty && shown>=total && voiceGate?.gated!=true) {
                                            // 只有本页新到的查资料回复才淡入；历史消息滚过去不该闪一下。
                                            Row(Modifier.fillMaxWidth().padding(start=40.dp),horizontalArrangement=Arrangement.Start){
                                                if(paced) SoftReveal(researchReduced) {
                                                    ReceiptChip(receipt,"reply-receipt-"+message.id,
                                                        Modifier.padding(top=6.dp).widthIn(max=width).then(receiptBounds(message.id))){receiptMessage=message.id;memoryBatch=null;receiptTurn=null}
                                                } else ReceiptChip(receipt,"reply-receipt-"+message.id,
                                                    Modifier.padding(top=6.dp).widthIn(max=width).then(receiptBounds(message.id))){receiptMessage=message.id;memoryBatch=null;receiptTurn=null}
                                            }
                                        }
                                    }
                                    if(message.mine) Box(Modifier.fillMaxWidth().padding(end=40.dp),contentAlignment=Alignment.CenterEnd){RelationshipParameterCard(vm,friend,message,parameterCards)}
                                    if(!message.mine){
                                        if(voiceGate?.gated!=true) CompanionReadMarker(vm,message,bounds,readViewport,viewedImage==null&&menu==null)
                                        val failedTurn=cd.aByAssistant[message.id]
                                        if(failedTurn!=null && failedTurn.assistantMessageId==message.id && failedTurn.state in setOf(TurnState.FAILED,TurnState.INTERRUPTED) && message.id !in cd.aDeletedIds){
                                            Row(Modifier.fillMaxWidth().padding(start=40.dp),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top){
                                                CompositionLocalProvider(LocalChatCapsuleOwner provides failedTurn.id){
                                                    ChatTurnControls(vm,failedTurn,null,guard.sendBlocked)
                                                }
                                            }
                                        }
                                    }
                                    } } }
                                }
                        }
                        }
                        if(system!=null) Box(receiptBounds(system.message)){ResearchNotice(system,retry)}
                        group.messages.mapNotNull{message->cd.aByUser[message.id]?.takeIf{turn->
                            turnShowsFallback(turn,typing,cd.aPendingBody,cd.aDeletedIds,latestTurn?.id)
                        }?.let{it to message.sticker}}.forEach{(turn,sticker)->
                            CompositionLocalProvider(LocalChatCapsuleOwner provides turn.id){
                            if(turn.state==TurnState.PENDING && typing)ChatReplyDraft(cd.aPreview,turn,friend,Modifier.fillMaxWidth(),bubbleWidth=width,visible=if(cd.aPacedTurn==turn.id)cd.aPacedShownNow else 0,viewport=cd.aViewportNow,loadRecall=recallReader,entrance=cd.aEntrance,store=vm.processing.store,onShown={count,ordered->vm.replyShown(friend.id,turn.id,turn.attempt,count,ordered,cd.aPreview?.responseGen?:0)},reasoningProvider=remember(turn.id,turn.attempt,friend.id,vm){ { vm.chatPreview?.takeIf{it.turnId==turn.id&&it.attempt==turn.attempt}?.reasoning.orEmpty() } })
                            else TurnFallbackContent(
                                vm = vm,
                                friend = friend,
                                turn = turn,
                                sticker = sticker,
                                width = width,
                                sendBlocked = guard.sendBlocked,
                                recallReader = recallReader,
                                onOpenTurnReceipt = { id -> receiptTurn = id; receiptMessage = null; memoryBatch = null },
                            )
                            }
                        }
                        }
                        }
                    }
                }}
            }
            // Right-bottom "back to the newest reply" control. It appears only after the cd.aList really
            // leaves the bottom edge, so the last bubble's fractional offset never flashes it.
            val jumpShown=awayFromBottom&&!selecting&&viewedImage==null&&menu==null
            // Streaming and saved replies both count as one item per turn, handed off without flicker.
            val latestRowIndex by rememberUpdatedState(cd.aTimeline.lastIndex)
            val unreadTracker=remember(friend.id){ChatJumpUnreadTracker()}
            val unreadUpdate=unreadTracker.prepare(friend.id,messages,cd.aPreview?.let{it.turnId to it.attempt},cd.aPreview?.bubbles?.size?:0,
                cd.aPacedShown,!awayFromBottom,watchedIds=cd.aVoiceGatedIds,messageById=cd.aMessageById,
                turnKey={id->cd.aByAssistant[id]?.let{it.id to it.attempt}},
                revealedCount={id->revealedBubbleCount(id)})
            val unread=unreadUpdate.snapshot
            SideEffect { unreadTracker.commit(unreadUpdate) }
            val newCount=unread.newCount
            ChatJumpToBottom(
                visible=jumpShown,
                newCount=newCount,
                bottomInset=when {
                    suggestionsVisible && notice!=null -> 160.dp
                    suggestionsVisible -> 108.dp
                    notice!=null -> 68.dp
                    else -> 14.dp
                },
                onJump={
                    val info=cd.aList.layoutInfo
                    val lastVisible=info.visibleItemsInfo.lastOrNull()?.index?:0
                    if(cd.aTimeline.isNotEmpty())imageScope.launch{
                        // Read the newest row again inside the coroutine: a reply may land mid-scroll.
                        val target=latestRowIndex
                        if(ChatJumpBottom.needsTeleport(lastVisible,target)){
                            cd.aList.scrollToItem(ChatJumpBottom.teleportTarget(target))
                        }
                        cd.aList.animateScrollToItem(target)
                        cd.aList.showEndOf(target)
                    }
                })
            ResearchOverlayHost(research,friend.id,liveRows,vm,Modifier.align(Alignment.TopCenter),
                toolActivities=cd.aPendingTopTools,
                toolKey=cd.aPendingTopTurn?.let{"${it.id}:${it.attempt}"},
                toolTurnId=cd.aPendingTopTurn?.id,
                onClearance={topSlotClearance=it})
            notice?.let { (_, label) ->
                val shape = RoundedCornerShape(50)
                val surface = if (Paper.luminance() < .5f) colors.surfaceContainerHigh else Paper
                Text(label, Modifier.align(Alignment.BottomCenter).padding(bottom = if (suggestionsVisible) 104.dp else 12.dp)
                    .shadow(6.dp, shape).background(surface, shape).border(.5.dp, Line, shape)
                    .testTag("chat-action-toast").padding(horizontal = 16.dp, vertical = 8.dp), color = Ink)
            }
        ChatSuggestionsAndTools(
            vm=vm,friend=friend,guard=guard,draftState=cd.aDraftState,
            tray=tray,selecting=selecting,menuOpen=menu!=null,
            onSuggestionsVisibleChanged={ suggestionsVisible=it },
            dismissedSuggestionQuery=dismissedSuggestionQuery,setDismissedSuggestionQuery={ dismissedSuggestionQuery=it },
            blankSticker=blankSticker,setBlankSticker={ blankSticker=it },
            stickerRows=stickerRows,setStickerRows={ stickerRows=it },
            followPanelResize=followPanelResize,setFollowPanelResize={ followPanelResize=it },
            toolsOpen=toolsOpen,setToolsOpen={ toolsOpen=it },
            clearField={ clearField() },stopSpeech={ speech.stop();voicePlayback.cancelChain() },
            modifier=Modifier.align(Alignment.BottomCenter).padding(horizontal=10.dp,vertical=8.dp),
        )
        }
        ImageGenStatusStrip(vm,friend.id)
        ChatComposerArea(
            selecting=selecting,selection=selection,deleting=deleting,
            previewDelete={ keys->previewDelete(keys) },
            guard=guard,vm=vm,friend=friend,draftState=cd.aDraftState,
            updateField={ value->updateField(value) },
            tray=tray,setTray={ open,toKeyboard->setTray(open,toKeyboard) },
            editSticker=editSticker,setEditSticker={ editSticker=it },
            blankSticker=blankSticker,setBlankSticker={ blankSticker=it },
            stickerRows=stickerRows,setStickerRows={ stickerRows=it },
            focused=focused,setFocused={ focused=it },
            inputFocus=inputFocus,openMedia={ source,mime->openMedia(source,mime) },
            photo=photo,
            toolsOpen=toolsOpen,setToolsOpen={ toolsOpen=it },
            followPanelResize=followPanelResize,setFollowPanelResize={ followPanelResize=it },
            onSend={ send() },panelHeight=panelHeight,keyboardHandoff=keyboardHandoff,imageScope=imageScope,
            stopSpeech={ speech.stop();voicePlayback.cancelChain() },
            focusManager=focusManager,keyboardController=keyboardController,openTurnId=openTurn?.id,list=cd.aList,
        )
    }
    }
    val menuResendAction=menu?.let{item->item.message.resendAction(latestTurn)}
    MessageMenuOverlay(menu,viewport,speech.key,menuResendAction,{ menu=null },pluginVm=vm,pluginRoleId=friend.id,pluginRoleName=friend.name) { action,item ->
        when(action) {
            "select"->{
                if(item.message.id in pendingIds)notice=System.nanoTime() to "正在回复中，稍后再删。"
                else {
                    focusManager.clearFocus();keyboardController?.hide()
                    if(tray)setTray(false)
                    pendingAnchor=captureScrollAnchor()
                    selection=setOf(selectionKeyFor(item))
                }
            }
            "delete"->previewDelete(setOf(ChatSelectionKey(item.message.id)),item.takeIf {
                !it.message.mine && it.kind in setOf("text","voice","sticker") &&
                    notices[it.message.id]?.let{notice->notice.state!="tool_offline"}!=true
            })
            "copy" -> {
                val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("恋叙消息",item.text))
                notice=System.nanoTime() to "已复制"
            }
            "speak" -> {
                val id="${item.message.id}:${item.segmentIndex}"
                if(speech.key==id) speech.stop()
                else when(val status=speechAccount.manualSpeechStatus(friend.id)) {
                    ManualSpeechStatus.NeedVoiceService -> vm.guideVoice(friend,true)
                    ManualSpeechStatus.NeedRoleVoice -> vm.guideVoice(friend,false)
                    is ManualSpeechStatus.Ready -> speech.start(id,item.text,status.target){ notice=System.nanoTime() to it }
                }
            }
            "resend" -> when(item.message.resendAction(latestTurn)){
                MessageResend.REGENERATE -> when {
                    guard.sendBlocked -> notice=System.nanoTime() to "请先处理上方整理记忆提示"
                    vm.chatSending || !vm.chatInputAvailable || vm.isReplying(friend.id) -> notice=System.nanoTime() to "正在等待回复，请稍后再重新生成"
                    else -> imageScope.launch {
                        try {
                            val preview=vm.previewRegeneration(item.message)
                            if(preview.memories.isEmpty())vm.confirmRegeneration(preview,false)
                            else regeneration=preview
                        }catch(e:kotlinx.coroutines.CancellationException){throw e}
                        catch(e:Exception){notice=System.nanoTime() to regenerationError(e)}
                    }
                }
                MessageResend.RETRY,MessageResend.SEND_TEXT -> when {
                    guard.sendBlocked -> notice=System.nanoTime() to "请先处理上方整理记忆提示"
                    vm.chatSending || !vm.chatInputAvailable -> notice=System.nanoTime() to "正在等待回复，请稍候"
                    else -> vm.resendMessage(item.message)
                }
                null -> Unit
            }
            "transcript" -> item.transcript?.invoke()
            "quote" -> { draftState.quote.value=ChatReplyQuote(item.message.id,item.message.mine,ChatReplyQuote.shorten(item.text),item.kind);draftState.version.longValue++ }
            "save" -> item.message.image?.let { ref -> mediaSave.save(ref) }
        }
    }
    }
    regeneration?.let { preview ->
        ChatRegenerateDialog(preview,regenerating,{if(!regenerating)regeneration=null}){ retract ->
            if(!regenerating){
                regenerating=true
                imageScope.launch{
                    try{ vm.confirmRegeneration(preview,retract);regeneration=null }
                    catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(e:Exception){notice=System.nanoTime() to regenerationError(e);regeneration=null}
                    finally{regenerating=false}
                }
            }
        }
    }
    deletion?.let { plan ->
        ChatDeleteDialog(plan,selecting,deleting,{deletion=null}){deleteMemories->
            deleting=true
            val planAnchor=captureScrollAnchor(plan.affectedMessageIds.toSet())
            imageScope.launch{
                try{
                    vm.deleteChatMessages(plan,deleteMemories)
                    if(speech.key?.substringBefore(':')?.toLongOrNull() in plan.affectedMessageIds)speech.stop()
                    pendingAnchor=planAnchor
                    selection=null
                }catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch(e:Exception){deletionError(e)}
                finally{deleting=false;deletion=null}
            }
        }
    }
    ChatPhotoDrawerHost(photo,draftState)
    viewedImage?.let{ChatMediaViewer(it,onClose={viewedImage=null},onSave={ref,done->mediaSave.save(ref,done)})}
}

/**
 * Warm-paper circle that widens into a light capsule while unseen replies wait below.
 * Entering fades and lifts from 92% scale (never from zero) and the width change is interruptible.
 */
@Composable private fun ChatSuggestionsAndTools(
    vm:AppState,friend:Friend,guard:ChatSummaryGuard,draftState:ChatDraftState,
    tray:Boolean,selecting:Boolean,menuOpen:Boolean,
    onSuggestionsVisibleChanged:(Boolean)->Unit,
    dismissedSuggestionQuery:String?,setDismissedSuggestionQuery:(String?)->Unit,
    blankSticker:StickerEntry?,setBlankSticker:(StickerEntry?)->Unit,
    stickerRows:List<StickerEntry>?,setStickerRows:(List<StickerEntry>?)->Unit,
    followPanelResize:Boolean?,setFollowPanelResize:(Boolean?)->Unit,
    toolsOpen:Boolean,setToolsOpen:(Boolean)->Unit,
    clearField:()->Unit,stopSpeech:()->Unit,modifier:Modifier,
){
    val draft=draftState.text.value
    val suggestionEligible = StickerSuggestions.shouldShow(
        draft=draft,
        dismissedQuery=dismissedSuggestionQuery,
        trayOpen=tray,
        toolsOpen=toolsOpen,
        selecting=selecting,
        hasAttachment=draftState.images.value.isNotEmpty(),
        importingImage=draftState.importing.value,
        sendBlocked=guard.sendBlocked,
        inputAvailable=vm.chatInputAvailable,
        menuOpen=menuOpen,
    )
    LaunchedEffect(tray,suggestionEligible,stickerRows==null) {
        if((tray || suggestionEligible) && stickerRows==null) setStickerRows(withContext(Dispatchers.IO){Stickers.list(vm.processing.store.readableDatabase)})
    }
    val suggestedStickers = remember(draft,suggestionEligible,stickerRows) {
        if(!suggestionEligible) emptyList() else StickerSuggestions.match(draft,stickerRows.orEmpty())
    }
    val shown=suggestedStickers.isNotEmpty()
    LaunchedEffect(shown){onSuggestionsVisibleChanged(shown)}
    StickerSuggestionBar(
        store=vm.processing.store,
        items=suggestedStickers,
                onSelect={entry->
            if(!guard.sendBlocked && vm.chatInputAvailable){
                        val version=draftState.version.longValue
                        // 与键盘发送共用「按角色 + 草稿版本单飞」：未落库前同版本重复点击/同时发送都被拦截。
                        val submitted=draftState.submittedVersion.longValue
                        if(version>submitted||version==submitted&&!vm.chatSending&&version>draftState.persistedVersion.longValue){
                            val previous=draftState.submittedVersion.longValue
                            val sentText=draftState.text.value
                            val sentQuote=draftState.quote.value
                            draftState.submittedVersion.longValue=version
                            val accepted=vm.sendSticker(StickerSnapshot(entry.hash,entry.label,entry.origin),
                                quote=sentQuote,
                                onPersisted={
                                    draftState.persistedVersion.longValue=maxOf(draftState.persistedVersion.longValue,version)
                                    if(draftState.version.longValue==version && draftState.text.value==sentText){
                                        clearField()
                                        setDismissedSuggestionQuery(null)
                                        vm.composerChanged(friend.id,false)
                                        setBlankSticker(null)
                                        setFollowPanelResize(true)
                                    }
                                },
                                onFailed={
                                    if(draftState.submittedVersion.longValue==version)draftState.submittedVersion.longValue=previous
                                    // 贴图可能在点击瞬间已被移除/事务失败：刷新贴图库缓存，保留用户草稿。
                                    setStickerRows(null)
                                })
                            if(!accepted){
                                draftState.submittedVersion.longValue=previous
                                setStickerRows(null)
                            } else {
                                draftState.quote.value=null
                                stopSpeech()
                            }
                        }
                    }
                },
        onDismiss={setDismissedSuggestionQuery(StickerSuggestions.query(draftState.text.value))},
        modifier=modifier,
    )
    val toolsVisibility = remember(friend.id) { MutableTransitionState(false) }
    var activeChatPlugin by remember(friend.id) { mutableStateOf<InstalledPlugin?>(null) }
    val chatPluginEnv = rememberPluginEnv(vm.processing.store)
    toolsVisibility.targetState = toolsOpen
    if(toolsOpen || toolsVisibility.currentState)
        ChatToolsPanelHost(vm,friend.id,{setToolsOpen(false)},toolsVisibility,onOpenPlugin={plugin->
            setToolsOpen(false)
            activeChatPlugin=plugin
        })
    activeChatPlugin?.let{plugin->
        PluginChatSheet(
            plugin=plugin,
            rootDir=chatPluginEnv.rootDir,
            vault=chatPluginEnv.vault,
            registry=chatPluginEnv.registry,
            roleId=friend.id,
            store=vm.processing.store,
            roleName=friend.name,
            onDismiss={activeChatPlugin=null},
            onProposeDraft={text->
                val safe=text.take(2000)
                draftState.text.value=safe
                draftState.selection.value=androidx.compose.ui.text.TextRange(safe.length)
                draftState.composition.value=null
                draftState.version.longValue=draftState.version.longValue+1L
                vm.composerChanged(friend.id,tray || safe.isNotBlank())
            },
        )
    }
}

@Composable private fun ChatComposerArea(
    selecting:Boolean,selection:Set<ChatSelectionKey>?,deleting:Boolean,previewDelete:(Set<ChatSelectionKey>)->Unit,
    guard:ChatSummaryGuard,vm:AppState,friend:Friend,draftState:ChatDraftState,
    updateField:(TextFieldValue)->Unit,tray:Boolean,setTray:(Boolean,Boolean)->Unit,
    editSticker:StickerEntry?,setEditSticker:(StickerEntry?)->Unit,
    blankSticker:StickerEntry?,setBlankSticker:(StickerEntry?)->Unit,
    stickerRows:List<StickerEntry>?,setStickerRows:(List<StickerEntry>?)->Unit,
    focused:Boolean,setFocused:(Boolean)->Unit,
    inputFocus:FocusRequester,openMedia:(ImageSource,String)->Unit,photo:ChatPhotoController,
    toolsOpen:Boolean,setToolsOpen:(Boolean)->Unit,
    followPanelResize:Boolean?,setFollowPanelResize:(Boolean?)->Unit,
    onSend:()->Unit,panelHeight:androidx.compose.ui.unit.Dp,keyboardHandoff:Boolean,
    imageScope:kotlinx.coroutines.CoroutineScope,stopSpeech:()->Unit,
    focusManager:androidx.compose.ui.focus.FocusManager,keyboardController:androidx.compose.ui.platform.SoftwareKeyboardController?,
    openTurnId:String?,list:LazyListState,
){
    if(selecting)ChatSelectionActions(selection.orEmpty().size,deleting){previewDelete(selection.orEmpty())}
    else{
    if (guard.sendBlocked) ChatSummarySendHint(guard) { vm.openMemoryModel(friend.id) }
    androidx.compose.animation.AnimatedVisibility(draftState.quote.value!=null) {
            draftState.quote.value?.let { QuoteStrip(it,friend.name,Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 2.dp).testTag("chat-composer-quote"),true) {
                draftState.quote.value=null; draftState.version.longValue++
            } }
        }
    editSticker?.let{StickerEditor(vm.processing.store,it,true,{setEditSticker(null)},{setBlankSticker(null);setStickerRows(null)})}
    blankSticker?.let{entry->Row(verticalAlignment=Alignment.CenterVertically){Text("这张未补标签，纯文字模式下看不到画面",Modifier.weight(1f).padding(start=12.dp),style=MaterialTheme.typography.bodySmall,color=Muted);SoftTextButton({setEditSticker(entry)}){Text("补标签")}}}
    val draftImages=draftState.images.value
    PendingImageStrip(
        images=draftImages,
        onRemove={index->
            val current=draftState.images.value
            val removed=current.getOrNull(index)
            if(removed!=null){
                draftState.images.value=current.toMutableList().also{it.removeAt(index)}
                removed.close()
                if(draftState.images.value.isEmpty()||VideoPolicy.isVideo(removed.mime))draftState.sendOriginal.value=false
                photo.error=""
                draftState.version.longValue++
            }
        },
        onView={image->openMedia(image.source,image.mime)},
        onAdd={photo.openFromPlus()},
    )
    if(draftState.importing.value)Text("正在读取图片或视频…",Modifier.padding(horizontal=56.dp),style=MaterialTheme.typography.bodySmall,color=Muted)
    if(photo.error.isNotBlank())Text(photo.error,Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
    vm.foregroundChatRequest?.let { request -> key(request) { ChatNotificationHint(vm) } }
        ChatComposerBar(
            draft=chatFieldValue(draftState.text.value,draftState.selection.value,draftState.composition.value),
            onDraftChange={value->updateField(value)},
            attachment=draftState.images.value.isNotEmpty(),
            tray=tray,
            onToggleTray={
                val opening = !tray
                if(opening) {
                    setTray(true,false)
                    focusManager.clearFocus()
                    keyboardController?.hide()
                } else {
                    setTray(false,true)
                    inputFocus.requestFocus()
                    keyboardController?.show()
                }
            },
            importingImage=draftState.importing.value,
            sendBlocked=guard.sendBlocked,
            inputAvailable=vm.chatInputAvailable,
            replyStarted=vm.chatReplyStarted,
            focused=focused,
            openTurnId=openTurnId,
            submittedAt=draftState.submittedAt.longValue,
            inputFocus=inputFocus,
            onFocused={has-> setFocused(has)
                if(has) {
                    if(toolsOpen)setToolsOpen(false)
                    if(tray) setTray(false,true)
                    else setFollowPanelResize(!list.canScrollForward && !list.isScrollInProgress)
                }},
            onPickMedia={photo.openFromPlus()},
            onSend=onSend,
            onStop={vm.stopReply(friend.id)},
        )
        if(tray)ChatExpressionTray(
            vm=vm,role=friend.id,items=stickerRows.orEmpty(),height=panelHeight,
            draftEmpty=draftState.text.value.isEmpty(),
            onInsertEmoji={emoji->updateField(insertChatEmoji(chatFieldValue(draftState.text.value,draftState.selection.value,draftState.composition.value),emoji))},
            onBackspace={updateField(backspaceChatCluster(chatFieldValue(draftState.text.value,draftState.selection.value,draftState.composition.value)))}
        ){entry->
            if(!guard.sendBlocked && vm.chatInputAvailable){
                val preserveDraft=draftState.text.value.isNotBlank() || draftState.images.value.isNotEmpty()
                val sentQuote=if(preserveDraft)null else draftState.quote.value
                if(vm.sendSticker(StickerSnapshot(entry.hash,entry.label,entry.origin),quote=sentQuote)){
                    if(!preserveDraft)draftState.quote.value=null
                    stopSpeech()
                    setTray(false,false)
                    setBlankSticker(null)
                    if(entry.label.isBlank())imageScope.launch {
                        val labelsOnly=withContext(Dispatchers.IO){ChatImages.enabled(vm.processing.store.readableDatabase)} || vm.modelAccess.credential(ModelPurpose.CHAT)?.config?.stickerTextOnly==true
                        if(labelsOnly)setBlankSticker(entry)
                    }
                }
            }
    } else if(keyboardHandoff) Spacer(Modifier.height(panelHeight))
    }
}

@Composable private fun BoxScope.ChatJumpToBottom(visible:Boolean,newCount:Int,bottomInset:androidx.compose.ui.unit.Dp,onJump:()->Unit){
    val density=androidx.compose.ui.platform.LocalDensity.current
    val liftPx=with(density){8.dp.roundToPx()}
    val interaction=remember{MutableInteractionSource()}
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(if(pressed).94f else 1f,tween(100,easing=FastOutSlowInEasing),label="chat-jump-press")
    val shape=RoundedCornerShape(50)
    val chevronColor=GreenText
    androidx.compose.animation.AnimatedVisibility(
        visible=visible,
        enter=androidx.compose.animation.fadeIn(tween(180,easing=FastOutSlowInEasing))+
            androidx.compose.animation.scaleIn(tween(180,easing=FastOutSlowInEasing),initialScale=.92f)+
            androidx.compose.animation.slideInVertically(tween(180,easing=FastOutSlowInEasing)){liftPx},
        exit=androidx.compose.animation.fadeOut(tween(150))+
            androidx.compose.animation.scaleOut(tween(150),targetScale=.92f)+
            androidx.compose.animation.slideOutVertically(tween(150)){liftPx},
        // 8dp/6dp of transparent breathing room so the soft shadow is never clipped by the
        // visibility layer; the visual pill still lands 16dp from the right edge and bottomInset up.
        modifier=Modifier.align(Alignment.BottomEnd)
            .padding(end=8.dp,bottom=(bottomInset-6.dp).coerceAtLeast(0.dp))
    ){
        Row(Modifier.padding(horizontal=8.dp,vertical=6.dp)){
            Row(Modifier.height(48.dp).clickable(interactionSource=interaction,indication=null,onClick=onJump)
                .semantics{contentDescription=if(newCount>0)"查看新消息并回到底部" else "回到底部"}
                .testTag("chat-jump-bottom")
                .padding(horizontal=8.dp,vertical=4.dp).scale(pressScale),
                verticalAlignment=Alignment.CenterVertically){
                // The shadow lives on the rounded surface and is never clipped: animateContentSize
                // (which clips to a rectangle) stays on the inner content row.
                Row(Modifier.height(40.dp).widthIn(min=40.dp)
                    .shadow(2.dp,shape,clip=false,ambientColor=Ink.copy(alpha=.08f),spotColor=Ink.copy(alpha=.14f))
                    .clip(shape).background(Paper).border(1.dp,Line,shape),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
                    Row(Modifier.animateContentSize()
                        .padding(horizontal=if(newCount>0)12.dp else 0.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.Center){
                        if(newCount>0){
                            Box(Modifier.size(7.dp).background(MaterialTheme.colorScheme.tertiary,CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(ChatJumpBottom.label(newCount),style=MaterialTheme.typography.labelMedium,color=GreenText,maxLines=1)
                            Spacer(Modifier.width(8.dp))
                        }
                        Canvas(Modifier.size(24.dp)){
                            val s=size.width/24f
                            val stroke=1.8f*s
                            val cap=androidx.compose.ui.graphics.StrokeCap.Round
                            val ink=chevronColor
                            drawLine(ink,Offset(7f*s,8f*s),Offset(12f*s,13f*s),strokeWidth=stroke,cap=cap)
                            drawLine(ink,Offset(12f*s,13f*s),Offset(17f*s,8f*s),strokeWidth=stroke,cap=cap)
                            drawLine(ink,Offset(7f*s,13f*s),Offset(12f*s,18f*s),strokeWidth=stroke,cap=cap)
                            drawLine(ink,Offset(12f*s,18f*s),Offset(17f*s,13f*s),strokeWidth=stroke,cap=cap)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatReceiptHost(
    selected: Long?,
    memoryBatch: String?,
    receiptTurn: String?,
    byAssistant: Map<Long, ChatTurn>,
    turns: List<ChatTurn>,
    researchMessages: Map<Long, ResearchTask>,
    standaloneBatches: Map<String, List<MemoryPill>>,
    attached: Map<Long, List<MemoryPill>>,
    recallReader: suspend (List<ChatToolActivity>) -> List<RecallContentPart>,
    memoryReader: suspend (String) -> StoredMemory?,
    batchReader: suspend (String) -> MemoryPillDetails,
    onDismiss: () -> Unit,
) {
    if (receiptTurn != null) {
        val turnActivities = remember(turns, receiptTurn) {
            turns.firstOrNull { it.id == receiptTurn }?.toolActivities.orEmpty()
        }
        val details = rememberReplyReceipt(turnActivities, null, emptyList())
        if (details.hasDetails) {
            ReplyReceiptSheet(details, recallReader, memoryReader, batchReader, ownerId = receiptTurn, onDismiss = onDismiss)
        } else {
            LaunchedEffect(receiptTurn, turnActivities) { onDismiss() }
        }
    } else if (selected != null || memoryBatch != null) {
        val batches = standaloneBatches[memoryBatch]
        val details = rememberReplyReceipt(
            byAssistant[selected]?.toolActivities.orEmpty(),
            researchMessages[selected],
            batches ?: attached[selected].orEmpty(),
        )
        if (details.hasDetails) {
            ReplyReceiptSheet(details, recallReader, memoryReader, batchReader, ownerId = selected, onDismiss = onDismiss)
        } else {
            LaunchedEffect(selected, batches) { onDismiss() }
        }
    }
}

private fun turnShowsFallback(turn:ChatTurn,typing:Boolean,pendingBody:Long?,deletedIds:Set<Long>,latestTurnId:String?):Boolean = when(turn.state){
    TurnState.PENDING -> if(typing)
        (turn.assistantMessageId==pendingBody && turn.assistantMessageId !in deletedIds)
    else
        (turn.assistantMessageId==null && (turn.partialReasoning.isNotEmpty() || turn.toolActivities.isNotEmpty()))
    TurnState.COMPLETED -> false
    TurnState.SUPERSEDED -> turn.id==latestTurnId && turn.assistantMessageId==null && (turn.partialReasoning.isNotEmpty() || turn.toolActivities.any{it.belowReply()})
    TurnState.CANCELLED -> turn.assistantMessageId==null && (turn.partialReasoning.isNotEmpty() || turn.toolActivities.isNotEmpty())
    TurnState.FAILED,TurnState.INTERRUPTED -> turn.assistantMessageId==null
}

@Composable
private fun TurnFallbackContent(
    vm: AppState,
    friend: Friend,
    turn: ChatTurn,
    sticker: StickerSnapshot?,
    width: androidx.compose.ui.unit.Dp,
    sendBlocked: Boolean,
    recallReader: suspend (List<ChatToolActivity>) -> List<RecallContentPart>,
    onOpenTurnReceipt: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (turn.assistantMessageId == null) {
            val hosted = if (turn.state == TurnState.PENDING) topSlotToolActivities(turn.toolActivities) else emptyList()
            val hostedIds = hosted.mapTo(hashSetOf()) { it.id }
            val hiddenResearch = if (turn.state == TurnState.PENDING) turn.toolActivities.filter { it.pendingResearchInlineHidden() } else emptyList()
            val hiddenIds = hiddenResearch.mapTo(hashSetOf()) { it.id }
            val inline = turn.toolActivities.filter { it.id !in hostedIds && it.id !in hiddenIds }
            val beforeItems = turn.toolActivities.distinctBy { it.id }.filter { it.before.isNotBlank() }
            if (beforeItems.isNotEmpty()) {
                if (turn.state != TurnState.PENDING) {
                    FailedTurnThinkingBlock(turn, inline, recallReader, onOpenTurnReceipt, Modifier.fillMaxWidth().padding(start = 40.dp))
                } else {
                    Column(Modifier.fillMaxWidth().padding(start = 40.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChatReasoningPanel("${turn.id}-${turn.attempt}", turn.partialReasoning, false)
                        ChatToolActivities(inline, loadRecall = recallReader, renderBefore = false)
                    }
                }
                ChatToolBeforeBubbles(friend, width, beforeItems, "turn-${turn.id}-${turn.attempt}", Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth().padding(start = 40.dp), horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top) {
                    ChatTurnControls(vm, turn, sticker, sendBlocked)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top) {
                    Avatar(friend, 32)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.widthIn(max = width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (turn.state != TurnState.PENDING) {
                            FailedTurnThinkingBlock(turn, inline, recallReader, onOpenTurnReceipt, Modifier)
                        } else {
                            ChatReasoningPanel("${turn.id}-${turn.attempt}", turn.partialReasoning, false)
                            ChatToolActivities(inline, loadRecall = recallReader, renderBefore = false)
                        }
                        ChatTurnControls(vm, turn, sticker, sendBlocked)
                    }
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start, verticalAlignment = Alignment.Top) {
                Avatar(friend, 32)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.widthIn(max = width), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChatTurnControls(vm, turn, sticker, sendBlocked)
                }
            }
        }
    }
}

@Composable
private fun FailedTurnThinkingBlock(
    turn: ChatTurn,
    inline: List<ChatToolActivity>,
    recallReader: suspend (List<ChatToolActivity>) -> List<RecallContentPart>,
    onOpenTurnReceipt: (String) -> Unit,
    modifier: Modifier,
) {
    val hideThinking = turn.state in setOf(TurnState.FAILED, TurnState.INTERRUPTED)
    val turnReceipt = rememberReplyReceipt(inline, null, emptyList())
    val residual = remember(inline) { inline.filterNot { it.belowReply() } }
    if (hideThinking && turnReceipt.isEmpty && residual.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!hideThinking) {
            ChatReasoningPanel("${turn.id}-${turn.attempt}", turn.partialReasoning, false)
        }
        if (!turnReceipt.isEmpty) {
            ReceiptChip(
                receipt = turnReceipt,
                tag = "turn-receipt-${turn.id}",
                onClick = if (turnReceipt.hasDetails) {
                    { onOpenTurnReceipt(turn.id) }
                } else null,
            )
        }
        if (residual.isNotEmpty()) {
            ChatToolActivities(residual, loadRecall = recallReader, renderBefore = false)
        }
    }
}
