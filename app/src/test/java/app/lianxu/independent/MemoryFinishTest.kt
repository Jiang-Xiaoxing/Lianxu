package app.lianxu.independent

import org.junit.Assert.*
import org.junit.Test

class MemoryFinishTest {
    @Test fun recallDefaultsOnWhileWriteRemainsOff() {
        val defaults=MemoryRules()
        assertTrue(defaults.proactiveRecall);assertFalse(defaults.immediateWrite)
        assertTrue(defaults.copy(proactiveRecall=true).valid())
        assertTrue(defaults.copy(immediateWrite=true).valid())
        assertEquals(15,defaults.relatedCount)
    }
    @Test fun recallLimitsRejectOverflowAndInconsistentBudgets() {
        val r=MemoryRules()
        listOf(r.copy(recallRounds=0),r.copy(recallRounds=101),r.copy(recallTokens=255),r.copy(recallTokens=64001),r.copy(recallPerCall=127),r.copy(recallPerCall=4001)).forEach{assertFalse(it.valid())}
        assertTrue(r.copy(recallRounds=100,recallTokens=64000,recallPerCall=64000).valid())
    }
    @Test fun birthdayDoesNotInventYearAndLeapDayIsPreserved() {
        assertEquals(null to "02-29",MemoryDates.birthday("2月29日"))
        assertEquals("2000-02-29" to "02-29",MemoryDates.birthday("2000年2月29日"))
        assertEquals(null to null,MemoryDates.birthday("2001年2月29日"))
        assertEquals(null to null,MemoryDates.birthday("不知道生日"))
        assertEquals(null to null,MemoryDates.birthday("4月31日"))
    }
    @Test fun birthdayRequiresTheWholeExpressionInsteadOfFirstDateInText() {
        for(value in listOf("5月20日和6月1日","我的生日是5月20日","2000年2月29日或3月1日","01-02和03-04"))
            assertEquals(value,null to null,MemoryDates.birthday(value))
        assertEquals(null to "05-20",MemoryDates.birthday("5月20日"))
        assertEquals(null to "01-20",MemoryDates.birthday("１月２０日"))
        assertEquals("2000-02-29" to "02-29",MemoryDates.birthday(" 2000-02-29 "))
    }
    @Test fun annualDateValidationUsesLeapCapableMonthDay() {
        assertEquals("02-29",MemoryDates.monthDay("02-29"))
        for(value in listOf("2-29","02-30","13-01","00-01")) assertTrue(runCatching{MemoryDates.monthDay(value)}.isFailure)
    }
}
