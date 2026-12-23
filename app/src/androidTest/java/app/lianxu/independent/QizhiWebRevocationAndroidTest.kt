package app.lianxu.independent

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/** Device-side check that ToolRegistry revocation cancels in-flight steward web calls immediately. */
class QizhiWebRevocationAndroidTest {
    @Test fun toolRegistryRevocationCancelsInFlightStewardWebCallImmediately() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val name = "qizhi-web-revoke-${System.nanoTime()}.db"
        val store = Store(app, name)
        try {
            store.savePreference(
                ToolRegistry.PREF,
                JSONObject()
                    .put("search", true)
                    .put("read", true)
                    .put("provider", "bocha")
                    .put("key-bocha", "synthetic-key-only")
                    .put("rev-search", "rev-s")
                    .put("rev-read", "rev-r")
                    .toString(),
            )
            val registry = ToolRegistry(store)
            val started = CompletableDeferred<Unit>()
            val gateway = object : QizhiWebGateway {
                override suspend fun targets(): List<ResearchTarget> = registry.targets()
                override suspend fun read(target: ResearchTarget, question: String): List<ResearchEvidence> {
                    started.complete(Unit)
                    awaitCancellation()
                }
            }
            val runner = QizhiWebTargetRunner(gateway)
            val searchRevision = requireNotNull(runner.tools().searchRevision)
            val job = async(Dispatchers.Default) { runner.search("公开资料", searchRevision) }
            withTimeout(3000) { started.await() }
            registry.setSwitch("search", false)
            val outcome = withTimeout(3000) { job.await() }
            assertTrue("ToolRegistry revocation must cancel in-flight call: $outcome", outcome is QizhiWebOutcome.Revoked)
            assertTrue(registry.targets().none { it.id == "search" })
        } finally {
            store.close()
            app.deleteDatabase(name)
        }
    }
}
