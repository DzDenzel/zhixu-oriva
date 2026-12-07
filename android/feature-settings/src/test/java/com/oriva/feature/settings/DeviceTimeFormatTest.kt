package com.oriva.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class DeviceTimeFormatTest {
    private val tz = TimeZone.getTimeZone("Asia/Shanghai")
    private val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { timeZone = tz }
        .parse("2026-12-07 10:30:00")!!.time

    @Test
    fun `formats offset timestamp on same day as today`() {
        assertEquals("今天 00:49", formatDeviceOnlineTime("2026-12-07T00:49:12+08:00", now, tz))
        assertEquals("今天 08:15", formatDeviceOnlineTime("2026-12-07T00:15:00.123Z", now, tz))
        assertEquals("今天 08:15", formatDeviceOnlineTime("2026-12-07T00:15:00.5Z", now, tz))
        assertEquals("今天 08:15", formatDeviceOnlineTime("2026-12-07T00:15:00.123456+00:00", now, tz))
    }

    @Test
    fun `formats legacy offsetless timestamp as UTC`() {
        assertEquals("今天 09:05", formatDeviceOnlineTime("2026-12-07 01:05:00", now, tz))
    }

    @Test
    fun `formats earlier dates in same year and previous year`() {
        assertEquals("12-03 18:24", formatDeviceOnlineTime("2026-12-03T18:24:00+08:00", now, tz))
        assertEquals("2025-11-30 23:59", formatDeviceOnlineTime("2025-11-30T23:59:00+08:00", now, tz))
    }

    @Test
    fun `returns unknown for blank or malformed values`() {
        assertEquals("未知", formatDeviceOnlineTime(null, now, tz))
        assertEquals("未知", formatDeviceOnlineTime("  ", now, tz))
        assertEquals("未知", formatDeviceOnlineTime("not-a-date", now, tz))
    }
}
