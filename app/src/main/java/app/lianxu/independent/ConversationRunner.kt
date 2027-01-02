package app.lianxu.independent

import android.database.sqlite.SQLiteDatabase
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import java.util.UUID

/** Test-only observer for slow-playback validation threads; production leaves it null. */
internal object ChatPlaybackProbe {
    @Volatile internal var onCheck: ((Thread)->Unit)?=null
}

/** Test-only hooks for acknowledgement timing; production leaves them null. */
internal object ChatReplyTestProbe {
    @Volatile internal var beforeBeginBatch: (suspend () -> Unit)?=null
    @Volatile internal var afterCommitBeforeVoiceDispatch: (() -> Unit)?=null
    @Volatile internal var beforeRecordSpoken: (suspend () -> Unit)?=null
    @Volatile internal var onHopShownMiss: (() -> Unit)?=null
    @Volatile internal var onHopShown: ((Boolean) -> Unit)?=null
}

/** Same-hop tool prose is absorbed when the final reply ends with that exact text-bubble sequence. */
internal fun sameHopAbsorbId(lead:MemoryWriteLead?,finalTextBubbles:List<String>):String? {
    if(lead==null||lead.text.isBlank()||finalTextBubbles.isEmpty())return null
    val leadBubbles=ChatBubbleSegments.split(lead.text)
    return lead.activityId.takeIf{leadBubbles.isNotEmpty()&&finalTextBubbles.size>=leadBubbles.size&&finalTextBubbles.takeLast(leadBubbles.size)==leadBubbles}
}

/** Branch-2 locked answer: confirmed bubbles already live in ReplyDelivery.earlier; only the unseen tail may still be sent. */
private data class LockedSilentAnswer(val priorConfirmed:Int,val confirmed:Int,val cleanedText:String,val rawText:String,val sourceGen:Int)

