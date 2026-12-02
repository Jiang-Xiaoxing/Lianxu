package app.lianxu.independent

import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Run seed, force-stop the dedicated test APK after its receipt, then run verify in a fresh process. */
class ReplyWaitRestartTest {
    @Test fun survivesProcessDeathBeforeDispatchOnly():Unit=runBlocking {
        val phase=InstrumentationRegistry.getArguments().getString("delayRestart")
        assumeTrue(phase in listOf("seed","verify"))
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val dbName="reply-wait-restart.db"
        val receipt=File(context.filesDir,"reply-wait-ready")
        AppServices.databaseName=dbName
        AppServices.vaultNamespace=dbName
        val replies=mutableListOf<String>()
        AppServices.createTextClient={object:TextChatClient {
            override suspend fun complete(config:ModelConfig,key:String,request:TextChatRequest):TextChatResult {
                val stage=syntheticCompanionStage(request)
                if(stage!=null)return stage
                synchronized(replies){replies+=request.latestUserText()}
                return syntheticFinalReply(request,TextChatResult.Success("收到"))
            }
        }}
        if(phase=="seed"){
            context.deleteDatabase(dbName);receipt.delete()
            seedLegacyTestRoles(context,dbName)
            val vault=ModelVault(context,dbName)
            vault.save(ModelConfig("fixture","模拟服务","custom","https://example.invalid/v1","fixture"),"synthetic-key-only")
            vault.setPurpose(ModelPurpose.CHAT,"fixture")
        }
        val store=Store(context,dbName)
        val ledger=ChatLedger(store)
        try {
            if(phase=="seed"){
                store.setPreference(ReplyDelay.KEY,"30")
                val started=ledger.begin("seed-an","已经放行","fixture",waiting=true)
                assertNotNull(ledger.claimWait(started))
                val queued=ledger.begin("seed-lin","尚未回复","fixture",waiting=true)
                receipt.writeText("${android.os.Process.myPid()},${queued.id},${started.id}")
                delay(60000)
                error("host did not stop the seed process")
            }
            val (pid,queued,started)=receipt.readText().split(",")
            assertNotEquals(pid.toInt(),android.os.Process.myPid())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { ViewModelProvider(it)[AppState::class.java] }
                withTimeout(20000){while(ledger.all().none{it.id==queued && it.state==TurnState.COMPLETED})delay(100)}
                assertEquals(TurnState.INTERRUPTED,ledger.all().single{it.id==started}.state)
                assertEquals(1,store.messagesFor("seed-lin").count{!it.mine && it.text=="收到"})
                assertFalse(synchronized(replies){replies.any{"已经放行" in it}})
                assertTrue(ledger.waitingTurns().isEmpty())
            }
        } finally {
            store.close()
            if(phase=="verify") {
                receipt.delete()
                context.deleteDatabase(dbName)
                ModelVault(context,dbName).clearRestartTestConfig()
            }
        }
    }

    private fun ModelVault.clearRestartTestConfig() { list().forEach { delete(it.id) } }
}
