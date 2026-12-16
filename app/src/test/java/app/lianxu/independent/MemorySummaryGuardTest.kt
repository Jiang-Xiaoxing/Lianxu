package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class MemorySummaryGuardTest {
    private fun blocked(action:()->Unit){assertEquals("MEMORY_SUMMARIZING",(runCatching(action).exceptionOrNull() as ProcessingRejected).code)}
    @Test fun successAndFailureFinallyBothReleaseProtection(){
        for(success in listOf(true,false)){
            val g=MemorySummaryGuard();val t=g.begin("a",ChatAttemptLease(),10000){}!!
            try{blocked{g.requireEditable("a")};if(!success)throw IllegalStateException("synthetic")}
            catch(_:IllegalStateException){}finally{g.finish(t)}
            g.requireEditable("a");assertTrue(g.roles.value.isEmpty());assertFalse(t.lease.isActive())
        }
    }
    @Test fun cancellationRevokesLateCommitAndAllowsRestart(){
        val g=MemorySummaryGuard();var cancelled=0;val old=g.begin("a",ChatAttemptLease(),10000){cancelled++}!!
        g.stop("a");assertEquals(1,cancelled);assertFalse(old.lease.guard{fail("late write");true})
        val fresh=g.begin("a",ChatAttemptLease(),10000){}!!
        g.finish(old);g.timeout(old);blocked{g.requireEditable("a")};assertTrue(g.current(fresh));g.finish(fresh)
    }
    @Test fun deadlineAlsoExpiresWithoutACooperatingWorkerOrWatchdog(){
        var clock=0L;var cancelled=0;val g=MemorySummaryGuard{clock};val t=g.begin("a",ChatAttemptLease(),300000){cancelled++}!!
        clock=299999;blocked{g.requireEditable("a")};clock=300000;g.requireEditable("a")
        assertTrue(t.timedOut);assertEquals(1,cancelled);assertFalse(t.lease.isActive());g.timeout(t);assertEquals(1,cancelled)
    }
    @Test fun duplicateStartsAreRejectedAndRolesStayIndependent(){
        val g=MemorySummaryGuard();val a=g.begin("a",ChatAttemptLease(),10000){}!!
        assertNull(g.begin("a",ChatAttemptLease(),10000){});g.requireEditable("b")
        val b=g.begin("b",ChatAttemptLease(),10000){}!!;g.stop("a");assertTrue(g.current(b));assertFalse(g.current(a));g.finish(b)
    }
    @Test fun allRoleReplacementIsBlockedButReadAndAnotherRoleRemainAvailable(){
        val g=MemorySummaryGuard();val t=g.begin("a",ChatAttemptLease(),10000){}!!
        blocked{g.requireAllEditable()};g.requireEditable("b");g.finish(t);g.requireAllEditable()
    }
    @Test fun processLocalOwnershipIsNotRestoredAsAPermanentLock(){
        val old=MemorySummaryGuard();old.begin("a",ChatAttemptLease(),10000){}!!
        val restarted=MemorySummaryGuard();restarted.requireEditable("a");assertTrue(restarted.roles.value.isEmpty())
    }
    @Test fun startAndManualTransactionCannotInterleave(){
        val g=MemorySummaryGuard();val entered=java.util.concurrent.CountDownLatch(1);val finished=java.util.concurrent.CountDownLatch(1)
        var started:MemorySummaryGuard.Ticket?=null
        AppMutationGate.read{
            g.requireEditable("a")
            Thread{entered.countDown();started=g.begin("a",ChatAttemptLease(),10000){};finished.countDown()}.start()
            assertTrue(entered.await(1,java.util.concurrent.TimeUnit.SECONDS));assertFalse(finished.await(30,java.util.concurrent.TimeUnit.MILLISECONDS))
        }
        assertTrue(finished.await(1,java.util.concurrent.TimeUnit.SECONDS));blocked{g.requireEditable("a")};g.finish(started!!)
    }
    private fun progress(run:String,index:Int,done:Int,rounds:Int,left:Int,total:Int)=
        MemorySummaryGuard.Progress(run,index,done,rounds,left,total)
    @Test fun progressTracksBatchesAndIsIsolatedPerRole(){
        val g=MemorySummaryGuard()
        val t=g.begin("a",ChatAttemptLease(),10000){}!!
        g.updateProgress("a",progress("r1",1,0,16,32,48))
        assertEquals(1,g.progress.value["a"]?.batchIndex)
        g.updateProgress("a",progress("r1",2,1,16,16,48))
        assertEquals(2,g.progress.value["a"]?.batchIndex)
        assertEquals(1,g.progress.value["a"]?.completedBatches)
        // 跨角色隔离。
        val t2=g.begin("b",ChatAttemptLease(),10000){}!!
        g.updateProgress("b",progress("r2",1,0,8,0,8))
        assertEquals(1,g.progress.value["b"]?.batchIndex)
        assertEquals(2,g.progress.value["a"]?.batchIndex)
        g.finish(t);g.finish(t2)
    }
    @Test fun staleRunIdCannotOverwriteOrClearNewTask(){
        val g=MemorySummaryGuard()
        val t=g.begin("a",ChatAttemptLease(),10000){}!!
        g.updateProgress("a",progress("r1",2,1,16,16,48),t)
        // 无 ticket 的旧 runId 写不进新进度。
        g.updateProgress("a",progress("r0",1,0,16,32,48))
        assertEquals("r1",g.progress.value["a"]?.runId)
        // 旧 runId 清理不误伤新任务。
        g.clearProgress("a","r0")
        assertEquals("r1",g.progress.value["a"]?.runId)
        g.clearProgress("a","r1")
        assertNull(g.progress.value["a"])
        g.finish(t)
    }
    @Test fun stopAndTimeoutClearProgressButFinishKeepsIt(){
        val g=MemorySummaryGuard()
        var t=g.begin("a",ChatAttemptLease(),10000){}!!
        g.updateProgress("a",progress("r1",1,0,16,32,48),t)
        g.finish(t)
        assertEquals("r1",g.progress.value["a"]?.runId)
        t=g.begin("a",ChatAttemptLease(),10000){}!!
        g.updateProgress("a",progress("r2",1,0,8,0,8),t)
        g.stop("a")
        assertNull(g.progress.value["a"])
        t=g.begin("a",ChatAttemptLease(),10000){}!!
        g.updateProgress("a",progress("r3",1,0,8,0,8),t)
        g.timeout(t)
        assertNull(g.progress.value["a"])
    }
}
