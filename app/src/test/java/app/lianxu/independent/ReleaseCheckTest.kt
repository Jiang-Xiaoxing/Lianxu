package app.lianxu.independent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class ReleaseCheckTest {
    private val installed = InstalledBuild("app.lianxu.independent","1.0.8",85)
    private val next = ReleaseManifest(86,"1.0.9",listOf("一项改进"),"https://github.com/Jiang-Xiaoxing/Lianxu/releases/latest")
    private var reminder = UpdateReminder()
    private var clock = 1000L
    private fun CoroutineScope.session(fetch: suspend () -> ReleaseManifest = { next }) =
        ReleaseCheck(CoroutineScope(coroutineContext + Dispatchers.Unconfined),installed,fetch,{ reminder },{ reminder = it },{ clock },Dispatchers.Unconfined)

    @Test fun newerBuildNumberWinsEvenWhenVersionNameIsTheSame() = runBlocking {
        val newer = session { next.copy(version = installed.versionName) }
        newer.startup(false)
        assertEquals(86L,newer.dialog?.code)
        for (code in listOf(84L,85L)) {
            val check = session { next.copy(code=code,version="9.0.0") }
            check.startup(false)
            assertNull(check.dialog)
            assertEquals(ReleaseStatus.Idle,check.status)
            check.manualCheck()
            assertEquals(ReleaseStatus.Latest,check.status)
        }
    }

    @Test fun localNoticeOwnsTheLaunchEvenAfterItIsAcknowledged() = runBlocking {
        var requests = 0
        val check = session { requests++; next }
        check.startup(true)
        check.startup(false)
        assertEquals(1,requests)
        assertNull(check.dialog)
        assertEquals(ReleaseStatus.Available,check.status)
        check.manualCheck()
        assertEquals(next,check.dialog)
        assertEquals(1,requests)
    }

    @Test fun laterSurvivesRestartUntilExactly24HoursAndManualCheckOverridesIt() = runBlocking<Unit> {
        session().apply { startup(false); later(); assertNull(dialog) }
        clock += 86_400_000L - 1
        session().apply { startup(false); assertNull(dialog); manualCheck(); assertEquals(next,dialog) }
        clock++
        session().apply { startup(false); assertEquals(next,dialog) }
    }

    @Test fun skipSuppressesThisAndLowerCodesButAllowsManualAndNextBuild() = runBlocking<Unit> {
        session { next.copy(code=87) }.apply { startup(false); skip(); assertNull(dialog) }
        for (code in listOf(86L,87L)) {
            session { next.copy(code=code) }.apply {
                startup(false); assertNull(dialog)
                manualCheck(); assertEquals(code,dialog?.code)
            }
        }
        session { next.copy(code=88) }.apply { startup(false); assertEquals(88L,dialog?.code) }
    }

    @Test fun silentFailureDoesNotChangeTheRowAndManualRetryRecovers() = runBlocking {
        var online = false
        val check = session { if (!online) throw IOException("offline"); next }
        check.startup(false)
        assertNull(check.dialog)
        assertEquals(ReleaseStatus.Idle,check.status)
        check.manualCheck()
        assertEquals(ReleaseStatus.Offline,check.status)
        online = true
        check.manualCheck()
        assertEquals(next,check.dialog)
        check.downloadOpened()
        assertNull(check.dialog)
        assertEquals(UpdateReminder(),reminder)
    }

    @Test fun repeatedTapsJoinAnInflightSilentRequestAndUpgradeItToManual() = runBlocking {
        val response = CompletableDeferred<ReleaseManifest>()
        var calls = 0
        val check = session { calls++; response.await() }
        check.startup(true)
        check.manualCheck()
        check.manualCheck()
        assertEquals(ReleaseStatus.Checking,check.status)
        response.complete(next)
        kotlinx.coroutines.yield()
        assertEquals(1,calls)
        assertEquals(next,check.dialog)
    }
}
