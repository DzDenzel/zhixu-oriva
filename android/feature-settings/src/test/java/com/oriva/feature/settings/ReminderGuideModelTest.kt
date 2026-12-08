package com.oriva.feature.settings

import com.oriva.app.api.AlarmDeferral
import com.oriva.app.api.AlarmKind
import com.oriva.app.api.ReadinessKey
import com.oriva.app.api.ReadinessState
import com.oriva.app.api.ReadinessState.OFF
import com.oriva.app.api.ReadinessState.ON
import com.oriva.app.api.ReadinessState.UNKNOWN
import com.oriva.app.api.ReminderReadiness
import com.oriva.app.api.ReminderReadinessItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderGuideModelTest {
    private fun readiness(overrides: Map<ReadinessKey, ReadinessState> = emptyMap(), deferral: AlarmDeferral? = null) =
        ReminderReadiness(ReadinessKey.entries.map { ReminderReadinessItem(it, overrides[it] ?: ON, null) }, deferral)

    @Test fun allOnIsReadyAndOnlyEssentialRowsShow() {
        val model = reminderGuideModel(readiness())
        assertEquals(ReminderGuideVerdict.READY, model.verdict)
        assertEquals(listOf(ReadinessKey.NOTIFICATIONS, ReadinessKey.FULL_SCREEN, ReadinessKey.BACKGROUND, ReadinessKey.VENDOR_NOTIFICATION),
            model.rows.map { it.key })
        assertEquals("提醒已就绪", verdictTitle(model))
    }

    @Test fun colorOsUnreadableItemsAskForSelfCheckNotReady() {
        val model = reminderGuideModel(readiness(mapOf(ReadinessKey.VENDOR_NOTIFICATION to UNKNOWN, ReadinessKey.BACKGROUND to UNKNOWN)))
        assertEquals(ReminderGuideVerdict.SELF_CHECK, model.verdict)
        assertEquals(0, model.missing)
    }

    @Test fun usuallyOnItemsAppearOnlyWhenOff() {
        val model = reminderGuideModel(readiness(mapOf(ReadinessKey.EXACT_ALARM to OFF, ReadinessKey.PROMOTED to UNKNOWN)))
        assertTrue(model.rows.any { it.key == ReadinessKey.EXACT_ALARM })
        assertFalse(model.rows.any { it.key == ReadinessKey.PROMOTED })
        assertEquals(ReminderGuideVerdict.NEEDS_ACTION, model.verdict)
        assertEquals("还差 1 项", verdictTitle(model))
    }

    @Test fun calendarIsASwitchNotAChecklistRow() {
        val model = reminderGuideModel(readiness(mapOf(ReadinessKey.CALENDAR_FALLBACK to OFF)))
        assertFalse(model.calendarOn)
        assertFalse(model.rows.any { it.key == ReadinessKey.CALENDAR_FALLBACK })
        assertEquals(ReminderGuideVerdict.READY, model.verdict)
    }

    @Test fun deferralPutsBackgroundFirstAndStatesTheDelay() {
        val deferral = AlarmDeferral(AlarmKind.START, 7, "晨读", scheduledAt = 0, deliveredAt = 259_200_000)
        val model = reminderGuideModel(readiness(mapOf(ReadinessKey.BACKGROUND to UNKNOWN), deferral))
        assertEquals(ReadinessKey.BACKGROUND, model.rows.first().key)
        assertEquals("上次提醒被系统推迟了 72 小时", model.deferralHeader)
        assertEquals("晨读", model.deferralPlan)
        assertNull(reminderGuideModel(readiness()).deferralHeader)
    }

    @Test fun deferralHeaderSwitchesToHoursAtSixtyMinutes() {
        fun header(lateMs: Long) = reminderGuideModel(readiness(deferral = AlarmDeferral(AlarmKind.START, 1, "x", 0, lateMs))).deferralHeader
        assertEquals("上次提醒被系统推迟了 59 分钟", header(59 * 60_000L + 59_999))
        assertEquals("上次提醒被系统推迟了 1 小时", header(60 * 60_000L))
        assertEquals("上次提醒被系统推迟了 1 小时", header(61 * 60_000L))
    }

    @Test fun colorOsPutsCalendarFirstAndRecommendsItUntilOn() {
        val off = reminderGuideModel(readiness(mapOf(ReadinessKey.CALENDAR_FALLBACK to OFF)), colorOs = true)
        assertTrue(off.calendarFirst)
        assertEquals("推荐：这台手机会推迟应用的提醒，系统日历能按时提醒", off.calendarRecommendation)
        val on = reminderGuideModel(readiness(), colorOs = true)
        assertTrue(on.calendarFirst)
        assertNull(on.calendarRecommendation)
        val other = reminderGuideModel(readiness(mapOf(ReadinessKey.CALENDAR_FALLBACK to OFF)), colorOs = false)
        assertFalse(other.calendarFirst)
        assertNull(other.calendarRecommendation)
    }

    @Test fun colorOsManufacturersAreRecognised() {
        listOf("OPPO", "OnePlus", " realme ").forEach { assertTrue(isColorOsManufacturer(it)) }
        listOf("Google", "Xiaomi", "samsung").forEach { assertFalse(isColorOsManufacturer(it)) }
    }

    @Test fun permissionScreenReminderSummaryCollapsesStatesCorrectly() {
        assertEquals("去查看", summarizeReminderReadiness(emptyMap()).tag)
        assertFalse(summarizeReminderReadiness(emptyMap()).ready)

        val ready = summarizeReminderReadiness(
            mapOf(ReadinessKey.FULL_SCREEN to ON, ReadinessKey.PROMOTED to ON, ReadinessKey.BACKGROUND to ON),
        )
        assertEquals("已就绪", ready.tag)
        assertTrue(ready.ready)

        val missing = summarizeReminderReadiness(
            mapOf(ReadinessKey.FULL_SCREEN to OFF, ReadinessKey.PROMOTED to ON, ReadinessKey.BACKGROUND to UNKNOWN),
        )
        assertEquals("待处理（2 项）", missing.tag)
        assertFalse(missing.ready)

        val deferredWithActualDeferral = summarizeReminderReadiness(
            readiness(deferral = AlarmDeferral(AlarmKind.START, 9, "自习", 0, 120_000)),
        )
        assertEquals("曾有延期", deferredWithActualDeferral.tag)
        assertFalse(deferredWithActualDeferral.ready)

        val deferredCleanReady = summarizeReminderReadiness(readiness(deferral = null))
        assertEquals("已就绪", deferredCleanReady.tag)
        assertTrue(deferredCleanReady.ready)

        val deferredWithPending = summarizeReminderReadiness(
            readiness(
                mapOf(ReadinessKey.FULL_SCREEN to OFF, ReadinessKey.BACKGROUND to UNKNOWN),
                deferral = AlarmDeferral(AlarmKind.START, 9, "自习", 0, 120_000),
            ),
        )
        assertEquals("待处理（2 项 · 有延期）", deferredWithPending.tag)
        assertFalse(deferredWithPending.ready)

        val unknown = summarizeReminderReadiness(
            mapOf(ReadinessKey.FULL_SCREEN to ON, ReadinessKey.PROMOTED to ON, ReadinessKey.BACKGROUND to UNKNOWN),
        )
        assertEquals("待确认（1 项）", unknown.tag)
        assertFalse(unknown.ready)

        val partial = summarizeReminderReadiness(mapOf(ReadinessKey.FULL_SCREEN to ON))
        assertEquals("待确认（2 项）", partial.tag)
        assertFalse(partial.ready)
    }

    @Test fun connectionSaveDialogDistinguishesReachableAndOfflineAndResolvesServerLabel() {
        val online = connectionSaveDialogCopy("工作室实例", reachable = true)
        assertEquals("已连上「工作室实例」", online.first)
        assertTrue(online.second.contains("现在登录"))

        val onlineWithUrl = connectionSaveDialogCopy("工作室实例", reachable = true, apiBaseUrl = "https://oriva.example.com/api/v1/")
        assertEquals("已连上「工作室实例」", onlineWithUrl.first)
        assertTrue(onlineWithUrl.second.contains("https://oriva.example.com"))
        assertTrue(onlineWithUrl.second.contains("Web 门户"))
        assertTrue(onlineWithUrl.second.contains("双端登录同一账号即可实时同步"))

        val offline = connectionSaveDialogCopy("我的知序", reachable = false)
        assertEquals("已保存「我的知序」", offline.first)
        assertTrue(offline.second.contains("暂未连上服务器"))

        val defaultConfig = com.oriva.app.api.ConnectionConfig.parseUserInput("http://192.168.1.9:18080")
        val serverHealth = com.oriva.app.api.ConnectionHealthResult(reachable = true, healthy = true, instanceLabel = "书房实例")
        val resolved = resolveConnectionLabelFromHealth(defaultConfig, serverHealth)
        assertEquals("书房实例", resolved?.instanceLabel)

        val customConfig = com.oriva.app.api.ConnectionConfig.parseUserInput("oriva://connect?url=http%3A%2F%2F192.168.1.9%3A18080&name=%E5%B7%A5%E4%BD%9C%E5%AE%A4")
        assertEquals("工作室", resolveConnectionLabelFromHealth(customConfig, serverHealth)?.instanceLabel)
    }

    @Test fun unreachablePreviewNeverOffersConfirmConnectAndCardNeverClaimsConnected() {
        val probingPreview = connectionPreviewDialogState(reachable = null, healthy = false, probing = true)
        assertEquals("正在检查后端连接", probingPreview.title)
        assertEquals(ConnectionPreviewActionMode.PROBING, probingPreview.actionMode)

        val offlinePreview = connectionPreviewDialogState(reachable = false, healthy = false, probing = false)
        assertEquals("暂未连上后端", offlinePreview.title)
        assertFalse(offlinePreview.title.contains("确认连接"))
        assertEquals(ConnectionPreviewActionMode.RETRY_OR_SAVE_OFFLINE, offlinePreview.actionMode)
        assertTrue(offlinePreview.statusIsError)
        assertTrue(offlinePreview.statusText.contains("当前无法连接到服务器"))

        val onlinePreview = connectionPreviewDialogState(reachable = true, healthy = true, probing = false)
        assertEquals("确认连接后端", onlinePreview.title)
        assertEquals(ConnectionPreviewActionMode.CONFIRM_CONNECT, onlinePreview.actionMode)
        assertTrue(onlinePreview.statusIsPositive)

        val cardOffline = connectionCardPresentation("我的知序", reachable = false, probing = false)
        assertFalse(cardOffline.title.contains("已连接"))
        assertTrue(cardOffline.title.contains("服务器当前不可达"))
        assertEquals("重新检测连接", cardOffline.primaryLabel)
        assertFalse(cardOffline.primaryIsLogin)
        assertEquals("尝试登录", cardOffline.secondaryLabel)

        val cardUnknown = connectionCardPresentation("我的知序", reachable = null, probing = false)
        assertFalse(cardUnknown.title.contains("已连接"))
        assertTrue(cardUnknown.title.contains("等待连线"))
        assertEquals("重新检测连接", cardUnknown.primaryLabel)

        val cardOnline = connectionCardPresentation("我的知序", reachable = true, probing = false)
        assertEquals("已连接「我的知序」", cardOnline.title)
        assertEquals("立即登录账号", cardOnline.primaryLabel)
        assertTrue(cardOnline.primaryIsLogin)
    }
}
