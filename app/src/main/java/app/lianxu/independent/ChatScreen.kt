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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal val LocalChatVoiceFile = staticCompositionLocalOf<(Context, String) -> File> { ChatVoiceDelivery::file }

private suspend fun LazyListState.showEndOf(index:Int){
    scrollToItem(index)
    var info=layoutInfo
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

@OptIn(ExperimentalMaterial3Api::class,androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable internal fun Chat(vm:AppState){
    val friend=vm.friends.find{it.id==vm.activeId}?:return
    var memoryBatch by remember(friend.id){mutableStateOf<String?>(null)}
    var receiptMessage by remember(friend.id){mutableStateOf<Long?>(null)}
    var selection by remember(friend.id){mutableStateOf<Set<ChatSelectionKey>?>(null)}
    val selecting=selection!=null
    val parameterCards=rememberParameterCards(vm,friend.id)
    // Pending prefixes are durable already, but the attempt preview owns their one visible copy.
    val turns=remember(vm.turns,friend.id){vm.turns.filter{it.friendId==friend.id}}
    val byUser=remember(turns){turns.associateBy{it.userMessageId}}
    val byAssistant=remember(turns){buildMap{turns.forEach{turn->turn.assistantMessageId?.let{putIfAbsent(it,turn)}}}}
    val openTurn=turns.lastOrNull()?.takeIf{it.state!=TurnState.COMPLETED}
    val preview=vm.chatPreview?.takeIf{openTurn?.state==TurnState.PENDING&&it.turnId==openTurn.id&&it.attempt==openTurn.attempt}
    val previewTurn=vm.chatPreview?.turnId
    val previewAttempt=vm.chatPreview?.attempt
    val pendingBody=remember(turns,previewTurn,previewAttempt){turns.firstOrNull{it.id==previewTurn&&it.attempt==previewAttempt&&it.state==TurnState.PENDING}?.assistantMessageId}
    val deletedIds=remember(vm.messages,friend.id){vm.messages.filter{it.friendId==friend.id&&it.deleted}.mapTo(hashSetOf()){it.id}}
    val messages=remember(vm.messages,friend.id,pendingBody){vm.messages.filter{it.friendId==friend.id&&it.id!=pendingBody&&!it.deleted}}
    val pendingIds=remember(turns){turns.filter{it.state==TurnState.PENDING}.flatMap{listOfNotNull(it.userMessageId,it.assistantMessageId)}.toSet()}
    val entrance = remember(friend.id) { ChatBubbleEntranceTracker(messages.map { it.id }.toSet()) }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val latestSettled = vm.latestSettledMessage(friend.id)
    LaunchedEffect(friend.id, latestSettled, lifecycleState) {
        if (vm.isReadingChat(friend.id)) vm.markChatRead(friend.id)
    }
    val pills=remember(vm.memoryPills,friend.id){vm.memoryPills.filter{it.friendId==friend.id}}
    val researchMessages=remember(vm.researchRows,friend.id){vm.researchRows.filter{it.role==friend.id && it.message>0}.associateBy{it.message}}
    val notices=remember(researchMessages){researchMessages.filterValues{it.failed || it.state=="cancelled"}}
    val latestRoleMessageId=messages.lastOrNull{!it.mine && it.id !in notices}?.id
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
    val timeline=remember(messages,notices,standaloneBatches,selecting){
        val standalone=if(selecting)messages.mapTo(hashSetOf()){it.id} else notices.keys
        chatTimeline(messages,standaloneBatches.values.map{it.first()},standalone)
    }
    val staticFrames=remember(turns,pills,preview?.turnId){buildMap{
        turns.forEach{turn->if(turn.id!=preview?.turnId && turn.toolActivities.isNotEmpty())putAll(chatCapsuleFrames(turn.toolActivities,emptyList(),turn.id))}
        putAll(chatCapsuleFrames(emptyList(),pills))
    }}
    val capsuleFrames=remember(staticFrames,preview?.turnId,preview?.tools){
        if(preview==null)staticFrames else staticFrames+chatCapsuleFrames(preview.tools,emptyList(),preview.turnId)
    }
    val capsuleMotion=remember(friend.id){ChatCapsuleMotionTracker(capsuleFrames)}
    val durationScale=rememberCoroutineScope().coroutineContext[androidx.compose.ui.MotionDurationScale]?.scaleFactor?:1f
    val capsuleUpdate=capsuleMotion.prepare(capsuleFrames,capsuleMotionNow(),durationScale)
    SideEffect{capsuleMotion.commit(capsuleUpdate)}
    val list=rememberLazyListState()
    // Distance still hidden below the viewport. Read before the next frame lays out, it is exactly
    // how far the user had scrolled away when a new bubble arrived.
    val jumpThresholdPx=with(androidx.compose.ui.platform.LocalDensity.current){24.dp.toPx()}
    val bottomDistance by remember(list,timeline){derivedStateOf{
        val info=list.layoutInfo
        val last=info.visibleItemsInfo.lastOrNull()
        // An empty conversation (or a first frame with nothing measured yet) is "at the bottom",
        // never "infinitely far away", or the control would sit there on a blank page.
        if(timeline.isEmpty()||last==null)0f
        else ChatJumpBottom.distanceFromBottom(last.index,timeline.lastIndex,(last.offset+last.size).toFloat(),(info.viewportEndOffset-info.afterContentPadding).toFloat())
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
    var draft by draftState.text
    var draftVersion by draftState.version
    var submittedVersion by draftState.submittedVersion
    var persistedVersion by draftState.persistedVersion
    var submittedAt by draftState.submittedAt
    var tray by rememberSaveable(friend.id){mutableStateOf(false)}
    var followPanelResize by remember(friend.id){ mutableStateOf<Boolean?>(null) }
    var keyboardHandoff by remember(friend.id){ mutableStateOf(false) }
    fun setTray(open:Boolean, toKeyboard:Boolean=false) {
        followPanelResize = !list.canScrollForward && !list.isScrollInProgress
        keyboardHandoff = toKeyboard
        tray = open
        vm.composerChanged(friend.id,open || draft.isNotBlank())
    }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect {
            if(it is androidx.compose.foundation.interaction.DragInteraction.Start) followPanelResize=false
        }
    }
    val composerPaused=tray || draft.isNotBlank()
    SideEffect { vm.composerChanged(friend.id,composerPaused) }
    var blankSticker by remember(friend.id){mutableStateOf<StickerEntry?>(null)}
    var editSticker by remember(friend.id){mutableStateOf<StickerEntry?>(null)}
    var selectedImage by draftState.image
    var importingImage by draftState.importing
    var imageError by remember(friend.id){mutableStateOf("")}
    var viewedImage by remember(friend.id){mutableStateOf<ChatMediaPreview?>(null)}
    val pendingVoice by ChatVoiceDelivery.pending.collectAsState()
    val voicePlayback = rememberChatVoicePlayback()
    val speechAccount = rememberBreezeAccount()
    val speech = rememberBubbleSpeech(friend.id,speechAccount,voicePlayback)
    LaunchedEffect(vm.page,vm.activeId) { if(vm.page!="chat" || vm.activeId!=friend.id) speech.stop() }
    val voiceFileFor = LocalChatVoiceFile.current
    val voiceRevision by ChatVoiceDelivery.revision.collectAsState()
    val context=LocalContext.current
    val imageScope=rememberCoroutineScope()
    val inputFocus=remember(friend.id){FocusRequester()}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()){uri->
        val selectedFor=vm.imagePickerRole;vm.imagePickerRole=null
        if(uri!=null&&selectedFor==friend.id&&!importingImage){
            importingImage=true
            imageScope.launch{var candidate:PendingChatImage?=null;try{
                withContext(kotlinx.coroutines.Dispatchers.IO){
                    val video=VideoPolicy.isVideo(context.contentResolver.getType(uri).orEmpty())
                    val extract=video&&ToolboxPreferences.videoMode(vm.processing.store)==ToolboxPreferences.VideoMode.FRAMES
                    val jobContext=kotlinx.coroutines.currentCoroutineContext()
                    candidate=context.contentResolver.openInputStream(uri)?.let{if(video)ChatVideos.prepare(it,context.cacheDir,extract){jobContext.ensureActive()}else ChatImages.prepare(it,context.cacheDir)}?:error("无法打开图片或视频")
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if(vm.chatDrafts[friend.id]!==draftState)return@launch
                selectedImage?.close();selectedImage=requireNotNull(candidate);candidate=null;draftVersion++;imageError=""
            }catch(e:kotlinx.coroutines.CancellationException){throw e}
            catch(e:Exception){imageError=e.message?:"无法读取图片或视频，请重新选择"}
            finally{candidate?.close();importingImage=false}}

        }
    }
    var menu by remember(friend.id) { mutableStateOf<BubbleAction?>(null) }
    var notice by remember(friend.id) { mutableStateOf<Pair<Long,String>?>(null) }
    var deletion by remember(friend.id){mutableStateOf<ChatDeletion?>(null)}
    var deleting by remember(friend.id){mutableStateOf(false)}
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
        if(draftState.quote.value?.messageId in deletedIds){draftState.quote.value=null;draftVersion++}
        if(speech.key?.substringBefore(':')?.toLongOrNull() in deletedIds)speech.stop()
        selection=selection?.filterNot{it.messageId in deletedIds}?.toSet()
    }
    var quoteHighlight by remember(friend.id) { mutableStateOf<Long?>(null) }
    var jumpJob by remember(friend.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val mediaSaver=LocalChatMediaSaver.current
    val hasMediaPermission = LocalChatMediaPermissionCheck.current
    var pendingSave by remember(friend.id) { mutableStateOf<ChatImageRef?>(null) }
    fun saveMedia(ref: ChatImageRef) {
        imageScope.launch {
            val label=try {
                mediaSaver(context,ref,vm.processing.read { db->ChatImages.source(db,ref) })
                "已保存到相册"
            } catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:SecurityException) { "没有相册写入权限" }
            catch(_:Exception) { "保存失败，请重试" }
            notice=System.nanoTime() to label
        }
    }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val ref = pendingSave
        pendingSave = null
        if (ref != null && ref.friendId == friend.id) {
            if (granted) saveMedia(ref)
            else notice = System.nanoTime() to "未授予存储权限，无法保存到相册"
        }
    }
    LaunchedEffect(notice) { if(notice!=null) { kotlinx.coroutines.delay(1500);notice=null } }
    var viewport by remember{mutableStateOf(Rect.Zero)}
    var focused by remember{mutableStateOf(false)}
    val focusManager=LocalFocusManager.current
    val keyboardController=LocalSoftwareKeyboardController.current
    fun openMedia(source:ImageSource,mime:String){
        if(VideoPolicy.isVideo(mime)){focusManager.clearFocus();keyboardController?.hide()}
        viewedImage=ChatMediaPreview(source,mime)
    }
    val density=androidx.compose.ui.platform.LocalDensity.current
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
    androidx.activity.compose.BackHandler(selecting){if(!deleting)selection=null}
    var stickerRows by remember(vm.processing.store){ mutableStateOf<List<StickerEntry>?>(null) }
    LaunchedEffect(tray,stickerRows==null) {
        if(tray && stickerRows==null) stickerRows=withContext(Dispatchers.IO){Stickers.list(vm.processing.store.readableDatabase)}
    }
    var keyboardWasVisible by remember(friend.id){mutableStateOf(false)}
    LaunchedEffect(imeVisible,selectedImage){
        if(imeVisible)keyboardWasVisible=true
        else if(keyboardWasVisible){if(selectedImage!=null)focusManager.clearFocus();keyboardWasVisible=false}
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
    val selected=receiptMessage
    val batches=standaloneBatches[memoryBatch]
    if(selected!=null || memoryBatch!=null){
        val details=rememberReplyReceipt(byAssistant[selected]?.toolActivities.orEmpty(),researchMessages[selected],batches ?: attached[selected].orEmpty())
        if(details.hasDetails) ReplyReceiptSheet(details,recallReader,memoryReader,batchReader){receiptMessage=null;memoryBatch=null}
        else LaunchedEffect(selected,batches){receiptMessage=null;memoryBatch=null}
    }
    val time=remember{SimpleDateFormat("HH:mm",Locale.getDefault())}
    // 本页会话里新落库的查资料回复逐条冒出来；页面打开时已有的历史回复直接完整显示。
    val researchOpenedAt=remember(friend.id){System.currentTimeMillis()}
    val researchShown=remember(friend.id){mutableStateMapOf<Long,Int>()}
    val researchReduced=rememberReducedMotion()
    // The attempt owns delivered bubbles, so switching pages never releases an unseen tail.
    val pacedTurn=preview?.turnId
    var pacedShown by remember(friend.id,preview?.turnId,preview?.attempt,preview?.sticker){mutableIntStateOf(preview?.visible?:0)}
    LaunchedEffect(pacedTurn,preview?.attempt,preview?.bubbles?.size,preview?.visible,pacedShown,lifecycleState,preview?.sticker,preview?.lastShownAt){
        val p=preview?:return@LaunchedEffect
        if(pacedShown<p.visible)pacedShown=p.visible
        if(vm.isReadingChat(friend.id)&&pacedShown<p.bubbles.size&&pacedShown<=p.visible){
            kotlinx.coroutines.delay(ReplyPacing.remaining(pacedShown,p.bubbles,p.lastShownAt,android.os.SystemClock.elapsedRealtime()))
            if(vm.isReadingChat(friend.id))pacedShown++
        }
    }
    val summaryRoles by vm.processing.store.memorySummary.roles.collectAsState()
    val catchUps by vm.memory.catchUpRoles.collectAsState()
    val catchingUp = catchUps[friend.id] == true
    val guard = vm.summaryGuard(friend.id, friend.id in summaryRoles || catchingUp, catchingUp)
    val typing=vm.chatReplyStarted
    fun send(sent:String=draft,version:Long=draftVersion){if(!guard.sendBlocked&&(sent.isNotBlank()||selectedImage!=null)&&!importingImage&&vm.chatInputAvailable&&
        (version>submittedVersion||version==submittedVersion&&!vm.chatSending&&version>persistedVersion)){
        val previous=submittedVersion
        submittedVersion=version
        if(vm.sendImage(sent,selectedImage,draftState.quote.value){persistedVersion=maxOf(persistedVersion,version);if(draftVersion==version){draftState.quote.value=null;draft="";selectedImage?.close();selectedImage=null}})submittedAt=android.os.SystemClock.uptimeMillis()
        else submittedVersion=previous
    }}
    LaunchedEffect(messages.lastOrNull()?.id,vm.notificationTarget){
        if(jump!=null && lastSeen==null){lastSeen=messages.lastOrNull()?.id;return@LaunchedEffect}
        val id=messages.lastOrNull()?.id
        val unread=if(lastSeen==null)vm.companionReceipts.filter{r->r.readAt==null&&messages.any{m->m.id==r.messageId}}.map{it.messageId} else emptyList()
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
                if(lastSeen==null||messages.lastOrNull()?.mine==true||!readingOlder){
                    if(messages.lastOrNull()?.mine==true)readingOlder=false
                    list.showEndOf(timeline.lastIndex)
                }
                lastSeen=id
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
    CompositionLocalProvider(LocalOpenBubble provides { menu=it }, LocalFocusedBubble provides menu?.anchor, LocalChatCapsuleMotion provides capsuleUpdate.events){
    Column(Modifier.fillMaxSize().background(ChatPageBackground)){
        if(selecting)ChatSelectionBar(selection.orEmpty().size){if(!deleting)selection=null}
        else Row(Modifier.fillMaxWidth().heightIn(min=68.dp).background(ChatBarBackground).padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically){
            IconButton(onClick={vm.back()},modifier=Modifier.size(UiSpace.action).testTag("back").semantics{contentDescription="返回"}){ControlIcon("back",Ink)}
            Box(Modifier.weight(1f).padding(horizontal=8.dp,vertical=8.dp)) {
                val titleModifier = Modifier.testTag("chat-title")
                if (typing) {
                    TypingLabel(titleModifier, MaterialTheme.typography.titleMedium, "对方正在输入…", maxLines = 2)
                } else {
                    Text(friend.name,titleModifier,style=MaterialTheme.typography.titleLarge,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            if(vm.page=="chat") TheaterEntry(vm,friend)
            IconButton(onClick={vm.open("detail",friend.id)},modifier=Modifier.size(UiSpace.action).testTag("chat-role-detail").semantics{contentDescription="角色资料"}){ControlIcon("more")}
        }
        val liveRows=remember(vm.researchRows,deletedIds){vm.researchRows.filterNot{it.message in deletedIds}}
        val recentTask=visibleResearch(liveRows,friend.id)
        var visibleReceipt by remember(recentTask?.id,recentTask?.message){mutableStateOf(false)}
        val research=recentTask?.takeIf{it.running || it.failed || it.message==0L || (readingOlder && !visibleReceipt)}
    // 气泡还在一句句冒的时候，时间戳先不出现，避免首帧闪一下。
    fun researchPacingPending(m:Message):Boolean{
        val total=ResearchPacing.total(m.text)
        val shown=researchShown[m.id]
        if(shown!=null)return shown<total
        return total>1 && ResearchPacing.paced(researchMessages[m.id],researchOpenedAt,researchReduced,selecting)
    }
        fun receiptBounds(id:Long):Modifier = if(recentTask?.message!=id) Modifier else Modifier.onGloballyPositioned{
            val pos=it.localToWindow(Offset.Zero)
            if(!viewport.isEmpty && Rect(pos,it.size.toSize()).overlaps(viewport))visibleReceipt=true
        }
        val capsuleTextHeight=with(androidx.compose.ui.platform.LocalDensity.current){MaterialTheme.typography.labelMedium.lineHeight.toDp()}
        val capsuleClearance=16.dp+maxOf(28.dp,capsuleTextHeight+8.dp)
        // The research capsule clips the top of the list, so a bubble hidden under it must not count
        // as seen. Shift the read-receipt viewport by exactly the same clearance.
        val readViewport=remember(viewport,research,capsuleClearance,density){
            if(research==null)viewport else viewport.copy(top=viewport.top+with(density){capsuleClearance.toPx()})
        }

        ChatSummaryBanner(guard, { vm.retryMemory(friend.id) }, { vm.openMaintenance(friend.id) }, { vm.openMemoryModel(friend.id) })
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned{val p=it.localToWindow(Offset.Zero);viewport=Rect(p,it.size.toSize())}){
            val width=minOf(320.dp,maxWidth*.78f-32.dp)
            val historyHeight=maxHeight
            // The keyboard can finish opening after the turn state changes. Lazy items outside the shrunken viewport are disposed,
            // so the list itself keeps the latest unfinished turn's status and retry/cancel control at the bottom edge.
            LaunchedEffect(openTurn?.id,openTurn?.state,openTurn?.attempt,timeline.size){
                // A tapped notification owns the scroll position; never steal it for a pending turn.
                if(jump==null&&vm.notificationTarget==null&&openTurn!=null&&timeline.isNotEmpty()){withFrameNanos{};list.showEndOf(timeline.lastIndex)}
            }
            LaunchedEffect(historyHeight) {
                if(timeline.isNotEmpty() && (followPanelResize ?: (jump==null && openTurn!=null))) {
                    withFrameNanos { }
                    if(followPanelResize!=false) list.showEndOf(timeline.lastIndex)
                }
            }
            LaunchedEffect(preview?.text?.length,preview?.phase,preview?.tools){
                if(preview!=null&&!list.isScrollInProgress&&list.layoutInfo.visibleItemsInfo.lastOrNull()?.index==timeline.lastIndex){
                    withFrameNanos{};list.showEndOf(timeline.lastIndex)
                }
            }
            LaunchedEffect(pacedShown){
                if(pacedTurn!=null&&!list.isScrollInProgress&&list.layoutInfo.visibleItemsInfo.lastOrNull()?.index==timeline.lastIndex&&timeline.isNotEmpty()){
                    withFrameNanos{};list.showEndOf(timeline.lastIndex)
                }
            }
            LazyColumn(Modifier.fillMaxSize().drawWithContent {
                if(research==null) drawContent() else clipRect(top=capsuleClearance.toPx()) { this@drawWithContent.drawContent() }
            }.then(if(selectedImage==null)Modifier else Modifier.pointerInput(friend.id){detectTapGestures(onTap={focusManager.clearFocus();keyboardController?.hide()})}).testTag("chat-history"),state=list,contentPadding=PaddingValues(start=UiSpace.page,end=UiSpace.page,top=if(research!=null)capsuleClearance else 20.dp,bottom=20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                items(timeline,key={it.key}){row->when(row){
                    is ChatRow.Date->{val date=LocalDate.ofEpochDay(row.day);Text(if(date==LocalDate.now())"今天" else date.format(DateTimeFormatter.ofPattern("M月d日")),Modifier.fillMaxWidth().padding(bottom=8.dp),style=MaterialTheme.typography.labelSmall,color=Muted,textAlign=androidx.compose.ui.text.style.TextAlign.Center)}
                    is ChatRow.Pill->MemorySummaryPill(row.value,standaloneBatches.getValue(row.value.batchId)){memoryBatch=row.value.batchId}
                    is ChatRow.Group->{val group=row.value
                        val single=group.messages.singleOrNull()
                        val system=group.messages.singleOrNull()?.let{notices[it.id]}
                        val retry=system?.takeIf{task->task.failed && task.steps<4 && vm.researchRows.none{it.turn==task.turn && it.attempt>task.attempt}}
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
                            val voiceTurn=byAssistant[single.id]
                            val voiceId=voiceTurn?.let{ChatVoiceDelivery.key(friend.id,it.id,it.attempt,single.text)}
                            val voiceFile=remember(voiceId,voiceRevision,context,voiceFileFor){voiceId?.let{voiceFileFor(context,it)}?.takeIf{it.isFile}}
                            val ordered=remember(voiceTurn?.replyLayout,single){ if(voiceTurn!=null) OrderedChatReply.forMessage(single,voiceTurn.replyLayout) else null }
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
                                    val visibleOutside=outside.filter{!it.belowReply() || it.before.isNotBlank()}
                                    val shape=RoundedCornerShape(topStart=6.dp,topEnd=18.dp,bottomStart=18.dp,bottomEnd=18.dp)
                                    val bubbleHighlight=colors.primary.copy(alpha=if(single.id==quoteHighlight) .22f else if(single.id in highlightIds)highlightAlpha else 0f)
                                    val receipt=rememberReplyReceipt(voiceTurn?.toolActivities.orEmpty(),researchMessages[single.id],attached[single.id].orEmpty())
                                    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                        if(visibleOutside.isNotEmpty() || reasoning.isNotBlank()) {
                                            Row(Modifier.fillMaxWidth().padding(start=6.dp,end=6.dp)) {
                                                Spacer(Modifier.width(70.dp))
                                                Column(Modifier.weight(1f,fill=false).widthIn(max=width),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                    CompositionLocalProvider(LocalChatCapsuleOwner provides voiceTurn?.id.orEmpty()){
                                                        ChatToolActivities(visibleOutside,Modifier.widthIn(max=width),loadMemory=memoryReader,loadRecall=recallReader,completedReply=true)
                                                        if(interleaved)ChatThinkingStream("message-${single.id}",reasoning,false,
                                                            placed.sortedBy{it.reasoningAt}.map{ChatThinkingBreak(it.reasoningAt,it.id)},activities,Modifier.widthIn(max=width),loadMemory=memoryReader,loadRecall=recallReader)
                                                        else ChatReasoningPanel("message-${single.id}",reasoning,false,Modifier.widthIn(max=width))
                                                    }
                                                }
                                            }
                                        }
                                        if(ordered!=null && voiceTurn!=null && ordered.size>1) {
                                            ordered.forEachIndexed { index, part ->
                                                val kind=when { part.sticker -> "sticker"; part.voice -> "voice"; else -> "text" }
                                                val key=ChatSelectionKey(single.id,index,kind)
                                                val desc=if(part.sticker) single.sticker?.summary.orEmpty() else part.text
                                                ChatSelectableItem("chat-select-${single.id}-$kind-$index",desc,selection?.contains(key)==true,{toggleSelected(key)}) {
                                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top) {
                                                        if(index==0) Avatar(friend,32,Modifier.testTag("reply-avatar-${single.id}"))
                                                        else Spacer(Modifier.width(32.dp))
                                                        Spacer(Modifier.width(8.dp))
                                                        Column(Modifier.weight(1f,fill=false).widthIn(max=width),horizontalAlignment=Alignment.Start) {
                                                            OrderedAssistantBubblePart(part,index,voiceTurn,single.text,voicePlayback,speech,vm.processing.store,single.sticker,
                                                                shape,bubbleHighlight,{}) { false }
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            var visualIndex=0
                                            single.sticker?.let { st ->
                                                val first=visualIndex++==0
                                                val key=ChatSelectionKey(single.id,0,"sticker")
                                                ChatSelectableItem("chat-select-${single.id}-sticker-0",st.summary,selection?.contains(key)==true,{toggleSelected(key)}) {
                                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top) {
                                                        if(first) Avatar(friend,32,Modifier.testTag("reply-avatar-${single.id}"))
                                                        else Spacer(Modifier.width(32.dp))
                                                        Spacer(Modifier.width(8.dp))
                                                        StickerArt(vm.processing.store,st.hash,st.summary,Modifier.size(116.dp).clip(RoundedCornerShape(12.dp)),360)
                                                    }
                                                }
                                            }
                                            segments.forEachIndexed { index, segment ->
                                                val first=visualIndex++==0
                                                val key=ChatSelectionKey(single.id,index,"text")
                                                ChatSelectableItem("chat-select-${single.id}-text-$index",segment,selection?.contains(key)==true,{toggleSelected(key)}) {
                                                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.Start,verticalAlignment=Alignment.Top) {
                                                        if(first) Avatar(friend,32,Modifier.testTag("reply-avatar-${single.id}"))
                                                        else Spacer(Modifier.width(32.dp))
                                                        Spacer(Modifier.width(8.dp))
                                                        Column(Modifier.weight(1f,fill=false).widthIn(max=width),horizontalAlignment=Alignment.Start) {
                                                            Text(segment,Modifier.widthIn(max=width).clip(shape).background(ChatRoleBubble).background(bubbleHighlight).padding(UiSpace.bubble),
                                                                style=MaterialTheme.typography.bodyLarge,color=ChatRoleText)
                                                            BubbleSpeechPill(speech,"${single.id}:$index")
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        if(!receipt.isEmpty || row.showTime) {
                                            Row(Modifier.fillMaxWidth().padding(start=6.dp,end=6.dp)) {
                                                Spacer(Modifier.width(70.dp))
                                                Column(horizontalAlignment=Alignment.Start,verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                                    if(!receipt.isEmpty) ReceiptChip(receipt,"reply-receipt-"+single.id,
                                                        Modifier.padding(top=2.dp).widthIn(max=width).then(receiptBounds(single.id))){receiptMessage=single.id}
                                                    if(row.showTime && !researchPacingPending(single)) Text(time.format(Date(single.created)),Modifier.padding(horizontal=4.dp),style=MaterialTheme.typography.labelSmall,color=Muted)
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
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=if(group.mine)Arrangement.End else Arrangement.Start,verticalAlignment=Alignment.Top){
                            if(!group.mine){
                                Avatar(friend,32,Modifier.testTag("reply-avatar-${group.messages.first().id}"))
                                Spacer(Modifier.width(8.dp))
                            }
                            Column(if(group.mine)Modifier.widthIn(max=width)else Modifier,horizontalAlignment=if(group.mine)Alignment.End else Alignment.Start,verticalArrangement=Arrangement.spacedBy(4.dp)){
                                Column(horizontalAlignment=if(group.mine)Alignment.End else Alignment.Start,verticalArrangement=Arrangement.spacedBy(12.dp)){
                                group.messages.forEach{message->
                                    key(message.id) { CompositionLocalProvider(LocalBubbleMessage provides message) {
                                    Column(horizontalAlignment=if(group.mine)Alignment.End else Alignment.Start,verticalArrangement=Arrangement.spacedBy(4.dp)){
                                    var bounds by remember(message.id){mutableStateOf(Rect.Zero)}
                                    val shape=RoundedCornerShape(topStart=if(!group.mine)6.dp else 18.dp,topEnd=if(group.mine)6.dp else 18.dp,bottomStart=18.dp,bottomEnd=18.dp)

                                    if(!message.mine){
                                        val turn=byAssistant[message.id]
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
                                        CompositionLocalProvider(LocalChatCapsuleOwner provides turn?.id.orEmpty()){
                                        ChatToolActivities(outside.filter{!it.belowReply() || it.before.isNotBlank()},Modifier.width(width),loadMemory=memoryReader,loadRecall=recallReader,completedReply=true)
                                        if(interleaved)ChatThinkingStream("message-${message.id}",reasoning,false,
                                            placed.sortedBy{it.reasoningAt}.map{ChatThinkingBreak(it.reasoningAt,it.id)},activities,Modifier.width(width),loadMemory=memoryReader,loadRecall=recallReader)
                                        else ChatReasoningPanel("message-${message.id}",reasoning,false,Modifier.width(width))
                                        }
                                    }
                                    val voiceTurn=if(message.mine)null else byAssistant[message.id]
                                    val voiceId=voiceTurn?.let{ChatVoiceDelivery.key(friend.id,it.id,it.attempt,message.text)}
                                    val voiceFile=remember(voiceId,voiceRevision,context,voiceFileFor){voiceId?.let{voiceFileFor(context,it)}?.takeIf{it.isFile}}
                                    val ordered=remember(voiceTurn?.replyLayout,message){ if(voiceTurn!=null) OrderedChatReply.forMessage(message,voiceTurn.replyLayout) else null }
                                    val userSticker=message.mine && message.sticker!=null
                                    val replyQuote=if(message.mine) byUser[message.id]?.replyQuote else null
                                    val reveal=remember(message.id) { BringIntoViewRequester() }
                                    LaunchedEffect(quoteHighlight) { if(message.id==quoteHighlight) reveal.bringIntoView() }
                                    val quoteFocus=Modifier.bringIntoViewRequester(reveal).then(if(message.id==quoteHighlight) Modifier.background(colors.primary.copy(alpha=.18f),shape) else Modifier)
                                    Column {
                                    if(ordered!=null && voiceTurn!=null) {
                                        Column(Modifier.widthIn(max=width).then(quoteFocus).onGloballyPositioned{val p=it.localToWindow(Offset.Zero);bounds=Rect(p,it.size.toSize())}.testTag("message-${message.id}"),verticalArrangement=Arrangement.spacedBy(12.dp)){
                                            OrderedAssistantBubbles(ordered,voiceTurn,message.text,voicePlayback,speech,vm.processing.store,message.sticker,
                                                shape,colors.primary.copy(alpha=if(message.id==quoteHighlight) .22f else if(message.id in highlightIds)highlightAlpha else 0f),
                                                {}, motion={ index -> bubbleEntrance(message.id,index) { entrance.saved(message,"${voiceTurn.id}-${voiceTurn.attempt}",index) } }) { rect -> vm.isReadingChat(friend.id) && viewedImage==null && menu==null && !rect.isEmpty && rect.overlaps(viewport) }
                                        }
                                    } else if(voiceFile!=null) Box(Modifier.widthIn(max=width).then(quoteFocus).onGloballyPositioned{val p=it.localToWindow(Offset.Zero);bounds=Rect(p,it.size.toSize())}.testTag("message-${message.id}")){ChatVoiceBubble(voiceFile,message.text,voicePlayback,manage=null) { status,reason ->
                                        if(voiceTurn!=null) ObserveVoiceRow(voiceTurn,status,reason){vm.isReadingChat(friend.id) && viewedImage==null && menu==null && !bounds.isEmpty && bounds.overlaps(viewport)}
                                    }}
                                    else if(voiceId!=null && voiceId in pendingVoice) Text("正在合成语音…",style=MaterialTheme.typography.bodySmall,color=Muted)
                                    else Column(
                                        Modifier.widthIn(max = width).then(quoteFocus)
                                            .onGloballyPositioned { bounds = Rect(it.localToWindow(Offset.Zero), it.size.toSize()) }
                                            .testTag("message-${message.id}")
                                            .semantics(mergeDescendants = true) { text = androidx.compose.ui.text.AnnotatedString(message.searchText) }
                                            .then(if (replyQuote == null) Modifier else Modifier.clip(shape).background(ChatUserBubble)
                                                .background(colors.primary.copy(alpha = if (message.id == quoteHighlight) .22f else if (message.id in highlightIds) highlightAlpha else 0f))
                                                .padding(horizontal = 12.dp, vertical = 10.dp)),
                                        horizontalAlignment = if(userSticker) Alignment.End else Alignment.Start,
                                        verticalArrangement = Arrangement.spacedBy(if (replyQuote != null) 6.dp else 12.dp)
                                    ) {
                                        if(voiceTurn!=null && ChatVoiceDiagnostics.known(voiceTurn))
                                            ObserveVoiceRow(voiceTurn,VoiceStatus.TEXT_RENDERED,null){vm.isReadingChat(friend.id) && viewedImage==null && menu==null && !bounds.isEmpty && bounds.overlaps(viewport)}
                                        replyQuote?.let { quote ->
                                            val shownQuote=if(quote.messageId in deletedIds)quote.copy(snippet="原消息已删除",mediaKind="text") else quote
                                            QuoteStrip(shownQuote,friend.name,Modifier.widthIn(max = width).testTag("message-quote-${message.id}"),false) {
                                                val index=timeline.indexOfFirst { it is ChatRow.Group && it.value.messages.any { m->m.id==quote.messageId } }
                                                if(index>=0) {
                                                    focusManager.clearFocus()
                                                    keyboardController?.hide()
                                                    jumpJob?.cancel()
                                                    jumpJob=imageScope.launch {
                                                        quoteHighlight=null
                                                        list.animateScrollToItem(index)
                                                        quoteHighlight=quote.messageId
                                                        kotlinx.coroutines.delay(1500)
                                                        quoteHighlight=null
                                                    }
                                                } else if(quote.messageId in deletedIds)notice=System.nanoTime() to "原消息已删除"
                                            }
                                        }
                                        message.sticker?.let{st->StickerArt(vm.processing.store,st.hash,st.summary,Modifier.size(116.dp).clip(RoundedCornerShape(12.dp)).bubbleActions(st.summary,"sticker").testTag("sticker-message-"+message.id),360)}
                                        message.image?.let{ref->MessagePicture(vm,ref){data->openMedia(data,ref.mime)}}
                                        val segments=if(message.text.isBlank())emptyList()else ChatBubbleSegments.forMessage(message.text,message.mine)
                                        val pacedResearch=ResearchPacing.paced(researchMessages[message.id],researchOpenedAt,researchReduced,selecting)
                                        val shownSegments=if(pacedResearch)researchShown[message.id]?:ResearchPacing.initial(segments.size) else segments.size
                                        LaunchedEffect(pacedResearch,message.id,shownSegments,segments.size,lifecycleState){
                                            if(!pacedResearch||segments.size<=1)return@LaunchedEffect
                                            if(researchShown[message.id]==null)researchShown[message.id]=shownSegments
                                            if(shownSegments>=segments.size||!vm.isReadingChat(friend.id))return@LaunchedEffect
                                            kotlinx.coroutines.delay(ReplyPacing.waitBefore(shownSegments,segments))
                                            researchShown[message.id]=ResearchPacing.advance(shownSegments,segments.size)
                                        }
                                        segments.take(shownSegments).forEachIndexed{index,segment->
                                            val face = if (replyQuote == null) {
                                                Modifier.clip(shape).background(if (group.mine) ChatUserBubble else ChatRoleBubble)
                                                    .background(colors.primary.copy(alpha=if(message.id==quoteHighlight) .22f else if(message.id in highlightIds)highlightAlpha else 0f)).padding(UiSpace.bubble)
                                            } else Modifier
                                            val motion = bubbleEntrance(message.id,index) {
                                                entrance.saved(message,voiceTurn?.let { "${it.id}-${it.attempt}" },index)
                                            }
                                            Text(segment,motion.widthIn(max=width).bubbleActions(segment,segmentIndex=index).then(face).clearAndSetSemantics{testTag=if(message.id==quoteHighlight || highlighted && message.id in highlightIds)"chat-turn-highlight" else "bubble-${message.id}-$index"},style=MaterialTheme.typography.bodyLarge,color=if(group.mine)ChatUserText else ChatRoleText)
                                            BubbleSpeechPill(speech,"${message.id}:$index")
                                        }
                                    }
                                    if(!message.mine) {
                                        val receipt=rememberReplyReceipt(voiceTurn?.toolActivities.orEmpty(),researchMessages[message.id],attached[message.id].orEmpty())
                                        val paced=ResearchPacing.paced(researchMessages[message.id],researchOpenedAt,researchReduced,selecting)
                                        val total=ResearchPacing.total(message.text)
                                        val shown=if(paced)researchShown[message.id]?:ResearchPacing.initial(total) else total
                                        if(!receipt.isEmpty && shown>=total) {
                                            // 只有本页新到的查资料回复才淡入；历史消息滚过去不该闪一下。
                                            if(paced) SoftReveal(researchReduced) {
                                                ReceiptChip(receipt,"reply-receipt-"+message.id,
                                                    Modifier.padding(top=6.dp).widthIn(max=width).then(receiptBounds(message.id))){receiptMessage=message.id}
                                            } else ReceiptChip(receipt,"reply-receipt-"+message.id,
                                                Modifier.padding(top=6.dp).widthIn(max=width).then(receiptBounds(message.id))){receiptMessage=message.id}
                                        }
                                    }
                                    }
                                    if(message.mine)RelationshipParameterCard(vm,friend,message,parameterCards)
                                    if(!message.mine)CompanionReadMarker(vm,message,bounds,readViewport,viewedImage==null&&menu==null,message.id==latestRoleMessageId)
                                    } } }
                                }
                                }
                                if(row.showTime && !researchPacingPending(group.messages.last()))Text(time.format(Date(group.messages.last().created)),Modifier.padding(horizontal=4.dp),style=MaterialTheme.typography.labelSmall,color=Muted)
                            }
                            if(group.mine){Spacer(Modifier.width(8.dp));SelfAvatar(vm.userAvatar,32,"self-avatar-${group.messages.first().id}")}
                        }
                        if(system!=null) Box(receiptBounds(system.message)){ResearchNotice(system,retry)}
                        group.messages.mapNotNull{message->byUser[message.id]?.takeIf{it.assistantMessageId !in deletedIds && when(it.state){
                            TurnState.COMPLETED -> false
                            TurnState.SUPERSEDED -> it.partialReasoning.isNotEmpty()
                            TurnState.CANCELLED -> it.assistantMessageId==null && (it.partialReasoning.isNotEmpty() || it.toolActivities.isNotEmpty())
                            else -> true
                        }}?.let{it to message.sticker}}.forEach{(turn,sticker)->
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Top){
                                Avatar(friend,32);Spacer(Modifier.width(8.dp))
                                CompositionLocalProvider(LocalChatCapsuleOwner provides turn.id){
                                if(turn.state==TurnState.PENDING && vm.chatReplyStarted)ChatReplyDraft(preview,turn,Modifier.width(width),if(pacedTurn==turn.id)pacedShown else 0,viewport,loadRecall=recallReader,entrance=entrance,store=vm.processing.store){count,ordered->vm.replyShown(friend.id,turn.id,turn.attempt,count,ordered)}
                                else Column(Modifier.width(width),verticalArrangement=Arrangement.spacedBy(8.dp)){if(turn.assistantMessageId==null){
                                    ChatReasoningPanel("${turn.id}-${turn.attempt}",turn.partialReasoning,false)
                                    ChatToolActivities(turn.toolActivities,loadRecall=recallReader)
                                }
                                ChatTurnControls(vm,turn,sticker,guard.sendBlocked)}
                                }
                            }
                        }
                        }
                        }
                    }
                }}
            }
            // Right-bottom "back to the newest reply" control. It appears only after the list really
            // leaves the bottom edge, so the last bubble's fractional offset never flashes it.
            val awayFromBottom=ChatJumpBottom.visible(bottomDistance,jumpThresholdPx)
            val jumpShown=awayFromBottom&&!selecting&&viewedImage==null&&menu==null
            // Baseline = newest non-user row already present when this page opened. Only strictly newer
            // rows count, so deleting the newest bubble never resurrects older ids as "new".
            var incomingBaseline by remember(friend.id){mutableStateOf<Long?>(null)}
            val latestIncomingId=messages.filterNot{it.mine}.maxOfOrNull{it.id}
            LaunchedEffect(friend.id,messages.isNotEmpty()){
                if(incomingBaseline==null&&messages.isNotEmpty())incomingBaseline=latestIncomingId
            }
            val latestRowIndex by rememberUpdatedState(timeline.lastIndex)
            val savedNew=incomingBaseline?.let{base->messages.count{!it.mine&&it.id>base}}?:0
            // The turn still streaming has no saved row yet; once it lands the saved count replaces it,
            // so one reply is never counted twice.
            val streamingNew=if(pacedTurn!=null&&preview!=null&&openTurn?.assistantMessageId==null)1 else 0
            val newCount=savedNew+streamingNew
            // Staying at the bottom keeps the baseline current: a reply the user watched arrive must not
            // turn into "new messages" the moment the keyboard shrinks the viewport. Opening the menu,
            // entering multi-select or the full-screen viewer still keeps the badge untouched.
            LaunchedEffect(awayFromBottom,latestIncomingId){
                if(!awayFromBottom)incomingBaseline=latestIncomingId
            }
            ChatJumpToBottom(
                visible=jumpShown,
                newCount=newCount,
                bottomInset=if(notice!=null)68.dp else 14.dp,
                onJump={
                    incomingBaseline=messages.filterNot{it.mine}.maxOfOrNull{it.id}
                    val info=list.layoutInfo
                    val lastVisible=info.visibleItemsInfo.lastOrNull()?.index?:0
                    if(timeline.isNotEmpty())imageScope.launch{
                        // Read the newest row again inside the coroutine: a reply may land mid-scroll.
                        val target=latestRowIndex
                        if(ChatJumpBottom.needsTeleport(lastVisible,target)){
                            list.scrollToItem(ChatJumpBottom.teleportTarget(target))
                        }
                        list.animateScrollToItem(target)
                        list.showEndOf(target)
                    }
                })
            ResearchOverlayHost(research,friend.id,liveRows,vm,Modifier.align(Alignment.TopCenter))
            notice?.let { (_, label) ->
                val shape = RoundedCornerShape(50)
                val surface = if (Paper.luminance() < .5f) colors.surfaceContainerHigh else Paper
                Text(label, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                    .shadow(6.dp, shape).background(surface, shape).border(.5.dp, Line, shape)
                    .testTag("chat-action-toast").padding(horizontal = 16.dp, vertical = 8.dp), color = Ink)
            }
        }
        if(selecting)ChatSelectionActions(selection.orEmpty().size,deleting){previewDelete(selection.orEmpty())}
        else{
        if (guard.sendBlocked) ChatSummarySendHint(guard)
        androidx.compose.animation.AnimatedVisibility(draftState.quote.value!=null) {
            draftState.quote.value?.let { QuoteStrip(it,friend.name,Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 2.dp).testTag("chat-composer-quote"),true) {
                draftState.quote.value=null; draftVersion++
            } }
        }
        editSticker?.let{StickerEditor(vm.processing.store,it,true,{editSticker=null},{blankSticker=null;stickerRows=null})}
        blankSticker?.let{entry->Row(verticalAlignment=Alignment.CenterVertically){Text("这张未补标签，纯文字模式下看不到画面",Modifier.weight(1f).padding(start=12.dp),style=MaterialTheme.typography.bodySmall,color=Muted);TextButton({editSticker=entry}){Text("补标签")}}}
        selectedImage?.let{image->PendingPicture(image,focused,{inputFocus.requestFocus()},{openMedia(image.source,image.mime)},{selectedImage?.close();selectedImage=null;draftVersion++})}
        if(importingImage)Text("正在读取图片或视频…",Modifier.padding(horizontal=56.dp),style=MaterialTheme.typography.bodySmall,color=Muted)
        if(imageError.isNotBlank())Text(imageError,Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
        vm.foregroundChatRequest?.let { request -> key(request) { ChatNotificationHint(vm) } }
        Surface(modifier=Modifier.testTag("chat-input-bar"),color=ChatBarBackground,shadowElevation=0.dp){Column{
            HorizontalDivider(color=ChatInputBorder,thickness=.5.dp)
            Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=4.dp),verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                IconButton(onClick={vm.imagePickerRole=friend.id;picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))},enabled=!importingImage,modifier=Modifier.size(UiSpace.action).testTag("chat-attach").semantics{contentDescription="选择图片或视频"}){ControlIcon("plus")}
                IconButton({setTray(!tray);if(tray){focusManager.clearFocus();keyboardController?.hide()}},modifier=Modifier.size(UiSpace.action).testTag("chat-stickers").semantics{contentDescription="表情包"}){StickerFace(if(tray)GreenText else Muted)}
                val shape=RoundedCornerShape(28.dp)
                val interaction=remember{MutableInteractionSource()}
                val fieldColors=TextFieldDefaults.colors(focusedContainerColor=Paper,unfocusedContainerColor=Paper,disabledContainerColor=Paper,focusedIndicatorColor=Color.Transparent,unfocusedIndicatorColor=Color.Transparent,cursorColor=ChatSendButton)
                BasicTextField(draft,{draft=it.take(2000);draftVersion++;vm.composerChanged(friend.id,tray || draft.isNotBlank())},modifier=Modifier.weight(1f).padding(vertical=6.dp).heightIn(min=36.dp).focusRequester(inputFocus).onFocusChanged{focused=it.hasFocus
                    if(focused) {
                        if(tray) setTray(false,toKeyboard=true)
                        else followPanelResize=!list.canScrollForward && !list.isScrollInProgress
                    }}.border(if(focused)1.dp else .5.dp,ChatInputBorder,shape).testTag("message-input"),
                    textStyle=MaterialTheme.typography.bodyLarge.copy(color=colors.onSurface),maxLines=4,interactionSource=interaction,cursorBrush=SolidColor(ChatSendButton),
                    keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send),keyboardActions=KeyboardActions(onSend={send()}),decorationBox={inner->
                        TextFieldDefaults.DecorationBox(draft,inner,true,false,VisualTransformation.None,interaction,
                            placeholder={Text(if(research?.running==true)"她查的时候也能继续聊…" else "说点什么…",style=MaterialTheme.typography.bodyLarge)},shape=shape,colors=fieldColors,contentPadding=PaddingValues(horizontal=16.dp,vertical=6.dp))
                    })
                val stopping=vm.chatReplyStarted&&draft.isBlank()&&selectedImage==null
                val enabled=stopping||!guard.sendBlocked&&(draft.isNotBlank()||selectedImage!=null)&&!importingImage&&vm.chatInputAvailable
                val dark=Paper.luminance()<.5f
                val actionColor=when{
                    stopping->if(dark)Color(0xFFE9B6B1)else Color(0xFF915753)
                    draft.isNotBlank()||selectedImage!=null->if(dark)Color(0xFFAFC9B5)else Color(0xFF4E7058)
                    else->Muted
                }
                val sendInteraction = remember { MutableInteractionSource() }
                val pressed by sendInteraction.collectIsPressedAsState()
                val faceScale by animateFloatAsState(if (pressed && enabled) .94f else 1f,
                    if(durationScale==0f) snap() else tween(140,easing=CubicBezierEasing(.22f,1f,.36f,1f)), label="发送按压")
                val faceColor by animateColorAsState(when {
                    !enabled -> actionColor.copy(alpha=.07f)
                    stopping && dark -> if(pressed) Color(0xFF492F2D) else Color(0xFF573A38)
                    stopping -> if(pressed) Color(0xFFE7C5BF) else Color(0xFFF1D6D2)
                    dark -> if(pressed) Color(0xFF2B4434) else Color(0xFF35513F)
                    else -> if(pressed) Color(0xFFC5E6C8) else Color(0xFFD9F1DB)
                },if(durationScale==0f) snap() else tween(120),label="发送底色")
                Box(Modifier.size(width=60.dp,height=48.dp)
                    .clickable(interactionSource=sendInteraction,indication=null,enabled=enabled,role=Role.Button){if(stopping){
                        // The second tap of Send must not become Stop when persistence clears the
                        // field. Only this newly converted Stop is guarded; a new draft sends now.
                        if(android.os.SystemClock.uptimeMillis()-submittedAt>android.view.ViewConfiguration.getDoubleTapTimeout())vm.stopReply(friend.id)
                    }else send()}
                    .testTag(if(stopping)"cancel-turn-${openTurn?.id.orEmpty()}"else"send-message")
                    .semantics{contentDescription=if(stopping)"停止回复"else"发送"},contentAlignment=Alignment.Center){
                    Box(Modifier.fillMaxWidth().heightIn(min=36.dp).scale(faceScale).clip(RoundedCornerShape(8.dp)).background(faceColor).testTag("chat-send-face"),contentAlignment=Alignment.Center){
                        Text(if(stopping)"停止"else"发送",style=MaterialTheme.typography.labelLarge,color=actionColor.copy(alpha=if(enabled)1f else .38f))
                    }
                }
            }
        }}
        if(tray)StickerPanel(vm,friend.id,stickerRows.orEmpty(),panelHeight){entry->
            if(!guard.sendBlocked && vm.chatInputAvailable){
                if(vm.sendSticker(StickerSnapshot(entry.hash,entry.label,entry.origin))){
                    setTray(false)
                    blankSticker=null
                    if(entry.label.isBlank())imageScope.launch {
                        val labelsOnly=withContext(Dispatchers.IO){ChatImages.enabled(vm.processing.store.readableDatabase)} || vm.modelAccess.credential(ModelPurpose.CHAT)?.config?.stickerTextOnly==true
                        if(labelsOnly)blankSticker=entry
                    }
                }
            }
        } else if(keyboardHandoff) Spacer(Modifier.height(panelHeight))
        }
    }
    }
    val canResend=menu?.let{item->
        item.message.resendAction(openTurn)!=null
    }==true
    MessageMenuOverlay(menu,viewport,speech.key,canResend,{ menu=null }) { action,item ->
        when(action) {
            "select"->{
                if(item.message.id in pendingIds)notice=System.nanoTime() to "正在回复中，稍后再删。"
                else {
                    focusManager.clearFocus();keyboardController?.hide()
                    if(tray)setTray(false)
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
            "resend" -> when {
                guard.sendBlocked -> notice=System.nanoTime() to "请先处理上方整理记忆提示"
                vm.chatSending || !vm.chatInputAvailable -> notice=System.nanoTime() to "正在等待回复，请稍候"
                else -> vm.resendMessage(item.message)
            }
            "transcript" -> item.transcript?.invoke()
            "quote" -> { draftState.quote.value=ChatReplyQuote(item.message.id,item.message.mine,ChatReplyQuote.shorten(item.text),item.kind);draftVersion++ }
            "save" -> item.message.image?.let { ref ->
                if (hasMediaPermission(context)) saveMedia(ref)
                else {
                    pendingSave = ref
                    storagePermission.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
    }
    }
    deletion?.let { plan ->
        ChatDeleteDialog(plan,selecting,deleting,{deletion=null}){deleteMemories->
            deleting=true
            imageScope.launch{
                try{
                    vm.deleteChatMessages(plan,deleteMemories)
                    if(speech.key?.substringBefore(':')?.toLongOrNull() in plan.affectedMessageIds)speech.stop()
                    selection=null
                }catch(e:kotlinx.coroutines.CancellationException){throw e}
                catch(e:Exception){deletionError(e)}
                finally{deleting=false;deletion=null}
            }
        }
    }
    viewedImage?.let{ChatMediaViewer(it){viewedImage=null}}
}

/**
 * Warm-paper circle that widens into a light capsule while unseen replies wait below.
 * Entering fades and lifts from 92% scale (never from zero) and the width change is interruptible.
 */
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
