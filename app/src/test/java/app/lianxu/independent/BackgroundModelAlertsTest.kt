package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class BackgroundModelAlertsTest {
    @Test fun tracksOnlyFourHttpFailuresAndFormatsLabels() {
        for (status in listOf(401, 402, 403, 429)) {
            val f = BackgroundModelAlerts.fromHttpStatus(status)
            assertNotNull(f)
            assertTrue(BackgroundModelAlerts.isTracked(ModelPurpose.MEMORY, f!!))
            assertTrue(BackgroundModelAlerts.isTracked(ModelPurpose.REVIEW, f))
            assertTrue(BackgroundModelAlerts.isTracked(ModelPurpose.EMBEDDING, f))
            assertFalse(BackgroundModelAlerts.isTracked(ModelPurpose.CHAT, f))
        }
        assertNull(BackgroundModelAlerts.fromHttpStatus(500))
        assertFalse(BackgroundModelAlerts.isTracked(ModelPurpose.MEMORY, ChatFailure.TIMEOUT))
        assertFalse(BackgroundModelAlerts.isTracked(ModelPurpose.MEMORY, ChatFailure.NETWORK))

        assertEquals("密钥失效", BackgroundModelAlerts.shortLabel(ChatFailure.UNAUTHORIZED))
        assertEquals("余额不足", BackgroundModelAlerts.shortLabel(ChatFailure.PAYMENT))
        assertEquals("无访问权限", BackgroundModelAlerts.shortLabel(ChatFailure.FORBIDDEN))
        assertEquals("额度已用完", BackgroundModelAlerts.shortLabel(ChatFailure.RATE_LIMIT))
    }

    @Test fun bannerDeduplicatesSameConfigAndFailureAndEncodeRoundTrips() {
        val a1 = BackgroundModelAlert(ModelPurpose.MEMORY, "cfg-1", ChatFailure.RATE_LIMIT, false, 200L)
        val a2 = BackgroundModelAlert(ModelPurpose.EMBEDDING, "cfg-1", ChatFailure.RATE_LIMIT, false, 100L)
        assertEquals("后台整理或向量模型额度已用完（429）", BackgroundModelAlerts.bannerText(listOf(a1, a2)))
        assertEquals("记忆整理模型余额不足（402）", BackgroundModelAlerts.bannerText(listOf(a1.copy(failure = ChatFailure.PAYMENT))))

        val decoded = BackgroundModelAlerts.decode(BackgroundModelAlerts.encode(a1.copy(dismissed = true)))
        assertEquals(a1.copy(dismissed = true), decoded)
    }
}
