package app.lianxu.independent

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.TimeUnit
import java.io.IOException

internal data class VoiceBatchNotice(val batchId:String,val role:String,val text:String,val at:Long)

internal object ChatVoiceDelivery {
    val pending = MutableStateFlow(emptySet<String>())
    /** Same pending keys grouped by role; kept in step with [pending] under the object lock. */
    val pendingByRole = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val revision = MutableStateFlow(0L)
    /** One deduplicated chat notice per failed voice batch/role. */
    val batchNotices = MutableStateFlow<Map<String, VoiceBatchNotice>>(emptyMap())
    private val batchFailures = mutableMapOf<String, VoiceReason>()
    private fun batchKey(role:String,batchId:String)="$role\u0000$batchId"
    fun voiceFailureMessage(reason:VoiceReason?):String?=when(reason){
        VoiceReason.HTTP_403->"微风蓝语音合成被拒绝（403），可能是余额不足或权限失效，已先转为文字；请检查余额后前往「大模型配置 → 语音」刷新恢复。"
        VoiceReason.HTTP_401->"微风蓝语音密钥已失效（401），已先转为文字；请前往「大模型配置 → 语音」重新连接。"
        VoiceReason.HTTP_429->"微风蓝语音请求较频繁（429），本条已先转为文字，稍后再试。"
        else->null
    }
    @Synchronized fun reportBatchFailure(role:String,batchId:String,reason:VoiceReason?){
        val message=voiceFailureMessage(reason)?:return
        batchFailures[batchKey(role,batchId)]=reason!!
        val old=batchNotices.value[role]
        if(old!=null&&old.batchId==batchId&&old.text==message)return
        batchNotices.value=batchNotices.value+(role to VoiceBatchNotice(batchId,role,message,System.currentTimeMillis()))
    }
    @Synchronized fun dismissBatchNotice(role:String){batchNotices.value=batchNotices.value-role}
    @Synchronized fun clearBatchNotices(){batchNotices.value=emptyMap();batchFailures.clear()}
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val tails = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val activeIds = mutableSetOf<String>()
    private val activeJobs = mutableMapOf<String, Job>()
    /** Cancel old voice work and remove its cached audio so a late completion cannot resurrect it. */
    fun cancelAndClear(context:Context, ids:Collection<String>) {
        if (ids.isEmpty()) return
        val targets = ids.distinct()
        val jobs = synchronized(this@ChatVoiceDelivery) {
            val found = targets.mapNotNull { activeJobs.remove(it) }
            targets.forEach { activeIds.remove(it) }
            found
        }
        jobs.forEach { it.cancel() }
        synchronized(this@ChatVoiceDelivery) {
            val remove = targets.toSet()
            pending.value = pending.value - remove
            pendingByRole.value = pendingByRole.value.mapValues { (_, set) -> set - remove }.filterValues { it.isNotEmpty() }
            revision.value = revision.value + 1
        }
        targets.forEach { runCatching { file(context, it).delete() } }
    }
    val definition = OrderedChatReply.definition
    fun key(role:String,turn:String,attempt:Int,text:String) = stableDigest(listOf(role,turn,attempt.toString(),text).joinToString("\u0000"))
    fun file(context:Context,id:String) = File(File(context.cacheDir,"reply-audio"),"$id.mp3")

    private fun addPending(role:String,id:String) {
        pending.update { it+id }
        pendingByRole.update { current ->
            current + (role to ((current[role] ?: emptySet()) + id))
        }
    }
    private fun removePending(role:String,id:String) {
        pending.update { it-id }
        pendingByRole.update { current ->
            val left=(current[role] ?: emptySet()) - id
            if(left.isEmpty()) current-role else current+(role to left)
        }
    }
    /** Pre-register a whole batch before any synthesis coroutine starts, so the UI never sees a text frame. */
    @Synchronized fun registerPending(context:Context,role:String,ids:Collection<String>) {
        val missing=ids.distinct().filterNot { file(context,it).isFile }
        if(missing.isEmpty())return
        missing.forEach { addPending(role,it) }
    }

    private fun safeReason(stage: VoiceStage, e: Exception): VoiceReason = when {
        e is BreezeBlueSpeechException -> when (e.code) {
            401 -> VoiceReason.HTTP_401
            403 -> VoiceReason.HTTP_403
            404 -> VoiceReason.HTTP_404
            429 -> VoiceReason.HTTP_429
            in 500..599 -> VoiceReason.HTTP_5XX
            else -> VoiceReason.entries.firstOrNull { it.name == e.reason.name } ?: VoiceReason.UNKNOWN
        }
        e is java.net.SocketTimeoutException -> VoiceReason.TIMEOUT
        e is IOException -> VoiceReason.IO
        stage == VoiceStage.DECODE -> VoiceReason.DECODER_ERROR
        else -> VoiceReason.UNKNOWN
    }

