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

    @Test
    fun `all 73049 supported Gregorian dates round trip including leap months`() {
        for (year in ChineseCalendarInfo.MIN_YEAR..ChineseCalendarInfo.MAX_YEAR) {
            val terms = mutableListOf<String>()
            for (month in 1..12) {
                for (day in 1..ChineseCalendarInfo.solarMonthDays(year, month)) {
                    val date = checkNotNull(ChineseCalendarInfo.fromGregorian(year, month, day))
                    val result = ChineseCalendarInfo.toGregorian(
                        date.lunarYear, date.lunarMonth, date.lunarDay, date.isLeapMonth,
                    )
                    assertEquals(date.isoDate, result?.isoDate)
                    date.solarTerm?.let(terms::add)
                }
            }
            assertEquals("Gregorian year $year", 24, terms.size)
            assertEquals("Gregorian year $year", 24, terms.toSet().size)
        }
    }

    @Test
    fun `inverse validates leap months smaller months and supported bounds`() {
        fun iso(year: Int, month: Int, day: Int, leap: Boolean = false) =
            ChineseCalendarInfo.toGregorian(year, month, day, leap)?.isoDate
        assertEquals("2025-07-25", iso(2025, 6, 1, true))
        assertEquals("2025-08-22", iso(2025, 6, 29, true))
        assertNull(iso(2025, 6, 30, true))
        assertNull(iso(2025, 7, 1, true))
        assertNull(iso(2026, 12, 30))
        assertNull(iso(2026, 0, 1))
        assertNull(iso(2026, 13, 1))
        assertNull(iso(2026, 1, 0))
        assertNull(iso(2026, 1, 31))
        assertNull(iso(1900, 1, 1))
        assertNull(iso(2100, 12, 29))
        assertNull(iso(Int.MAX_VALUE, 1, 1))
        assertEquals("2018-11-07", iso(2018, 9, 30))
        assertEquals("2018-11-08", iso(2018, 10, 1))
        assertEquals("2030-02-02", iso(2029, 12, 30))
        assertEquals("2030-02-03", iso(2030, 1, 1))
        assertEquals("2033-12-22", iso(2033, 11, 1, true))
        val eve = ChineseCalendarInfo.toGregorian(2026, 12, 29)
        assertEquals("2027-02-05", eve?.isoDate)
        assertEquals("除夕", eve?.primarySubLabel)
        val newYear = ChineseCalendarInfo.toGregorian(2027, 1, 1)
        assertEquals("2027-02-06", newYear?.isoDate)
        assertEquals("春节", newYear?.primarySubLabel)
    }

    @Test
    fun `all HKO midnight solar term corrections use the official civil day`() {
        val cases = mapOf(
            "1912-10-09" to "寒露", "1912-11-23" to "小雪", "1913-09-24" to "秋分",
            "1923-02-19" to "雨水", "1927-09-08" to "白露", "1928-06-21" to "夏至",
            "1950-04-20" to "谷雨", "1951-12-23" to "冬至", "1979-01-21" to "大寒",
            "2014-03-06" to "惊蛰", "2016-07-07" to "小暑", "2045-07-07" to "小暑",
            "2047-03-06" to "惊蛰", "2051-03-20" to "春分", "2082-01-20" to "大寒",
            "2097-05-05" to "立夏",
        )
        cases.forEach { (iso, expected) ->
            assertEquals(iso, expected, ChineseCalendarInfo.fromIsoDate(iso)?.solarTerm)
        }
    }

    @Test
    fun `each 2027 date has the exact statutory badge and rest dates have a festival label`() {
        val year = java.time.Year.of(2027)
        val dates = (1..year.length()).map(year::atDay)
        val rest = setOf(
            "01-01", "01-02", "01-03", "02-05", "02-06", "02-07", "02-08", "02-09", "02-10",
            "02-11", "02-12", "02-13", "04-03", "04-04", "04-05", "05-01", "05-02", "05-03",
            "05-04", "05-05", "06-09", "09-15", "10-01", "10-02", "10-03", "10-04", "10-05",
            "10-06", "10-07",
        )
        val work = setOf("01-31", "02-14", "05-08", "09-26", "10-09")
        for (date in dates) {
            val iso = date.toString()
            val expected = when (iso.substring(5)) {
                in rest -> HolidayBadge.REST
                in work -> HolidayBadge.WORK
                else -> null
            }
            val actual = checkNotNull(ChineseCalendarInfo.fromIsoDate(iso))
            assertEquals(iso, expected, actual.holidayBadge)
            assertEquals(iso, expected == HolidayBadge.REST, actual.statutoryHoliday != null)
        }
        assertEquals("劳动节", ChineseCalendarInfo.fromIsoDate("2026-05-02")?.primarySubLabel)
        assertEquals("劳动节", ChineseCalendarInfo.fromIsoDate("2027-05-05")?.primarySubLabel)
    }
}
