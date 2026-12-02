package com.oriva.design

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sin

enum class HolidayBadge(val label: String) {
    REST("休"),
    WORK("班"),
}

data class ChineseDateInfo(
    val isoDate: String,
    val solarYear: Int,
    val solarMonth: Int,
    val solarDay: Int,
    val lunarYear: Int,
    val lunarMonth: Int,
    val lunarDay: Int,
    val isLeapMonth: Boolean,
    val ganZhiYear: String,
    val zodiac: String,
    val lunarMonthName: String,
    val lunarDayName: String,
    val solarTerm: String?,
    val traditionalFestival: String?,
    val holidayBadge: HolidayBadge?,
    val statutoryHoliday: String? = null,
) {
    val primarySubLabel: String
        get() = when {
            traditionalFestival != null -> traditionalFestival
            statutoryHoliday != null -> statutoryHoliday
            solarTerm != null -> solarTerm
            lunarDay == 1 -> lunarMonthName
            else -> lunarDayName
        }

    val headerSummary: String
        get() = "${ganZhiYear}年${lunarMonthName}${lunarDayName}"
}

/**
 * Pure Kotlin, offline, deterministic Chinese lunar calendar (1901-2100),
 * 24 solar terms (Meeus apparent solar longitude in UTC+8), traditional festivals,
 * and 2024-2027 China statutory holidays / compensatory workdays.
 */
object ChineseCalendarInfo {
    const val MIN_YEAR = 1901
    const val MAX_YEAR = 2100

    // Calibrated against the Hong Kong Observatory Gregorian?lunar tables.
    private val LUNAR_INFO = intArrayOf(
        0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2,
        0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977,
        0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970,
        0x06566, 0x0d4a0, 0x0ea50, 0x16a95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950,
        0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557,
        0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0,
        0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0,
        0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6,
        0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570,
        0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x05ac0, 0x0ab60, 0x096d5, 0x092e0,
        0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5,
        0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930,
        0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530,
        0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45,
        0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0,
        0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06aa0, 0x1a6c4, 0x0aae0,
        0x092e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4,
        0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0,
        0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160,
        0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252,
        0x0d520,
    )

