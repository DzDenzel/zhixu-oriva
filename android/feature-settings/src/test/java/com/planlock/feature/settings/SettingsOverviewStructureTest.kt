package com.planlock.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsOverviewStructureTest {
    @Test
    fun `overview keeps three cohesive sections and exposes every item once`() {
        val sections = SettingsOverviewStructure.sections

        assertEquals(listOf("偏好与体验", "账号与多端", "安全与系统"), sections.map { it.title })
        assertEquals(
            listOf("外观与天气", "基础工具不计入分心", "插件与工坊"),
            sections[0].items.map { it.title },
        )
        assertEquals(
            listOf("账号与设备", "后端连接"),
            sections[1].items.map { it.title },
        )
        assertEquals(
            listOf("安全保护与备用密码", "权限与系统能力"),
            sections[2].items.map { it.title },
        )

        val items = sections.flatMap { it.items }
        assertEquals(SettingsOverviewItem.entries.toList(), items)
        assertEquals(7, items.distinct().size)
        assertTrue(sections.all { it.items.isNotEmpty() })
    }

    @Test
    fun `basic tools is inline switch without dedicated subpage and domains match cohesive routes`() {
        assertTrue(SettingsOverviewItem.BASIC_TOOLS.isInlineSwitch)
        assertNull(SettingsOverviewItem.BASIC_TOOLS.domain)
        assertFalse(SettingsOverviewItem.PERMISSIONS.isInlineSwitch)
        assertNull(SettingsOverviewItem.PERMISSIONS.domain)

        val domainItems = SettingsOverviewItem.entries.filter { it.domain != null }
        assertEquals(SettingsDomain.entries.toList(), domainItems.map { it.domain })
        assertTrue(domainItems.none { it.isInlineSwitch })
        assertEquals(
            listOf("appearance", "plugins", "account", "connection", "security"),
            SettingsDomain.entries.map { it.route },
        )
    }
}
