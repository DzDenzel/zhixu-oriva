package com.oriva.feature.settings

import androidx.datastore.preferences.core.preferencesOf
import com.oriva.app.api.OrivaPreferenceKeys
import com.oriva.app.api.WeatherLocation
import com.oriva.app.security.basePermissionSummary
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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

    @Test
    fun `loadSettingsOverviewSummary degrades safely on persistent IOException and clears on retry`() = runBlocking {
        val failed = loadSettingsOverviewSummary(
            readPreferences = { throw IOException("persistent datastore read error") },
            readPluginSummary = { "总开关开启 · 安全模式开启 · 1 个已安装" },
            readWeather = { throw IOException("weather datastore read error") },
            readHasPassword = { throw IOException("password datastore read error") },
            readPermissions = { basePermissionSummary(emptyMap()) },
            readDeviceCount = { -1 },
        )
        assertEquals("设置读取失败，请点击重试", failed.preferencesReadError)
        assertTrue(failed.summary.basicToolsEnabled)
        assertEquals("天气未设置", failed.summary.weather)
        assertEquals("未设置", failed.summary.password)
        assertFalse(failed.summary.actionGate)
        assertEquals("总开关开启 · 安全模式开启 · 1 个已安装", failed.summary.pluginSummary)

        val recovered = loadSettingsOverviewSummary(
            fallback = failed.summary,
            readPreferences = {
                preferencesOf(
                    OrivaPreferenceKeys.basicToolsEnabled to false,
                    OrivaPreferenceKeys.actionGateEnabled to true,
                )
            },
            readPluginSummary = { "总开关开启 · 安全模式开启 · 1 个已安装" },
            readWeather = { "北京" },
            readHasPassword = { true },
            readPermissions = { basePermissionSummary(emptyMap()) },
            readDeviceCount = { 2 },
        )
        assertNull(recovered.preferencesReadError)
        assertFalse(recovered.summary.basicToolsEnabled)
        assertEquals("北京", recovered.summary.weather)
        assertEquals("已设置", recovered.summary.password)
        assertTrue(recovered.summary.actionGate)
        assertEquals(2, recovered.summary.deviceCount)
    }

    @Test
    fun `loadSettingsOverviewSummary rethrows CancellationException`() = runBlocking {
        try {
            loadSettingsOverviewSummary(
                readPreferences = { throw CancellationException("cancelled") },
                readPluginSummary = { "ok" },
                readWeather = { "ok" },
                readHasPassword = { false },
                readPermissions = { basePermissionSummary(emptyMap()) },
                readDeviceCount = { -1 },
            )
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun `resolveOverviewWeatherLabel follows manual located cached priority`() {
        val manual = WeatherLocation("上海市 · 上海 · 中国", 31.2, 121.5, "Asia/Shanghai")
        val located = WeatherLocation("深圳市 · 广东 · 中国", 22.5, 114.0, "Asia/Shanghai")
        val cached = WeatherLocation("杭州市 · 浙江 · 中国", 30.2, 120.1, "Asia/Shanghai")

        assertEquals("上海市", resolveOverviewWeatherLabel(manual, located, cached))
        assertEquals("深圳市", resolveOverviewWeatherLabel(null, located, cached))
        assertEquals("杭州市", resolveOverviewWeatherLabel(null, null, cached))
        assertEquals("天气未设置", resolveOverviewWeatherLabel(null, null, null))
    }
}