    private val HEAVENLY_STEMS = arrayOf("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸")
    private val EARTHLY_BRANCHES = arrayOf("子", "丑", "寅", "卯", "辰", "巳", "午", "未", "申", "酉", "戌", "亥")
    private val ZODIAC_ANIMALS = arrayOf("鼠", "牛", "虎", "兔", "龙", "蛇", "马", "羊", "猴", "鸡", "狗", "猪")
    private val LUNAR_MONTHS = arrayOf("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")
    private val CHINESE_DIGITS = arrayOf("日", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十")
    private val TERM_NAMES = arrayOf(
        "春分", "清明", "谷雨", "立夏", "小满", "芒种",
        "夏至", "小暑", "大暑", "立秋", "处暑", "白露",
        "秋分", "寒露", "霜降", "立冬", "小雪", "大雪",
        "冬至", "小寒", "大寒", "立春", "雨水", "惊蛰",
    )

    // HKO dates for terms whose estimated instant falls on the wrong side of CST midnight.
    private val SOLAR_TERM_CORRECTIONS = mapOf(
        (1912 to "寒露") to (10 to 9),
        (1912 to "小雪") to (11 to 23),
        (1913 to "秋分") to (9 to 24),
        (1923 to "雨水") to (2 to 19),
        (1927 to "白露") to (9 to 8),
        (1928 to "夏至") to (6 to 21),
        (1950 to "谷雨") to (4 to 20),
        (1951 to "冬至") to (12 to 23),
        (1979 to "大寒") to (1 to 21),
        (2014 to "惊蛰") to (3 to 6),
        (2016 to "小暑") to (7 to 7),
        (2045 to "小暑") to (7 to 7),
        (2047 to "惊蛰") to (3 to 6),
        (2051 to "春分") to (3 to 20),
        (2082 to "大寒") to (1 to 20),
        (2097 to "立夏") to (5 to 5),
    )

    private val solarTermCache = ConcurrentHashMap<Int, Map<Int, String>>()

    private data class Holiday(val badge: HolidayBadge, val name: String? = null)

    private val HOLIDAYS: Map<String, Holiday> = buildMap {
        fun work(vararg dates: String) = dates.forEach { put(it, Holiday(HolidayBadge.WORK)) }
        fun rest(name: String, year: Int, month: Int, startDay: Int, endDay: Int = startDay) {
            val holiday = Holiday(HolidayBadge.REST, name)
            for (day in startDay..endDay) {
                put("%04d-%02d-%02d".format(Locale.US, year, month, day), holiday)
            }
        }

        // 2024 年国务院办公厅节假日安排
        rest("元旦", 2024, 1, 1)
        rest("春节", 2024, 2, 10, 17)
        work("2024-02-04", "2024-02-18")
        rest("清明", 2024, 4, 4, 6)
        work("2024-04-07")
        rest("劳动节", 2024, 5, 1, 5)
        work("2024-04-28", "2024-05-11")
        rest("端午", 2024, 6, 8, 10)
        rest("中秋", 2024, 9, 15, 17)
        work("2024-09-14")
        rest("国庆", 2024, 10, 1, 7)
        work("2024-09-29", "2024-10-12")

        // 2025 年国务院办公厅节假日安排
        rest("元旦", 2025, 1, 1)
        rest("春节", 2025, 1, 28, 31)
        rest("春节", 2025, 2, 1, 4)
        work("2025-01-26", "2025-02-08")
        rest("清明", 2025, 4, 4, 6)
        rest("劳动节", 2025, 5, 1, 5)
        work("2025-04-27")
        rest("端午", 2025, 5, 31, 31)
        rest("端午", 2025, 6, 1, 2)
        rest("国庆", 2025, 10, 1, 8)
        work("2025-09-28", "2025-10-11")

        // 2026 年国务院办公厅节假日安排
        rest("元旦", 2026, 1, 1, 3)
        work("2026-01-04")
        rest("春节", 2026, 2, 15, 23)
        work("2026-02-14", "2026-02-28")
        rest("清明", 2026, 4, 4, 6)
        rest("劳动节", 2026, 5, 1, 5)
        work("2026-05-09")
        rest("端午", 2026, 6, 19, 21)
        rest("中秋", 2026, 9, 25, 27)
        rest("国庆", 2026, 10, 1, 7)
        work("2026-09-20", "2026-10-10")

        // 国办发明电〔2026〕10号
        rest("元旦", 2027, 1, 1, 3)
        rest("春节", 2027, 2, 5, 13)
        work("2027-01-31", "2027-02-14")
        rest("清明", 2027, 4, 3, 5)
        rest("劳动节", 2027, 5, 1, 5)
        work("2027-05-08")
        rest("端午", 2027, 6, 9)
        rest("中秋", 2027, 9, 15)
        rest("国庆", 2027, 10, 1, 7)
        work("2027-09-26", "2027-10-09")
    }

    private val BASE_EPOCH_DAY = daysFromCivil(1900, 1, 31)

    fun fromIsoDate(isoDate: String): ChineseDateInfo? {
        if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(isoDate)) return null
        val y = isoDate.substring(0, 4).toIntOrNull() ?: return null
        val m = isoDate.substring(5, 7).toIntOrNull() ?: return null
        val d = isoDate.substring(8, 10).toIntOrNull() ?: return null
        return fromGregorian(y, m, d)
    }

    fun daysInclusive(startIso: String?, endIso: String?): Int? {
        val start = startIso?.let(::fromIsoDate) ?: return null
        val end = endIso?.let(::fromIsoDate) ?: return null
        val diff = daysFromCivil(end.solarYear, end.solarMonth, end.solarDay) -
            daysFromCivil(start.solarYear, start.solarMonth, start.solarDay)
        return if (diff >= 0) diff + 1 else null
    }

    /** Returns a date within the supported Gregorian years, including 1900 lunar dates in early 1901. */
    fun toGregorian(
        lunarYear: Int,
        lunarMonth: Int,
        lunarDay: Int,
        isLeapMonth: Boolean = false,
    ): ChineseDateInfo? {
        if (lunarYear !in 1900..MAX_YEAR || lunarMonth !in 1..12) return null
        val leap = leapMonth(lunarYear)
        if (isLeapMonth && lunarMonth != leap) return null
        val monthLength = if (isLeapMonth) leapDays(lunarYear) else monthDays(lunarYear, lunarMonth)
        if (lunarDay !in 1..monthLength) return null

        var epochDay = BASE_EPOCH_DAY + lunarDay - 1
        for (year in 1900 until lunarYear) epochDay += lunarYearDays(year)
        for (month in 1 until lunarMonth) epochDay += monthDays(lunarYear, month)
        if (leap in 1 until lunarMonth) epochDay += leapDays(lunarYear)
        if (isLeapMonth) epochDay += monthDays(lunarYear, lunarMonth)
        val (year, month, day) = civilFromDays(epochDay)
        return fromGregorian(year, month, day)
    }