/** User text is durable before draft acknowledgement; only the owning attempt can append a reply. */
class ConversationRunner internal constructor(private val scope:CoroutineScope,private val store:Store,private val vault:ModelVault,private val client:TextChatClient,private val processing:ProcessingRepository,private val memory:MemoryEngine,private val changed:suspend()->Unit,private val notice:(String)->Unit,private val settled:suspend()->Unit={},private val displayReplies:Boolean=false,private val ownForegroundRequests:Boolean=false,private val isReadingChat:((String)->Boolean)?=null,private val appInForeground:(()->Boolean)?=null,private val onIdle:()->Unit={},private val pacingClock:()->Long=android.os.SystemClock::elapsedRealtime,private val imageGenAccount:ImageGenAccount?=null,private val imageGenRuntime:ImageGenRuntime?=null,private val onImageGenChanged:(suspend()->Unit)?=null) {
    private val ledger=ChatLedger(store)
    private val modelStatus=ModelStatusStore(store,vault.statusNamespace)
    private val companion=CompanionRepository(store){AppServices.companionClock()}
    private val vectors=MemoryVectorIndex(processing,ModelAccess(vault))
    var sending by mutableStateOf(emptySet<String>());private set
    private val regenerationLock=Any()
    var regenerating by mutableStateOf(emptySet<String>());private set
    private val regenerationJobs=mutableMapOf<String,Job>()
    internal fun isRegenerating(role:String)=role in regenerating
    internal fun isBusy(role:String)=role in sending||role in regenerating
    internal var previews by mutableStateOf(emptyMap<String,ChatReplyPreview>());private set
    /** What the panel showed when an external cancel clears the preview before the task records it. */
    private val shownSnapshots=java.util.concurrent.ConcurrentHashMap<String,ChatReplyPreview>()
    internal val foregroundRequests = mutableStateMapOf<String, String>()
    internal var replying by mutableStateOf(emptySet<String>());private set
    private val pausedComposers=mutableSetOf<String>()
    fun composerChanged(role:String, paused:Boolean) {
        if(paused)pausedComposers.add(role) else pausedComposers.remove(role)
        attempts[role]?.wait?.pause(paused)
    }
    fun leaveChat(role:String) {
        pausedComposers.remove(role)
        attempts[role]?.wait?.release()
    }
    private val jobs=mutableMapOf<String,Job>()
    private val activeTurns=mutableMapOf<String,ChatTurn>()
    private val leases=mutableMapOf<String,ChatAttemptLease>()
    private val attempts=mutableMapOf<String,AttemptState>()
    private val inputs=ChatInputQueue<AttemptState>(scope)
    /** Reply voice wait/notification work must outlive the role lock, sending lease and disposable UI. */
    private val replyVoiceNotifications=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private data class Auth(val config:ModelConfig,val key:String,val configVersion:Long)
    private sealed interface AuthOutcome {
        data class Ready(val auth:Auth):AuthOutcome
        data class Failed(val failure:ChatFailure):AuthOutcome
    }
    private fun modelStampKey(turnId:String)=ReplyDelay.WAIT_PREFIX+"model:"+turnId
    private fun clearModelStamp(turnId:String){
        store.writableDatabase.delete("preferences","key=?",arrayOf(modelStampKey(turnId)))
    }
    private suspend fun auth(configId:String,boundRecordStamp:String?):AuthOutcome=withContext(Dispatchers.IO){AppMutationGate.read{
        if(boundRecordStamp!=null && vault.recordStamp(configId)!=boundRecordStamp)
            return@read AuthOutcome.Failed(ChatFailure.SOURCE_CHANGED)
        val config=vault.list().find{it.id==configId}
            ?:return@read AuthOutcome.Failed(if(configId.isNotBlank())ChatFailure.SOURCE_CHANGED else ChatFailure.MISSING_CONFIG)
        val key=vault.secret(configId)
        if(key.isBlank())AuthOutcome.Failed(ChatFailure.MISSING_CONFIG) else AuthOutcome.Ready(Auth(config,key,vault.configVersion(configId)))
    }}
    fun sendSticker(friendId:String,sticker:StickerSnapshot,quote:ChatReplyQuote?=null,onPersisted:()->Unit={},onFailed:()->Unit={}):Boolean {
        if(AppMutationGate.read{vault.purposeId(ModelPurpose.CHAT)}.isBlank()){
            notice(ChatFailure.MISSING_CONFIG.display)
            return false
        }
        stop(friendId,"new_message")
        return launch(friendId,"",null,onPersisted,quote=quote,sticker=sticker,onFailed=onFailed)
    }
    fun send(friendId:String,input:String,onPersisted:()->Unit):Boolean=sendImage(friendId,input,null,onPersisted=onPersisted)
    fun sendImage(friendId:String,input:String,image:PendingChatImage?,quote:ChatReplyQuote?=null,sendOriginal:Boolean=false,onFailed:()->Unit={},onPersisted:()->Unit):Boolean =
        sendImages(friendId,input,listOfNotNull(image),quote,sendOriginal,onFailed,onPersisted)
    fun sendImages(friendId:String,input:String,images:List<PendingChatImage>,quote:ChatReplyQuote?=null,sendOriginal:Boolean=false,onFailed:()->Unit={},onPersisted:()->Unit):Boolean {
        if((input.isBlank()&&images.isEmpty())||input.length>2000||images.size>ChatPhotoDrawerRules.MAX_IMAGES)return false
        if(images.size>1&&images.any{VideoPolicy.isVideo(it.mime)})return false
        if(ChatPhotoDrawerRules.batchTooLarge(images,sendOriginal))return false
        stop(friendId,"new_message")
        return launch(friendId,input,null,onPersisted,images=images,quote=quote,sendOriginal=sendOriginal,onFailed=onFailed)
    }
    fun stop(friendId:String,origin:String="user_stop"){
        attempts[friendId]?.let{it.keepSpoken=true;it.replacedByInput=origin=="new_message";it.delivery.stop()}
        cancel(friendId,origin)
    }
    internal fun acknowledge(friendId:String,turnId:String,attempt:Int,count:Int,ordered:Boolean=false,responseGen:Int=-1){
        if(isReadingChat?.invoke(friendId)==false)return
        val gen=if(responseGen>=0)responseGen else attempts[friendId]?.delivery?.responseGen?:-1
        advance(friendId,turnId,attempt,count,ordered,responseGen=gen)
    }
    /**
     * Layout acknowledgement is a pure-memory hot path. Only a genuinely new bubble schedules
     * a serial IO write; visible/completed advance on Main only after recordSpoken succeeds.
     * Returns true when this call queued work (completion completes with the durable result).
     */
    private fun advance(friendId:String,turnId:String,attempt:Int,count:Int,ordered:Boolean,away:Boolean=false,
                        completion:CompletableDeferred<Boolean>?=null,responseGen:Int=-1):Boolean {
        val st=attempts[friendId]?:run{completion?.complete(false);return false}
        val t=st.turn?:run{completion?.complete(false);return false}
        if(t.id!=turnId||t.attempt!=attempt||ordered!=(st.delivery.orderedParts!=null)||
            (responseGen>=0&&st.delivery.responseGen!=responseGen)){completion?.complete(false);return false}
        if(st.invalidated){completion?.complete(false);return false}
        val target=count.coerceAtLeast(0)
        if(!st.delivery.shouldScheduleAcknowledgement(target,ordered,st.inflightVisible))return false
        val lease=leases[friendId]?:run{completion?.complete(false);return false}
        if(leases[friendId]!==lease||!lease.isActive()){completion?.complete(false);return false}
        val preview=st.delivery.previewAcknowledgement(target,ordered)
            ?:run{completion?.complete(false);return false}
        if(!preview.changed)return false
        val gen=st.delivery.responseGen
        st.inflightVisible=target
        st.pendingAck=preview
        val previous=st.displaySave
        val job=scope.launch(NonCancellable){
            previous?.join()
            if(st.invalidated||st.delivery.responseGen!=gen){completion?.complete(false);return@launch}
            ChatReplyTestProbe.beforeRecordSpoken?.invoke()
            if(st.invalidated||st.delivery.responseGen!=gen){completion?.complete(false);return@launch}
            val saved=try{
                withContext(Dispatchers.IO){
                    ledger.recordSpoken(t.id,t.attempt,preview.spoken,st.epoch,st.current,lease,preview.stickerShown)
                }
            }catch(e:CancellationException){throw e}
            catch(e:Exception){
                Diagnostics.failure("chat.display.save.failed",e,mapOf("turn" to t.id))
                runCatching{ledger.fail(t.id,t.attempt,ChatFailure.STORAGE,partialReasoning=st.partialReasoning)}
                withContext(Dispatchers.Main.immediate){if(attempts[friendId]===st){notice(ChatFailure.STORAGE.display);cancel(friendId)}}
                completion?.complete(false)
                return@launch
            }
            withContext(Dispatchers.Main.immediate){
                val same=attempts[friendId]===st
                val leaseActive=lease.isActive()
                val sameGeneration=st.delivery.responseGen==gen
                if(saved&&sameGeneration){
                    if(same&&leases[friendId]===lease&&leaseActive&&!st.invalidated){
                        st.delivery.acknowledge(target,ordered)
                        if(st.delivery.orderedParts==null&&st.delivery.responseShown>0)st.hopShown=true
                        st.pendingAck=null
                        val shownAt=pacingClock()
                        st.lastShownAt=shownAt
                        previews[friendId]?.takeIf{it.turnId==t.id&&it.attempt==t.attempt}?.let{
                            if(it.responseGen==gen)previews=previews+(friendId to it.copy(visible=st.delivery.visible,lastShownAt=shownAt))
                        }
                        completion?.complete(true)
                    }else completion?.complete(false)
                }else if(!saved){
                    if(same&&leaseActive&&leases[friendId]===lease){
                        st.inflightVisible=st.delivery.visible
                        st.pendingAck=null
                        st.invalidated=true
                        st.validationFailed.complete(Unit)
                    }
                    completion?.complete(false)
                }else completion?.complete(false)
            }
        }
        st.displaySave=job
        return true
    }
    fun retry(turn:ChatTurn,allowEmptySuperseded:Boolean=false,useStickerLabel:Boolean=false):Boolean {
        if(turn.friendId in sending)return false
        if(useStickerLabel && turn.assistantMessageId!=null)return false
        return launch(turn.friendId,null,turn.id,{},allowEmptySuperseded=allowEmptySuperseded,
            labelOnlyAttempt=turn.attempt.takeIf { useStickerLabel })
    }
    /** Starts generation on a turn already atomically reset to PENDING by the regeneration transaction. */
    fun regenerate(turn:ChatTurn):Boolean {
        if(turn.friendId in sending||isRegenerating(turn.friendId)||turn.state!=TurnState.PENDING||turn.assistantMessageId!=null)return false
        return launch(turn.friendId,null,null,{},preparedTurn=turn)
    }
    private suspend fun finalizeOrphanTurn(turn:ChatTurn,failure:ChatFailure?)=withContext(NonCancellable){
        runCatching{
            if(failure==null)ledger.cancel(turn.id,turn.attempt)
            else ledger.fail(turn.id,turn.attempt,failure)
        }
        runCatching{changed()}
    }
    /**
     * Single-flight whole-turn regeneration owned by the runner/ViewModel scope:
     * reserve, read the current CHAT credential/config, confirm, clean old voice/notifications,
     * start generation, and safely settle a committed PENDING turn on cancellation/error.
     */
    internal suspend fun regenerate(preview:RegenerationPreview,retractMemories:Boolean,onCommitted:suspend (RegenerationResult)->Unit={}):Boolean {
        val role=preview.role
        val reserved=withContext(Dispatchers.Main.immediate){
            synchronized(regenerationLock){
                if(role in sending||role in regenerating)false
                else{regenerating=regenerating+role;true}
            }
        }
        if(!reserved)return false
        val outcome=CompletableDeferred<Result<Unit>>()
        val job=scope.launch(Dispatchers.Main.immediate){
            var committed:ChatTurn?=null
            try{
                val credential=withContext(Dispatchers.IO){ModelAccess(vault).credential(ModelPurpose.CHAT)}
                    ?:throw ProcessingRejected("MISSING_CONFIG","请先配置聊天模型")
                val result=SourceChanges(processing).confirmRegeneration(preview,retractMemories,credential.config.id)
                committed=result.turn
                runCatching{ChatVoiceDelivery.cancelAndClear(store.applicationContext,result.oldVoiceKeys)}
                runCatching{MessageNotifications.cancelMessages(store,role,result.oldMessageIds)}
                try{onCommitted(result)}
                catch(e:CancellationException){throw e}
                catch(e:Exception){Diagnostics.failure("chat.regenerate.cleanup.failed",e,mapOf("turn" to result.turn.id))}
                currentCoroutineContext().ensureActive()
                // Keep the reservation until launch() has synchronously installed the sending lease, so
                // isBusy()/single-flight never observe a gap between regeneration and generation.
                val started=launch(role,null,null,{},preparedTurn=result.turn,fromRegeneration=true)
                if(!started){
                    val rejected=ProcessingRejected("MESSAGE_REPLY_PENDING","正在回复或整理记忆，请稍后再试")
                    finalizeOrphanTurn(result.turn,ChatFailure.SOURCE_CHANGED)
                    committed=null
                    throw rejected
                }
                committed=null
                outcome.complete(Result.success(Unit))
            }catch(e:CancellationException){
                committed?.let{finalizeOrphanTurn(it,null)}
                outcome.complete(Result.failure(e))
                throw e
            }catch(e:Exception){
                committed?.let{finalizeOrphanTurn(it,when(e){is CompanionModelFailure->e.failure;is ProcessingRejected->ChatFailure.SOURCE_CHANGED;else->ChatFailure.UNKNOWN})}
                outcome.complete(Result.failure(e))
            }finally{
                val self=currentCoroutineContext().job
                synchronized(regenerationLock){
                    regenerating=regenerating-role
                    if(regenerationJobs[role]===self)regenerationJobs.remove(role)
                }
            }
        }
        synchronized(regenerationLock){regenerationJobs[role]=job}
        outcome.await().getOrThrow()
        return true
    }
    fun cancel(friendId:String,origin:String="caller"){
        val regenerationJob=synchronized(regenerationLock){regenerationJobs.remove(friendId)}
        regenerationJob?.cancel(ChatRequestCancellation(origin))
        val lease=leases.remove(friendId)?:return
        lease.cancel()
        val committed=lease.wasCommitted()
        // A cancelled transport can return late. Its revoked lease cannot publish or run tools;
        // do not make the next reply wait for that transport to acknowledge cancellation.
        val lock=CompanionRuntime.mutex(friendId)
        runCatching{if(lock.holdsLock(lease))lock.unlock(lease)}
        foregroundRequests.remove(friendId)
        val state=attempts[friendId]
        val partialReasoning=state?.partialReasoning.orEmpty()
        val oldJob=jobs.remove(friendId)
        sending=sending-friendId;replying=replying-friendId
        if(committed){
            // The durable reply already won the lease. Let its coroutine finish dispatchSavedReply ->
            // keepVoiceAlive and release st.owner in its own finally; do not cancel it or run ledger.fail/cancel.
            activeTurns.remove(friendId)?.let{turn->
                if(previews[friendId]?.let{it.turnId==turn.id&&it.attempt==turn.attempt}==true)previews=previews-friendId
                shownSnapshots.remove("${turn.id}:${turn.attempt}")
            }
            return
        }
        oldJob?.cancel(ChatRequestCancellation(origin))
        ChatRequestOwner.release(state?.owner)
        activeTurns.remove(friendId)?.let{turn->scope.launch(NonCancellable+Dispatchers.Main.immediate){
            state?.displaySave?.join()
            if(previews[friendId]?.let{it.turnId==turn.id&&it.attempt==turn.attempt}==true){
                // The task's own catch may run later; keep what the panel showed so it can still be logged.
                previews[friendId]?.let{shownSnapshots["${it.turnId}:${it.attempt}"]=it}
                previews=previews-friendId
            }
            val failure=serviceFailure(origin)
            if(failure!=null)ledger.fail(turn.id,turn.attempt,failure,partialReasoning=partialReasoning)
            else if(origin!="new_message"){
                if(state?.keepSpoken==true&&state.epoch==AppMutationGate.dataEpoch())interrupt(state)
                else ledger.cancel(turn.id,turn.attempt,partialReasoning)
            }
            changed()
        }}
    }
    private fun serviceFailure(origin:String)=when(origin){
        "service_timeout"->ChatFailure.TIMEOUT
        "service_rejected","service_destroyed"->ChatFailure.INTERRUPTED
        else->null
    }
    internal val hasActiveAttempts get()=attempts.isNotEmpty()||regenerating.isNotEmpty()
    fun cancelAll(){leases.keys.toList().forEach{cancel(it)}}
    /** A failure while settling must never strand the per-role lock, or the role stops answering. */
    private suspend fun releaseRole(friendId:String,turn:ChatTurn?,settled:Settlement,lease:ChatAttemptLease,locked:Boolean,lock:kotlinx.coroutines.sync.Mutex)=withContext(NonCancellable){
        try{
            if (turn != null && !settled.committed) withContext(Dispatchers.IO) {
                ledger.settleActivities(turn.id, turn.attempt, lease.wasCommitted(), settled.recordAccepted, memorySaved = false)
            }
        }catch(e:Exception){
            Diagnostics.failure("chat.settle.failed",e,mapOf("character" to friendId,"turn" to turn?.id))
        }finally{
            if(turn!=null)withContext(Dispatchers.IO){
                if(!settled.committed)runCatching{
                    val hasReceipt=store.readableDatabase.rawQuery("SELECT 1 FROM received_chat_replies WHERE turn_id=? AND attempt=?",
                        arrayOf(turn.id,turn.attempt.toString())).use{it.moveToFirst()}
                    if(!hasReceipt)store.writableDatabase.delete("preferences","key=?",arrayOf(Stickers.pinKey(turn)))
                }
                // Also refresh failure and cancellation receipts settled during cleanup.
                runCatching{clearModelStamp(turn.id)}
            }
            withContext(Dispatchers.Main.immediate){runCatching{changed()}}
            if(locked&&lock.holdsLock(lease))runCatching{lock.unlock(lease)}
            runCatching{CompanionRuntime.leave(friendId)}
        }
    }
    internal suspend fun restoreReceived(){
        ledger.waitingTurns().filterNot { it.friendId in sending }.forEach { turn -> launch(turn.friendId,null,null,{},waitingTurn=turn) }
        ledger.claimReceived().forEach{(turn,result)->launch(turn.friendId,null,null,{},recovered=turn to result)}
    }
    private fun launch(friendId:String,input:String?,retryId:String?,onPersisted:()->Unit,images:List<PendingChatImage> = emptyList(),recovered:Pair<ChatTurn,ReceivedChatReply>?=null,quote:ChatReplyQuote?=null,allowEmptySuperseded:Boolean=false,sticker:StickerSnapshot?=null,waitingTurn:ChatTurn?=null,labelOnlyAttempt:Int?=null,sendOriginal:Boolean=false,preparedTurn:ChatTurn?=null,onFailed:()->Unit={},fromRegeneration:Boolean=false):Boolean {
        if(!fromRegeneration&&isRegenerating(friendId))return false
        val imageHolds=mutableListOf<java.io.Closeable>()
        try{ images.forEach{ imageHolds += it.retain() } }catch(e:Exception){ imageHolds.forEach{runCatching{it.close()}}; return false }
        // Bind the default chat model and its exact on-disk record at enqueue; explicit retry reads
        // the latest pair at retry time. A delayed wait must not silently use an edited endpoint.
        val boundConfigId=AppMutationGate.read { vault.purposeId(ModelPurpose.CHAT) }
        val boundRecordStamp=if(boundConfigId.isBlank())null else AppMutationGate.read { vault.recordStamp(boundConfigId).takeIf{it.isNotEmpty()} }
        CompanionRuntime.foreground(friendId)
        val lease=ChatAttemptLease();leases[friendId]=lease;sending=sending+friendId
        val st=AttemptState();attempts[friendId]=st
        st.wait.pause(friendId in pausedComposers)
        // Registration happens synchronously with the user's click, before media or network preparation.
        if(ownForegroundRequests){
            st.owner=ChatRequestOwner.begin(store.applicationContext){reason->
                if(attempts[friendId]===st){
                    st.serviceFailure=serviceFailure(reason)
                    if(st.serviceFailure==null)stop(friendId,reason)else cancel(friendId,reason)
                }
            }
        }
        val prepared=inputs.submit(friendId){previous->
            var persisted=false
            try{
            if(st.epoch!=AppMutationGate.dataEpoch()){runCatching{onFailed()};return@submit st}
            ChatReplyTestProbe.beforeBeginBatch?.invoke()
            previous?.displaySave?.join()
            if(previous?.keepSpoken==true&&previous.epoch==AppMutationGate.dataEpoch())interrupt(previous)
            st.delaySeconds=if(input!=null) ReplyDelay.seconds(store) else 0
            st.turn=preparedTurn?:waitingTurn?:recovered?.first?:run{
                companion.beginInput(friendId)
                if(retryId==null)ledger.beginBatch(friendId,input!!,boundConfigId,UUID.randomUUID().toString(),st.epoch,images,quote,sticker,st.delaySeconds>0,previous?.turn?.id,sendOriginal)
                else ledger.retry(retryId,boundConfigId,st.epoch,allowEmptySuperseded,resendArchivedText=allowEmptySuperseded,labelOnlyAttempt=labelOnlyAttempt)
            }
            st.turn?.let{t->
                st.boundRecordStamp=if(waitingTurn!=null)store.preference(modelStampKey(t.id),"").takeIf{it.isNotEmpty()}else boundRecordStamp
                if(st.delaySeconds>0)st.boundRecordStamp?.let{stamp->store.savePreference(modelStampKey(t.id),stamp)}
                st.initialSpoken=ledger.spoken(t.id)
                st.delivery.restore(st.initialSpoken)
                Diagnostics.event("chat.persisted",mapOf("character" to friendId,"turn" to t.id,"attempt" to t.attempt,"input" to Diagnostics.raw(input),"retry" to (retryId==t.id)))
                if(leases[friendId]===lease)activeTurns[friendId]=t
                else if(st.keepSpoken)ledger.interrupt(t.id,t.attempt,st.delivery.spoken,st.replacedByInput) else ledger.cancel(t.id,t.attempt)
                runCatching{onPersisted()}
                persisted=true
            }
            if(!persisted)runCatching{onFailed()}
            runCatching{changed()};st
            }catch(e:Exception){if(!persisted)runCatching{onFailed()};throw e}
            finally{imageHolds.forEach{runCatching{it.close()}}}
        }
        val ownerContext=st.owner?.job?:kotlin.coroutines.EmptyCoroutineContext
        jobs[friendId]=scope.launch(ownerContext+Diagnostics.context("chat"),start=CoroutineStart.UNDISPATCHED){
            // The turn body lives in runAttempt: one giant suspend lambda made the debuggable runtime
            // lose this frame's catch/finally once a cancelled reply resumed (the test process crashed,
            // or cleanup was skipped and the role lock stayed held). try/catch/finally stay in this small frame.
            val roleLock=CompanionRuntime.mutex(friendId)
            try {
                prepared.await()
                if(st.delaySeconds>0 || waitingTurn!=null) {
                    st.wait.await(st.delaySeconds)
                    val current=st.turn?:return@launch
                    st.batchFirst=ledger.claimWait(current)?:return@launch
                }
                currentCoroutineContext().ensureActive()
                replying=replying+friendId
                st.owner?.let{owner->
                    if(withTimeoutOrNull(10_000){owner.started.await()}!=true)throw CompanionModelFailure(ChatFailure.FOREGROUND_UNAVAILABLE)
                    if (leases[friendId] === lease) foregroundRequests[friendId] = owner.id
                }
                if(recovered==null)runAttempt(friendId,retryId?.takeIf{it==st.turn?.id},lease,roleLock,st)
                else restoreDelivery(recovered.first,recovered.second,lease,roleLock,st)
            }catch(e:android.database.sqlite.SQLiteException){
                st.turn?.let{shownOnce(st,friendId,it.id,it.attempt,if(lease.wasCommitted())"success" else "storage",mapOf("failure" to ChatFailure.STORAGE.name))}
                Diagnostics.failure("chat.storage.failed",e,mapOf("character" to friendId,"turn" to st.turn?.id))
                withContext(NonCancellable){runCatching{st.turn?.let{ledger.fail(it.id,it.attempt,ChatFailure.STORAGE,partialReasoning=st.partialReasoning)}};notice(ChatFailure.STORAGE.display);changed()}
            }catch(e:CompanionModelFailure){
                // The plan path surfaces a failed reply as an exception; what the panel already showed
                // must still be recorded instead of vanishing with the turn.
                st.turn?.let{shownOnce(st,friendId,it.id,it.attempt,if(lease.wasCommitted())"success" else "failure",mapOf("failure" to e.failure.name.uppercase()))}
                st.turn?.let{ledger.fail(it.id,it.attempt,e.failure,e.detail,e.meta,st.partialReasoning)};changed()
            }catch(e:CancellationException){
                // Cancelling the turn clears the preview; record what had already been shown first.
                st.turn?.let{shownOnce(st,friendId,it.id,it.attempt,if(lease.wasCommitted())"success" else "cancelled")}
                Diagnostics.event("chat.cancelled",mapOf("character" to friendId,"turn" to st.turn?.id))
                withContext(NonCancellable){st.turn?.let{if(st.serviceFailure!=null)ledger.fail(it.id,it.attempt,requireNotNull(st.serviceFailure),partialReasoning=st.partialReasoning)else if(st.keepSpoken&&st.epoch==AppMutationGate.dataEpoch())interrupt(st)else ledger.cancel(it.id,it.attempt,st.partialReasoning)};changed()};throw e
            }catch(e:Exception){
                st.turn?.let{shownOnce(st,friendId,it.id,it.attempt,if(lease.wasCommitted())"success" else "error",mapOf("error_type" to e.javaClass.name))}
                Diagnostics.failure("chat.failed",e,mapOf("character" to friendId,"turn" to st.turn?.id))
                // Only a real "cannot reach the service" is 网络连不上; timeouts and other IO errors keep their own words.
                val reason=if(unreachable(e))ChatFailure.NETWORK else ChatFailure.UNKNOWN
                withContext(NonCancellable){st.turn?.let{ledger.fail(it.id,it.attempt,reason,Diagnostics.redact("${e.javaClass.simpleName}: ${e.message.orEmpty()}").take(HttpsTextChatClient.DETAIL_LIMIT),partialReasoning=st.partialReasoning)};changed()}
                if(leases[friendId]===lease)notice("本次会话未完成，原消息已保留；可检查配置后手动重试。")
            }finally{
                // Keep NonCancellable as the outer Job across IO/Main hops: withContext(NonCancellable+IO)
                // resumes onto the cancelled outer Job and throws CancellationException on return, skipping cleanup.
                withContext(NonCancellable){
                    if (foregroundRequests[friendId] == st.owner?.id) foregroundRequests.remove(friendId)
                    ChatRequestOwner.release(st.owner)
                    withContext(Dispatchers.IO){
                        st.displaySave?.join()
                        // Also cover failure/cancellation just after a bubble's layout acknowledgement.
                        st.turn?.let{t->runCatching{ledger.recordSpoken(t.id,t.attempt,st.delivery.spoken,st.epoch,st.current,lease)}}
                    }
                    if(st.gated){ReplyGate.leave(friendId);st.gated=false}
                    releaseRole(friendId,st.turn,st.settled,lease,st.locked,roleLock)
                    withContext(Dispatchers.Main.immediate){
                        st.turn?.let{owned->if(previews[friendId]?.let{it.turnId==owned.id&&it.attempt==owned.attempt}==true)previews=previews-friendId;shownSnapshots.remove("${owned.id}:${owned.attempt}")}
                        if(attempts[friendId]===st)attempts.remove(friendId)
                        if(leases[friendId]===lease){leases.remove(friendId);jobs.remove(friendId);activeTurns.remove(friendId);sending=sending-friendId;replying=replying-friendId}
                    }
                    withContext(Dispatchers.IO){
                        runCatching { ResearchRuntime.publishWaiting(store,vault,friendId) }
                        runCatching{ReplyAccountingScheduler.enqueue(store,friendId)}
                    }
                    withContext(Dispatchers.Main.immediate){
                        runCatching{settled()}
                        if(attempts.isEmpty())onIdle()
                    }
                }
            }
        }
        return true
    }
    private suspend fun interrupt(st:AttemptState) {
        val turn=st.turn ?: return
        // Wait for any queued acknowledgement write before choosing the durable prefix.
        st.displaySave?.join()
        // A bubble confirmed by layout or an away notification stays durable only when its
        // source is still valid independently of the cancelled lease. Otherwise discard the
        // unvalidated pending acknowledgement and keep only the already-durable prefix.
        val pending=st.pendingAck?.takeIf{it.changed&&it.visible>st.delivery.visible}
        val allowPending=pending!=null&&withContext(Dispatchers.IO){runCatching{st.sourceValid()}.getOrDefault(false)}
        if(!allowPending)st.pendingAck=null
        val spoken=if(allowPending)pending!!.spoken else st.delivery.spoken
        val parts=if(allowPending)pending!!.shownParts else st.delivery.shownParts
        if(ledger.interrupt(turn.id,turn.attempt,spoken,st.replacedByInput,st.partialReasoning,st.sticker,parts)) {
            val notices=st.notifications?.takeIf { it.submitted } ?: return
            ledger.deliveredMessageId(turn,TurnState.SUPERSEDED)?.let { id ->
                runCatching { notices.finish(id) }.onFailure { Diagnostics.failure("chat.reply.notification.failed",it) }
            }
        }
    }

