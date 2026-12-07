package com.oriva.feature.settings

import com.oriva.app.security.PermissionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionSettingsStateTest {
    @Test
    fun `ungranted notification permission prompts to enable instead of claiming suppressed`() {
        val ui = notificationPermissionUi(granted = false, reminderCanAlert = false)
        assertEquals("去开启", ui.status)
        assertEquals(PermissionKind.NOTIFICATIONS.consequence, ui.detail)
        assertFalse(ui.healthy)
    }

    @Test
    fun `granted notification permission with downgraded channel reports suppressed`() {
        val ui = notificationPermissionUi(granted = true, reminderCanAlert = false)
        assertEquals("不会弹出", ui.status)
        assertEquals("提醒不会弹出，点按前往系统设置调整", ui.detail)
        assertFalse(ui.healthy)
    }

    @Test
    fun `granted notification permission with alertable channel reports enabled`() {
        val ui = notificationPermissionUi(granted = true, reminderCanAlert = true)
        assertEquals("已开启", ui.status)
        assertEquals(PermissionKind.NOTIFICATIONS.consequence, ui.detail)
        assertTrue(ui.healthy)
    }
}
