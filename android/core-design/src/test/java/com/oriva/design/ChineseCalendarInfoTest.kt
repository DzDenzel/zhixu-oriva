package com.oriva.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChineseCalendarInfoTest {
    @Test
    fun `regular lunar months and spring festival dates match almanac`() {
        val day2026 = checkNotNull(ChineseCalendarInfo.fromIsoDate("2026-12-02"))
        assertEquals(2026, day2026.lunarYear)
        assertEquals(10, day2026.lunarMonth)
        assertEquals(24, day2026.lunarDay)
        assertFalse(day2026.isLeapMonth)
        assertEquals("丙午", day2026.ganZhiYear)
        assertEquals("十月", day2026.lunarMonthName)
        assertEquals("廿四", day2026.lunarDayName)
        assertEquals("丙午年十月廿四", day2026.headerSummary)

        val cny2025 = checkNotNull(ChineseCalendarInfo.fromIsoDate("2025-01-29"))
        assertEquals(1, cny2025.lunarMonth)
        assertEquals(1, cny2025.lunarDay)
        assertEquals("乙巳", cny2025.ganZhiYear)
        assertEquals("春节", cny2025.traditionalFestival)
        assertEquals("春节", cny2025.primarySubLabel)

        val cny2026 = checkNotNull(ChineseCalendarInfo.fromIsoDate("2026-02-17"))
        assertEquals(1, cny2026.lunarMonth)
        assertEquals(1, cny2026.lunarDay)
        assertEquals("丙午", cny2026.ganZhiYear)
        assertEquals("春节", cny2026.primarySubLabel)
    }

    @Test
    fun `leap months display leap month name on first day`() {
        // 2025 has a leap 6th month starting 2025-07-25
        val leapFirst = checkNotNull(ChineseCalendarInfo.fromIsoDate("2025-07-25"))
        assertTrue(leapFirst.isLeapMonth)
        assertEquals(6, leapFirst.lunarMonth)
        assertEquals(1, leapFirst.lunarDay)
        assertEquals("闰六月", leapFirst.lunarMonthName)
        assertEquals("闰六月", leapFirst.primarySubLabel)

        // 2023 has a leap 2nd month starting 2023-03-22
        val leap2023 = checkNotNull(ChineseCalendarInfo.fromIsoDate("2023-03-22"))
        assertTrue(leap2023.isLeapMonth)
        assertEquals(2, leap2023.lunarMonth)
        assertEquals(1, leap2023.lunarDay)
        assertEquals("闰二月", leap2023.primarySubLabel)
    }

    @Test
    fun `solar terms accurately hit Qingming and Winter Solstice across 2024 to 2027`() {
        assertEquals("清明", ChineseCalendarInfo.fromIsoDate("2024-04-04")?.solarTerm)
        assertEquals("清明", ChineseCalendarInfo.fromIsoDate("2025-04-04")?.solarTerm)
        assertEquals("清明", ChineseCalendarInfo.fromIsoDate("2026-04-05")?.solarTerm)
        assertEquals("清明", ChineseCalendarInfo.fromIsoDate("2027-04-05")?.solarTerm)

        assertEquals("冬至", ChineseCalendarInfo.fromIsoDate("2024-12-21")?.solarTerm)
        assertEquals("冬至", ChineseCalendarInfo.fromIsoDate("2025-12-21")?.solarTerm)
        assertEquals("冬至", ChineseCalendarInfo.fromIsoDate("2026-12-22")?.solarTerm)
        assertEquals("冬至", ChineseCalendarInfo.fromIsoDate("2027-12-22")?.solarTerm)
    }

    @Test
    fun `statutory holidays and compensatory workdays for 2025 and 2026 are accurately marked`() {
        // 2025 Spring Festival rest + workdays
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2025-01-26")?.holidayBadge)
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2025-01-28")?.holidayBadge)
        assertEquals("除夕", ChineseCalendarInfo.fromIsoDate("2025-01-28")?.primarySubLabel)
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2025-02-04")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2025-02-08")?.holidayBadge)

        // 2025 National Day + Mid-Autumn
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2025-09-28")?.holidayBadge)
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2025-10-01")?.holidayBadge)
        assertEquals("国庆", ChineseCalendarInfo.fromIsoDate("2025-10-01")?.primarySubLabel)
        assertEquals("中秋", ChineseCalendarInfo.fromIsoDate("2025-10-06")?.primarySubLabel)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2025-10-11")?.holidayBadge)

        // 2026 New Year, Spring Festival, Labor Day, National Day
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2026-01-01")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2026-01-04")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2026-02-14")?.holidayBadge)
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2026-02-15")?.holidayBadge)
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2026-02-23")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2026-02-28")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2026-05-09")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2026-09-20")?.holidayBadge)
        assertEquals(HolidayBadge.REST, ChineseCalendarInfo.fromIsoDate("2026-10-01")?.holidayBadge)
        assertEquals(HolidayBadge.WORK, ChineseCalendarInfo.fromIsoDate("2026-10-10")?.holidayBadge)
    }

    @Test
    fun `invalid and out-of-range dates return null safely`() {
        assertNull(ChineseCalendarInfo.fromIsoDate(""))
        assertNull(ChineseCalendarInfo.fromIsoDate("2025-02-29"))
        assertNull(ChineseCalendarInfo.fromIsoDate("1900-12-31"))
        assertNull(ChineseCalendarInfo.fromIsoDate("2101-01-01"))
    }
}
