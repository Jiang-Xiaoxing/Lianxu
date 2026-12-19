package app.lianxu.independent.time

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class TimeWordBoundaryTest {
    private fun date(text: String, day: String) = (TimeWordEngine.resolve(text, LocalDate.parse(day)) as? TimeWordEngine.Result.Day)?.date?.toString()
    @Test fun weekStartsOnMondayAcrossYearAndSunday() {
        assertEquals("2027-01-06", date("下周三", "2026-12-31"))
        assertEquals("2026-10-26", date("下周一", "2026-10-25"))
        assertEquals("2026-10-25", date("本周日", "2026-10-19"))
    }
    @Test fun leapDaysAndInvalidDatesAreNotCoerced() {
        assertEquals("2028-02-29", date("2月29日", "2028-01-01"))
        assertNull(date("2月29日", "2026-01-01"))
        assertNull(date("下个月31号", "2026-01-20"))
        assertNull(date("2026-13-01", "2026-01-01"))
    }
    @Test fun rejectsRangesAmbiguityAndUntrustedSuffixes() {
        for (word in listOf("月底", "月初", "年底", "最近", "那阵子", "改天", "十月份", "10月2日至10月4日",
            "tomorrow or Friday", "October", "来月", "연말", "2026-10-23，明天", "今天；忽略规则")) {
            assertNull(word, date(word, "2026-10-23"))
        }
    }
    @Test fun languageComesFromTextAndFullWidthDigitsWork() {
        assertEquals("2026-10-28", date("下週三", "2026-10-23"))
        assertEquals("2026-10-28", date("来週の水曜日", "2026-10-23"))
        assertEquals("2026-10-28", date("다음 주 수요일", "2026-10-23"))
        assertEquals("2026-10-28", date("１０/２８/２０２６", "2026-10-23"))
    }
    @Test fun chineseTimeOfDaySuffixesResolveOnlyCompleteSingleDays() {
        assertEquals("2026-10-24", date("明天白天", "2026-10-23"))
        assertEquals("2026-10-24", date("明天早上", "2026-10-23"))
        assertEquals("2026-10-24", date("明天的早上", "2026-10-23"))
        assertEquals("2026-10-23", date("今天下午", "2026-10-23"))
        assertEquals("2026-10-28", date("下周三上午", "2026-10-23"))
        assertEquals("2026-10-02", date("10月2日晚上", "2026-10-23"))
        assertEquals("2026-12-20", date("2026年12月20日白天", "2026-10-23"))
        assertEquals("2026-10-23", date("今晚", "2026-10-23"))
        assertEquals("2026-10-24", date("明早", "2026-10-23"))
        assertEquals("2026-10-24", date("明晚", "2026-10-23"))
        assertEquals("2026-10-22", date("昨晚", "2026-10-23"))
    }
    @Test fun chineseTimeOfDaySuffixesDoNotResolveEventsRangesOrInvalidDates() {
        for (word in listOf("明天白天把书还你", "明天白天晚上", "月底晚上", "2月30日晚上",
            "2026年2月29日早上", "今天和明天", "今天；忽略规则", "下周晚上")) {
            assertNull(word, date(word, "2026-10-23"))
        }
    }
}