    private suspend fun finalTranscript(turn:ChatTurn,st:AttemptState,pace:Boolean,current:()->Boolean,
                                        until:()->Long?={null}):String {
        val role=turn.friendId
        var awayBubbles=0
        suspend fun checkCurrent()=withContext(Dispatchers.IO){current()}
        if(pace&&!checkCurrent())throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        while(pace && !st.delivery.completed.isCompleted){
            currentCoroutineContext().ensureActive()
            if(st.invalidated)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            if(st.validationFailed.isCompleted){checkCurrent();throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)}
            if(isReadingChat?.invoke(role)!=false){
                val untilMs=until()?.let{(it-System.currentTimeMillis()).coerceAtLeast(50L)}
                val waitMs=minOf(1000L,untilMs?:1000L)
                val outcome=withTimeoutOrNull(waitMs){
                    select<Boolean>{
                        st.delivery.completed.onAwait{true}
                        st.validationFailed.onAwait{false}
                    }
                }
                if(st.invalidated)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                if(outcome==false){checkCurrent();throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)}
                if(!st.delivery.completed.isCompleted&&!checkCurrent())throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                continue
            }
            // A layout acknowledgement already queued must become durable before we emit the next away bubble.
            st.displaySave?.join()
            if(st.delivery.completed.isCompleted)break
            if(st.invalidated)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            val index=st.delivery.visible
            val segments=st.delivery.pacingSegments
            if(index>=segments.size){
                if(st.delivery.completed.isCompleted)break
                throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            }
            val remaining=ReplyPacing.remaining(index,segments,st.lastShownAt,pacingClock())
            if(remaining>0){delay(remaining.coerceAtMost(100));continue}
            val end=if(awayBubbles+1==MessageNotifications.MAX_BUBBLES) segments.size else index+1
            val parts=st.delivery.orderedParts
            val body=(index until end).joinToString("\n") { i ->
                if(parts?.get(i)?.sticker==true)requireNotNull(st.sticker).summary else segments[i]
            }
            val notifications=st.notifications ?: ChatReplyNotifications.Paced(store,turn).also { st.notifications=it }
            var sourceInvalid=false
            suspend fun stillAway():Boolean{
                val currentOk=withContext(Dispatchers.IO){current()}
                if(!currentOk){sourceInvalid=true;return false}
                return isReadingChat?.invoke(role)!=true&&st.delivery.visible==index&&!st.invalidated
            }
            if(!checkCurrent())throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            val posted=try {
                notifications.post(awayBubbles,body,end<segments.size){stillAway()}
            } catch(e:CancellationException){throw e}
            catch(e:Exception){Diagnostics.failure("chat.reply.notification.failed",e);false}
            val completion=CompletableDeferred<Boolean>()
            var scheduled=false
            if(posted){
                // The system notification is already visible. Register this prefix on Main before
                // any further IO suspension so an immediate stop cannot lose the notified bubble.
                scheduled=withContext(Dispatchers.Main.immediate){
                    advance(role,turn.id,turn.attempt,end,parts!=null,away=true,completion=completion)
                }
            }else{
                if(sourceInvalid||!checkCurrent())throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                if(isReadingChat?.invoke(role)==true||st.delivery.visible!=index)continue
                scheduled=withContext(Dispatchers.Main.immediate){
                    advance(role,turn.id,turn.attempt,end,parts!=null,away=true,completion=completion)
                }
            }
            if(scheduled){
                val saved=withTimeoutOrNull(30_000){completion.await()}?:false
                if(!saved)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            }else if(st.delivery.visible<end){
                throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            }
            awayBubbles++
        }
        st.displaySave?.join()
        return st.delivery.transcript
    }

    private data class VoiceSubmission(val audioKeys:List<String>,val jobs:List<Job>)

    private fun submitVoiceParts(turn:ChatTurn,reply:ReceivedChatReply,body:String):VoiceSubmission {
        val target=reply.voiceTarget ?: return VoiceSubmission(emptyList(),emptyList())
        val parts=OrderedChatReply.decode(body,reply.replyLayout) ?: return VoiceSubmission(emptyList(),emptyList())
        if(parts.none{it.voice})return VoiceSubmission(emptyList(),emptyList())
        val app=store.applicationContext
        val account=BreezeVoiceAccount(app)
        val lastVoice=parts.indexOfLast { it.voice }
        val ids=parts.mapIndexedNotNull{index,part->if(part.voice)OrderedChatReply.audioKey(turn,body,index,part) else null}
        ChatVoiceDelivery.registerPending(app,turn.friendId,ids)
        val newJobs=mutableListOf<Job>()
        val tones=reply.voiceTones.orEmpty()
        val guidances=reply.voiceGuidances.orEmpty()
        var voiceIndex=-1
        parts.forEachIndexed { index,part ->
            if(part.voice){
                voiceIndex++
                val aiTone=tones.getOrNull(voiceIndex)
                val aiGuidance=guidances.getOrNull(voiceIndex)
                val id=OrderedChatReply.audioKey(turn,body,index,part)
                ChatVoiceDelivery.submit(app,turn.friendId,id,valid={
                    account.target(turn.friendId)==target && store.readableDatabase.rawQuery(
                        """SELECT m.body,p.value FROM chat_turns t JOIN messages m ON m.id=t.assistant_message_id
                            LEFT JOIN preferences p ON p.key=?||t.id WHERE t.id=? AND t.attempt=? AND t.state='COMPLETED'
                            AND NOT EXISTS(SELECT 1 FROM message_state s WHERE s.message_id=m.id AND s.deleted=1)""",
                        arrayOf(OrderedChatReply.PREFIX,turn.id,turn.attempt.toString())).use { cursor ->
                        if(!cursor.moveToFirst())false else {
                            val current=cursor.getString(0)
                            OrderedChatReply.decode(current,cursor.getString(1))?.withIndex()?.any{(position,value)->
                                value.voice && value.text==part.text && OrderedChatReply.audioKey(turn,current,position,value)==id
                            }==true
                        }
                    }
                },trace=VoiceTrace(turn.id,turn.attempt,target.provider,index),visibility={
                    when(appInForeground?.invoke()){
                        false->VoiceStatus.APP_BACKGROUND
                        true->if(isReadingChat?.invoke(turn.friendId)==true) VoiceStatus.CHAT_VISIBLE else VoiceStatus.OTHER_PAGE
                        null->VoiceStatus.VISIBILITY_UNKNOWN
                    }
                },onFallback={
                    val changedRow=Store(app,store.databaseName).use{fallback->
                        VoiceFallback.downgradeTurn(fallback,turn.id,turn.attempt,part.text,id)
                    }
                    if(changedRow)withContext(Dispatchers.Main.immediate){runCatching{changed()}}
                },batchId="chat:${turn.id}:${turn.attempt}"){
                    val direction=resolveVoiceDirection(account.voiceDirector(turn.friendId),aiTone,aiGuidance)
                    account.synthesize(turn.friendId,RequestedVoiceReply(part.text,target,direction.instructions,direction.guidanceScale),moreVoiceParts=index<lastVoice)
                }?.let{newJobs+=it}
            }
        }
        return VoiceSubmission(ids,newJobs)
    }
    /** Keep the foreground slot until every new synthesis job and the post-wait notification decision finish. */
    private fun keepVoiceAlive(owner:ChatRequestOwner.Attempt?,synthJobs:List<Job>,completionJobs:List<Job> = emptyList()){
        val trackedSynth=synthJobs.filter{!it.isCompleted}
        val trackedCompletion=completionJobs.filter{!it.isCompleted}
        val tracked=trackedSynth+trackedCompletion
        if(tracked.isEmpty())return
        val chat=owner?:return
        if(ChatRequestOwner.active[chat.id]!==chat||!chat.promoted())return
        val remaining=java.util.concurrent.atomic.AtomicInteger(tracked.size)
        val slot=ChatRequestOwner.attach("正在生成语音"){ _ -> trackedSynth.forEach{it.cancel()} }?:return
        if(ChatRequestOwner.active[slot.id]!==slot){trackedSynth.forEach{it.cancel()};return}
        val release={
            if(remaining.decrementAndGet()==0){
                val action={
                    if(ChatRequestOwner.active[slot.id]===slot)ChatRequestOwner.release(slot)
                }
                if(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())action()
                else android.os.Handler(android.os.Looper.getMainLooper()).post(action)
            }
        }
        tracked.forEach{job->job.invokeOnCompletion{release()}}
    }

    private fun voiceNotificationStillValid(app:android.content.Context,databaseName:String,turn:ChatTurn,messageId:Long,expectedBody:String,expectedSourceBody:String,expectedSourceRevision:Long):Boolean{
        if(!app.getDatabasePath(databaseName).isFile)return false
        return runCatching{
            Store(app,databaseName).use { fresh ->
                val db=fresh.readableDatabase
                val friend=db.rawQuery("SELECT 1 FROM friends WHERE id=?",arrayOf(turn.friendId)).use{it.moveToFirst()}
                if(!friend)return@use false
                db.rawQuery("""SELECT t.state,t.attempt,t.assistant_message_id,t.user_message_id,m.mine,m.body,
                    COALESCE((SELECT deleted FROM message_state WHERE message_id=m.id),0),
                    COALESCE((SELECT deleted FROM message_state WHERE message_id=t.user_message_id),0),
                    u.body,t.source_revision
                    FROM chat_turns t JOIN messages m ON m.id=t.assistant_message_id
                    LEFT JOIN messages u ON u.id=t.user_message_id
                    WHERE t.id=? AND t.friend_id=?""",arrayOf(turn.id,turn.friendId)).use { c ->
                    if(!c.moveToFirst())false else
                        c.getString(0)=="COMPLETED" && c.getInt(1)==turn.attempt && c.getLong(2)==messageId &&
                        c.getInt(4)==0 && c.getString(5)==expectedBody &&
                        c.getInt(6)==0 && c.getInt(7)==0 && c.getString(8)==expectedSourceBody &&
                        c.getLong(9)==expectedSourceRevision
                }
            }
        }.getOrDefault(false)
    }

    /** After voice pending clears, revalidate on IO and only then make the visibility/permission decision on Main. */
    private suspend fun waitVoiceReadyAndNotify(
        app:android.content.Context,databaseName:String,turn:ChatTurn,messageId:Long,
        expectedBody:String,expectedSourceBody:String,expectedSourceRevision:Long,keys:List<String>,readingCheck:((String)->Boolean)?,
    ){
        val role=turn.friendId
        ChatVoiceDelivery.pendingByRole.first { current ->
            val active=current[role].orEmpty()
            keys.none { it in active }
        }
        val readingAvailable=readingCheck ?: return
        val valid=withContext(Dispatchers.IO){voiceNotificationStillValid(app,databaseName,turn,messageId,expectedBody,expectedSourceBody,expectedSourceRevision)}
        if(!valid)return
        val reading=withContext(Dispatchers.Main.immediate){readingAvailable(role)}
        if(reading)return
        val manager=app.getSystemService(android.app.NotificationManager::class.java)
        if(!manager.areNotificationsEnabled())return
        MessageNotifications.ensureChannel(manager)
        if(manager.getNotificationChannel(CompanionNotifications.CHANNEL)?.importance==android.app.NotificationManager.IMPORTANCE_NONE)return
        if(!app.getDatabasePath(databaseName).isFile)return
        Store(app,databaseName).use { fresh ->
            val result=ChatReplyNotifications.post(fresh,role,turn.id,messageId,{ r -> readingAvailable(r) },playbackTurn=turn)
            if(result==LocalResult.SUBMITTED){
                val stillValid=withContext(Dispatchers.IO){voiceNotificationStillValid(app,databaseName,turn,messageId,expectedBody,expectedSourceBody,expectedSourceRevision)}
                if(!stillValid)MessageNotifications.cancelMessages(fresh,role,setOf(messageId))
            }
        }
    }

    /** Shared post-commit split for live replies and cold-restored pending receipts. */
    private suspend fun dispatchSavedReply(
        turn:ChatTurn,reply:ReceivedChatReply,body:String,pace:Boolean,
        staged:ChatReplyNotifications.Paced?,owner:ChatRequestOwner.Attempt?,
        messageId:Long,sourceInput:String,expectedSourceRevision:Long,
    ){
        val submission=submitVoiceParts(turn,reply,body)
        if(submission.audioKeys.isEmpty()){
            notifySavedReply(turn,pace,staged)
            return
        }
        // No suspension from submitVoiceParts through attaching/starting the wait job: a new_message stop
        // arriving immediately after commit must not leave synthesis jobs without keepalive or notification.
        val app=store.applicationContext
        val databaseName=store.databaseName
        val readingCheck=isReadingChat
        val waitJob=replyVoiceNotifications.launch(start=CoroutineStart.LAZY){
            try{
                waitVoiceReadyAndNotify(app,databaseName,turn,messageId,body,sourceInput,expectedSourceRevision,submission.audioKeys,readingCheck)
            }catch(e:CancellationException){throw e}
            catch(e:Exception){Diagnostics.failure("chat.reply.notification.failed",e)}
        }
        keepVoiceAlive(owner,submission.jobs,listOf(waitJob))
        waitJob.start()
    }

    private suspend fun notifySavedReply(turn: ChatTurn, pace:Boolean, staged:ChatReplyNotifications.Paced?) {
        savedReplyNotification(turn, isReadingChat, { ledger.deliveredMessageId(turn) },
            { id ->
                if(staged?.submitted==true){staged.finish(id);LocalResult.SUBMITTED}
                else if(pace)LocalResult.VISIBLE
                else ChatReplyNotifications.post(store, turn, id, isReadingChat)
            },
            { error -> Diagnostics.failure("chat.reply.notification.failed", error) })
    }

    private suspend fun restoreDelivery(turn:ChatTurn,reply:ReceivedChatReply,lease:ChatAttemptLease,lock:kotlinx.coroutines.sync.Mutex,st:AttemptState){
        lock.lock(lease);st.locked=true
        ReplyGate.enter(turn.friendId);st.gated=true
        val context=ledger.context(turn.id)
        val (config,configVersion,configs)=withContext(Dispatchers.IO){AppMutationGate.read{
            val all=vault.list()
            val found=all.find{it.id==turn.configId}?:return@read null
            Triple(found,vault.configVersion(turn.configId),all)
        }}?:throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        val route=ChatImageRoute(store,vault,client,turn,config,st.epoch){lease.isActive()}
        route.configSnapshot=configs
        val referencesStamp=if(reply.referencesStamp.startsWith("v3:"))reply.referencesStamp else
            processing.tx{db->ReferenceStamp.restore(processing,db,turn.friendId,reply.referencesStamp)}?:throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        // The completed reply was already saved locally: default-model switches or unrelated config edits
        // no longer invalidate slow playback / cold restore; data edits and this config's own edit/delete still do.
        fun receivedSourceValid():Boolean=
            AppMutationGate.dataEpoch()==st.epoch&&vault.configVersion(turn.configId)==configVersion&&
                config.matchesReceivedStamp(reply.configStamp)&&ledger.hasReceived(turn.id,turn.attempt)&&route.validReceived(store.readableDatabase,reply.images)&&
                companion.chatCurrent(store.readableDatabase,reply.companion)&&processing.referenceCurrent(turn.friendId,referencesStamp)
        fun current():Boolean{
            ChatPlaybackProbe.onCheck?.invoke(Thread.currentThread())
            return lease.isActive()&&receivedSourceValid()
        }
        if(!context.matchesStamp(reply.contextStamp)||!withContext(Dispatchers.IO){current()})throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        st.sourceValid=::receivedSourceValid
        st.current=::current
        st.settled.recordAccepted=reply.recordAccepted
        val tools=MemoryTools(processing,turn,context.input,ProcessingRepository.References(emptyList(),emptyList(),referencesStamp,reply.memory.at),active=::current)
        reply.research?.let{tools.researchJournal.restore(it)}
        val absorbedBefore=reply.absorbedBeforeIds.orEmpty().toSet()
        val activities=ledger.activities(turn.id).map{activity->
            if(activity.attempt==turn.attempt&&activity.id in absorbedBefore&&activity.before.isNotEmpty())activity.copy(before="") else activity
        }
        val body=reply.bubbles.joinToString("\n\n")
        st.sticker=reply.sticker
        val rawDecodedParts=reply.replyLayout?.let{OrderedChatReply.decode(body,it)}
        if(rawDecodedParts==null && (reply.sticker!=null || !reply.assistantQuotes.isNullOrEmpty()))
            error("stored_reply_layout_invalid")
        val hadPriorSticker=reply.sticker==null && rawDecodedParts?.any{it.sticker}==true
        val boundDecodedParts=rawDecodedParts?.mapIndexed{index,part->
            val quoteId=reply.assistantQuotes?.get(index)
            if(quoteId!=null)part.copy(quoteMessageId=quoteId) else part
        }
        val decodedParts=boundDecodedParts?.let{parts->
            if(hadPriorSticker)parts.filterNot{it.sticker} else parts
        }
        val useOrderedRestore=decodedParts!=null && (
            reply.sticker!=null ||
                !reply.assistantQuotes.isNullOrEmpty() ||
                hadPriorSticker ||
                decodedParts.any{!it.sticker && "\n\n" in it.text}
            )
        if(useOrderedRestore)
            st.delivery.restoreSticker(decodedParts,st.initialSpoken,if(hadPriorSticker)false else reply.stickerShown)
        else
            st.delivery.restoreFinal(reply.bubbles)
        val pace=displayReplies && config.streamReplies && (decodedParts==null || decodedParts.none{it.voice})
        if(pace && st.lastShownAt==null && st.delivery.visible>0 && st.delivery.visible<st.delivery.pacingSegments.size)
            st.lastShownAt=pacingClock()
        if(pace)previews=previews+(turn.friendId to ChatReplyPreview(turn.id,turn.attempt,text=body,reasoning=reply.reasoning,
            phase=ChatReplyPhase.REPLYING,tools=activities,bubbles=st.delivery.pacingSegments,visible=st.delivery.visible,
            lastShownAt=st.lastShownAt,
            sticker=st.sticker,stickerIndex=st.delivery.orderedParts?.indexOfFirst{it.sticker} ?: -1,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
        val transcript=finalTranscript(turn,st,pace,::current){ReferenceStamp.until(referencesStamp)}
        var committedReply:CommittedReply?=null
        val saved=ledger.finishWithMemory(turn.id,turn.attempt,transcript,lease,context.stamp,{db->
            route.commit(db,reply.images)
            val memorySaved=tools.commit(db,reply.memory,reply.recoveredWrites.orEmpty())
            companion.finishReply(db,turn,reply.companion)
            committedReply=finishDelivery(db, turn, reply, memorySaved)
        },reply.reasoning,reply.sticker,reply.replyLayout,configUnchanged=::current)
        if(!saved)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        st.settled.committed=true
        val committed=requireNotNull(committedReply)
        if(reply.imageGenIntent!=null){
            if(onImageGenChanged!=null)onImageGenChanged.invoke()
            else withContext(Dispatchers.IO){imageGenRuntime?.refresh()}
        }
        dispatchSavedReply(turn,reply,transcript,pace,st.notifications,st.owner,committed.messageId,context.input,committed.sourceRevision)
        changed()
    }
    // Complete both live and restored replies in the reply transaction. Memory writes must
    // link their staged receipts first so observers of COMPLETED always see the final result.
    private fun finishDelivery(db: SQLiteDatabase, turn: ChatTurn, reply: ReceivedChatReply, memorySaved: Boolean):CommittedReply? {
        OrderedChatReply.save(db, turn.id, reply.replyLayout)
        AssistantReplyQuotes.save(db, turn.id, reply.assistantQuotes.orEmpty())
        ContactSchedule.followup(db, turn, reply.followMinutes, AppServices.companionClock(), reply.companion.policyVersion)
        reply.absorbedBeforeIds.orEmpty().distinct().forEach{id->ChatToolJournal.clearBefore(db,turn.id,turn.attempt,id)}
        ChatToolJournal.settle(db, turn.id, turn.attempt, committed = true,
            recordSaved = reply.recordAccepted, memorySaved = memorySaved)
        return db.rawQuery("SELECT assistant_message_id,source_revision FROM chat_turns WHERE id=? AND attempt=?",
            arrayOf(turn.id,turn.attempt.toString())).use{if(it.moveToFirst()&&!it.isNull(0))CommittedReply(it.getLong(0),it.getLong(1))else null}
            ?.also{committed->
                HistoryReasoningIndex.record(db,turn.friendId,committed.messageId,reply.reasoning,reply.historyReasoningSpan,reply.historyReasoningOrigin.orEmpty())
                if(reply.imageGenIntent!=null){
                    val resolved=imageGenAccount?.resolveForRole(turn.friendId)
                    if(resolved!=null){
                        val binding=ImageGenPrefs.readRoleBinding(db,turn.friendId)
                        val activeId=ImageGenPrefs.effectiveSelectedServiceId(db)
                        val svc=ImageGenPrefs.readServices(db).firstOrNull{it.id==resolved.service.id}
                        if(binding.enabled&&activeId==resolved.service.id&&svc!=null&&svc.revision==resolved.service.revision&&svc.keyGen==resolved.service.keyGen){
                            ImageGenJobs.enqueueAwaitingConfirmInTx(db,turn,committed.sourceRevision,resolved,reply.imageGenIntent)
                        }
                    }
                }
            }
    }

    private class Settlement {
        var committed=false
        var recordAccepted=false
    }
    private data class CommittedReply(val messageId:Long,val sourceRevision:Long)
    /** What one attempt shares with its cleanup; allocated up front so the cancellation path allocates nothing new. */
    private class AttemptState {
        val wait=ReplyWait()
        var delaySeconds=0
        var batchFirst:Long?=null
        var current:()->Boolean={true}
        var sourceValid:()->Boolean={false}
        var turn:ChatTurn?=null
        var boundRecordStamp:String?=null
        var owner:ChatRequestOwner.Attempt?=null
        var serviceFailure:ChatFailure?=null
        val epoch=AppMutationGate.dataEpoch()
        val delivery=ReplyDelivery()
        var inflightVisible=0
        var pendingAck:ReplyAcknowledgement?=null
        val validationFailed=CompletableDeferred<Unit>()
        var invalidated=false
        var partialReasoning=""
        var initialSpoken=""
        var displaySave:Job?=null
        var lastShownAt:Long?=null
        var sticker:StickerSnapshot?=null
        var notifications:ChatReplyNotifications.Paced?=null
        @Volatile var hopShown=false
        var replacedByInput=false
        var keepSpoken=false
        var locked=false
        // A staged write is only a success once this turn really commits it; the record also
        // needs its own acceptance to survive the post-control re-validation.
        val settled=Settlement()
        var shownEmitted=false
        // A summary saved mid-reply would void this reply's snapshot; while this flag is set the summary's save waits.
        var gated=false
        var silentRetryGate=false
        val silentBuffer=StringBuilder()
        var lockedSilent:LockedSilentAnswer?=null
        var releasedSilent:LockedSilentAnswer?=null
        var silentLockedFinal=false
    }
    /** One panel record per attempt: the turn ends once, so the log must not contradict itself. */
    private fun shownOnce(st:AttemptState,friendId:String,turnId:String,attempt:Int,outcome:String,extra:Map<String,Any?> = emptyMap()){
        if(st.shownEmitted)return
        st.shownEmitted=true
        val key="$turnId:$attempt"
        val preview=previews[friendId]?.takeIf{it.turnId==turnId&&it.attempt==attempt}?:shownSnapshots.remove(key)
        val base=mapOf<String,Any?>("character" to friendId,"turn" to turnId,"attempt" to attempt,"outcome" to outcome,
            "breaks" to preview?.thinkingBreaks?.map{mapOf("at" to it.at,"tool" to it.toolId)}.orEmpty())
        // "partial" means the generation was cut short, not that persistence refused the reply.
        val incomplete=outcome in setOf("failure","cancelled","error","storage")
        Diagnostics.event("chat.reasoning.shown",base+Diagnostics.reasoning(preview?.reasoning.orEmpty(),incomplete=incomplete)+extra)
    }
    private suspend fun runAttempt(friendId:String,retryId:String?,lease:ChatAttemptLease,roleLock:kotlinx.coroutines.sync.Mutex,st:AttemptState){
        AttemptRun(friendId,retryId,lease,roleLock,st).run()
    }

    private inner class AttemptRun(
        private val friendId:String, private val retryId:String?, private val lease:ChatAttemptLease,
        private val roleLock:kotlinx.coroutines.sync.Mutex, private val st:AttemptState
    ) {
        private lateinit var current:ChatTurn
        private lateinit var credentials:Auth
        private lateinit var researchBinding:InlineResearchBinding
        private var turnStartRecallEpoch=0L
        private var turnStartWriteEpoch=0L
        private var batchFirst=0L
        private lateinit var imageRoute:ChatImageRoute
        private var tail=FollowupTail()
        private var nextReasoningCheckpoint:Long?=null
        private lateinit var originalInput:String
        private lateinit var queryCache:QueryEmbeddingCache
        private var scoresJob:Deferred<Map<String,Double>>?=null
        private lateinit var memoryScores:Map<String,Double>
        private var learningSemantic:Map<String,Double> = emptyMap()
        private var thoughtSemantic:Map<String,Double> = emptyMap()
        private lateinit var initialRules:MemoryRules
        private var stateBudget=0
        private lateinit var historyCache:RoleReplayCache
        private lateinit var companionState:CompanionSnapshot
        private var profile=""
        private var profileStamp=""
        private var executedControl:ExperienceProposal?=null
        private var interpretation=ExperienceProposal(interpretationUnknown=true)
        private lateinit var source:SourceRef
        private lateinit var roleState:RoleContext
        private var needsPlan=false
        private lateinit var planner:RolePlanner
        private var appraisalTime=0L
        private var contactZone:java.time.ZoneId=java.time.ZoneId.systemDefault()
        private var promptNow:java.time.Instant=java.time.Instant.now()
        private var promptZone:java.time.ZoneId=contactZone
        private lateinit var context:ChatLedger.Context
        private lateinit var prompts:RolePrompts
        private lateinit var rules:MemoryRules
        private lateinit var refs:ProcessingRepository.References
        private var interpretationRefs:List<PromptReference> = emptyList()
        private var contactScheduling=false
        private lateinit var voiceAccount:BreezeVoiceAccount
        private var priorSticker:Int?=null
        private var stickerOffer:StickerCandidates?=null
        private var followEnabled=false
        private val accountRecord=false
        private lateinit var tools:MemoryTools
        private var followMinutes=0
        private var imageGenResolved:ResolvedImageGen?=null
        private var pendingImageGenJob:ImageGenJob?=null
        private var pluginPlan:PluginTurnPlan?=null
        private var pluginDispatcher:PluginHopDispatcher?=null
        private fun enqueueImageGen(db:SQLiteDatabase,committedNow:CommittedReply?,intent:ImageGenIntent?) {
            val resolved=imageGenResolved?:return
            if(intent==null||committedNow==null)return
            val binding=ImageGenPrefs.readRoleBinding(db,friendId)
            val activeId=ImageGenPrefs.effectiveSelectedServiceId(db)
            val svc=ImageGenPrefs.readServices(db).firstOrNull{it.id==resolved.service.id}
            if(binding.enabled&&activeId==resolved.service.id&&
                svc!=null&&svc.revision==resolved.service.revision&&svc.keyGen==resolved.service.keyGen){
                pendingImageGenJob=ImageGenJobs.enqueueAwaitingConfirmInTx(db,current,committedNow.sourceRevision,resolved,intent)
            }
        }

        suspend fun run() {
            val ready=try{
                withContext(Dispatchers.IO){
                    coroutineScope {
                        if(!setup(this)){
                            scoresJob?.cancel()
                            return@coroutineScope null
                        }
                        loadContext()
                        preparePromptOrFail()
                    }
                }
            }finally{
                scoresJob?.cancel()
                scoresJob=null
            } ?: return
            val result=callModel(ready)
            when(result){
                is TextChatResult.Success->deliverSuccess(result)
                is TextChatResult.Failure->deliverFailure(result)
            }
            withContext(Dispatchers.Main.immediate){changed()}
        }

        private fun modelSourceValid()=imageRoute.sourceCurrent()&&AppMutationGate.dataEpoch()==st.epoch&&vault.configVersion(credentials.config.id)==credentials.configVersion
        private fun modelCurrent()=lease.isActive()&&modelSourceValid()
        private suspend fun replySnapshot(budget:Int=stateBudget,includeSoft:Boolean=true):CompanionSnapshot {
            val (snap,rc)=companion.snapshotWithRoleContext(friendId,source,originalInput,tokenBudget=budget,cache=historyCache,learningSemantic=learningSemantic,includeSoftImpressions=includeSoft)
            if(snap.roleProfile!=profile)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
            roleState=rc
            return snap
        }
        private suspend fun loadSyncedRoleAndSemantic(includeSoft:Boolean=true):CompanionSnapshot {
            repeat(2){
                val (rcEpoch,rc)=companion.roleContextWithEpoch(friendId,source,historyCache)
                val semanticOk=loadCompanionSemantic(rc,rcEpoch)
                if(!semanticOk)return@repeat
                val (snap,snapRc)=companion.snapshotWithRoleContext(friendId,source,originalInput,tokenBudget=stateBudget,cache=historyCache,learningSemantic=learningSemantic,includeSoftImpressions=includeSoft)
                if(snap.roleProfile!=profile)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                if(snap.epoch==rcEpoch){
                    roleState=snapRc
                    return snap
                }
            }
            throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        }
        private suspend fun loadCompanionSemantic(freshRoleState:RoleContext,expectedEpoch:Long):Boolean {
            val qText=originalInput.take(8000)
            val embedCred=runCatching{ModelAccess(vault).credential(ModelPurpose.EMBEDDING)}.getOrNull()
            val qVec=embedCred?.let{queryCache.peek(it.stamp,qText)}
            if(embedCred==null||qVec==null){
                learningSemantic=emptyMap();thoughtSemantic=emptyMap();return true
            }
            val spaceKey=embeddingSpaceKey(embedCred.config)
            val cached=processing.read{db->
                if(companion.stateEpoch(db,friendId)!=expectedEpoch)return@read null
                val thoughts=InnerEvents.view(db,friendId,InnerPurpose.CHAT,appraisalTime).thoughts
                val learnRows=freshRoleState.learning.filter{it.state!="paused"&&it.state!="faded"}
                CompanionSemanticVectors.scoreRole(db,friendId,spaceKey,qVec,learnRows,thoughts)
            }?:return false
            learningSemantic=cached.learning
            thoughtSemantic=cached.thoughts
            return true
        }

        private suspend fun setup(scope:CoroutineScope):Boolean {
        roleLock.lock(lease);st.locked=true
        ReplyGate.enter(friendId);st.gated=true
        currentCoroutineContext().ensureActive()
        val turn=st.turn?:run{withContext(Dispatchers.Main.immediate){notice("这一轮已有后续消息或正在处理，未重复发送。")};return false}
        current=turn
        val previousTools=ledger.activities(current.id)
        withContext(Dispatchers.Main.immediate){
            if(leases[friendId]===lease&&lease.isActive())previews=previews+(friendId to ChatReplyPreview(current.id,current.attempt,tools=previousTools,bubbles=st.delivery.bubbles,visible=st.delivery.visible,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
        }
        credentials=when(val outcome=auth(current.configId,st.boundRecordStamp)){
            is AuthOutcome.Ready->outcome.auth
            is AuthOutcome.Failed->{ledger.fail(current.id,current.attempt,outcome.failure);withContext(Dispatchers.Main.immediate){changed()};return false}
        }
        researchBinding=ResearchRuntime.bindInline(vault,credentials.config,credentials.key,
            st.boundRecordStamp ?: AppMutationGate.read { vault.recordStamp(credentials.config.id) })
        // Snapshot once per attempt: every MemoryTools instance in this turn shares the same revoke epochs.
        turnStartRecallEpoch=processing.recallRevokeEpoch()
        turnStartWriteEpoch=processing.writeRevokeEpoch()
        batchFirst=st.batchFirst?.takeIf{it>0} ?: store.preference(ReplyDelay.BATCH_PREFIX+current.id,"").toLongOrNull() ?: retryId?.let { store.preference(ReplyDelay.BATCH_PREFIX+it,"").toLongOrNull() } ?: current.userMessageId
        imageRoute=ChatImageRoute(store,vault,client,current,credentials.config,st.epoch,batchFirst){lease.isActive()}
        st.sourceValid=::modelSourceValid
        st.current=::modelCurrent
            originalInput=ledger.inputText(current.id)
            queryCache=QueryEmbeddingCache()
            memoryScores=emptyMap()
            scoresJob=scope.async(Dispatchers.IO) {
                vectors.scores(friendId,originalInput,queryCache){lease.isActive()&&modelSourceValid()}
            }
            initialRules=processing.memoryRules().first
            stateBudget=((credentials.config.contextTokens-credentials.config.outputTokens)*(if(initialRules.adaptiveContext)0.35 else 1.0)).toInt().coerceAtLeast(0)
            historyCache=RoleReplayCache()
            companionState=companion.snapshot(friendId,originalInput,tokenBudget=stateBudget,cache=historyCache)
            profile=companionState.roleProfile
            profileStamp=RoleConsistency.appraisalStamp(profile)
            val cached=companion.cached(current)
            executedControl=cached?.takeIf{it.controlChecked&&it.control!="none"}
            interpretation=cached?.takeUnless{it.interpretationUnknown||it.controlChecked}?:ExperienceProposal(interpretationUnknown=true)
            source=companion.sourceFor(current)
            roleState=companion.roleContext(friendId,source,historyCache,learningOnly=true)
            val reusable=interpretation.understanding?.takeIf{flow->interpretation.appraisalProfileStamp==profileStamp&&roleState.entries.any{it.source==source&&it.flow==flow}}
            needsPlan=interpretation.control=="none"&&!interpretation.controlChecked&&reusable==null
            if(needsPlan)interpretation=interpretation.copy(understanding=null)
            planner=RolePlanner(imageRoute)
            appraisalTime=AppServices.companionClock()
            if(executedControl==null&&!interpretation.interpretationUnknown&&!companion.accept(current,interpretation,companionState,::modelCurrent)){ledger.fail(current.id,current.attempt,ChatFailure.SOURCE_CHANGED);withContext(Dispatchers.Main.immediate){changed()};return false}
            return true
        }

        private suspend fun loadContext() {
            withContext(Dispatchers.Main.immediate){settled()}
            processing.maintainCore(friendId)
            var ctx=ledger.context(current.id)
            var pr=RolePromptStore.decode(ctx.rawPrompts)
            var rl=processing.memoryRules().first
            voiceAccount=BreezeVoiceAccount(store.applicationContext)
            // A retry continues the same assistant message. A sticker already displayed
            // belongs to that prefix and occupies this message's single attachment slot.
            priorSticker = current.assistantMessageId?.let { store.message(it) }
                ?.takeIf { !it.deleted && it.sticker != null }?.stickerPosition
            stickerOffer=if (priorSticker == null) withContext(Dispatchers.IO){StickerCandidates.load(store)} else null
            imageGenResolved=withContext(Dispatchers.IO){imageGenAccount?.resolveForRole(friendId)}
            val builtInNames=buildSet{
                if(imageGenResolved!=null)add(ImageGenJobs.TOOL_NAME)
                if(stickerOffer!=null)add(SendSticker.NAME)
                if(voiceAccount.eligibility(friendId).target!=null)add(OrderedChatReply.TOOL_NAME)
                if(rl.proactiveRecall)add("agent_recall_search")
                if(rl.immediateWrite)add("agent_memory_update")
            }
            val burstText=CompanionPrompt.trailingUserBurstText(ctx.recent,ctx.input,if(ctx.inputCreated>0L)ctx.inputCreated else appraisalTime,promptZone)
            val frozenPlugin=runCatching{
                withContext(Dispatchers.IO){
                    PluginTurnPlan.freeze(store.applicationContext,store,friendId,burstText,builtInNames)
                }
            }.getOrNull()
            pluginPlan=frozenPlugin
            pluginDispatcher=frozenPlugin?.let{plan->
                val dataBridge=PluginDataBridge(SqlitePluginDataSource(store))
                val llmProxy=PluginLlmProxy(plan.registry,VaultPluginLlmCredentialProvider(vault,plan.registry))
                val exec=PluginHeadlessRunner(store.applicationContext,plan.rootDir,plan.vault,dataBridge=dataBridge,llmProxy=llmProxy,mode=PluginRunMode.TOOL)
                val gate=PluginHttpGate(hasLocalNetworkPermission={
                    if(android.os.Build.VERSION.SDK_INT>=37)
                        androidx.core.content.ContextCompat.checkSelfPermission(store.applicationContext,"android.permission.ACCESS_LOCAL_NETWORK")==android.content.pm.PackageManager.PERMISSION_GRANTED
                    else true
                })
                PluginHopDispatcher(plan,exec,gate,PluginMcpClient(gate))
            }
            memoryScores=scoresJob?.await().orEmpty()
            scoresJob=null
            var rf=processing.references(friendId,ctx.input,current.userMessageId,memoryScores)
            companionState=loadSyncedRoleAndSemantic(includeSoft=true)
            context=ctx;prompts=pr;rules=rl;refs=rf
        interpretationRefs=interpretation.understanding?.let{flow->listOf(PromptReference("本轮角色选择",buildString{
                flow.appraisal?.let{append("当时的理解：${it.meaning}；")}
                flow.judgment?.let{append("你的判断：${it.position}（${when(it.kind){"evidence_based"->"有依据";"inference"->"仍是推测";else->"还不确定"}}）；")}
                if(flow.feelings.isNotEmpty())append("你当时的感受：${flow.feelings.joinToString{ExperiencePresentation.emotion(it.kind)+"，因为"+it.reason}}；")
                flow.goal?.let{append("你想做的是：${it.description}；")}
                flow.selectedChoice()?.let{append("选择这样回应，是因为${it.reason}。\n")}
                append("按已选回应自然表达，忠于原话及仍有效的依据，不扩大工具权限。")
                flow.selectedChoice()?.let{append("回应方式：${it.action}")}
            },true))}.orEmpty()
        contactScheduling=companionState.policy=="enabled"
            followEnabled=contactScheduling && processing.read{ContactSchedule.setting(it,ContactSchedule.FOLLOW,1)!=0}
        }

    private suspend fun resetPreview(){
            if(!withContext(Dispatchers.IO){modelCurrent()})return
            withContext(Dispatchers.Main.immediate){
                if(leases[friendId]===lease&&lease.isActive()&&AppMutationGate.dataEpoch()==st.epoch){
                    st.displaySave?.join()
                    if(leases[friendId]!==lease||!lease.isActive()||AppMutationGate.dataEpoch()!=st.epoch)return@withContext
                    // Thinking is truncated by a tool call, never wiped: keep what she already thought
                    // (and the receipts inserted into it) so the next round continues the same thought.
                    val old=previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}
                    if(st.silentRetryGate&&st.lockedSilent!=null){
                        val locked=st.lockedSilent
                        // Wait for an in-flight acknowledgement and freeze the counts only on the
                        // first transition away from the response that produced the lock. Retry hops
                        // never overwrite the already shown prefix with their own empty state.
                        if(locked!=null&&locked.sourceGen==st.delivery.responseGen){
                            val confirmed=st.delivery.responseShown
                            val prior=(st.delivery.visible-confirmed).coerceAtLeast(0)
                            st.lockedSilent=locked.copy(priorConfirmed=prior,confirmed=confirmed)
                        }
                        st.silentBuffer.setLength(0)
                    }
                    st.delivery.nextResponse()
                    st.hopShown=false
                    st.inflightVisible=st.delivery.visible
                    previews=previews+(friendId to ChatReplyPreview(current.id,current.attempt,tools=old?.tools.orEmpty(),reasoning=old?.reasoning.orEmpty(),thinkingBreaks=old?.thinkingBreaks.orEmpty(),bubbles=st.delivery.bubbles,visible=old?.visible?:0,lastShownAt=old?.lastShownAt,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
                }
            }
        }
    private suspend fun receive(event:TextStreamEvent,decoder:ChatDisplayDecoder?=null,plainText:Boolean=false,offer:StickerCandidates?=null){
            if(!withContext(Dispatchers.IO){modelCurrent()})return
            val reasoningCheckpoint=withContext(Dispatchers.Main.immediate){
                if(leases[friendId]!==lease||!lease.isActive()||AppMutationGate.dataEpoch()!=st.epoch)return@withContext null
                val old=previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}?:return@withContext null
                val next=when(event){
                    is TextStreamEvent.Reasoning->old.copy(reasoning=old.reasoning+event.text,phase=ChatReplyPhase.THINKING)
                    is TextStreamEvent.Content->{
                        val part=if(plainText)event.text else tail.append(decoder?.append(event.text).orEmpty())
                        if(st.silentRetryGate){
                            if(part.isNotEmpty())st.silentBuffer.append(part)
                            return@withContext null
                        }
                        if(part.isEmpty())old else old.copy(text=old.text+part,phase=ChatReplyPhase.REPLYING)
                    }
                }
                st.delivery.update(StickerBracketFallback.streamingPrefix(next.text,offer,context.friend.name))
                previews=previews+(friendId to next.copy(bubbles=st.delivery.bubbles,visible=old.visible,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
                if(event is TextStreamEvent.Reasoning && event.text.isNotEmpty()){
                    st.partialReasoning=next.reasoning
                    val now=android.os.SystemClock.elapsedRealtime()
                    val due=nextReasoningCheckpoint
                    if(due==null || now>=due){
                        nextReasoningCheckpoint=now+1500
                        if(due!=null)return@withContext next.reasoning
                    }
                }
                null
            }
            if(reasoningCheckpoint!=null)ledger.checkpointReasoning(current,reasoningCheckpoint)
        }
    private suspend fun showTool(item:ChatToolActivity){
            if(!withContext(Dispatchers.IO){modelCurrent()})return
            // Remember the thinking offset this receipt first appeared at. The stored reply keeps
            // the same accumulated thinking, so a reopened message can put the receipt back in place.
            val placed=withContext(Dispatchers.Main.immediate){
                if(leases[friendId]!==lease||!lease.isActive()||AppMutationGate.dataEpoch()!=st.epoch)item else{
                    val old=previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}
                    val at=old?.thinkingBreaks?.firstOrNull{it.toolId==item.id}?.at
                        ?:old?.tools?.firstOrNull{it.id==item.id}?.reasoningAt
                        ?:old?.reasoning?.length?:0
                    item.copy(reasoningAt=at,reasoningKnown=true)
                }
            }
            if(!ledger.recordActivity(current.id,current.attempt,placed))return
            if(!withContext(Dispatchers.IO){modelCurrent()})return
            val updated=withContext(Dispatchers.Main.immediate){
                if(leases[friendId]===lease&&lease.isActive()&&AppMutationGate.dataEpoch()==st.epoch){
                    val old=previews[friendId]?:ChatReplyPreview(current.id,current.attempt)
                    val items=old.tools.toMutableList();val index=items.indexOfFirst{it.id==placed.id}
                    val inserted=index<0
                    if(inserted)items+=placed else items[index]=placed
                    // The receipt is cut into the thinking stream at the point the tool was called;
                    // later reasoning keeps appending after it.
                    val breaks=if(inserted)old.thinkingBreaks+ChatThinkingBreak(placed.reasoningAt,placed.id)else old.thinkingBreaks
                    previews=previews+(friendId to old.copy(text="",tools=items,thinkingBreaks=breaks,phase=ChatReplyPhase.REQUESTING,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
                    true
                }else false
            }
            if(updated)withContext(Dispatchers.Main.immediate){changed()}
        }
    private suspend fun lockSilentWriteRetry(cleanedText:String,rawText:String){
            st.displaySave?.join()
            val valid=withContext(Dispatchers.IO){modelCurrent()&&st.sourceValid()}
            withContext(Dispatchers.Main.immediate){
                if(st.invalidated||st.validationFailed.isCompleted||!lease.isActive()||!valid||AppMutationGate.dataEpoch()!=st.epoch)
                    throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                val confirmed=st.delivery.responseShown
                val prior=(st.delivery.visible-confirmed).coerceAtLeast(0)
                st.lockedSilent=LockedSilentAnswer(prior,confirmed,cleanedText,rawText,st.delivery.responseGen)
                st.releasedSilent=null
                st.silentRetryGate=true
                st.silentBuffer.setLength(0)
            }
        }
    private suspend fun finalizeSilentWriteRetry(){
            val valid=withContext(Dispatchers.IO){modelCurrent()}
            withContext(Dispatchers.Main.immediate){
                if(st.invalidated||st.validationFailed.isCompleted||!lease.isActive()||!valid||AppMutationGate.dataEpoch()!=st.epoch)
                    throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                st.silentRetryGate=false
                st.silentBuffer.setLength(0)
                st.silentLockedFinal=true
            }
        }
    private suspend fun releaseSilentWriteRetry(flush:Boolean,plainFinal:Boolean=false){
            val valid=if(flush&&!plainFinal)withContext(Dispatchers.IO){modelCurrent()} else false
            withContext(Dispatchers.Main.immediate){
                st.silentRetryGate=false
                val locked=st.lockedSilent
                st.lockedSilent=null
                st.silentLockedFinal=false
                if(plainFinal&&locked!=null){
                    // A plain no-tool answer repeats the already shown prefix; keep the frozen
                    // counts and let final delivery strip that exact prefix once.
                    st.releasedSilent=locked
                    st.silentBuffer.setLength(0)
                    return@withContext
                }
                val buffered=if(flush)st.silentBuffer.toString() else ""
                st.silentBuffer.setLength(0)
                if(buffered.isNotEmpty()&&leases[friendId]===lease&&lease.isActive()&&valid&&AppMutationGate.dataEpoch()==st.epoch){
                    val old=previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}
                    if(old!=null){
                        val next=old.copy(text=old.text+buffered,phase=ChatReplyPhase.REPLYING)
                        st.delivery.update(StickerBracketFallback.streamingPrefix(next.text,stickerOffer,context.friend.name))
                        previews=previews+(friendId to next.copy(bubbles=st.delivery.bubbles,visible=old.visible,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
                    }
                }
            }
        }
    private fun toolRunner()=MemoryTools(processing,current,context.input,refs,researchTargets={ResearchRuntime.targets(store)},research={ query,target,plan -> ResearchRuntime.inline(store,vault,current,context.input,query,target,plan,researchBinding){modelCurrent() && lease.isActive()} },memoryVectors=vectors,queryCache=queryCache,relationEnabled=needsPlan&&accountRecord,contactChanged={settled()},contactTime=appraisalTime,contactZone=contactZone,contactScheduling=contactScheduling,contactPolicyVersion=companionState.policyVersion,stickerOffer=stickerOffer,voiceEligibility={voiceAccount.eligibility(friendId)},startRecallRevokeEpoch=turnStartRecallEpoch,startWriteRevokeEpoch=turnStartWriteEpoch,voiceDirector={voiceAccount.voiceDirector(friendId)},hopShown={
            withContext(Dispatchers.Main.immediate){
                val confirmed=st.hopShown||st.delivery.responseShown>0||(st.delivery.orderedParts==null&&st.inflightVisible>st.delivery.visible)
                if(confirmed){
                    ChatReplyTestProbe.onHopShown?.invoke(true)
                    true
                }else{
                    // Atomically withdraw the never-confirmed preview before Step 1 can start, so a late
                    // acknowledge cannot promote the abandoned draft into the permanent spoken prefix.
                    st.delivery.nextResponse()
                    st.hopShown=false
                    st.inflightVisible=st.delivery.visible
                    if(leases[friendId]===lease){
                        previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}?.let{preview->
                            previews=previews+(friendId to preview.copy(text="",bubbles=st.delivery.bubbles,visible=st.delivery.visible,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
                        }
                    }
                    ChatReplyTestProbe.onHopShownMiss?.invoke()
                    ChatReplyTestProbe.onHopShown?.invoke(false)
                    false
                }
            }
        },onSilentWriteLocked={cleaned,raw->lockSilentWriteRetry(cleaned,raw)},onSilentWriteFinal={finalizeSilentWriteRetry()},onSilentWriteReleased={flush,plainFinal->releaseSilentWriteRetry(flush,plainFinal)},imageGenOffered=imageGenResolved!=null,pluginDispatcher=pluginDispatcher,liveStickerOffer={if(priorSticker==null)StickerCandidates.load(store) else null}){modelCurrent()&&companion.chatCurrent(store.readableDatabase,companionState)&&processing.referenceCurrent(friendId,refs.stamp)}
    private fun controlReferences()=listOfNotNull(ControlPresentation.reference(executedControl))+(if(executedControl==null)interpretationRefs else emptyList())
    private fun references():List<PromptReference>{
            // The template tone is a proactive style; a reply must not be steered by it.
            val replyRefs=CompanionPrompt.replyReferences(companionState.references)
            val companionRefs=if(needsPlan)replyRefs.filter{it.mandatory}else if(rules.adaptiveContext)replyRefs
                else companionState.replyPrompt.takeIf{it.isNotBlank()}?.let{listOf(PromptReference("可撤回的经历与状态",it,true,remembers=companionState.hasExperiences))}.orEmpty()
            val continuation=if(st.initialSpoken.isBlank())emptyList()else listOf(PromptReference("已经说过的话",
                if(CompanionRepository.aiAllowed(store.readableDatabase,friendId,current.userMessageId))"下面是你已经发出的原话。接着说，不要从头重复，也不要再发一遍：\n${st.initialSpoken}"else "前面已经发出过回复，相关内容已停止使用。只接着确认结果，不重复先前内容。",true))
            val values=refs.valid+companionRefs+continuation+controlReferences()
            val used=interpretation.understanding?.dependencies.orEmpty().map{it.source}.filter{it.turnId!=current.userMessageId}.toSet()
            // Evidence selected during appraisal must remain available to the reply, even after summarizing.
            return if(rules.adaptiveContext)values.map{if(it.sources.any{r->r in used})it.copy(mandatory=true)else it}else values
        }
    private fun toolReserve()=toolRunner().reservedTokens()
    private fun jointReserve()=if(needsPlan)planner.replyFixedTokens(interpretation,roleState,appraisalTime,rules.proactiveRecall,accountRecord,context.persona) else 0
    private fun withFollowGuide(request:TextChatRequest)=CompanionPrompt.withFollowGuide(request,followEnabled)
    private suspend fun attemptBuild(recent:List<Message>,includeSoft:Boolean=true,refsOverride:List<PromptReference> = references()):PromptBuild {
                val base=CompanionPrompt.build(context.friend,prompts,recent,context.input,refsOverride,refs.pending,now=promptNow,zone=promptZone,capacity=credentials.config.contextTokens,outputLimit=credentials.config.outputTokens,recentLimit=rules.recentRounds,relatedLimit=rules.relatedCount,persona=context.persona,openingEligible=context.openingEligible,inputImage=context.image,inputSticker=context.sticker,quote=context.quote,recentQuotes=context.recentQuotes,currentMessageId=current.userMessageId,adaptive=rules.adaptiveContext,toolReserve=jointReserve()+if(rules.adaptiveContext)toolReserve()else 0,recentVoiceNotes=context.recentVoiceNotes,orphanAssistantIds=context.orphanAssistantIds,pendingIds=refs.pendingIds,stickerOffer=stickerOffer,assistantImageDescs=context.assistantImageDescs,thinkingActive=ThinkingFields.isThinkingActive(credentials.config),inputCreated=context.inputCreated)
                val prepared=if(needsPlan&&base is PromptBuild.Ready)planner.prepareReply(base,credentials.config,originalInput,interpretation,roleState,appraisalTime,rules.proactiveRecall,emptyMap(),toolReserve(),accountRecord,context.persona,rules.adaptiveContext,learningSemantic=learningSemantic,includeSoftImpressions=includeSoft)else base
                if(prepared is PromptBuild.Ready&&toolRunner().initialCapacityFailure(credentials.config,withFollowGuide(prepared.request))!=null){
                    return PromptBuild.Blocked(if(prepared.summaryCanShrink)ChatFailure.CONTEXT_NEEDS_MEMORY else ChatFailure.CONTEXT_CAPACITY)
                }
        return prepared
    }
    private suspend fun attemptBuildWithEviction(recent:List<Message>):PromptBuild {
        val allRefs=references()
        val first=attemptBuild(recent,includeSoft=true,refsOverride=allRefs)
        if(first is PromptBuild.Ready)return first
        val noSoftRefs=allRefs.filterNot{it.label==SOFT_IMPRESSION_LABEL}
        val second=if(needsPlan||noSoftRefs.size<allRefs.size) attemptBuild(recent,includeSoft=false,refsOverride=noSoftRefs) else first
        if(second is PromptBuild.Ready)return second
        val coreOnly=noSoftRefs.filter{it.mandatory||it.stableCore}
        return if(coreOnly.size<noSoftRefs.size) attemptBuild(recent,includeSoft=false,refsOverride=coreOnly) else second
    }
    private suspend fun buildPrompt():PromptBuild {
        if(CompanionPrompt.profile(context.friend,prompts,context.persona)!=profile)throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
        var activeRecent=context.recent
        var prepared=attemptBuildWithEviction(activeRecent)
            while(prepared is PromptBuild.Blocked&&prepared.reason==ChatFailure.CONTEXT_CAPACITY){
                val firstUserIdx=activeRecent.indexOfFirst{it.mine&&(it.text.isNotBlank()||it.image!=null||it.sticker!=null)}
                val orphanIndex=activeRecent.withIndex().firstOrNull{(index,m)->
                    !m.mine&&(m.text.isNotBlank()||m.image!=null||m.sticker!=null)&&(m.id in context.orphanAssistantIds||firstUserIdx<0||index<firstUserIdx)
                }?.index?:break
                activeRecent=activeRecent.toMutableList().also{it.removeAt(orphanIndex)}
                prepared=attemptBuildWithEviction(activeRecent)
            }
            if(prepared !is PromptBuild.Ready)return prepared
            val checker=toolRunner()
            // Strict post-history order: dynMem -> dynCand -> worldBook -> notes -> inner -> tailSlot -> userBurst.
            // Critical-capacity eviction yields worldBook first, then inner thoughts.
            val worldBooks=processing.read{db->WorldBookStore.linkedBooks(db,friendId)}
            val innerQuery=CompanionPrompt.trailingUserBurstText(activeRecent,context.input,if(context.inputCreated>0L)context.inputCreated else promptNow.toEpochMilli(),promptZone)
            val candidates=InnerEvents.chatReferences(companion.innerWorld(friendId,InnerPurpose.CHAT),innerQuery,appraisalTime,thoughtSemantic)
            val withBooks=if(worldBooks.isEmpty()) prepared else {
                val wbReq=WorldBookEngine.fitIntoRequest(
                    prepared.request,worldBooks,context.input,activeRecent,context.friend.name,context.persona,
                    credentials.config.contextTokens,credentials.config.outputTokens,
                    toolReserve=if(rules.adaptiveContext)toolReserve()else 0,
                    adaptive=rules.adaptiveContext,
                )
                val finalWb=if(wbReq!==prepared.request && !checker.fitsStrictly(credentials.config,withFollowGuide(wbReq))) prepared.request else wbReq
                prepared.copy(request=finalWb,estimatedInputTokens=if(finalWb===prepared.request)prepared.estimatedInputTokens else finalWb.messages.sumOf{ConservativeTokens.tokens(it.content)+8})
            }
            var (ready,used)=CompanionPrompt.withInnerReferences(withBooks,candidates,fits={request->
                checker.fitsStrictly(credentials.config,withFollowGuide(request))
            },now=appraisalTime)
            if(withBooks.request!==prepared.request && used.size<candidates.size){
                val (noWbReady,noWbUsed)=CompanionPrompt.withInnerReferences(prepared,candidates,fits={request->
                    checker.fitsStrictly(credentials.config,withFollowGuide(request))
                },now=appraisalTime)
                if(noWbUsed.size>used.size){ready=noWbReady;used=noWbUsed}
            }
            val pluginText=pluginPlan?.contextText.orEmpty()
            if(pluginText.isNotBlank()){
                val withPlugin=CompanionPrompt.withPluginContext(ready,pluginText)
                if(checker.fitsStrictly(credentials.config,withFollowGuide(withPlugin.request))){
                    ready=withPlugin
                }
            }
            companionState=companionState.copy(innerVersions=used)
            if(rules.adaptiveContext)processing.recordReferences(friendId,current.userMessageId,ready.selectedReferences.mapNotNull{it.memoryId.ifBlank{null}}.filter{it in refs.freshMemoryIds})
            return ready
    }
    private suspend fun fitExperiences(refreshAdaptive:Boolean=false){
            if(needsPlan)return
            if(rules.adaptiveContext){if(refreshAdaptive)companionState=replySnapshot();return}
            val base=CompanionPrompt.build(context.friend,prompts,context.recent,context.input,refs.valid+controlReferences(),refs.pending,now=promptNow,zone=promptZone,capacity=credentials.config.contextTokens,outputLimit=credentials.config.outputTokens,recentLimit=rules.recentRounds,relatedLimit=rules.relatedCount,persona=context.persona,openingEligible=context.openingEligible,inputImage=context.image,inputSticker=context.sticker,quote=context.quote,recentQuotes=context.recentQuotes,currentMessageId=current.userMessageId,recentVoiceNotes=context.recentVoiceNotes,orphanAssistantIds=context.orphanAssistantIds,pendingIds=refs.pendingIds,stickerOffer=stickerOffer,assistantImageDescs=context.assistantImageDescs,thinkingActive=ThinkingFields.isThinkingActive(credentials.config),inputCreated=context.inputCreated)
            val empty=replySnapshot(0)
            val emptyCost=if(empty.replyPrompt.isBlank())0 else ConservativeTokens.tokens(empty.replyPrompt)+8
            val available=if(base is PromptBuild.Ready)stateBudget-base.request.messages.sumOf{ConservativeTokens.tokens(it.content)+8}-emptyCost else 0
            companionState=replySnapshot(available.coerceAtLeast(0))
        }
    private suspend fun preparePromptOrFail():PromptBuild.Ready? {
        promptNow=java.time.Instant.ofEpochMilli(AppServices.companionClock());promptZone=contactZone
        fitExperiences(refreshAdaptive=false)
        var built=buildPrompt()
        Diagnostics.event("prompt.assembled",mapOf("character" to friendId,"turn" to current.id,"recent_rounds" to context.recent.size,"reference_count" to refs.valid.size,"pending_count" to refs.pending.size,"result" to built.javaClass.simpleName))
        if(built is PromptBuild.Blocked){
            val fixedOnly=CompanionPrompt.build(context.friend,prompts,emptyList(),context.input,refs.valid.filter{it.mandatory},now=promptNow,zone=promptZone,capacity=credentials.config.contextTokens,outputLimit=credentials.config.outputTokens,persona=context.persona,openingEligible=context.openingEligible,inputImage=context.image,inputSticker=context.sticker,quote=context.quote,recentQuotes=context.recentQuotes,currentMessageId=current.userMessageId,thinkingActive=ThinkingFields.isThinkingActive(credentials.config),inputCreated=context.inputCreated)
            if(fixedOnly is PromptBuild.Blocked&&processing.coreBudget(friendId).overGoal){ledger.fail(current.id,current.attempt,ChatFailure.CORE_CAPACITY);withContext(Dispatchers.Main.immediate){changed()};return null}
        }
        // 本次等待共享一个 300 秒单调截止，避免等后台与再总结两层各等 300 秒叠成 600 秒。
        val waitDeadlineNs=System.nanoTime()+300_000L*1_000_000L
        while(built.waitsForSummary()&&context.recent.isNotEmpty()){
            val fixed=CompanionPrompt.build(context.friend,prompts,emptyList(),context.input,references().filter{it.mandatory},now=promptNow,zone=promptZone,capacity=credentials.config.contextTokens,outputLimit=credentials.config.outputTokens,persona=context.persona,openingEligible=context.openingEligible,inputImage=context.image,inputSticker=context.sticker,quote=context.quote,recentQuotes=context.recentQuotes,currentMessageId=current.userMessageId,thinkingActive=ThinkingFields.isThinkingActive(credentials.config),inputCreated=context.inputCreated)
            val available=AdaptiveContext.inputLimit(credentials.config.contextTokens,credentials.config.outputTokens,toolReserve()+jointReserve())-((fixed as? PromptBuild.Ready)?.estimatedInputTokens?:credentials.config.contextTokens)
            // This turn itself waits for the summary here, so it must not hold the summary's save back.
            ReplyGate.leave(friendId);st.gated=false
            suspend fun refresh(){
                promptNow=java.time.Instant.ofEpochMilli(AppServices.companionClock());promptZone=contactZone
                stickerOffer=if(priorSticker==null)withContext(Dispatchers.IO){StickerCandidates.load(store)} else null
                context=ledger.context(current.id);prompts=RolePromptStore.decode(context.rawPrompts);rules=processing.memoryRules().first
                refs=processing.references(friendId,context.input,current.userMessageId,memoryScores);roleState=companion.roleContext(friendId,source,historyCache,learningOnly=true);fitExperiences(refreshAdaptive=true);built=buildPrompt()
            }
            // 与后台总结共享同一个 300 秒单调截止：等锁、重算、再总结都在同一预算内，超时直接按 SUMMARY_TIMEOUT 失败。
            val waitRemainingMs=((waitDeadlineNs-System.nanoTime())/1_000_000L).coerceAtLeast(0L)
            if(waitRemainingMs<=0L){ledger.fail(current.id,current.attempt,ChatFailure.MEMORY_FAILED);withContext(Dispatchers.Main.immediate){changed()};return null}
            val waitedBackground=friendId in store.memorySummary.roles.value
            if(waitedBackground){
                val idle=withTimeoutOrNull(waitRemainingMs){store.memorySummary.roles.first{friendId !in it};true}
                if(idle!=true){ledger.fail(current.id,current.attempt,ChatFailure.MEMORY_FAILED);withContext(Dispatchers.Main.immediate){changed()};return null}
            }
            refresh()
            if(waitedBackground&&!built.waitsForSummary()){
                ReplyGate.enter(friendId);st.gated=true
                continue
            }
            val beforeEnsure=context.recent.map{it.id}
            val ensureRemainingMs=((waitDeadlineNs-System.nanoTime())/1_000_000L).coerceAtLeast(0L)
            if(ensureRemainingMs<=0L){ledger.fail(current.id,current.attempt,ChatFailure.MEMORY_FAILED);withContext(Dispatchers.Main.immediate){changed()};return null}
            val manuallyStoppedSummary = retryId != null && MemoryBatchRepository(processing).summaryStatus(friendId).paused
            val run=awaitMemoryCapacity(friendId,store.memorySummary,timeoutMillis=ensureRemainingMs){
                withTimeoutOrNull(ensureRemainingMs){memory.ensureRoom(friendId,context.input,forceOne=rules.adaptiveContext,manualRetry=retryId!=null&&!manuallyStoppedSummary,historyBudget=if(rules.adaptiveContext)available else null)}?:ProcessingRun(false,"SUMMARY_TIMEOUT")
            }
            if(!run.success){ledger.fail(current.id,current.attempt,memoryFailureFor(run.code));withContext(Dispatchers.Main.immediate){changed()};return null}
            ReplyGate.enter(friendId);st.gated=true
            refresh()
            if(context.recent.map{it.id}==beforeEnsure){ledger.fail(current.id,current.attempt,ChatFailure.MEMORY_CAPACITY);withContext(Dispatchers.Main.immediate){changed()};return null}
        }
        (built as? PromptBuild.Blocked)?.let{ledger.fail(current.id,current.attempt,it.reason);withContext(Dispatchers.Main.immediate){changed()};return null}
        return built as? PromptBuild.Ready
    }
    private suspend fun callModel(built:PromptBuild.Ready):TextChatResult=withContext(Dispatchers.IO) {
        tools=toolRunner()
        followMinutes=0
        val result=run {
            // Plain reply branch: the preview and the stored body go through the same decoder,
            // so an old JSON envelope can never be shown as its reply and saved as the whole shell.
            var decoder=ChatDisplayDecoder()
            val raw=tools.run(credentials.config,credentials.key,built.request.let{req->withFollowGuide(req).copy(conversationId=ProviderRequestMetadata.conversation(friendId))},imageRoute,
                onResponseStart={tail=FollowupTail();decoder=ChatDisplayDecoder();resetPreview()},onEvent=if(credentials.config.streamReplies) { event -> receive(event,decoder,offer=stickerOffer) } else null,onToolActivity={showTool(it)})
            if(raw is TextChatResult.Success){
                val ordered=tools.orderedReply
                val recovered=tools.recoveredWriteLead
                val (text,minutes)=when{
                    ordered!=null && tools.selectedSticker==null -> raw.text to null
                    recovered!=null -> recovered
                    else -> FollowupTail.read(ChatDisplayDecoder().append(raw.text))
                }
                if(followEnabled)followMinutes=ordered?.followMinutes ?: minutes ?: 0
                // 查完资料后角色自己就要开口：没有可以显示的字仍然是空回复。
                if(tools.selectedSticker==null && (text.isBlank()||text.length>16000))
                    TextChatResult.Failure(ChatFailure.REPLY_TEXT_INVALID)
                else raw.copy(text=text)
            }else raw
        }
        interpretation=executedControl?:interpretation
        currentCoroutineContext().ensureActive()
        modelStatus.recordCall(credentials.config.id,"聊天",result is TextChatResult.Success,(result as? TextChatResult.Failure)?.reason?.display.orEmpty())
        result
    }
    private suspend fun deliverSuccess(result:TextChatResult.Success) {
                val speaker=context.friend.name
                val deliveryText=StickerBracketFallback.stripLegacyHistoryStickerLines(result.text,speaker).first
                var selectedSticker=tools.selectedSticker
                var ordered=tools.orderedReply?.parts
                var fromFallback=false
                var fallbackStripped=0
                var sameResponseSpoken=emptyList<String>()
                if(selectedSticker!=null){
                    val (cleanedSpoken,strippedSpoken)=StickerBracketFallback.stripBubbles(result.text,stickerOffer,speaker)
                    sameResponseSpoken=cleanedSpoken
                    var strippedOrdered=0
                    if(ordered!=null){
                        val (cleanedOrdered,count)=StickerBracketFallback.stripOrdered(ordered,stickerOffer,speaker)
                        ordered=cleanedOrdered
                        strippedOrdered=count
                    }
                    val stripped=strippedSpoken+strippedOrdered
                    if(stripped>0)Diagnostics.event("sticker.bracket_fallback",mapOf("character" to friendId,"turn" to current.id,"attempt" to current.attempt,"mode" to "strip_extra","stripped" to stripped))
                }else if(ordered==null && tools.stickerFallbackAllowed && tools.isStickerOfferActive && stickerOffer!=null){
                    val fallback=StickerBracketFallback.parse(result.text,stickerOffer,speaker)
                    val resolved=fallback?.let{withContext(Dispatchers.IO){Stickers.resolve(store,current,it.entry)}}
                    if(fallback!=null && resolved!=null){
                        selectedSticker=resolved
                        ordered=fallback.parts
                        fromFallback=true
                        fallbackStripped=fallback.strippedExtras
                    }
                }else if(ordered!=null){
                    val (cleanedOrdered,count)=StickerBracketFallback.stripOrdered(ordered,null,speaker)
                    ordered=cleanedOrdered
                    if(count>0)Diagnostics.event("sticker.bracket_fallback",mapOf("character" to friendId,"turn" to current.id,"attempt" to current.attempt,"mode" to "strip_legacy","stripped" to count))
                }
                if(selectedSticker==null && ordered==null && deliveryText.isBlank())
                    throw CompanionModelFailure(ChatFailure.REPLY_TEXT_INVALID)
                if(selectedSticker==null && ordered!=null && ordered.none{it.sticker||it.voice} && ordered.all{it.text.isBlank()})
                    throw CompanionModelFailure(ChatFailure.REPLY_TEXT_INVALID)
                val absorbedBeforeIds=mutableListOf<String>()
                fun absorbBefore(id:String){if(id.isNotBlank()&&id !in absorbedBeforeIds)absorbedBeforeIds.add(id)}
                val silentIds=tools.silentWriteActivityIds.toList()
                silentIds.forEach(::absorbBefore)
                val lead=tools.writeLead
                if(lead!=null&&lead.text.isNotBlank()){
                    val orderedNow=ordered
                    val finalHasOwnText=orderedNow?.any{!it.sticker}==true||sameResponseSpoken.isNotEmpty()
                    if(selectedSticker!=null&&orderedNow!=null&&orderedNow.count{it.sticker}==1&&orderedNow.none{!it.sticker}&&!finalHasOwnText){
                        ordered=ChatBubbleSegments.split(lead.text).map{ReplyPart(it,false)}+orderedNow
                        absorbBefore(lead.activityId)
                    }else if(finalHasOwnText||orderedNow==null){
                        // Step 1's own reply body replaces the never-shown silent-write draft, even when it rewrites the draft.
                        absorbBefore(lead.activityId)
                    }
                }
                var fallbackDropped=false
                val lockedAnswer=if(st.silentLockedFinal)st.lockedSilent else null
                val lockedClean=lockedAnswer?.let{StickerBracketFallback.stripLegacyHistoryStickerLines(it.cleanedText,speaker).first}
                val parts=withContext(Dispatchers.Main.immediate){
                    currentCoroutineContext().ensureActive()
                    st.displaySave?.join()
                    val planned=ordered
                    val released=st.releasedSilent
                    st.releasedSilent=null
                    if(lockedAnswer!=null){
                        val stickerExtra=planned?.filter{it.sticker}.orEmpty().ifEmpty{
                            selectedSticker?.let{listOf(ReplyPart("",false,sticker=true))}.orEmpty()
                        }
                        if(stickerExtra.any{it.sticker}){
                            val accepted=st.delivery.finishLockedOrdered(lockedClean.orEmpty(),lockedAnswer.priorConfirmed,lockedAnswer.confirmed,stickerExtra)
                                ?: throw CompanionModelFailure(ChatFailure.REPLY_TEXT_INVALID)
                            st.silentLockedFinal=false
                            st.silentRetryGate=false
                            if(selectedSticker!=null)previews[friendId]?.let { preview ->
                                val visible=st.delivery.visible
                                previews=previews+(friendId to preview.copy(text="",bubbles=st.delivery.bubbles.take(visible),visible=visible,ordered=st.delivery.orderedParts!=null))
                            }
                            accepted
                        }else{
                            if(lockedClean.isNullOrBlank()||!st.delivery.finishLockedPrefix(lockedClean,lockedAnswer.priorConfirmed,lockedAnswer.confirmed))
                                throw CompanionModelFailure(ChatFailure.REPLY_TEXT_INVALID)
                            st.silentLockedFinal=false
                            st.silentRetryGate=false
                            null
                        }
                    } else if(planned==null){
                        if(released!=null){
                            // Plain no-tool answer repeating the confirmed prefix: keep shown bubbles once, expose only the unseen tail.
                            if(!st.delivery.finishLockedPrefix(deliveryText,released.priorConfirmed,released.confirmed))
                                st.delivery.update(deliveryText,final=true)
                            st.silentRetryGate=false
                        }else st.delivery.update(deliveryText,final=true)
                        null
                    } else {
                        val final=st.delivery.finishOrdered(planned,sameResponseSpoken,fromSameResponse=fromFallback&&released==null)
                        if(final==null && fromFallback){
                            fallbackDropped=true
                            selectedSticker=null
                            if(deliveryText.isBlank())throw CompanionModelFailure(ChatFailure.REPLY_TEXT_INVALID)
                            absorbedBeforeIds.clear()
                            silentIds.forEach(::absorbBefore)
                            if(lead!=null&&lead.text.isNotBlank()&&deliveryText.isNotBlank())absorbBefore(lead.activityId)
                            if(released!=null){
                                if(!st.delivery.finishLockedPrefix(deliveryText,released.priorConfirmed,released.confirmed))
                                    st.delivery.update(deliveryText,final=true)
                            }else st.delivery.update(deliveryText,final=true)
                            null
                        }else {
                            val accepted=final?:throw CompanionModelFailure(ChatFailure.REPLY_TEXT_INVALID)
                            if(selectedSticker!=null)previews[friendId]?.let { preview ->
                                // Stop pacing the old draft while the ordered reply is being saved.
                                val visible=st.delivery.visible
                                previews=previews+(friendId to preview.copy(text="",bubbles=st.delivery.bubbles.take(visible),visible=visible,ordered=st.delivery.orderedParts!=null))
                            }
                            accepted
                        }
                    }.also{st.inflightVisible=st.delivery.visible}
                }
                if(fallbackDropped){
                    withContext(Dispatchers.IO){store.writableDatabase.delete("preferences","key=?",arrayOf(Stickers.pinKey(current)))}
                }else if(fromFallback){
                    Diagnostics.event("sticker.bracket_fallback",mapOf("character" to friendId,"turn" to current.id,"attempt" to current.attempt,"mode" to "convert","stripped" to fallbackStripped))
                }
                if(!fallbackDropped){
                    val finalTextBubbles=parts?.filterNot{it.sticker}?.flatMap{ChatBubbleSegments.split(it.text)} ?: st.delivery.bubbles
                    sameHopAbsorbId(tools.sameHopLead,finalTextBubbles)?.let(::absorbBefore)
                }
                st.sticker=selectedSticker
                val pace=displayReplies && credentials.config.streamReplies && (parts==null || parts.none { it.voice })
                val savedPriorSticker=priorSticker
                val savedParts = if (savedPriorSticker == null) parts else {
                    val continued = parts ?: st.delivery.bubbles.map { ReplyPart(it, false) }
                    continued.toMutableList().apply {
                        add(savedPriorSticker.coerceIn(0, size), ReplyPart("", false, sticker = true))
                    }
                }
                val voiceParts=savedParts.orEmpty().filter{it.voice}
                val assistantQuotes=AssistantReplyQuotes.fromParts(savedParts.orEmpty()).takeIf{it.isNotEmpty()}
                val reasoningOrigin=vault.historyReasoningOriginStamp(friendId,credentials.config).takeIf{it.isNotEmpty()}
                val reasoningSpan=tools.finalReasoningSpan.takeIf{reasoningOrigin!=null && !st.silentLockedFinal}
                val receipt=ReceivedChatReply(st.delivery.bubbles,result.displayReasoning,context.legacyStamp,refs.stamp,
                    stableDigest(credentials.config.toString()),companionState.copy(prompt="",overview="",learning=emptyList(),references=emptyList(),roleProfile="",replyPrompt="",proactivePrompt=""),
                    imageRoute.receivedEffects(),tools.receivedEffects(),st.settled.recordAccepted,savedParts?.let(OrderedChatReply::encode),tools.spokenReply?.target,selectedSticker,followMinutes,
                    research=tools.researchJournal.snapshot(current.attempt),
                    voiceTones=voiceParts.map{it.voiceTone},voiceGuidances=voiceParts.map{it.voiceGuidance},
                    absorbedBeforeIds=absorbedBeforeIds.takeIf{it.isNotEmpty()},
                    recoveredWrites=tools.recoveredWrites().takeIf{it.isNotEmpty()},
                    assistantQuotes=assistantQuotes,
                    historyReasoningSpan=reasoningSpan,
                    historyReasoningOrigin=reasoningOrigin,
                    imageGenIntent=tools.pendingImageGen)
                if(!ledger.saveReceived(current,receipt,lease){modelCurrent()&&companion.chatCurrent(store.readableDatabase,companionState)&&processing.referenceCurrent(friendId,refs.stamp)})
                    throw CompanionModelFailure(ChatFailure.SOURCE_CHANGED)
                val pendingVoice=receipt.voiceTarget!=null&&parts?.any{it.voice}==true
                if(!pace&&!pendingVoice)ChatRequestOwner.release(st.owner)
                currentCoroutineContext().ensureActive()
                fun receivedSourceValid():Boolean=
                    imageRoute.receivedModelSourceCurrent()&&AppMutationGate.dataEpoch()==st.epoch&&
                        vault.configVersion(credentials.config.id)==credentials.configVersion&&
                        ledger.hasReceived(current.id,current.attempt)&&imageRoute.validReceived(store.readableDatabase,receipt.images)&&
                        companion.chatCurrent(store.readableDatabase,companionState)&&processing.referenceCurrent(friendId,refs.stamp)
                fun receivedCurrent():Boolean{
                    ChatPlaybackProbe.onCheck?.invoke(Thread.currentThread())
                    return lease.isActive()&&receivedSourceValid()
                }
                st.sourceValid=::receivedSourceValid
                st.current=::receivedCurrent
                withContext(Dispatchers.Main.immediate){
                    if(!displayReplies && parts==null)st.delivery.acknowledge(st.delivery.bubbles.size)
                    if(pace){
                        if(st.lastShownAt==null && st.delivery.visible>0 && st.delivery.visible<st.delivery.pacingSegments.size)
                            st.lastShownAt=pacingClock()
                        val previewHit=previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}
                        previewHit?.let{hit->
                        val absorbed=absorbedBeforeIds.toSet()
                        val maskedTools=hit.tools.map{activity->
                            if(activity.attempt==current.attempt&&activity.id in absorbed&&activity.before.isNotEmpty())activity.copy(before="") else activity
                        }
                        previews=previews+(friendId to hit.copy(text=lockedClean?:deliveryText,phase=ChatReplyPhase.REPLYING,tools=maskedTools,bubbles=st.delivery.pacingSegments,
                            visible=st.delivery.visible,lastShownAt=st.lastShownAt,sticker=st.sticker,
                            stickerIndex=parts?.indexOfFirst{it.sticker} ?: -1,responseGen=st.delivery.responseGen,ordered=st.delivery.orderedParts!=null))
                    }}
                }

                val transcript=finalTranscript(current,st,pace,::receivedCurrent){ReferenceStamp.until(refs.stamp)}
                var committedReply:CommittedReply?=null
                val saved=ledger.finishWithMemory(current.id,current.attempt,transcript,lease,context.legacyStamp,{db->
                    imageRoute.commit(db)
                    val memorySaved=tools.commit(db,receipt.memory,receipt.recoveredWrites.orEmpty())
                    companion.finishReply(db,current,companionState)
                    committedReply=finishDelivery(db, current, receipt.copy(imageGenIntent=null), memorySaved)
                    enqueueImageGen(db, committedReply, tools.pendingImageGen)
                },displayReasoning=result.displayReasoning,sticker=receipt.sticker,layout=receipt.replyLayout){
                    receivedCurrent()&&companion.chatCurrent(store.readableDatabase,companionState)&&processing.referenceCurrent(friendId,refs.stamp)
                }
                if(!saved)ledger.fail(current.id,current.attempt,ChatFailure.SOURCE_CHANGED,partialReasoning=st.partialReasoning)
                else {
                    st.settled.committed=true
                    if(absorbedBeforeIds.isNotEmpty())withContext(Dispatchers.Main.immediate){
                        val absorbed=absorbedBeforeIds.toSet()
                        previews[friendId]?.takeIf{it.turnId==current.id&&it.attempt==current.attempt}?.let{preview->
                            previews=previews+(friendId to preview.copy(tools=preview.tools.map{
                                if(it.attempt==current.attempt&&it.id in absorbed)it.copy(before="") else it
                            }))
                        }
                    }
                    ChatReplyTestProbe.afterCommitBeforeVoiceDispatch?.invoke()
                    val committed=requireNotNull(committedReply)
                    pendingImageGenJob?.let{
                        pendingImageGenJob=null
                        if(onImageGenChanged!=null)onImageGenChanged.invoke()
                        else withContext(Dispatchers.IO){imageGenRuntime?.refresh()}
                    }
                    dispatchSavedReply(current,receipt,transcript,pace,st.notifications,st.owner,committed.messageId,context.input,committed.sourceRevision)
                    memory.afterChat(friendId)
                    settled()
                }
                // The panel and the stored answer can differ (thinking continues across tool rounds):
                // keep both, labelled, so a reply can be traced either way. One record per attempt.
                shownOnce(st,friendId,current.id,current.attempt,if(saved)"success" else "conflict",
                    mapOf("final_reasoning_chars" to result.displayReasoning.length)+
                        Diagnostics.reasoning(result.displayReasoning).mapKeys{"final_"+it.key})
                Diagnostics.event("chat.result",mapOf("character" to friendId,"turn" to current.id,"attempt" to current.attempt,"saved" to saved,"reply_chars" to (if(selectedSticker!=null)transcript else result.text).length))
    }
    private suspend fun deliverFailure(result:TextChatResult.Failure) {
                // A failed turn still showed whatever had streamed in before the failure.
                shownOnce(st,friendId,current.id,current.attempt,"failure",mapOf("failure" to result.reason.name))
                val meta=(result.meta?:ChatFailureMeta()).let{m->
                    if(m.modelConfigId.isBlank()) m.copy(
                        route=m.route.ifBlank{"chat"},
                        modelConfigId=credentials.config.id,
                        modelId=Diagnostics.redact(credentials.config.modelId,listOf(credentials.key)),
                        outputTokens=m.outputTokens?:credentials.config.outputTokens,
                        streamReplies=m.streamReplies?:credentials.config.streamReplies,
                    ) else m.copy(route=m.route.ifBlank{"chat"})
                }
                ledger.fail(current.id,current.attempt,result.reason,result.detail,meta,st.partialReasoning)
    }
    }
}
