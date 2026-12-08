package app.lianxu.independent

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A wake-up only; unfinished work is in the database, not in the chat coroutine. */
internal object ReplyAccountingScheduler {
    private val scheduling=Mutex()
    suspend fun enqueue(store:Store,role:String){
        if(store.databaseName!=AppServices.databaseName)return
        scheduling.withLock {
            val repo=ProcessingRepository(store)
            val state=repo.tx{db->
                val rules=repo.memoryRules(db).first
                ReplyAccountingQueue.activity(db,role,rules.reviewIdleMinutes,AppServices.companionClock(),settle=true).state
            }
            val delay=when(state){
                ReplyAccountingQueue.Idle.Ready->0L
                is ReplyAccountingQueue.Idle.Waiting->state.remainingMs
                else->null
            }
            val work=WorkManager.getInstance(store.applicationContext)
            val timer="reply-review-timer:$role"
            if(delay==null){work.cancelUniqueWork(timer).await();return@withLock}
            // The replaceable timer never owns an in-flight review.
            val request=OneTimeWorkRequestBuilder<ReviewWakeWorker>().setInitialDelay(delay,TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf("role" to role)).build()
            work.enqueueUniqueWork(timer,ExistingWorkPolicy.REPLACE,request).await()
        }
    }
    suspend fun recover(store:Store){
        if(store.databaseName!=AppServices.databaseName)return
        ProcessingRepository(store).read{ReplyAccountingQueue.roles(it)}.forEach{enqueue(store,it)}
    }
}

class ReviewWakeWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
    override suspend fun doWork():Result {
        val role=inputData.getString("role")?:return Result.failure()
        val request=OneTimeWorkRequestBuilder<ReplyAccountingWorker>().setInputData(workDataOf("role" to role))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).addTag("reply-accounting:$role").build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork("reply-accounting:$role",ExistingWorkPolicy.APPEND_OR_REPLACE,request).await()
        return Result.success()
    }
}

class ReplyAccountingWorker(context:Context,params:WorkerParameters):CoroutineWorker(context,params){
    override suspend fun doWork():Result {
        val store=Store(applicationContext,AppServices.databaseName)
        try{
            ChatLedger(store).recoverInterrupted()
            val role=inputData.getString("role")?:return Result.failure()
            val processor=ReplyAccounting(store,ModelAccess(ModelVault(applicationContext,AppServices.vaultNamespace,store)),LoggedTextChatClient(AppServices.createTextClient()))
            val complete=processor.drainIdle(role)
            if(complete)CompanionScheduler.enqueue(applicationContext,CompanionRepository(store,AppServices.companionClock))
            // One delayed retry per wake-up. Persistent failure stays queued for next chat/reopen.
            return if(!complete&&runAttemptCount<1)Result.retry()else Result.success()
        }finally{store.close()}
    }
}

internal class ReplyAccounting(private val store:Store,private val access:ModelAccess,private val client:TextChatClient){
    private val repo=ProcessingRepository(store)
    private val companion=CompanionRepository(store,AppServices.companionClock)
    data class Status(val pendingRounds:Int,val lastReviewedAt:Long?,val idleMinutes:Int,val shortFragmentWaiting:Boolean,val effectiveModelLabel:String)
    suspend fun status(role:String,now:Long=AppServices.companionClock()):Status{
        val label=access.effectiveReviewTarget()
        return repo.read{db->
            val rules=repo.memoryRules(db).first
            val activity=ReplyAccountingQueue.activity(db,role,rules.reviewIdleMinutes,now)
            Status(activity.pendingRounds,ReplyAccountingQueue.lastReviewedAt(db,role),rules.reviewIdleMinutes,
                (activity.state as? ReplyAccountingQueue.Idle.Waiting)?.shortFragment==true,label)
        }
    }

