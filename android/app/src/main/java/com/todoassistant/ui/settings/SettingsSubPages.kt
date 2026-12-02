package com.todoassistant.ui.settings

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.BuildConfig
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.IosSubPageTopBar
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.WheelTimePickerSheet
import com.todoassistant.ui.screens.SettingsNavRow
import com.todoassistant.ui.screens.SettingsViewModel
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime

// -----------------------------------------------------------------------------
// 1. Default Reminder, QuickAdd Default & Default Lead Reminders
// -----------------------------------------------------------------------------
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsReminderDefaultsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val settings by viewModel.defaultReminderSettings.collectAsStateWithLifecycle()
    val quickAddPreset by viewModel.quickAddDefaultPreset.collectAsStateWithLifecycle()
    val defaultLeads by viewModel.defaultLeadReminders.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("默认提醒与快速添加", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "ack") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("新建待办默认提醒方式")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            IosSegmentedControl(
                                options = AckMode.entries,
                                selectedOption = settings.defaultAckMode,
                                onSelect = viewModel::setDefaultAckMode,
                                labelProvider = { it.labelZh },
                            )
                            Text(
                                text = when (settings.defaultAckMode) {
                                    AckMode.NOTIFY -> "到点发送一次通知，不反复催办。"
                                    AckMode.CONFIRM -> "到点持续提醒并按间隔催办，直到点击完成。"
                                    AckMode.ALARM -> "到点响铃并在锁屏弹出全屏提醒。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                            if (settings.defaultAckMode != AckMode.NOTIFY) {
                                Text("默认催办间隔", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(5, 10, 15, 30).forEach { mins ->
                                        ChoicePill("每 $mins 分", settings.defaultNagIntervalMinutes == mins) {
                                            haptics.segmentTick()
                                            viewModel.setDefaultNagInterval(mins)
                                        }
                                    }
                                }
                                Text("默认最多催办次数", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(3, 6, 10).forEach { cnt ->
                                        ChoicePill("$cnt 次", settings.defaultNagMaxCount == cnt) {
                                            haptics.segmentTick()
                                            viewModel.setDefaultNagMaxCount(cnt)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "quickadd_preset") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("快速添加默认时间（空白启动）")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        val options = listOf(
                            DevicePreferencesRepository.QUICK_ADD_PRESET_IN_1_HOUR to "1 小时后",
                            DevicePreferencesRepository.QUICK_ADD_PRESET_TONIGHT to "今晚 20:00",
                            DevicePreferencesRepository.QUICK_ADD_PRESET_TOMORROW_9 to "明天 09:00",
                            DevicePreferencesRepository.QUICK_ADD_PRESET_INBOX to "收件箱",
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            options.forEach { (wire, label) ->
                                ChoicePill(label, quickAddPreset == wire) {
                                    haptics.segmentTick()
                                    viewModel.setQuickAddDefaultPreset(wire)
                                }
                            }
                        }
                    }
                }
            }

            item(key = "default_leads") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("默认截止提前提醒点")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        val presets = listOf(15 to "15 分钟前", 60 to "1 小时前", 120 to "2 小时前", 1440 to "1 天前", 4320 to "3 天前")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            presets.forEach { (mins, label) ->
                                ChoicePill(label, mins in defaultLeads) {
                                    haptics.segmentTick()
                                    viewModel.toggleDefaultLeadReminder(mins)
                                }
                            }
                        }
                    }
                }
            }

            item(key = "default_cal") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("默认系统日历写入模式")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        IosSegmentedControl(
                            options = CalendarMode.entries,
                            selectedOption = settings.defaultCalendarMode,
                            onSelect = viewModel::setDefaultCalendarMode,
                            labelProvider = { it.labelZh },
                        )
                    }
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// 2. Sound & Vibration + Alarm Ring Timeout
// -----------------------------------------------------------------------------
@Composable
fun SettingsSoundScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val ringTimeoutSec by viewModel.alarmRingTimeoutSeconds.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val context = LocalContext.current

    val channelRows = listOf(
        NotificationChannelRegistry.CHANNEL_REMINDER_V2 to "到点提醒（普通）",
        NotificationChannelRegistry.CHANNEL_CONFIRM_V2 to "需确认与催办",
        NotificationChannelRegistry.CHANNEL_ALARM_V2 to "强提醒（响铃 + 锁屏）",
        NotificationChannelRegistry.CHANNEL_DEADLINE_V2 to "截止提前预警",
        NotificationChannelRegistry.CHANNEL_TIMER_DONE_V2 to "计时结束",
        NotificationChannelRegistry.CHANNEL_DIGEST_V2 to "每日待办汇总",
    )

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("提醒声音与振动", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "timeout") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("强提醒单次响铃时长")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            IosSegmentedControl(
                                options = listOf(30, 60, 120),
                                selectedOption = ringTimeoutSec,
                                onSelect = viewModel::setAlarmRingTimeoutSeconds,
                                labelProvider = { "${it} 秒" },
                            )
                            Text(
                                text = "无人操作达到该时长后自动停止响铃并按催办间隔稍后再响。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                        }
                    }
                }
            }

            item(key = "channels") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("各提醒渠道声音设置（系统）")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        channelRows.forEachIndexed { idx, (channelId, label) ->
                            if (idx > 0) IosInsetDivider(startIndent = 48.dp)
                            SettingsNavRow(
                                icon = Icons.Rounded.NotificationsActive,
                                iconTint = if (channelId == NotificationChannelRegistry.CHANNEL_ALARM_V2) colors.danger else colors.accent,
                                title = label,
                                value = "系统设置",
                                onClick = {
                                    runCatching { context.startActivity(viewModel.createChannelSettingsIntent(channelId)) }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// 3. Multi-Window Quiet Hours (S-06: start != end validation)
// -----------------------------------------------------------------------------
private enum class QuietPickerTarget { MAIN_START, MAIN_END, EXTRA_START, EXTRA_END }

@Composable
fun SettingsQuietHoursScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val policy by viewModel.quietHoursPolicy.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    var pickerTarget by remember { mutableStateOf<QuietPickerTarget?>(null) }
    var draftExtraStart by remember { mutableIntStateOf(12 * 60 + 30) }
    var draftExtraEnd by remember { mutableIntStateOf(14 * 60) }

    val mainRangeSummary = buildString {
        append(TodoFormatting.formatTimeOfDay(policy.startMinutes))
        append(" 至 ")
        if (policy.endMinutes < policy.startMinutes) append("次日 ")
        append(TodoFormatting.formatTimeOfDay(policy.endMinutes))
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("免打扰时段", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "main") {
                IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("开启应用内免打扰", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text("免打扰时段内通知静默投递，需确认与强提醒延后至结束后催办", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        }
                        Switch(checked = policy.enabled, onCheckedChange = viewModel::setQuietHoursEnabled)
                    }
                    if (policy.enabled) {
                        IosInsetDivider(startIndent = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { pickerTarget = QuietPickerTarget.MAIN_START }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("开始时间", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text(TodoFormatting.formatTimeOfDay(policy.startMinutes), style = MaterialTheme.typography.titleMedium.tnumTextStyle(), color = colors.accent)
                        }
                        IosInsetDivider(startIndent = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { pickerTarget = QuietPickerTarget.MAIN_END }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("结束时间", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text(TodoFormatting.formatTimeOfDay(policy.endMinutes), style = MaterialTheme.typography.titleMedium.tnumTextStyle(), color = colors.accent)
                        }
                        IosInsetDivider(startIndent = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("强提醒（闹钟）穿透免打扰", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                Text("主时段：$mainRangeSummary", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                            Switch(checked = policy.allowAlarmBypass, onCheckedChange = viewModel::setQuietHoursAllowAlarmBypass)
                        }
                    }
                }
            }

            if (policy.enabled) {
                item(key = "extra_windows") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IosSectionHeader(
                            title = "额外免打扰时段（如午休）",
                            trailing = {
                                TextButton(onClick = { pickerTarget = QuietPickerTarget.EXTRA_START }) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Text("添加时段")
                                }
                            },
                        )
                        if (policy.extraWindows.isEmpty()) {
                            IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                                Text("暂无额外时段，点击右上角可添加午休等免打扰时间段。", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                        } else {
                            IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                                policy.extraWindows.forEachIndexed { idx, win ->
                                    if (idx > 0) IosInsetDivider(startIndent = 14.dp)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "${TodoFormatting.formatTimeOfDay(win.startMinutes)} – ${TodoFormatting.formatTimeOfDay(win.endMinutes)}",
                                            style = MaterialTheme.typography.titleSmall.tnumTextStyle(),
                                            color = colors.textPrimary,
                                        )
                                        IconButton(onClick = {
                                            haptics.reject()
                                            viewModel.removeExtraQuietWindow(idx)
                                        }) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "删除时段", tint = colors.danger)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val activeTarget = pickerTarget
    if (activeTarget != null) {
        val initialMins = when (activeTarget) {
            QuietPickerTarget.MAIN_START -> policy.startMinutes
            QuietPickerTarget.MAIN_END -> policy.endMinutes
            QuietPickerTarget.EXTRA_START -> draftExtraStart
            QuietPickerTarget.EXTRA_END -> draftExtraEnd
        }
        val title = when (activeTarget) {
            QuietPickerTarget.MAIN_START -> "免打扰开始时间"
            QuietPickerTarget.MAIN_END -> "免打扰结束时间"
            QuietPickerTarget.EXTRA_START -> "额外时段 · 开始时间"
            QuietPickerTarget.EXTRA_END -> "额外时段 · 结束时间"
        }
        WheelTimePickerSheet(
            title = title,
            initialTime = LocalTime.of((initialMins / 60).coerceIn(0, 23), (initialMins % 60).coerceIn(0, 59)),
            onConfirm = { picked ->
                val mins = picked.hour * 60 + picked.minute
                when (activeTarget) {
                    QuietPickerTarget.MAIN_START -> {
                        if (viewModel.setQuietHoursRange(mins, policy.endMinutes)) pickerTarget = null
                    }
                    QuietPickerTarget.MAIN_END -> {
                        if (viewModel.setQuietHoursRange(policy.startMinutes, mins)) pickerTarget = null
                    }
                    QuietPickerTarget.EXTRA_START -> {
                        draftExtraStart = mins
                        pickerTarget = QuietPickerTarget.EXTRA_END
                    }
                    QuietPickerTarget.EXTRA_END -> {
                        draftExtraEnd = mins
                        if (viewModel.addExtraQuietWindow(draftExtraStart, mins)) pickerTarget = null
                    }
                }
            },
            onDismiss = { pickerTarget = null },
        )
    }
}

// -----------------------------------------------------------------------------
// 4. Daily Digest (02 §9: warn when Quiet Hours ON and Digest OFF)
// -----------------------------------------------------------------------------
@Composable
fun SettingsDigestScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val policy by viewModel.missedSummaryPolicy.collectAsStateWithLifecycle()
    val quietPolicy by viewModel.quietHoursPolicy.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    var showTimeWheel by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("每日待办汇总", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (quietPolicy.enabled && !policy.enabled) {
                item(key = "warn_quiet") {
                    Surface(
                        color = colors.warningContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = colors.onWarningContainer, modifier = Modifier.size(18.dp))
                            Text(
                                text = "你已开启免打扰时段，建议同时开启每日待办汇总，以便次日早晨统一查看静默期间错过的提醒。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onWarningContainer,
                            )
                        }
                    }
                }
            }

            item(key = "card") {
                IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("开启每日待办汇总", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text("每天定时汇总未确认、已错过与昨日逾期的重要事项", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        }
                        Switch(checked = policy.enabled, onCheckedChange = viewModel::setMissedSummaryEnabled)
                    }
                    if (policy.enabled) {
                        IosInsetDivider(startIndent = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showTimeWheel = true }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("汇总发送时间", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text(
                                text = TodoFormatting.formatTimeOfDay(policy.summaryTimeMinutes),
                                style = MaterialTheme.typography.titleMedium.tnumTextStyle(),
                                color = colors.accent,
                            )
                        }
                    }
                }
            }
        }
    }

    if (showTimeWheel) {
        WheelTimePickerSheet(
            title = "每日汇总时间",
            initialTime = LocalTime.of(policy.summaryTimeMinutes / 60, policy.summaryTimeMinutes % 60),
            onConfirm = { picked ->
                showTimeWheel = false
                viewModel.setMissedSummaryTimeMinutes(picked.hour * 60 + picked.minute)
            },
            onDismiss = { showTimeWheel = false },
        )
    }
}

// -----------------------------------------------------------------------------
// 5. Widgets & Quick Settings Tiles
// -----------------------------------------------------------------------------
@Composable
fun SettingsWidgetsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val templates by viewModel.timerTemplates.collectAsStateWithLifecycle()
    val selectedTileId by viewModel.tileDefaultTimerTemplateId.collectAsStateWithLifecycle()
    val showCompleted by viewModel.todayWidgetShowCompleted.collectAsStateWithLifecycle()
    val showInbox by viewModel.todayWidgetShowInbox.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("小部件与磁贴", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "tile_default") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("「一键计时」快捷磁贴默认模板")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.setTileDefaultTimerTemplateId(null) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selectedTileId == null, onClick = { viewModel.setTileDefaultTimerTemplateId(null) })
                            Text("自动（最近使用的模板）", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                        }
                        templates.forEach { tpl ->
                            IosInsetDivider(startIndent = 48.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { viewModel.setTileDefaultTimerTemplateId(tpl.id) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = selectedTileId == tpl.id, onClick = { viewModel.setTileDefaultTimerTemplateId(tpl.id) })
                                Text("${tpl.title} · ${tpl.timerMinutes ?: 1} 分钟", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            }
                        }
                    }
                }
            }

            item(key = "today_widget") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("「今日待办」桌面小部件显示项")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("显示收件箱事项", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                Text("在 4×3 / 4×4 尺寸末尾附加收件箱任务", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                            Switch(checked = showInbox, onCheckedChange = viewModel::setTodayWidgetShowInbox)
                        }
                        IosInsetDivider(startIndent = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("显示今日已完成", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                Text("勾选完成后在列表末尾保留已完成条目", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                            Switch(checked = showCompleted, onCheckedChange = viewModel::setTodayWidgetShowCompleted)
                        }
                    }
                }
            }

            item(key = "guide") {
                IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("如何添加到桌面与控制中心", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                        Text(
                            text = "• 桌面小部件：在桌面双指捏合 → 添加小部件 → 搜索「待办助手」，支持「今日待办」「一键计时」「快速添加」三种尺寸自适应组件。\n• 快捷磁贴：下拉控制中心 → 编辑 → 添加「添加待办」和「一键计时」，长按磁贴可随时切换默认模板。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// 6. Computer Sync (S-10: confirm before re-pairing!)
// -----------------------------------------------------------------------------
@Composable
fun SettingsSyncScreen(
    onBack: () -> Unit,
    onOpenPairing: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    var showManualDialog by remember { mutableStateOf(false) }
    var showUnpairConfirm by remember { mutableStateOf(false) }
    var showRepairConfirm by remember { mutableStateOf(false) }
    var manualEndpointDraft by remember(syncState.manualEndpoint) { mutableStateOf(syncState.manualEndpoint.orEmpty()) }

    val statusWord = when {
        !syncState.isPaired -> "未配对"
        syncState.isSyncing -> "连接中"
        syncState.wsConnected -> "在线"
        else -> "离线"
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("电脑同步", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "sync_card") {
                IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("状态：$statusWord", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                        if (syncState.isPaired) {
                            Text("已配对设备：${syncState.serverDeviceName ?: "Windows 电脑"}", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary)
                            val ep = syncState.manualEndpoint?.takeIf { it.isNotBlank() } ?: syncState.lastKnownEndpoint
                            if (!ep.isNullOrBlank()) {
                                Text("地址：$ep", style = MaterialTheme.typography.bodySmall.tnumTextStyle(), color = colors.textSecondary)
                            }
                            if (syncState.lastSyncAtMs != null && syncState.lastSyncAtMs!! > 0L) {
                                Text("上次同步：${TodoFormatting.formatEpochDateTime(syncState.lastSyncAtMs!!)}", style = MaterialTheme.typography.bodySmall.tnumTextStyle(), color = colors.textSecondary)
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = viewModel::syncNow,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("立即同步")
                                }
                                OutlinedButton(
                                    onClick = { showManualDialog = true },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("手动地址")
                                }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FilledTonalButton(
                                    onClick = { showRepairConfirm = true },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("重新配对")
                                }
                                OutlinedButton(
                                    onClick = { showUnpairConfirm = true },
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(0.5.dp, colors.danger.copy(alpha = 0.4f)),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.LinkOff, contentDescription = null, tint = colors.danger, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("解除配对", color = colors.danger)
                                }
                            }
                        } else {
                            Text("手机与 Windows 端在同一局域网内扫码配对，实时加密同步任务与计时。", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            Button(
                                onClick = onOpenPairing,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("扫码配对电脑端")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRepairConfirm) {
        AlertDialog(
            onDismissRequest = { showRepairConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("重新配对电脑端？", color = colors.textPrimary) },
            text = { Text("将替换当前的配对密钥并连接到新扫描的电脑端。本地待办数据不会丢失。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    showRepairConfirm = false
                    onOpenPairing()
                }) {
                    Text("继续扫码", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { showRepairConfirm = false }) { Text("取消") } },
        )
    }

    if (showUnpairConfirm) {
        AlertDialog(
            onDismissRequest = { showUnpairConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("解除电脑配对？", color = colors.textPrimary) },
            text = { Text("解除后本机与电脑端将停止同步，本地已保存的待办不受影响。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    showUnpairConfirm = false
                    viewModel.unpair()
                }) {
                    Text("解除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { showUnpairConfirm = false }) { Text("取消") } },
        )
    }

    if (showManualDialog) {
        AlertDialog(
            onDismissRequest = { showManualDialog = false },
            containerColor = colors.elevatedSurface,
            title = { Text("手动同步地址", color = colors.textPrimary) },
            text = {
                OutlinedTextField(
                    value = manualEndpointDraft,
                    onValueChange = { manualEndpointDraft = it },
                    placeholder = { Text("http://192.168.x.x:45123") },
                    supportingText = { Text("留空则恢复局域网自动发现") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.saveManualEndpoint(manualEndpointDraft.trim().ifBlank { null }) {
                        showManualDialog = false
                    }
                }) {
                    Text("保存", color = colors.accent, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { showManualDialog = false }) { Text("取消") } },
        )
    }
}

// -----------------------------------------------------------------------------
// 7. System Calendar (S-05 & S-09)
// -----------------------------------------------------------------------------
@Composable
fun SettingsCalendarScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val enabled by viewModel.calendarSyncEnabled.collectAsStateWithLifecycle()
    val hasPerm by viewModel.calendarHasPermission.collectAsStateWithLifecycle()
    val mappedCount by viewModel.calendarMappedCount.collectAsStateWithLifecycle()
    val busy by viewModel.calendarBusy.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    var showClearConfirm by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res[Manifest.permission.READ_CALENDAR] == true && res[Manifest.permission.WRITE_CALENDAR] == true
        viewModel.onCalendarPermissionsResult(ok)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshCalendarPermission()
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("系统日历", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "cal_card") {
                IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("自动同步到系统日历", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                Text(
                                    text = if (hasPerm) "已映射 $mappedCount 条日程到专属本地日历" else "需先授予日历读写权限",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )
                            }
                            // S-09: Show OFF when permission is not granted; toggling requests permission first
                            Switch(
                                checked = hasPerm && enabled,
                                onCheckedChange = { wantEnable ->
                                    if (wantEnable && !hasPerm) {
                                        permLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                                    } else {
                                        viewModel.setCalendarSyncEnabled(wantEnable)
                                    }
                                },
                            )
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = {
                                    if (!hasPerm) {
                                        permLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                                    } else {
                                        viewModel.syncCalendarNow()
                                    }
                                },
                                enabled = !busy,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Rounded.CalendarMonth, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (!hasPerm) "授权并同步" else "立即同步")
                            }
                            OutlinedButton(
                                onClick = { showClearConfirm = true },
                                enabled = !busy && hasPerm && mappedCount > 0,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("清除日历事件", color = if (hasPerm && mappedCount > 0) colors.danger else colors.textDisabled)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = colors.elevatedSurface,
            title = { Text("清除所有已同步日历事件？", color = colors.textPrimary) },
            text = { Text("将删除专属日历中的 $mappedCount 条事件并关闭自动同步，待办助手内的任务不受影响。", color = colors.textSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    viewModel.clearCalendarEvents()
                }) {
                    Text("清除", color = colors.danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { showClearConfirm = false }) { Text("取消") } },
        )
    }
}

// -----------------------------------------------------------------------------
// 8. AI Assistant Settings (S-07 explicit Save, S-08 non-persisting Test)
// -----------------------------------------------------------------------------
@Composable
fun SettingsAssistantScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val config by viewModel.aiConfig.collectAsStateWithLifecycle()
    val isTesting by viewModel.aiTestingConnection.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors

    var baseUrl by remember(config.llmBaseUrl) { mutableStateOf(config.llmBaseUrl) }
    var model by remember(config.llmModel) { mutableStateOf(config.llmModel) }
    var llmKeyDraft by remember { mutableStateOf("") }
    var showLlmKey by remember { mutableStateOf(false) }

    var asrBaseUrl by remember(config.asrBaseUrl) { mutableStateOf(config.asrBaseUrl) }
    var asrModel by remember(config.asrModel) { mutableStateOf(config.asrModel) }
    var asrKeyDraft by remember { mutableStateOf("") }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            IosSubPageTopBar(
                title = "智能助手与语音",
                parentLabel = "设置",
                onBack = onBack,
                actions = {
                    TextButton(
                        onClick = {
                            viewModel.saveAiLlmSettings(baseUrl, model, llmKeyDraft)
                            llmKeyDraft = ""
                            if (config.asrProvider == AsrProvider.OPENAI_COMPATIBLE) {
                                viewModel.saveCustomAsrSettings(asrBaseUrl, asrModel, asrKeyDraft)
                                asrKeyDraft = ""
                            }
                        },
                    ) {
                        Text("完成", color = colors.accent, fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "offline_switch") {
                IosGroupedCard(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("离线规则优先", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text("开启后文字与语音均不访问云端接口（语音强制使用系统语音）", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        }
                        Switch(checked = config.preferOfflineParser, onCheckedChange = viewModel::setPreferOfflineParser)
                    }
                }
            }

            item(key = "llm_card") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("云端大模型（OpenAI / DeepSeek 兼容）")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = baseUrl,
                                onValueChange = { baseUrl = it },
                                label = { Text("Base URL") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    unfocusedContainerColor = colors.inputFill,
                                    focusedContainerColor = colors.inputFill,
                                    unfocusedBorderColor = Color.Transparent,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = model,
                                onValueChange = { model = it },
                                label = { Text("模型名称") },
                                singleLine = true,
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    unfocusedContainerColor = colors.inputFill,
                                    focusedContainerColor = colors.inputFill,
                                    unfocusedBorderColor = Color.Transparent,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = llmKeyDraft,
                                onValueChange = { llmKeyDraft = it },
                                label = { Text(if (config.hasLlmApiKey) "API Key（已保存，留空不修改）" else "API Key") },
                                singleLine = true,
                                visualTransformation = if (showLlmKey) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(onClick = { showLlmKey = !showLlmKey }) {
                                        Icon(if (showLlmKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, contentDescription = "显隐密钥")
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    unfocusedContainerColor = colors.inputFill,
                                    focusedContainerColor = colors.inputFill,
                                    unfocusedBorderColor = Color.Transparent,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = { viewModel.testAiConnection(baseUrl, model, llmKeyDraft) },
                                    enabled = !isTesting,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (isTesting) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    } else {
                                        Text("测试连通性")
                                    }
                                }
                                Button(
                                    onClick = {
                                        viewModel.saveAiLlmSettings(baseUrl, model, llmKeyDraft)
                                        llmKeyDraft = ""
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("保存配置")
                                }
                            }
                            if (config.hasLlmApiKey) {
                                TextButton(onClick = viewModel::clearLlmApiKey) {
                                    Text("清除已保存的 API Key", color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            item(key = "asr_card") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("语音识别方式")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            IosSegmentedControl(
                                options = AsrProvider.entries,
                                selectedOption = config.asrProvider,
                                onSelect = viewModel::setAsrProvider,
                                labelProvider = {
                                    when (it) {
                                        AsrProvider.DEEPSEEK -> "DeepSeek"
                                        AsrProvider.OPENAI_COMPATIBLE -> "自定义 ASR"
                                        AsrProvider.SYSTEM -> "系统语音"
                                    }
                                },
                            )
                            if (config.asrProvider == AsrProvider.OPENAI_COMPATIBLE) {
                                OutlinedTextField(
                                    value = asrBaseUrl,
                                    onValueChange = { asrBaseUrl = it },
                                    label = { Text("ASR Base URL") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = asrModel,
                                    onValueChange = { asrModel = it },
                                    label = { Text("ASR 模型（如 whisper-1）") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                OutlinedTextField(
                                    value = asrKeyDraft,
                                    onValueChange = { asrKeyDraft = it },
                                    label = { Text(if (config.hasAsrApiKey) "独立 ASR Key（已保存）" else "独立 ASR Key（可选）") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(
                                    onClick = {
                                        viewModel.saveCustomAsrSettings(asrBaseUrl, asrModel, asrKeyDraft)
                                        asrKeyDraft = ""
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("保存语音服务配置")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// -----------------------------------------------------------------------------
// 9. About, HyperOS Guide, Privacy Notice & JSON Export / Import (02 §9)
// -----------------------------------------------------------------------------
@Composable
fun SettingsAboutScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val colors = TodoTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val jsonText = viewModel.exportBackupJson()
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(jsonText) }
                }
                viewModel.showMessage("数据备份已导出")
            }.onFailure {
                viewModel.showMessage("导出失败，请重试")
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val raw = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                }
                viewModel.importBackupJson(raw)
            }.onFailure {
                viewModel.showMessage("读取备份文件失败")
            }
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("关于与数据备份", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "backup") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("本地数据备份（JSON）")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = "所有待办、重复规则、标签和历史记录都存储在你的设备本地。你可以随时导出完整 JSON 备份或合并导入。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = { exportLauncher.launch("todo-assistant-backup-${java.time.LocalDate.now()}.json") },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("导出备份")
                                }
                                OutlinedButton(
                                    onClick = { importLauncher.launch(arrayOf("application/json", "text/plain")) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("导入备份")
                                }
                            }
                        }
                    }
                }
            }

            item(key = "hyperos_help") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("帮助与常见问题（小米 / HyperOS 保活）")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Text(
                            text = "1. 自启动：在「提醒可靠性」点击自启动并开启「待办助手」。\n2. 省电策略：设为「无限制」，避免熄屏后系统冻结闹钟与桌面小部件。\n3. 锁屏强提醒：在应用权限中同时开启「锁屏显示」与「后台弹出界面」。\n4. 最近任务加锁：在多任务界面下拉待办助手卡片并点锁图标。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }
                }
            }

            item(key = "privacy") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("隐私说明")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Text(
                            text = "• 待办数据默认完全保存在本机，局域网同步仅在你配对的手机与电脑之间直连加密传输。\n• 仅当你主动配置并启用在线智能助手时，当前输入的指令与未归档任务标题摘要才会发往你配置的模型接口。\n• 开启「离线规则优先」后，文字与系统语音全程零网络请求。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }
                }
            }

            item(key = "version_footer") {
                Text(
                    text = "待办助手 v${BuildConfig.VERSION_NAME.substringBefore('-')}",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textTertiary,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) colors.accent else colors.inputFill,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) colors.onAccent else colors.textPrimary,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}
