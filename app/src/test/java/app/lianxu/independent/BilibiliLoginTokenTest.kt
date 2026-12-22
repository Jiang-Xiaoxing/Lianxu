package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BilibiliLoginTokenTest {
    @Test fun committedTokenRejectsLateCancelAndKeepsNewKey() {
        val token = BilibiliLoginToken()
        val commits = AtomicInteger()
        assertTrue(token.commitAtomically { commits.incrementAndGet() })
        assertTrue(token.isCommitted())
        assertFalse(token.isRevoked())
        assertFalse("late cancel must lose to committed login", token.revoke())
        assertFalse("revoked commit must never run", token.commitAtomically { commits.incrementAndGet() })
        assertEquals(1, commits.get())
    }

    @Test fun revokedTokenPreventsCommit() {
        val token = BilibiliLoginToken()
        assertTrue(token.revoke())
        assertTrue(token.isRevoked())
        assertFalse(token.commitAtomically { fail("revoked token must not mutate credentials") })
        assertFalse(token.revoke())
    }

    @Test fun concurrentCancelAndCommitHaveSingleLinearizedWinner() {
        repeat(200) {
            val token = BilibiliLoginToken()
            val committed = AtomicInteger()
            val revoked = AtomicInteger()
            val start = CountDownLatch(1)
            val t1 = Thread {
                start.await()
                if (token.commitAtomically { committed.incrementAndGet() }) Unit
            }
            val t2 = Thread {
                start.await()
                if (token.revoke()) revoked.incrementAndGet()
            }
            t1.start(); t2.start(); start.countDown()
            t1.join(2_000); t2.join(2_000)
            assertEquals("exactly one winner per race", 1, committed.get() + revoked.get())
            if (committed.get() == 1) {
                assertTrue(token.isCommitted())
                assertFalse(token.isRevoked())
                assertFalse(token.revoke())
            } else {
                assertTrue(token.isRevoked())
                assertFalse(token.isCommitted())
                assertFalse(token.commitAtomically { committed.incrementAndGet() })
            }
        }
    }
}
