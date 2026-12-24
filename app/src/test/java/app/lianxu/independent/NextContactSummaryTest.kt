package app.lianxu.independent

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 下次联系时间合并、格式化与 role-companion 原路返回纯逻辑。 */
class NextContactSummaryTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val baseDay = LocalDate.of(2026, 12, 24)
    private val now = at(2026, 12, 24, 19, 24)

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        LocalDate.of(year, month, day).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun opp(id: String, kind: String, notBefore: Long, reason: String = "") = CompanionOpportunity(
        id = id,
        role = "seed-lin",
        source = 1L,
        revision = 0L,
        epoch = 1L,
        policyVersion = 1L,
        notBefore = notBefore,
        expiresAt = 0L,
        reason = reason,
        state = "queued",
        attempt = 0,
        kind = kind,
    )

    @Test fun disabledIgnoresQueuedAndWakeSchedules() {
        val summary = NextContactSummary.from(
            enabled = false,
            queued = listOf(opp("1", "say", at(2026, 12, 24, 21, 30), "晚安")),
            wakeDue = at(2026, 12, 24, 20, 0),
            nowMillis = now,
            zone = zone,
        )
        assertFalse(summary.enabled)
        assertFalse(summary.hasSchedule)
        assertNull(summary.badgeLabel)
        assertNull(summary.tone)
        assertEquals("她想你时会自己找你", summary.detailDescription)
        assertEquals("未开启", summary.detailValue)
    }

    @Test fun appointmentEarlierThanWakeOrEqualWins() {
        val sayAt = at(2026, 12, 24, 21, 30)
        val wakeLater = at(2026, 12, 24, 22, 40)
        val earlier = NextContactSummary.from(
            enabled = true,
            queued = listOf(opp("s1", "say", sayAt, "  晚上九点半叫你  ")),
            wakeDue = wakeLater,
            nowMillis = now,
            zone = zone,
        )
        assertTrue(earlier.hasSchedule)
        assertEquals("say", earlier.kind)
        assertEquals(sayAt, earlier.dueAt)
        assertEquals(1, earlier.queuedCount)
        assertEquals("必发", earlier.badgeLabel)
        assertEquals(ContactTone.Plum, earlier.tone)
        assertEquals("今天 21:30", earlier.cardTime)
        assertEquals("晚上九点半叫你", earlier.cardHint)
        assertEquals("必发预约", earlier.detailDescription)
        assertEquals("今天 21:30", earlier.detailValue)

        val tied = NextContactSummary.from(
            enabled = true,
            queued = listOf(opp("r1", "remind", sayAt, "")),
            wakeDue = sayAt,
            nowMillis = now,
            zone = zone,
        )
        assertEquals("remind", tied.kind)
        assertEquals("提醒", tied.badgeLabel)
        assertEquals(ContactTone.Amber, tied.tone)
        assertEquals("约好到点找你", tied.cardHint)
        assertEquals("提醒预约", tied.detailDescription)
    }

    @Test fun wakeEarlierThanAppointmentWinsWhileCountingNonWakeItems() {
        val wakeAt = at(2026, 12, 24, 20, 40)
        val queued = listOf(
            opp("w0", "wake", at(2026, 12, 24, 19, 30), "旧唤醒行"),
            opp("f1", "followup", at(2026, 12, 25, 9, 0), "追问"),
            opp("s1", "say", at(2026, 12, 25, 11, 0), "定约"),
        )
        val summary = NextContactSummary.from(true, queued, wakeAt, now, zone)
        assertEquals("wake", summary.kind)
        assertEquals(wakeAt, summary.dueAt)
        assertEquals(2, summary.queuedCount)
        assertEquals("自动唤醒", summary.badgeLabel)
        assertEquals(ContactTone.Sage, summary.tone)
        assertEquals("约 今天 20:40", summary.cardTime)
        assertEquals("聊完沉默 2～4 小时后自然想起你", summary.cardHint)
        assertEquals("沉默自动唤醒", summary.detailDescription)
        assertEquals("约 20:40", summary.detailValue)
    }

    @Test fun multipleAppointmentsSortByNotBeforeAndMapKindTones() {
        val queued = listOf(
            opp("s1", "say", at(2026, 12, 26, 8, 15), "后天叫你"),
            opp("w1", "wake", at(2026, 12, 24, 19, 25), "应忽略"),
            opp("f1", "followup", at(2026, 12, 25, 9, 5), "问问任务收尾"),
            opp("r1", "remind", at(2026, 12, 26, 18, 0), "带书"),
        )
        val summary = NextContactSummary.from(true, queued, 0L, now, zone)
        assertEquals("followup", summary.kind)
        assertEquals(3, summary.queuedCount)
        assertEquals("追问", summary.badgeLabel)
        assertEquals(ContactTone.Sage, summary.tone)
        assertEquals("明天 09:05", summary.cardTime)
        assertEquals("问问任务收尾", summary.cardHint)
        assertEquals("短时追问，共 3 条待发", summary.detailDescription)
        assertEquals("明天 09:05", summary.detailValue)
    }

    @Test fun wakeOnlyFormatsSameDayTomorrowAndCrossDayDates() {
        val sameDay = NextContactSummary.from(true, emptyList(), at(2026, 12, 24, 22, 40), now, zone)
        assertEquals("约 今天 22:40", sameDay.cardTime)
        assertEquals("约 22:40", sameDay.detailValue)

        val tomorrow = NextContactSummary.from(true, emptyList(), at(2026, 12, 25, 8, 0), now, zone)
        assertEquals("约 明天 08:00", tomorrow.cardTime)
        assertEquals("约 明天 08:00", tomorrow.detailValue)

        val crossYear = NextContactSummary.from(
            true,
            emptyList(),
            at(2027, 1, 2, 7, 30),
            at(baseDay.year, baseDay.monthValue, baseDay.dayOfMonth, 23, 50),
            zone,
        )
        assertEquals("约 01/02 07:30", crossYear.cardTime)
        assertEquals("约 01/02 07:30", crossYear.detailValue)
    }

    @Test fun enabledWithoutScheduleShowsWaitingState() {
        val summary = NextContactSummary.from(true, listOf(opp("w", "wake", now + 1000)), 0L, now, zone)
        assertTrue(summary.enabled)
        assertFalse(summary.hasSchedule)
        assertNull(summary.kind)
        assertNull(summary.badgeLabel)
        assertNull(summary.tone)
        assertEquals(0, summary.queuedCount)
        assertEquals("等待下一次聊天", summary.cardTime)
        assertEquals("聊完后会自动安排唤醒，或聊天里直接约时间", summary.cardHint)
        assertEquals("等待下一次聊天", summary.detailDescription)
        assertEquals("已开启", summary.detailValue)
    }

    @Test fun companionReturnTargetsPreserveChatDetailAndToolboxPaths() {
        assertEquals("chat", companionReturnFor("chat"))
        assertEquals("detail", companionReturnFor("detail"))
        assertEquals("toolbox-contact", companionReturnFor("toolbox-contact"))
        assertEquals("toolbox-contact", companionReturnFor("home"))

        assertEquals("chat", companionBackPage("chat", "seed-lin"))
        assertEquals("detail", companionBackPage("detail", "seed-lin"))
        assertEquals("toolbox-contact", companionBackPage("chat", ""))
        assertEquals("toolbox-contact", companionBackPage("detail", "   "))
        assertEquals("toolbox-contact", companionBackPage("toolbox-contact", "seed-lin"))
    }
}