    fun fromGregorian(year: Int, month: Int, day: Int): ChineseDateInfo? {
        if (year !in MIN_YEAR..MAX_YEAR) return null
        if (month !in 1..12) return null
        val maxDay = solarMonthDays(year, month)
        if (day !in 1..maxDay) return null

        var offset = daysFromCivil(year, month, day) - BASE_EPOCH_DAY
        var lunarYear = 1900
        while (lunarYear <= MAX_YEAR && offset > 0) {
            val yd = lunarYearDays(lunarYear)
            if (offset < yd) break
            offset -= yd
            lunarYear++
        }
        val leap = leapMonth(lunarYear)
        var isLeap = false
        var lunarMonth = 1
        while (lunarMonth <= 12 && offset > 0) {
            val md = if (leap > 0 && lunarMonth == leap + 1 && !isLeap) {
                lunarMonth--
                isLeap = true
                leapDays(lunarYear)
            } else {
                monthDays(lunarYear, lunarMonth)
            }
            if (isLeap && lunarMonth == leap + 1) isLeap = false
            if (offset < md) break
            offset -= md
            lunarMonth++
        }
        if (offset == 0 && leap > 0 && lunarMonth == leap + 1) {
            if (isLeap) isLeap = false
            else {
                isLeap = true
                lunarMonth--
            }
        }
        val lunarDay = offset + 1

        val iso = "%04d-%02d-%02d".format(Locale.US, year, month, day)
        val stemIndex = ((lunarYear - 4) % 10 + 10) % 10
        val branchIndex = ((lunarYear - 4) % 12 + 12) % 12
        val ganZhi = HEAVENLY_STEMS[stemIndex] + EARTHLY_BRANCHES[branchIndex]
        val zodiac = ZODIAC_ANIMALS[branchIndex]
        val monthName = (if (isLeap) "闰" else "") + LUNAR_MONTHS[lunarMonth - 1] + "月"
        val dayName = formatLunarDay(lunarDay)
        val term = solarTermsForYear(year)[month * 100 + day]
        val festival = resolveFestival(month, day, lunarYear, lunarMonth, lunarDay, isLeap)
        val holiday = HOLIDAYS[iso]

        return ChineseDateInfo(
            isoDate = iso,
            solarYear = year,
            solarMonth = month,
            solarDay = day,
            lunarYear = lunarYear,
            lunarMonth = lunarMonth,
            lunarDay = lunarDay,
            isLeapMonth = isLeap,
            ganZhiYear = ganZhi,
            zodiac = zodiac,
            lunarMonthName = monthName,
            lunarDayName = dayName,
            solarTerm = term,
            traditionalFestival = festival,
            holidayBadge = holiday?.badge,
            statutoryHoliday = holiday?.name,
        )
    }

    internal fun solarMonthDays(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        else -> 0
    }

    internal fun isoDayOfWeek(year: Int, month: Int, day: Int): Int {
        // 1970-01-01 was Thursday (4). Returns ISO 1 (Mon)..7 (Sun).
        val days = daysFromCivil(year, month, day)
        return ((days + 3) % 7 + 7) % 7 + 1
    }

    private fun resolveFestival(
        solarMonth: Int,
        solarDay: Int,
        lunarYear: Int,
        lunarMonth: Int,
        lunarDay: Int,
        isLeap: Boolean,
    ): String? {
        if (!isLeap) {
            when {
                lunarMonth == 12 && lunarDay == monthDays(lunarYear, 12) -> return "除夕"
                lunarMonth == 1 && lunarDay == 1 -> return "春节"
                lunarMonth == 1 && lunarDay == 15 -> return "元宵"
                lunarMonth == 5 && lunarDay == 5 -> return "端午"
                lunarMonth == 7 && lunarDay == 7 -> return "七夕"
                lunarMonth == 8 && lunarDay == 15 -> return "中秋"
                lunarMonth == 9 && lunarDay == 9 -> return "重阳"
                lunarMonth == 12 && lunarDay == 8 -> return "腊八"
            }
        }
        return when (solarMonth * 100 + solarDay) {
            101 -> "元旦"
            501 -> "劳动节"
            1001 -> "国庆"
            else -> null
        }
    }