    fun submit(context:Context, role:String, id:String, valid:()->Boolean, trace:VoiceTrace?=null,
        visibility:(()->VoiceStatus)?=null, onFallback:(suspend()->Unit)?=null, batchId:String?=null,
        synthesize:suspend()->ByteArray):Job? {
        return submitFileCore(file(context,id), role,id,valid,trace,visibility?.let { read ->
            suspend { withContext(Dispatchers.Main.immediate) { read() } }
        },decode={VoiceAudio.decode(it)},synthesize=synthesize,onFallback=onFallback,batchId=batchId)
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    internal fun submitFile(file:File, role:String, id:String, valid:()->Boolean,
        trace:VoiceTrace?, visibility:(suspend ()->VoiceStatus)?, decode:(File)->Unit, synthesize:suspend()->ByteArray):Job? =
        submitFileCore(file,role,id,valid,trace,visibility,decode,synthesize,null,null)

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    internal fun submitFile(file:File, role:String, id:String, valid:()->Boolean,
        trace:VoiceTrace?, visibility:(suspend ()->VoiceStatus)?, decode:(File)->Unit, synthesize:suspend()->ByteArray,
        onFallback:(suspend()->Unit)?):Job? =
        submitFileCore(file,role,id,valid,trace,visibility,decode,synthesize,onFallback,null)

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    @Synchronized internal fun submitFileCore(file:File, role:String, id:String, valid:()->Boolean,
        trace:VoiceTrace?, visibility:(suspend ()->VoiceStatus)?, decode:(File)->Unit, synthesize:suspend()->ByteArray,
        onFallback:(suspend()->Unit)?, batchId:String?):Job? {
        if(id in activeIds) return null
        val reported=java.util.concurrent.atomic.AtomicBoolean(false)
        fun outcome(status:VoiceStatus, reason:VoiceReason?=null) {
            if (trace == null || !reported.compareAndSet(false,true)) return
            ChatVoiceDiagnostics.outcome(trace,status,reason)
            if (visibility != null) scope.launch {
                val surface=try { visibility() } catch(e:CancellationException){throw e} catch(_:Exception){VoiceStatus.VISIBILITY_UNKNOWN}
                trace.record(VoiceStage.PRESENTATION,surface)
            }
        }
        if(file.isFile) {
            if(id in pending.value) { removePending(role,id);revision.update{it+1} }
            trace?.record(VoiceStage.CACHE,VoiceStatus.CACHE_HIT)
            outcome(VoiceStatus.AUDIO_READY)
            return null
        }
        activeIds+=id
        val previous=tails[role]
        val gate=CompletableDeferred<Unit>()
        tails[role]=gate
        trace?.record(VoiceStage.QUEUE, VoiceStatus.STARTED)
        addPending(role,id)
        val job=scope.launch(start=CoroutineStart.ATOMIC) {
            var temp: File?=null
            var stage=VoiceStage.QUEUE
            var started=System.nanoTime()
            var ready=false
            fun begin(next:VoiceStage) {
                stage=next; started=System.nanoTime()
                trace?.record(stage,VoiceStatus.STARTED)
            }
            fun end(status:VoiceStatus,reason:VoiceReason?=null) {
                trace?.record(stage,status,reason,TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started))
            }
            suspend fun stillValid():Boolean {
                stage=VoiceStage.VALIDATE; started=System.nanoTime()
                currentCoroutineContext().ensureActive()
                if(valid()) return true
                end(VoiceStatus.CANCELLED,VoiceReason.STALE_TARGET_OR_MESSAGE)
                outcome(VoiceStatus.TEXT_FALLBACK,VoiceReason.STALE_TARGET_OR_MESSAGE)
                return false
            }
            try {
                previous?.join()
                currentCoroutineContext().ensureActive()
                if(!stillValid()) return@launch
                val aborted=if(batchId!=null)synchronized(this@ChatVoiceDelivery){batchFailures[batchKey(role,batchId)]}else null
                if(aborted!=null){
                    end(VoiceStatus.CANCELLED,aborted)
                    outcome(VoiceStatus.TEXT_FALLBACK,aborted)
                    return@launch
                }
                begin(VoiceStage.SYNTHESIS)
                val bytes=synthesize()
                end(VoiceStatus.SUCCEEDED)
                if(!stillValid()) return@launch
                begin(VoiceStage.TEMP_WRITE)
                val dir=requireNotNull(file.parentFile);dir.mkdirs()
                val f=File.createTempFile("reply-", ".tmp",dir);temp=f;f.writeBytes(bytes)
                end(VoiceStatus.SUCCEEDED)
                begin(VoiceStage.DECODE)
                decode(f)
                end(VoiceStatus.SUCCEEDED)
                if(stillValid()) {
                    begin(VoiceStage.CACHE)
                    currentCoroutineContext().ensureActive()
                    check(f.renameTo(file))
                    ready=true
                    end(VoiceStatus.SUCCEEDED)
                    outcome(VoiceStatus.AUDIO_READY)
                }
            } catch(e:CancellationException){
                end(VoiceStatus.CANCELLED)
                outcome(VoiceStatus.TEXT_FALLBACK)
                throw e
            } catch(e:Exception){
                val reason=if(stage==VoiceStage.CACHE && e is IllegalStateException) VoiceReason.RENAME_FAILED else safeReason(stage,e)
                if(batchId!=null && reason in setOf(VoiceReason.HTTP_401,VoiceReason.HTTP_403,VoiceReason.HTTP_429))reportBatchFailure(role,batchId,reason)
                end(VoiceStatus.FAILED,reason)
                outcome(VoiceStatus.TEXT_FALLBACK,reason)
            } finally {
                temp?.delete()
                try {
                    if(!ready)withContext(NonCancellable+Dispatchers.IO){runCatching{onFallback?.invoke()}}
                } finally {
                    val self=currentCoroutineContext()[Job]
                    synchronized(this@ChatVoiceDelivery){
                        if(activeJobs[id]===self){
                            activeJobs.remove(id);activeIds.remove(id);removePending(role,id);revision.update{it+1}
                        }
                    }
                }
            }
        }
        job.invokeOnCompletion { _ ->
            if(!reported.get()) outcome(VoiceStatus.TEXT_FALLBACK)
            scope.launch {
                runCatching { previous?.join() }
                gate.complete(Unit)
                synchronized(this@ChatVoiceDelivery){
                    if(tails[role]===gate && gate.isCompleted) tails.remove(role)
                }
            }
        }
        activeJobs[id]=job
        job.start()
        return job
    }
}
