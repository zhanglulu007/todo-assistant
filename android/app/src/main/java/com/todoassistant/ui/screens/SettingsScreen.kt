package com.todoassistant.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsPaused
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.todoassistant.BuildConfig
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.SyncUiState
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.StatusPill
import com.todoassistant.ui.components.TodoFormatting
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private enum class SettingsTimePickerTarget {
    QUIET_START,
    QUIET_END,
    SUMMARY_TIME,
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val syncEngine: SyncEngine,
    private val calendarSyncManager: CalendarSyncManager,
    private val missedSummaryScheduler: MissedSummaryScheduler,
) : ViewModel() {
    val deviceId: StateFlow<String?> = preferencesRepository.deviceIdFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = null,
    )

    val defaultReminderSettings: StateFlow<DefaultReminderSettings> =
        preferencesRepository.defaultReminderSettingsFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = DefaultReminderSettings(),
        )

    val calendarSyncEnabled: StateFlow<Boolean> =
        preferencesRepository.calendarSyncEnabledFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = true,
        )

    val calendarMappedCount: StateFlow<Int> =
        calendarSyncManager.observeMappedCount().stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = 0,
        )

    private val _calendarHasPermission = MutableStateFlow(calendarSyncManager.hasCalendarPermissions())
    val calendarHasPermission: StateFlow<Boolean> = _calendarHasPermission.asStateFlow()

    private val _calendarBusy = MutableStateFlow(false)
    val calendarBusy: StateFlow<Boolean> = _calendarBusy.asStateFlow()

    private val _calendarFeedback = MutableStateFlow<String?>(null)
    val calendarFeedback: StateFlow<String?> = _calendarFeedback.asStateFlow()

    val quietHoursPolicy: StateFlow<QuietHoursPolicy> =
        preferencesRepository.quietHoursPolicyFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = QuietHoursPolicy.DEFAULT,
        )

    val missedSummaryPolicy: StateFlow<MissedSummaryPolicy> =
        preferencesRepository.missedSummaryPolicyFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = MissedSummaryPolicy.DEFAULT,
        )

    private val _summaryFeedback = MutableStateFlow<String?>(null)
    val summaryFeedback: StateFlow<String?> = _summaryFeedback.asStateFlow()

    val syncState: StateFlow<SyncUiState> = syncEngine.uiState

    val deviceName: String = preferencesRepository.deviceName

    init {
        viewModelScope.launch {
            preferencesRepository.getOrCreateDeviceId()
        }
    }

    fun setDefaultAckMode(mode: AckMode) {
        viewModelScope.launch { preferencesRepository.setDefaultAckMode(mode) }
    }

    fun setDefaultNagInterval(minutes: Int) {
        viewModelScope.launch { preferencesRepository.setDefaultNagIntervalMinutes(minutes) }
    }

    fun setDefaultNagMaxCount(maxCount: Int) {
        viewModelScope.launch { preferencesRepository.setDefaultNagMaxCount(maxCount) }
    }

    fun setDefaultCalendarMode(mode: CalendarMode) {
        viewModelScope.launch { preferencesRepository.setDefaultCalendarMode(mode) }
    }

    fun refreshCalendarPermission() {
        _calendarHasPermission.value = calendarSyncManager.hasCalendarPermissions()
    }

    fun onCalendarPermissionsResult(granted: Boolean) {
        refreshCalendarPermission()
        if (granted) {
            _calendarFeedback.value = "日历权限已授权，正在同步…"
            syncCalendarNow()
        } else {
            _calendarFeedback.value = "未授予日历读写权限，无法写入系统日历"
        }
    }

    fun setCalendarSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setCalendarSyncEnabled(enabled)
            if (enabled && calendarSyncManager.hasCalendarPermissions()) {
                syncCalendarNow()
            } else if (!enabled) {
                _calendarFeedback.value = "已暂停自动同步到系统日历"
            }
        }
    }

    fun syncCalendarNow() {
        viewModelScope.launch {
            if (_calendarBusy.value) return@launch
            _calendarBusy.value = true
            try {
                refreshCalendarPermission()
                val res = calendarSyncManager.syncAllToCalendar()
                _calendarFeedback.value = when {
                    !res.permissionGranted -> "请先授予日历读写权限"
                    !res.enabled -> "系统日历自动同步已关闭"
                    res.error != null -> "同步失败：${res.error}"
                    else -> "同步完成：新增 ${res.created} · 更新 ${res.updated} · 清理 ${res.deleted}（共 ${res.totalMapped} 条）"
                }
            } finally {
                _calendarBusy.value = false
            }
        }
    }

    fun clearCalendarEvents() {
        viewModelScope.launch {
            if (_calendarBusy.value) return@launch
            _calendarBusy.value = true
            try {
                refreshCalendarPermission()
                val res = calendarSyncManager.clearAllCalendarEvents()
                _calendarFeedback.value = if (res.permissionGranted) {
                    "已清除 ${res.deleted} 条系统日历事件"
                } else {
                    "已清空本地映射记录（未授权系统日历权限）"
                }
            } finally {
                _calendarBusy.value = false
            }
        }
    }

    fun setQuietHoursEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setQuietHoursEnabled(enabled) }
    }

    fun setQuietHoursRange(startMinutes: Int, endMinutes: Int) {
        viewModelScope.launch { preferencesRepository.setQuietHoursRange(startMinutes, endMinutes) }
    }

    fun setQuietHoursAllowAlarmBypass(allow: Boolean) {
        viewModelScope.launch { preferencesRepository.setQuietHoursAllowAlarmBypass(allow) }
    }

    fun setMissedSummaryEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setMissedSummaryEnabled(enabled)
            missedSummaryScheduler.scheduleNextDigest()
        }
    }

    fun setMissedSummaryTimeMinutes(minutes: Int) {
        viewModelScope.launch {
            preferencesRepository.setMissedSummaryTimeMinutes(minutes)
            missedSummaryScheduler.scheduleNextDigest()
        }
    }

    fun triggerMissedSummaryTest() {
        viewModelScope.launch {
            val result = missedSummaryScheduler.triggerDigestNow(force = true)
            _summaryFeedback.value = if (result.posted) {
                "已发送汇总通知（包含 ${result.itemCount} 项未确认/错过提醒）"
            } else {
                "当前暂无未确认、已错过或昨日逾期的待办，未发送汇总通知"
            }
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            syncEngine.syncNow("settings_manual")
        }
    }

    fun saveManualEndpoint(raw: String?, onResult: (Result<String?>) -> Unit) {
        viewModelScope.launch {
            val result = syncEngine.setManualEndpoint(raw)
            onResult(result)
            if (result.isSuccess) {
                syncEngine.syncNow("manual_endpoint_updated")
            }
        }
    }

    fun unpair() {
        viewModelScope.launch {
            syncEngine.unpair()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onOpenDiagnostics: () -> Unit,
    onOpenPairing: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val deviceId by viewModel.deviceId.collectAsStateWithLifecycle()
    val reminderSettings by viewModel.defaultReminderSettings.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val calendarSyncEnabled by viewModel.calendarSyncEnabled.collectAsStateWithLifecycle()
    val calendarMappedCount by viewModel.calendarMappedCount.collectAsStateWithLifecycle()
    val calendarHasPermission by viewModel.calendarHasPermission.collectAsStateWithLifecycle()
    val calendarBusy by viewModel.calendarBusy.collectAsStateWithLifecycle()
    val calendarFeedback by viewModel.calendarFeedback.collectAsStateWithLifecycle()
    val quietHoursPolicy by viewModel.quietHoursPolicy.collectAsStateWithLifecycle()
    val missedSummaryPolicy by viewModel.missedSummaryPolicy.collectAsStateWithLifecycle()
    val summaryFeedback by viewModel.summaryFeedback.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var showManualEndpointDialog by remember { mutableStateOf(false) }
    var showUnpairConfirmDialog by remember { mutableStateOf(false) }
    var activeTimePickerTarget by remember { mutableStateOf<SettingsTimePickerTarget?>(null) }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val allGranted = results[Manifest.permission.READ_CALENDAR] == true &&
            results[Manifest.permission.WRITE_CALENDAR] == true
        viewModel.onCalendarPermissionsResult(allGranted)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshCalendarPermission()
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("设置") },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // M2: LAN Sync Card
            item(key = "lan_sync_card") {
                LanSyncSettingsCard(
                    syncState = syncState,
                    onPair = onOpenPairing,
                    onSyncNow = viewModel::syncNow,
                    onEditManualEndpoint = { showManualEndpointDialog = true },
                    onRequestUnpair = { showUnpairConfirmDialog = true },
                )
            }

            // M3: System Calendar Integration Card
            item(key = "calendar_integration_card") {
                CalendarIntegrationSettingsCard(
                    hasPermission = calendarHasPermission,
                    enabled = calendarSyncEnabled,
                    mappedCount = calendarMappedCount,
                    isBusy = calendarBusy,
                    feedback = calendarFeedback,
                    onRequestPermission = {
                        calendarPermissionLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_CALENDAR,
                                Manifest.permission.WRITE_CALENDAR,
                            ),
                        )
                    },
                    onToggleEnabled = viewModel::setCalendarSyncEnabled,
                    onSyncNow = viewModel::syncCalendarNow,
                    onClearEvents = viewModel::clearCalendarEvents,
                )
            }

            // M3: Quiet Hours & Daily Missed Summary Card
            item(key = "quiet_hours_summary_card") {
                QuietHoursAndSummaryCard(
                    quietHoursPolicy = quietHoursPolicy,
                    missedSummaryPolicy = missedSummaryPolicy,
                    summaryFeedback = summaryFeedback,
                    onToggleQuietHours = viewModel::setQuietHoursEnabled,
                    onSelectQuietPreset = { start, end -> viewModel.setQuietHoursRange(start, end) },
                    onPickQuietStart = { activeTimePickerTarget = SettingsTimePickerTarget.QUIET_START },
                    onPickQuietEnd = { activeTimePickerTarget = SettingsTimePickerTarget.QUIET_END },
                    onToggleAlarmBypass = viewModel::setQuietHoursAllowAlarmBypass,
                    onToggleMissedSummary = viewModel::setMissedSummaryEnabled,
                    onSelectSummaryTime = viewModel::setMissedSummaryTimeMinutes,
                    onPickSummaryTime = { activeTimePickerTarget = SettingsTimePickerTarget.SUMMARY_TIME },
                    onTestSummaryNow = viewModel::triggerMissedSummaryTest,
                )
            }

            // Default Reminder Settings
            item(key = "default_reminder_settings") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NotificationsActive,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "默认提醒设置",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        Text(
                            text = "新建待办的默认确认方式",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            AckMode.entries.forEachIndexed { idx, mode ->
                                SegmentedButton(
                                    selected = reminderSettings.defaultAckMode == mode,
                                    onClick = { viewModel.setDefaultAckMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(idx, AckMode.entries.size),
                                    label = { Text(mode.labelZh) },
                                )
                            }
                        }

                        Text(
                            text = "默认追提醒间隔（需确认 / 强提醒）",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(5, 10, 15, 30).forEach { minutes ->
                                FilterChip(
                                    selected = reminderSettings.defaultNagIntervalMinutes == minutes,
                                    onClick = { viewModel.setDefaultNagInterval(minutes) },
                                    label = { Text("${minutes} 分钟") },
                                )
                            }
                        }

                        Text(
                            text = "默认最多提醒次数",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(3 to "3 次", 6 to "6 次", 10 to "10 次", 0 to "不限").forEach { (count, label) ->
                                FilterChip(
                                    selected = reminderSettings.defaultNagMaxCount == count,
                                    onClick = { viewModel.setDefaultNagMaxCount(count) },
                                    label = { Text(label) },
                                )
                            }
                        }

                        HorizontalDivider()

                        Text(
                            text = "新建待办默认日历策略",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            CalendarMode.entries.forEachIndexed { idx, mode ->
                                SegmentedButton(
                                    selected = reminderSettings.defaultCalendarMode == mode,
                                    onClick = { viewModel.setDefaultCalendarMode(mode) },
                                    shape = SegmentedButtonDefaults.itemShape(idx, CalendarMode.entries.size),
                                    label = { Text(mode.labelZh) },
                                )
                            }
                        }
                    }
                }
            }

            // Diagnostics / M0 Spikes Entry (kept intact)
            item(key = "diagnostics_entry") {
                ElevatedCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenDiagnostics),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BugReport,
                            contentDescription = null,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "开发者 / 诊断",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "Spike 1 精确闹钟验证 · HyperOS 权限引导 · Spike 2 局域网发现与 Ping",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                        )
                    }
                }
            }

            // Device Identity & Info
            item(key = "device_info") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column {
                        ListItem(
                            leadingContent = {
                                Icon(Icons.Rounded.Devices, contentDescription = null)
                            },
                            headlineContent = { Text("本机身份") },
                            supportingContent = {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("${viewModel.deviceName} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                                    Text(
                                        text = deviceId ?: "正在生成 UUIDv7…",
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            },
                        )
                        ListItem(
                            leadingContent = {
                                Icon(Icons.Rounded.Info, contentDescription = null)
                            },
                            headlineContent = { Text("应用版本") },
                            supportingContent = {
                                Text("${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BuildConfig.BUILD_TYPE}")
                            },
                        )
                    }
                }
            }
        }
    }

    activeTimePickerTarget?.let { target ->
        val (dialogTitle, initialMinutes) = when (target) {
            SettingsTimePickerTarget.QUIET_START -> "免打扰开始时间" to quietHoursPolicy.startMinutes
            SettingsTimePickerTarget.QUIET_END -> "免打扰结束时间" to quietHoursPolicy.endMinutes
            SettingsTimePickerTarget.SUMMARY_TIME -> "每日错过汇总时间" to missedSummaryPolicy.summaryTimeMinutes
        }
        SettingsTimePickerDialog(
            title = dialogTitle,
            initialMinutes = initialMinutes,
            onDismiss = { activeTimePickerTarget = null },
            onConfirm = { pickedMinutes ->
                when (target) {
                    SettingsTimePickerTarget.QUIET_START -> {
                        viewModel.setQuietHoursRange(pickedMinutes, quietHoursPolicy.endMinutes)
                    }
                    SettingsTimePickerTarget.QUIET_END -> {
                        viewModel.setQuietHoursRange(quietHoursPolicy.startMinutes, pickedMinutes)
                    }
                    SettingsTimePickerTarget.SUMMARY_TIME -> {
                        viewModel.setMissedSummaryTimeMinutes(pickedMinutes)
                    }
                }
                activeTimePickerTarget = null
            },
        )
    }

    if (showManualEndpointDialog) {
        ManualEndpointDialog(
            initialEndpoint = syncState.manualEndpoint.orEmpty(),
            onDismiss = { showManualEndpointDialog = false },
            onSave = { raw, onError ->
                viewModel.saveManualEndpoint(raw) { result ->
                    result.onSuccess {
                        showManualEndpointDialog = false
                    }.onFailure { err ->
                        onError(err.message ?: "地址无效")
                    }
                }
            },
        )
    }

    if (showUnpairConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showUnpairConfirmDialog = false },
            title = { Text("解除电脑配对") },
            text = {
                Text("解除配对后将停止与「${syncState.serverDeviceName ?: "电脑"}」的局域网同步，本机待办数据不会被删除。")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showUnpairConfirmDialog = false
                        viewModel.unpair()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("解除配对")
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairConfirmDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@Composable
private fun CalendarIntegrationSettingsCard(
    hasPermission: Boolean,
    enabled: Boolean,
    mappedCount: Int,
    isBusy: Boolean,
    feedback: String?,
    onRequestPermission: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onClearEvents: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CalendarMonth,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "系统日历集成",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                StatusPill(
                    text = if (hasPermission) "已授权" else "未授权",
                    containerColor = if (hasPermission) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    },
                    contentColor = if (hasPermission) {
                        MaterialTheme.colorScheme.onTertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    },
                )
            }

            Text(
                text = "将未来 30 天内启用了日历显示的待办映射到独立本地日历「待办助手」（不写入外部云日历）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!hasPermission) {
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.CalendarMonth, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(8.dp))
                    Text("授予系统日历读写权限")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "启用系统日历自动映射",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "当前已同步 $mappedCount 个日历日程",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggleEnabled,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onSyncNow,
                    enabled = !isBusy && hasPermission && enabled,
                    modifier = Modifier.weight(1f),
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("立即同步日历")
                }
                OutlinedButton(
                    onClick = onClearEvents,
                    enabled = !isBusy,
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("清除日历事件")
                }
            }

            if (!feedback.isNullOrBlank()) {
                Text(
                    text = feedback,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuietHoursAndSummaryCard(
    quietHoursPolicy: QuietHoursPolicy,
    missedSummaryPolicy: MissedSummaryPolicy,
    summaryFeedback: String?,
    onToggleQuietHours: (Boolean) -> Unit,
    onSelectQuietPreset: (startMinutes: Int, endMinutes: Int) -> Unit,
    onPickQuietStart: () -> Unit,
    onPickQuietEnd: () -> Unit,
    onToggleAlarmBypass: (Boolean) -> Unit,
    onToggleMissedSummary: (Boolean) -> Unit,
    onSelectSummaryTime: (Int) -> Unit,
    onPickSummaryTime: () -> Unit,
    onTestSummaryNow: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bedtime,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "免打扰与每日错过汇总",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "开启免打扰时段",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "时段内静默通知弹窗，未确认事项纳入次日汇总",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = quietHoursPolicy.enabled,
                    onCheckedChange = onToggleQuietHours,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onPickQuietStart,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.AccessTime, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("开始 ${TodoFormatting.formatTimeOfDay(quietHoursPolicy.startMinutes)}")
                }
                OutlinedButton(
                    onClick = onPickQuietEnd,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Rounded.AccessTime, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text("结束 ${TodoFormatting.formatTimeOfDay(quietHoursPolicy.endMinutes)}")
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    Triple("23:00 - 07:00", 23 * 60, 7 * 60),
                    Triple("22:30 - 07:30", 22 * 60 + 30, 7 * 60 + 30),
                    Triple("午休 13:00 - 14:30", 13 * 60, 14 * 60 + 30),
                ).forEach { (label, start, end) ->
                    FilterChip(
                        selected = quietHoursPolicy.startMinutes == start && quietHoursPolicy.endMinutes == end,
                        onClick = { onSelectQuietPreset(start, end) },
                        label = { Text(label) },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "强提醒穿透免打扰",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "强提醒主到点时依然正常响铃（截止提前预警不穿透）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = quietHoursPolicy.allowAlarmBypass,
                    onCheckedChange = onToggleAlarmBypass,
                )
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "每日错过提醒汇总",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "每天定时推送一条汇总通知，列出未确认、已错过与昨日逾期事项",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = missedSummaryPolicy.enabled,
                    onCheckedChange = onToggleMissedSummary,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(8 * 60 to "08:00", 8 * 60 + 30 to "08:30", 9 * 60 to "09:00").forEach { (minutes, label) ->
                    FilterChip(
                        selected = missedSummaryPolicy.summaryTimeMinutes == minutes,
                        onClick = { onSelectSummaryTime(minutes) },
                        label = { Text(label) },
                    )
                }
                OutlinedButton(onClick = onPickSummaryTime) {
                    Icon(Icons.Rounded.AccessTime, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(4.dp))
                    Text("自定义 ${TodoFormatting.formatTimeOfDay(missedSummaryPolicy.summaryTimeMinutes)}")
                }
            }

            FilledTonalButton(
                onClick = onTestSummaryNow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.NotificationsPaused, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(8.dp))
                Text("立即测试汇总通知")
            }

            if (!summaryFeedback.isNullOrBlank()) {
                Text(
                    text = summaryFeedback,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun SettingsTimePickerDialog(
    title: String,
    initialMinutes: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    val clamped = initialMinutes.coerceIn(0, 1439)
    val state = rememberTimePickerState(
        initialHour = clamped / 60,
        initialMinute = clamped % 60,
        is24Hour = true,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            TimePicker(state = state)
        },
        confirmButton = {
            Button(onClick = { onConfirm(state.hour * 60 + state.minute) }) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LanSyncSettingsCard(
    syncState: SyncUiState,
    onPair: () -> Unit,
    onSyncNow: () -> Unit,
    onEditManualEndpoint: () -> Unit,
    onRequestUnpair: () -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "局域网同步",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                when {
                    !syncState.isPaired -> StatusPill(
                        text = "未配对",
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    syncState.isSyncing -> StatusPill(
                        text = "同步中…",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )

                    syncState.wsConnected -> StatusPill(
                        text = "实时在线",
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )

                    syncState.lastError != null -> StatusPill(
                        text = "未连接",
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )

                    else -> StatusPill(
                        text = "已配对",
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            if (!syncState.isPaired) {
                Text(
                    text = "通过局域网或 Tailscale 与 Windows 电脑双向加密同步。任意一端完成提醒，另一端自动取消后续追提醒。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onPair,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(8.dp))
                    Text("扫码配对电脑")
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Computer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = syncState.serverDeviceName ?: "Windows 电脑",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        val endpointText = buildString {
                            val manual = syncState.manualEndpoint
                            val last = syncState.lastKnownEndpoint
                            if (!manual.isNullOrBlank()) {
                                append("手动: $manual")
                                if (!last.isNullOrBlank() && last != manual) {
                                    append(" · 局域网: $last")
                                }
                            } else if (!last.isNullOrBlank()) {
                                append(last)
                            } else {
                                append("自动发现中 (mDNS / UDP)")
                            }
                        }
                        Text(
                            text = endpointText,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                val lastSyncLine = buildString {
                    val at = syncState.lastSyncAtMs
                    append(if (at != null) "上次同步：${TodoFormatting.formatEpochDateTime(at)}" else "尚未完成首次同步")
                    val summary = syncState.lastSyncSummary
                    if (!summary.isNullOrBlank()) {
                        append(" · $summary")
                    }
                }
                Text(
                    text = lastSyncLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                syncState.lastError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSyncNow,
                        enabled = !syncState.isSyncing,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (syncState.isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("立即同步")
                    }

                    FilledTonalButton(
                        onClick = onPair,
                        enabled = !syncState.isSyncing,
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("扫码配对电脑")
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(onClick = onEditManualEndpoint) {
                        Icon(Icons.Rounded.Router, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(6.dp))
                        Text("手动地址 (Tailscale)")
                    }
                    TextButton(
                        onClick = onRequestUnpair,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error,
                        ),
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("解除配对")
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualEndpointDialog(
    initialEndpoint: String,
    onDismiss: () -> Unit,
    onSave: (raw: String?, onError: (String) -> Unit) -> Unit,
) {
    var input by remember { mutableStateOf(initialEndpoint) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动地址 (Tailscale / 固定 IP)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "填写电脑的 Tailscale IP 或固定局域网地址（默认端口 52817）。留空则恢复自动发现。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        errorText = null
                    },
                    label = { Text("host:port") },
                    placeholder = { Text("例如 100.64.0.10:52817") },
                    singleLine = true,
                    isError = errorText != null,
                    supportingText = errorText?.let { err -> { Text(err) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(input.trim().ifBlank { null }) { err -> errorText = err }
                },
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            Row {
                if (initialEndpoint.isNotBlank()) {
                    TextButton(
                        onClick = {
                            onSave(null) { err -> errorText = err }
                        },
                    ) {
                        Text("清除")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("取消")
                }
            }
        },
    )
}