    private fun formatLunarDay(day: Int): String = when (day) {
        10 -> "初十"
        20 -> "二十"
        30 -> "三十"
        else -> {
            val prefix = when (day / 10) {
                0 -> "初"
                1 -> "十"
                2 -> "廿"
                else -> "三"
            }
            prefix + CHINESE_DIGITS[day % 10]
        }
    }

    private fun leapMonth(year: Int): Int = LUNAR_INFO[year - 1900] and 0xf
    private fun leapDays(year: Int): Int = if (leapMonth(year) != 0) {
        if ((LUNAR_INFO[year - 1900] and 0x10000) != 0) 30 else 29
    } else 0

    private fun monthDays(year: Int, month: Int): Int =
        if ((LUNAR_INFO[year - 1900] and (0x10000 shr month)) != 0) 30 else 29

    private fun lunarYearDays(year: Int): Int {
        var sum = 348
        var mask = 0x8000
        while (mask > 0x8) {
            if ((LUNAR_INFO[year - 1900] and mask) != 0) sum += 1
            mask = mask shr 1
        }
        return sum + leapDays(year)
    }

    private fun solarTermsForYear(year: Int): Map<Int, String> =
        solarTermCache.getOrPut(year) {
            buildMap {
                for (idx in TERM_NAMES.indices) {
                    val (m, d) = computeSolarTermCst(year, idx)
                    put(m * 100 + d, TERM_NAMES[idx])
                }
            }
        }

    private fun computeSolarTermCst(year: Int, idx: Int): Pair<Int, Int> {
        SOLAR_TERM_CORRECTIONS[year to TERM_NAMES[idx]]?.let { return it }
        val targetLon = (idx * 15.0) % 360.0
        val baseEpoch = if (idx < 19) daysFromCivil(year, 3, 21) else daysFromCivil(year, 1, 6)
        val offsetDays = if (idx < 19) idx * 15.218 else (idx - 19) * 15.218
        var jd = 2440587.5 + baseEpoch + offsetDays + 4.0 / 24.0 // ~12:00 CST in UTC JD
        repeat(5) {
            val lon = sunApparentLongitude(jd)
            val diff = ((targetLon - lon + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
            jd += diff / 0.985647
        }
        val cstEpochDay = floor(jd + 8.0 / 24.0 - 2440587.5).toInt()
        val (_, month, day) = civilFromDays(cstEpochDay)
        return month to day
    }

    private fun sunApparentLongitude(jd: Double): Double {
        val t = (jd - 2451545.0) / 36525.0
        val l0 = 280.46646 + 36000.76983 * t + 0.0003032 * t * t
        val mDeg = 357.52911 + 35999.05029 * t - 0.0001537 * t * t
        val mRad = mDeg * (PI / 180.0)
        val c = (1.914602 - 0.004817 * t - 0.000014 * t * t) * sin(mRad) +
            (0.019993 - 0.000101 * t) * sin(2.0 * mRad) +
            0.000289 * sin(3.0 * mRad)
        val trueLon = l0 + c
        val omega = (125.04 - 1934.136 * t) * (PI / 180.0)
        val appLon = trueLon - 0.00569 - 0.00478 * sin(omega)
        return ((appLon % 360.0) + 360.0) % 360.0
    }

    /** Howard Hinnant civil-calendar epoch-day conversion (1970-01-01 = 0). */
    internal fun daysFromCivil(year: Int, month: Int, day: Int): Int {
        val y = year - if (month <= 2) 1 else 0
        val era = if (y >= 0) y / 400 else (y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (month + if (month > 2) -3 else 9) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    private fun civilFromDays(zIn: Int): Triple<Int, Int, Int> {
        val z = zIn + 719468
        val era = if (z >= 0) z / 146097 else (z - 146096) / 146097
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = mp + if (mp < 10) 3 else -9
        return Triple(y + if (m <= 2) 1 else 0, m, d)
    }
}
