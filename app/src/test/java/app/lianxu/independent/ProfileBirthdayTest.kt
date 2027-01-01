package app.lianxu.independent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class ProfileBirthdayTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun validatesStrictFormatsAndRejectsInvalidDates() {
        for (valid in listOf("", "2006-05-12", "2024-02-29", "1900-01-01", "2100-12-31", "05-12", "02-29")) {
            assertTrue("expected valid: $valid", ProfileBirthday.isValid(valid))
        }
        for (invalid in listOf(
            "2025-02-29", "2024-13-01", "2024-1-1", "02-30", "04-31", "00-10",
            "1899-12-31", "2101-01-01", "2006/05/12", "5-12", "abc", "2006-05-12-01",
        )) {
            assertFalse("expected invalid: $invalid", ProfileBirthday.isValid(invalid))
        }
        assertEquals("2006-05-12", ProfileBirthday.normalize(" 2006-05-12 "))
        assertEquals("", ProfileBirthday.normalize("2025-02-29"))
    }

    @Test fun computesGregorianAgeIncludingLeapDayAndFutureDates() {
        // Regular date
        assertEquals(19, ProfileBirthday.ageOn("2006-05-12", LocalDate.of(2026, 5, 11)))
        assertEquals(20, ProfileBirthday.ageOn("2006-05-12", LocalDate.of(2026, 5, 12)))
        assertEquals(20, ProfileBirthday.ageOn("2006-05-12", LocalDate.of(2026, 12, 31)))
        // Feb 29 rolls to Feb 28 in non-leap year 2025
        assertEquals(24, ProfileBirthday.ageOn("2000-02-29", LocalDate.of(2025, 2, 27)))
        assertEquals(25, ProfileBirthday.ageOn("2000-02-29", LocalDate.of(2025, 2, 28)))
        assertEquals(25, ProfileBirthday.ageOn("2000-02-29", LocalDate.of(2025, 3, 1)))
        // Leap year 2024 checks exact Feb 29
        assertEquals(23, ProfileBirthday.ageOn("2000-02-29", LocalDate.of(2024, 2, 28)))
        assertEquals(24, ProfileBirthday.ageOn("2000-02-29", LocalDate.of(2024, 2, 29)))
        // Future date never produces negative age
        assertNull(ProfileBirthday.ageOn("2030-01-01", LocalDate.of(2026, 5, 12)))
        assertNull(ProfileBirthday.displayAge("2030-01-01", LocalDate.of(2026, 5, 12)))
        // Month-day only has no age
        assertNull(ProfileBirthday.ageOn("05-12", LocalDate.of(2026, 5, 12)))
        assertNull(ProfileBirthday.displayAge("05-12", LocalDate.of(2026, 5, 12)))
        assertEquals("5 月 12 日", ProfileBirthday.displayDate("05-12"))
        assertEquals("2006 年 5 月 12 日", ProfileBirthday.displayDate("2006-05-12"))
        assertEquals("未设置", ProfileBirthday.displayDate(""))
        assertEquals("生日：5月12日", ProfileBirthday.promptLine("05-12", LocalDate.of(2026, 5, 12)))
        assertEquals("出生日期：2006年5月12日（当前 20 周岁）", ProfileBirthday.promptLine("2006-05-12", LocalDate.of(2026, 5, 12)))
        assertEquals("出生日期：2006年5月12日", ProfileBirthday.promptLine("2006-05-12", null))
        assertEquals("出生日期：2030年1月1日", ProfileBirthday.promptLine("2030-01-01", LocalDate.of(2026, 5, 12)))
    }

    @Test fun userPersonaAndRolePromptStoreRoundTripAndOmitEmptyBirthday() {
        val empty = UserPersona("甲", "小甲", "介绍")
        val emptyJson = JsonParser.parseString(empty.encode()).asJsonObject
        assertFalse(emptyJson.has("birthday"))
        assertEquals(empty, UserPersona.decode(empty.encode()))

        val full = UserPersona("甲", "小甲", "介绍", "2006-05-12")
        val fullJson = JsonParser.parseString(full.encode()).asJsonObject
        assertEquals("2006-05-12", fullJson["birthday"].asString)
        assertEquals(full, UserPersona.decode(full.encode()))
        assertTrue(UserPersona(birthday = "05-12").configured)

        // Legacy 4-key payload decodes cleanly; invalid birthday and unknown key are rejected.
        assertEquals("", UserPersona.decode("""{"version":1,"name":"甲","address":"","introduction":""}""").birthday)
        assertTrue(runCatching { UserPersona.decode("""{"version":1,"name":"甲","address":"","introduction":"","birthday":"2025-02-29"}""") }.isFailure)
        assertTrue(runCatching { UserPersona.decode("""{"version":1,"name":"甲","address":"","introduction":"","extra":"x"}""") }.isFailure)

        val roleEmpty = RolePrompts(characterDefinition = "设定")
        assertFalse(JsonParser.parseString(RolePromptStore.encode(roleEmpty)).asJsonObject.has("birthday"))
        val roleFull = RolePrompts(characterDefinition = "设定", birthday = "2000-02-29")
        assertEquals("2000-02-29", RolePromptStore.decode(RolePromptStore.encode(roleFull)).birthday)
        assertEquals("", RolePromptStore.decode("""{"characterDefinition":"设定","birthday":"2025-02-29"}""").birthday)
    }

    @Test fun roleArchiveValidatesBirthdayField() {
        fun root(prompts: JsonObject) = JsonParser.parseString(
            """{"scope":"role","character":{"id":"s","name":"林澈","bio":"简介","prompt":"","tone":0},"prompts":$prompts,"records":{}}"""
        ).asJsonObject
        fun roundTrip(r: JsonObject) = ByteArrayOutputStream().also { RoleArchive.write(r, it) }.toByteArray()

        for (ok in listOf("", "2006-05-12", "05-12")) {
            val bytes = roundTrip(root(JsonObject().apply { addProperty("birthday", ok) }))
            val parsed = RoleArchive.read(bytes.inputStream()).root()["prompts"].asJsonObject
            assertEquals(ok, parsed["birthday"].asString)
        }
        for (bad in listOf("2025-02-29", "2024-1-1", "13-01")) {
            assertTrue("expected reject for $bad", runCatching {
                roundTrip(root(JsonObject().apply { addProperty("birthday", bad) }))
            }.isFailure)
        }
        assertTrue(runCatching {
            roundTrip(root(JsonObject().apply { addProperty("birthday", 20060512) }))
        }.isFailure)
    }

    @Test fun promptInjectsFrozenAgeInDailyAndCardModesWhileProfileDefaultStaysStableAcrossMidnight() {
        val friend = Friend("r", "林间", "温柔沉稳")
        val persona = UserPersona("小周", "阿周", "爱画水彩", birthday = "2006-05-12")
        val roleDaily = RolePrompts(characterDefinition = "画室伙伴", birthday = "2001-05-12")
        val roleCard = roleDaily.copy(cardStyleMode = "card", cardSystemPrompt = "原卡设定")

        // Default profile(today = null) is identical across days -> midnight rollover never triggers SOURCE_CHANGED.
        val stableProfile = CompanionPrompt.profile(friend, roleDaily, persona)
        assertTrue("出生日期：2001年5月12日" in stableProfile)
        assertTrue("出生日期：2006年5月12日" in stableProfile)
        assertFalse("周岁" in stableProfile)

        val beforeBday: Instant = LocalDateTime.of(2026, 5, 11, 23, 59).atZone(zone).toInstant()
        val onBday: Instant = LocalDateTime.of(2026, 5, 12, 0, 1).atZone(zone).toInstant()
        for (prompts in listOf(roleDaily, roleCard)) {
            val sysBefore = (CompanionPrompt.build(friend, prompts, emptyList(), "你好", persona = persona, now = beforeBday, zone = zone) as PromptBuild.Ready).request.messages.first().content
            assertTrue("出生日期：2001年5月12日（当前 24 周岁）" in sysBefore)
            assertTrue("出生日期：2006年5月12日（当前 19 周岁）" in sysBefore)

            val sysOn = (CompanionPrompt.build(friend, prompts, emptyList(), "生日快乐", persona = persona, now = onBday, zone = zone) as PromptBuild.Ready).request.messages.first().content
            assertTrue("出生日期：2001年5月12日（当前 25 周岁）" in sysOn)
            assertTrue("出生日期：2006年5月12日（当前 20 周岁）" in sysOn)
        }
        assertEquals(stableProfile, CompanionPrompt.profile(friend, roleDaily, persona))
    }

    @Test fun formatsAsciiUnderArabicLocaleAndSurvivesPersonaRoundTrip() {
        val original = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"))
            val full = ProfileBirthday.formatFull(2006, 5, 12)
            val md = ProfileBirthday.formatMonthDay(5, 12)
            assertEquals("2006-05-12", full)
            assertEquals("05-12", md)
            assertTrue(ProfileBirthday.isValid(full))
            assertTrue(ProfileBirthday.isValid(md))

            for (value in listOf(full, md)) {
                val persona = UserPersona("甲", "小甲", "介绍", birthday = value)
                assertTrue(persona.valid())
                assertEquals(persona, UserPersona.decode(persona.encode()))
                val roleRoot = JsonParser.parseString(
                    """{"scope":"role","character":{"id":"s","name":"林澈","bio":"简介","prompt":"","tone":0},"prompts":{"birthday":"$value"},"records":{}}"""
                ).asJsonObject
                val bytes = ByteArrayOutputStream().also { RoleArchive.write(roleRoot, it) }.toByteArray()
                assertEquals(value, RoleArchive.read(bytes.inputStream()).root()["prompts"].asJsonObject["birthday"].asString)
            }
        } finally {
            java.util.Locale.setDefault(original)
        }
    }
}
