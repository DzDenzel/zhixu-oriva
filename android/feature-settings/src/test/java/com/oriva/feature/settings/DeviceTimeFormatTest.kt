package com.oriva.feature.settings

import com.oriva.app.api.dto.DeviceDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun `deduplicates embedded ip in coarse location`() {
        assertEquals("127.0.0.1 · 本机回环", formatDeviceLoginLocation("127.0.0.1", "本机回环 (127.0.0.1)"))
        assertEquals("0:0:0:0:0:0:0:1 · 本机回环", formatDeviceLoginLocation("0:0:0:0:0:0:0:1", "本机回环 (0:0:0:0:0:0:0:1)"))
        assertEquals("127.0.0.1", formatDeviceLoginLocation("127.0.0.1", "127.0.0.1"))
        assertEquals("203.0.113.5 · 中国 广东", formatDeviceLoginLocation("203.0.113.5", "中国 广东"))
        assertEquals("中国 广东", formatDeviceLoginLocation(null, "中国 广东"))
        assertNull(formatDeviceLoginLocation(" ", ""))
    }

    @Test
    fun `splits device row metadata into two atomic lines without breaking today label`() {
        val device = DeviceDto(
            id = 1L,
            deviceName = "Safari · Windows",
            platform = "web",
            deviceUid = "web-1",
            isPrimary = false,
            online = true,
            keyBound = true,
            lastOnlineAt = "2026-12-07T00:49:12+08:00",
            lastLoginAt = "2026-12-07T00:49:12+08:00",
            lastLoginIp = "127.0.0.1",
            lastLoginLocation = "本机回环 (127.0.0.1)",
        )
        val (line1, line2) = formatDeviceRowLines(device, now, tz)
        assertEquals("网页端 · 密钥已绑定", line1)
        assertEquals("上次登录\u00A0今\u2060天\u00A000:49 · 127.0.0.1 · 本机回环 · 最近在线\u00A0今\u2060天\u00A000:49", line2)

        val (currentLine1, _) = formatDeviceRowLines(device.copy(isPrimary = true), now, tz, isCurrent = true)
        assertEquals("网页端 · 当前设备 · 主设备 · 密钥已绑定", currentLine1)
    }
}
