package com.oriva.feature.settings

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.oriva.app.api.ReadinessKey
import com.oriva.app.api.ReadinessState
import com.oriva.app.api.ReminderReadiness
import com.oriva.design.InkHue
import com.oriva.design.InkText
import com.oriva.design.InkTone
import com.oriva.design.PageAtmosphere
import com.oriva.design.SettingsDivider
import com.oriva.design.SettingsGroup
import com.oriva.design.SettingsHero
import com.oriva.design.SettingsItem
import com.oriva.design.SettingsStateTag
import com.oriva.design.SettingsSwitchItem
import com.oriva.design.orivaAtmosphere
import com.oriva.design.color
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * REQ-044 U-R5：系统能力跳系统设置，「准时开始」回应用权限页，返回即刷新。
 * 数据由调用方提供（app 模块汇总 ReminderReadiness 与日历兜底），本页不直接改系统策略。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReminderGuideScreen(
    load: suspend () -> ReminderReadiness,
    setCalendarFallback: suspend (Boolean) -> Boolean,
    onOpenPermissions: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findGuideActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var readiness by remember { mutableStateOf<ReminderReadiness?>(null) }
    var calendarBusy by remember { mutableStateOf(false) }
    var calendarNote by remember { mutableStateOf<String?>(null) }
    var pendingSystemGuide by remember { mutableStateOf<Triple<String, String, Intent>?>(null) }
    val requestPrefs = remember(context) { context.getSharedPreferences("capability_requests", Context.MODE_PRIVATE) }
    fun refresh() { scope.launch { readiness = load() } }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    fun applyCalendar(on: Boolean) {
        scope.launch {
            calendarBusy = true
            try {
                val ok = setCalendarFallback(on)
                calendarNote = if (on && !ok) "没能开启：请确认已允许日历权限" else null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                calendarNote = "设置没有保存，请重试"
                android.util.Log.w("OrivaReminderGuide", "Calendar fallback update failed", error)
            } finally { calendarBusy = false; readiness = load() }
        }
    }
    val calendarPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it }) applyCalendar(true) else calendarNote = "未允许日历权限，日历兜底保持关闭；可再次点击或前往应用设置开启"
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        refresh()
    }
    fun launchSettingsIntent(intent: Intent) {
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { runCatching { context.startActivity(com.oriva.app.security.PermissionIntent.appDetails(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }
    fun requestCalendar(on: Boolean) {
        if (!on) return applyCalendar(false)
        val needed = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        if (needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
            applyCalendar(true)
            return
        }
        val askedBefore = requestPrefs.getBoolean("CALENDAR_FALLBACK", false)
        val canAskAgain = needed.any { activity?.shouldShowRequestPermissionRationale(it) == true }
        if (!askedBefore || canAskAgain) {
            requestPrefs.edit().putBoolean("CALENDAR_FALLBACK", true).apply()
            calendarPermission.launch(needed)
        } else {
            pendingSystemGuide = Triple(
                "需要日历权限",
                "此前已选择不再弹窗，将打开系统应用权限页以允许日历读写，开启后系统日历可协助兜底提醒。",
                com.oriva.app.security.PermissionIntent.appDetails(context),
            )
        }
    }
    fun open(key: ReadinessKey, title: String, hint: String, intent: Intent?) {
        if (key == ReadinessKey.PUNCTUAL_START) {
            onOpenPermissions()
            return
        }
        if (key == ReadinessKey.NOTIFICATIONS && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val askedBefore = requestPrefs.getBoolean(com.oriva.app.security.Capability.NOTIFICATIONS.name, false)
            val canAskAgain = activity?.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) == true
            if (!askedBefore || canAskAgain) {
                requestPrefs.edit().putBoolean(com.oriva.app.security.Capability.NOTIFICATIONS.name, true).apply()
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        intent ?: return
        pendingSystemGuide = Triple(title, "此项属于系统或厂商专项提醒设置（$hint），将前往系统设置页面调整；随时可返回。", intent)
    }

    pendingSystemGuide?.let { (title, message, intent) ->
        AlertDialog(
            onDismissRequest = { pendingSystemGuide = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = {
                    pendingSystemGuide = null
                    launchSettingsIntent(intent)
                }) { Text("前往系统设置") }
            },
            dismissButton = { TextButton(onClick = { pendingSystemGuide = null }) { Text("暂不") } },
        )
    }

    Scaffold(
        modifier = Modifier.orivaAtmosphere(PageAtmosphere.QUIET),
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent), title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
                windowInsets = WindowInsets(0, 0, 0, 0))
        },
    ) { padding ->
        val current = readiness ?: return@Scaffold
        val model = reminderGuideModel(current, colorOs = isColorOsManufacturer(android.os.Build.MANUFACTURER))
        val intents = current.items.associate { it.key to it.settingsIntent }
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                SettingsHero("铃", InkHue.amber, "让提醒准时响起", verdictTitle(model),
                    model.verdict != ReminderGuideVerdict.NEEDS_ACTION, verdictDetail(model))
            }
            model.deferralHeader?.let { header ->
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(header, style = MaterialTheme.typography.titleMedium, color = InkTone.text)
                        Text("「${model.deferralPlan}」· 下面的「后台运行」和「日历再提醒」能减少这种情况",
                            style = InkText.caption, color = InkTone.soft)
                    }
                }
            }
            if (model.calendarFirst) item {
                CalendarGroup(model.calendarOn, calendarBusy, calendarNote, model.calendarRecommendation, ::requestCalendar)
            }
            item {
                SettingsGroup {
                    model.rows.forEachIndexed { index, row ->
                        if (index > 0) SettingsDivider(inset = 14.dp)
                        val action = when (row.state) { ReadinessState.OFF -> "去开启"; ReadinessState.UNKNOWN -> "去查看"; ReadinessState.ON -> null }
                        SettingsItem(
                            title = row.title, detail = row.hint,
                            onClick = action?.let { { open(row.key, row.title, row.hint, intents[row.key]) } },
                            trailing = {
                                if (action == null) SettingsStateTag(readinessStateLabel(row.state), true)
                                else Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                                    SettingsStateTag(readinessStateLabel(row.state), false)
                                    TextButton(onClick = { open(row.key, row.title, row.hint, intents[row.key]) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
                                }
                            },
                        )
                    }
                }
            }
            if (!model.calendarFirst) item { CalendarGroup(model.calendarOn, calendarBusy, calendarNote, null, ::requestCalendar) }
            if (model.verdict != ReminderGuideVerdict.NEEDS_ACTION) item {
                Button(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(20.dp)) { Text("完成") }
            }
        }
    }
}

@Composable
private fun CalendarGroup(on: Boolean, busy: Boolean, note: String?, recommendation: String?, onChange: (Boolean) -> Unit) {
    SettingsGroup {
        recommendation?.let {
            Text(it, Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp), style = InkText.caption,
                color = InkHue.amber.color())
        }
        SettingsSwitchItem(readinessTitle(ReadinessKey.CALENDAR_FALLBACK), readinessHint(ReadinessKey.CALENDAR_FALLBACK),
            checked = on, enabled = !busy, onCheckedChange = onChange)
        note?.let { Text(it, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = InkText.caption, color = InkTone.soft) }
    }
}

private tailrec fun Context.findGuideActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findGuideActivity()
    else -> null
}
