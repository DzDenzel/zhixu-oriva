package com.oriva.feature.plan

import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.oriva.app.api.WeatherSnapshot
import com.oriva.app.record.TimelineEntry
import com.oriva.design.AssistantIdentity
import com.oriva.design.AssistantMark
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.V2Tokens
import com.oriva.design.inkReveal
import com.oriva.design.themed
import java.util.Calendar
import java.util.Locale

private fun greeting(clock: Calendar): String = when (clock.get(Calendar.HOUR_OF_DAY)) {
    in 5..10 -> "早上好"
    in 11..12 -> "中午好"
    in 13..17 -> "下午好"
    in 18..22 -> "晚上好"
    else -> "夜深了"
}

internal fun formatTodayWeatherSummary(weather: WeatherSnapshot?): String? =
    weather?.let { "${weatherLabel(it.weatherCode)} ${"%.0f".format(Locale.US, it.temperatureC)}°" }

@Composable
internal fun TodayHeader(
    clock: Calendar,
    weather: WeatherSnapshot?,
    onWeatherInfo: () -> Unit,
    syncStatus: @Composable () -> Unit,
) {
    val weatherText = formatTodayWeatherSummary(weather)
    Column(
        Modifier.fillMaxWidth().inkReveal(0, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            com.oriva.design.FitText(
                formatCurrentDate(clock),
                InkText.caption,
                InkTone.soft,
                modifier = Modifier.weight(1f),
            )
            syncStatus()
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(greeting(clock), style = InkText.masthead, color = InkTone.text, modifier = Modifier.weight(1f))
            weatherText?.let { summary ->
                Text(
                    summary,
                    style = InkText.caption,
                    color = InkTone.soft,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onWeatherInfo)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/**
 * 助理简报：今日页顶部的一句话，由助理说出「接下来是什么」。点按进入助理继续对话。
 * 这是 AI 融入日常的入口：现在由本地规则生成，接入 AI 后换成个性化的一句。
 */
@Composable
internal fun AssistantBrief(
    entries: List<TimelineEntry>,
    isToday: Boolean,
    onAsk: () -> Unit,
) {
    // BUG-102：优先级见 todayBriefLine（全天日程永不作为「正在进行」）
    val line = todayBriefLine(entries, isToday)
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).inkReveal(1, introKey = TODAY_INTRO, introLeadMs = com.oriva.design.TODAY_INTRO_LEAD_MS)
            .clip(RoundedCornerShape(18.dp)).background(InkTone.raised)
            .clickable(onClick = onAsk)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AssistantMark(markSize = 28.dp)
        // 简报换句（如一项安排开始 / 结束）时淡出淡入，让变化可见；减弱动画时直接切换
        val reduced = com.oriva.design.LocalReducedMotion.current
        androidx.compose.animation.AnimatedContent(
            targetState = line,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
            transitionSpec = {
                if (reduced) androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                else androidx.compose.animation.fadeIn(tween(240, delayMillis = 80)) togetherWith androidx.compose.animation.fadeOut(tween(120))
            },
            label = "brief-line",
        ) { text ->
            Text(text ?: "和${AssistantIdentity.NAME}说说今天", style = MaterialTheme.typography.bodyMedium,
                color = if (text != null) InkTone.text else InkTone.faint, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun WeatherInfoDialog(snapshot: WeatherSnapshot, fromCache: Boolean, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("天气数据") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(snapshot.location.displayName, style = MaterialTheme.typography.titleMedium)
                Text("${"%.1f".format(Locale.US, snapshot.temperatureC)}°C · ${weatherLabel(snapshot.weatherCode)}")
                Text("观测时间 · ${snapshot.observedAt.takeLast(5)}")
                if (fromCache) Text("当前显示上次成功获取的数据", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("© Open-Meteo.com", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("CC BY 4.0", style = V2Tokens.labelMicro.themed(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}

private fun formatCurrentDate(clock: Calendar): String {
    val week = listOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")[clock.get(Calendar.DAY_OF_WEEK) - 1]
    return "${clock.get(Calendar.MONTH) + 1} 月 ${clock.get(Calendar.DAY_OF_MONTH)} 日 · $week"
}

private fun weatherLabel(code: Int): String = when (code) {
    0 -> "晴"
    1, 2 -> "少云"
    3 -> "阴"
    45, 48 -> "雾"
    in 51..67 -> "雨"
    in 71..77 -> "雪"
    in 80..82 -> "阵雨"
    in 85..86 -> "阵雪"
    in 95..99 -> "雷雨"
    else -> "天气"
}
