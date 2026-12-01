package com.planlock.app

import com.planlock.app.record.RecordStore
import com.planlock.app.record.entity.PlanSnapshotEntity

internal data class PlanNotificationText(val title: String, val body: String)

/**
 * Presentation only (REQ-044 U-R2 / U-R3 / U-R4 / U-R8); scheduling, scope ownership and delivery remain with the caller.
 * Public* strings are the lock-screen versions shown when the user hides sensitive notification content.
 */
internal object PlanNotificationCopy {
    const val ongoing = "正在按计划进行"
    const val publicWaiting = "知序 · 计划即将开始"
    const val publicStarted = "知序 · 计划开始了"
    const val publicRunning = "知序 · 计划进行中"
    const val publicCompleted = "知序 · 计划已完成"
    const val publicDeferred = "知序 · 提醒被系统推迟"
    const val publicForegroundStartBlocked = "知序 · 计划未能自动开始"

    /** 不写分钟数：剩余时间由系统倒计时给出，标题永远不会过时（CHANGE-063 后负责人 2026-11-02 定）。 */
    fun waitingTitle(name: String): String = "「$name」即将开始"

    fun startTitle(name: String) = "「$name」开始了"

    fun runningTitle(name: String): String {
        val clean = name.trim().ifEmpty { "计划" }
        return "$clean · 进行中"
    }

    /**
     * Compact status-bar capsule label (<= 12 half-width units / 6 CJK chars equivalent) for
     * centered punch-hole live-update capsules such as OnePlus PJD110, avoiding right-edge clipping.
     */
    fun shortCapsuleText(name: String, running: Boolean): String = if (running) {
        "${compactCapsuleName(name, maxUnits = 5)} 进行中"
    } else {
        "${compactCapsuleName(name, maxUnits = 5)} 将开始"
    }

    internal fun compactCapsuleName(name: String, maxUnits: Int = 5): String {
        val clean = name.trim().ifEmpty { "计划" }
        val total = capsuleDisplayUnits(clean)
        if (total <= maxUnits) return clean
        val ellipsisUnits = 2
        val budget = (maxUnits - ellipsisUnits).coerceAtLeast(2)
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < clean.length) {
            val cp = clean.codePointAt(i)
            val charCount = Character.charCount(cp)
            val w = codePointDisplayUnits(cp)
            if (used + w > budget) break
            out.appendCodePoint(cp)
            used += w
            i += charCount
        }
        if (out.isEmpty() && clean.isNotEmpty()) {
            out.appendCodePoint(clean.codePointAt(0))
        }
        out.append('…')
        return out.toString()
    }

    internal fun capsuleDisplayUnits(text: String): Int {
        var total = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            total += codePointDisplayUnits(cp)
            i += Character.charCount(cp)
        }
        return total
    }

    private fun codePointDisplayUnits(cp: Int): Int = if (cp in 0..0x7F) 1 else 2

    /** 「时段 · 类型」: the second line shared by every plan notification. */
    fun detail(startTime: String?, endTime: String?, typeLabel: String?): String =
        listOfNotNull(timeRange(startTime, endTime), typeLabel?.takeIf { it.isNotBlank() }).joinToString(" · ")

    fun completed(name: String, durationMillis: Long, detail: String) =
        PlanNotificationText("「$name」已完成 · 专注 ${durationLabel(durationMillis)}", detail)

    fun deferred(name: String, lateMs: Long) =
        PlanNotificationText("「$name」的提醒被系统推迟了 ${com.planlock.app.api.reminderDelayLabel(lateMs)}", "手机的后台策略推迟了提醒")

    fun foregroundStartBlocked(name: String) =
        PlanNotificationText("「$name」未能自动开始", "系统限制了后台启动，点击恢复执行或前往后台权限设置")

    /** CHANGE-063：再提醒会越过开始时刻时不推迟，告诉用户还有几分钟（向上取整，至少 1 分钟）。 */
    fun startsSoon(remainingMillis: Long): String =
        "再过 ${((remainingMillis + 59_999) / 60_000).coerceAtLeast(1)} 分钟计划就开始了，到时直接提醒你"

    /** U-R1 one-line hint, only when the plan itself silences the phone. */
    fun quietHint(autoDnd: Boolean, notifySilence: Boolean): String? = when {
        autoDnd && notifySilence -> "进行中会开启免打扰，并静默其他应用的通知"
        autoDnd -> "进行中会开启免打扰"
        notifySilence -> "进行中会静默其他应用的通知"
        else -> null
    }
}

internal suspend fun planNotificationDetail(store: RecordStore, plan: PlanSnapshotEntity): String =
    PlanNotificationCopy.detail(plan.startTime, plan.endTime, store.planTypeLabel(plan.type))

private fun clock(value: String?): String? = value?.takeIf { it.length >= 5 && it[2] == ':' }?.substring(0, 5)

internal fun timeRange(startTime: String?, endTime: String?): String? {
    val start = clock(startTime) ?: return null
    return clock(endTime)?.let { "$start–$it" } ?: start
}

internal fun durationLabel(millis: Long): String {
    val minutes = millis.coerceAtLeast(0) / 60_000
    return when { minutes < 1 -> "不足 1 分钟"; minutes < 60 -> "$minutes 分钟"
        minutes % 60 == 0L -> "${minutes / 60} 小时"; else -> "${minutes / 60} 小时 ${minutes % 60} 分" }
}
