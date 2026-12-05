package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*

/** Run only on the dedicated synthetic emulator, then kill/relaunch externally to verify persistence. */
class ProcessingRestartSeedTest {
    @Test fun seedDurableSyntheticProcessingStateWithoutNetwork()=runBlocking{
        val context=InstrumentationRegistry.getInstrumentation().targetContext;val store=Store(context,"lianxu.db");val repo=ProcessingRepository(store)
        val id="synthetic-restart-011";store.add(listOf(Friend(id,"合成·重启验收","专用模拟器数据，非真实用户。")),false)
        if(repo.sources(id).isEmpty()){
            val ledger=ChatLedger(store);val turn=ledger.begin(id,"合成重启原话","no-network");assertTrue(ledger.finish(turn.id,turn.attempt,"合成保存回复"))
            val memory=repo.manualSave(id,null,"合成第一版本",MemoryCategory.PROMISE,true,true)
            repo.manualSave(id,MemoryEditTarget(memory),"手动确认的重启记忆",MemoryCategory.PROMISE,true,true)
            val batches=MemoryBatchRepository(repo);val batch=batches.prepare(id,repo.sources(id),"synthetic-stamp");batches.beginAttempt(batch,"seed");assertTrue(batches.complete(batch,emptySet(),0,batch.id))
        }
        val current=repo.memories(id).single()
        assertEquals(2,current.version);assertEquals("手动确认的重启记忆",current.text)
        assertTrue(repo.recentSources(id).isEmpty());store.close()
    }
}