    suspend fun reviewNow(role:String)=drain(role,true)
    suspend fun drainIdle(role:String)=drain(role,false)
    private suspend fun drain(role:String,manual:Boolean):Boolean {
        var first=true
        var replan=false
        val ok=AccountingDrain.run(role,next={
            val batch=repo.tx{db->
                if(manual){
                    if(first)ReplyAccountingQueue.claimManual(db,role) else ReplyAccountingQueue.batch(db,role)
                }else{
                    val rules=repo.memoryRules(db).first
                    val claim=ReplyAccountingQueue.claimIdle(db,role,rules.reviewIdleMinutes,AppServices.companionClock())
                    replan=claim.state is ReplyAccountingQueue.Idle.Waiting
                    claim.batch
                }
            }
            first=false
            batch?.id
        },record={id->try{record(role,id)}catch(e:CancellationException){throw e}catch(e:Exception){Diagnostics.failure("reply.accounting.failed",e,mapOf("batch" to id));false}})
        if(replan)ReplyAccountingScheduler.enqueue(store,role)
        return ok
    }

    private suspend fun record(role:String,id:String):Boolean {
        val epoch=AppMutationGate.epoch()
        val (batch,items)=repo.read{db->val batch=ReplyAccountingQueue.batch(db,role)?:return@read null
            if(batch.id!=id)return@read null
            batch to ReplyAccountingQueue.frozen(db,role,batch)
        }?:return true
        val valid=repo.read{db->items.filter{ReplyAccountingQueue.valid(db,it)}}
        if(companion.relationship(role).attributionIncomplete){
            Diagnostics.event("reply.accounting.blocked",mapOf("batch" to id,"reason" to "RELATIONSHIP_ATTRIBUTION_UNVERIFIED"))
            CompanionRuntime.changed()
            return false // Keep frozen raw rounds pending; do not spend a model call or mark them reviewed.
        }
        val snapshot=companion.snapshot(role).let{it.copy(sources=it.sources.filter{r->r.turnId<=(items.lastOrNull()?.source?.turnId?:0)})}
        val job=currentCoroutineContext().job
        fun unchanged()=job.isActive&&epoch==AppMutationGate.epoch()&&companion.accountingCurrent(store.readableDatabase,snapshot)&&valid.all{ReplyAccountingQueue.valid(store.readableDatabase,it)}
        if(valid.isEmpty())return companion.finishReviewBatch(batch,items,emptyMap(),snapshot,AppServices.companionClock(),::unchanged)
        val credential=access.reviewCredential()?:return false
        fun active()=unchanged()&&access.reviewCurrent(credential.stamp)
        val first=valid.first().source
        val before=companion.roleContext(role,first).beforeCurrent()
        val extra=repo.read{db->val seen=valid.flatMap{it.readSources}.toSet()
            val resolve=RelationshipRecall.resolver(repo,db,role,AppServices.companionClock())
            before.relationInputs.filter{it.source in seen&&companion.refCurrent(db,it.source)&&CompanionRepository.aiAllowed(db,role,it.source.turnId)}.mapNotNull{row->
                before.relationState?.let{state->resolve(row.source).takeIf{it.isNotBlank()}?.let{RelationshipRecall.event(row,state,it)}}
            }
        }
        val view=before.copy(knownSources=before.knownSources.filterKeys{it<=first.turnId},facts=before.facts.filter{it.source.turnId<first.turnId},relationRecent=(before.relationRecent+extra).distinctBy{it["消息"]})
        val now=AppServices.companionClock()
        val records=try{ReviewBatchModel(client).review(credential.config,credential.key,valid,view,snapshot.roleProfile,now,allowInnerNote=batch.remaining.isEmpty(),active=::active)}
        catch(e:CompanionModelFailure){
            if(e.failure==ChatFailure.CONTEXT_CAPACITY){
                val split=valid.size>1&&repo.tx{db->active()&&ReplyAccountingQueue.splitForCapacity(db,role,batch)}
                Diagnostics.event("reply.accounting.capacity",mapOf("items" to valid.size,"action" to if(split)"split"else"blocked_single_or_changed"))
                if(split)return true // Reclaim the smaller frozen prefix; no record was committed yet.
            }
            throw e
        }
        val saved=companion.finishReviewBatch(batch,items,records,snapshot,now,::active)
        if(saved)CompanionRuntime.changed()
        return saved
    }
}
