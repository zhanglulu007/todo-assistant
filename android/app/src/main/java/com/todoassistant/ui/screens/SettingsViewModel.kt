package com.todoassistant.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.QuietHoursWindow
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.Task
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.platform.ReliabilityReport
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.sync.SyncEngine
import com.todoassistant.tile.QuickTimerTileService
import com.todoassistant.ui.common.ErrorText
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
    private val syncEngine: SyncEngine,
    private val calendarSyncManager: CalendarSyncManager,
    private val missedSummaryScheduler: MissedSummaryScheduler,
    private val llmTodoClient: LlmTodoClient,
    private val reliabilityInspector: ReliabilityInspector,
    private val widgetUpdater: WidgetUpdater,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    val themeMode: StateFlow<String> = preferencesRepository.themeModeFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = preferencesRepository.cachedThemeMode,
    )

    val lockscreenPrivacyMode: StateFlow<String> = preferencesRepository.lockscreenPrivacyModeFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
    )

    val hyperIslandEnabled: StateFlow<Boolean> = preferencesRepository.hyperIslandEnabledFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = true,
    )

    val hapticsEnabled: StateFlow<Boolean> = preferencesRepository.hapticsEnabledFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = true,
    )

    val alarmRingTimeoutSeconds: StateFlow<Int> = preferencesRepository.alarmRingTimeoutSecondsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DevicePreferencesRepository.DEFAULT_ALARM_RING_TIMEOUT_SECONDS,
    )

    val quickAddDefaultPreset: StateFlow<String> = preferencesRepository.quickAddDefaultPresetFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DevicePreferencesRepository.QUICK_ADD_PRESET_IN_1_HOUR,
    )

    val defaultLeadReminders: StateFlow<List<Int>> = preferencesRepository.defaultLeadRemindersFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DevicePreferencesRepository.DEFAULT_LEAD_REMINDERS,
    )

    val developerOptionsEnabled: StateFlow<Boolean> = preferencesRepository.developerOptionsEnabledFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = false,
    )

    val tileDefaultTimerTemplateId: StateFlow<String?> = preferencesRepository.tileDefaultTimerTemplateIdFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = null,
    )

    val todayWidgetShowCompleted: StateFlow<Boolean> = preferencesRepository.todayWidgetShowCompletedFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = false,
    )

    val todayWidgetShowInbox: StateFlow<Boolean> = preferencesRepository.todayWidgetShowInboxFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = false,
    )

    val timerTemplates: StateFlow<List<Task>> = todoRepository.observeTimerTemplates().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = emptyList(),
    )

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

    val aiConfig: StateFlow<AiConfig> = preferencesRepository.aiConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AiConfig(),
    )

    private val _aiTestingConnection = MutableStateFlow(false)
    val aiTestingConnection: StateFlow<Boolean> = _aiTestingConnection.asStateFlow()

    private val _reliabilityReport = MutableStateFlow(ReliabilityReport())
    val reliabilityReport: StateFlow<ReliabilityReport> = _reliabilityReport.asStateFlow()

    val syncState: StateFlow<SyncUiState> = syncEngine.uiState
    val deviceName: String = preferencesRepository.deviceName

    init {
        viewModelScope.launch {
            preferencesRepository.getOrCreateDeviceId()
        }
        refreshReliability()
    }

    fun refreshReliability() {
        viewModelScope.launch {
            _reliabilityReport.value = reliabilityInspector.inspectAll()
        }
        refreshCalendarPermission()
    }

    fun createChannelSettingsIntent(channelId: String): Intent =
        reliabilityInspector.createChannelSettingsIntent(channelId)

    fun showMessage(msg: String) = uiEventBus.showMessage(msg)

    // Display & Haptics
    fun setThemeMode(mode: String) {
        viewModelScope.launch { preferencesRepository.setThemeMode(mode) }
    }

    fun setLockscreenPrivacyMode(mode: String) {
        viewModelScope.launch { preferencesRepository.setLockscreenPrivacyMode(mode) }
    }

    fun setHyperIslandEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setHyperIslandEnabled(enabled) }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setHapticsEnabled(enabled) }
    }

    fun setAlarmRingTimeoutSeconds(seconds: Int) {
        viewModelScope.launch { preferencesRepository.setAlarmRingTimeoutSeconds(seconds) }
    }

    fun setQuickAddDefaultPreset(preset: String) {
        viewModelScope.launch { preferencesRepository.setQuickAddDefaultPreset(preset) }
    }

    fun toggleDefaultLeadReminder(minutes: Int) {
        viewModelScope.launch {
            val current = defaultLeadReminders.value.toMutableSet()
            if (minutes in current) current.remove(minutes) else current.add(minutes)
            preferencesRepository.setDefaultLeadReminders(current.sortedDescending())
        }
    }

    fun enableDeveloperOptions() {
        viewModelScope.launch {
            preferencesRepository.setDeveloperOptionsEnabled(true)
            uiEventBus.showMessage("已开启开发者选项")
        }
    }

    // Widgets & Tiles
    fun setTileDefaultTimerTemplateId(taskId: String?) {
        viewModelScope.launch {
            preferencesRepository.setTileDefaultTimerTemplateId(taskId)
            runCatching {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, QuickTimerTileService::class.java),
                )
            }
            uiEventBus.showMessage("已更新磁贴默认模板")
        }
    }

    fun setTodayWidgetShowCompleted(show: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setTodayWidgetShowCompleted(show)
            widgetUpdater.updateAllWidgets()
        }
    }

    fun setTodayWidgetShowInbox(show: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setTodayWidgetShowInbox(show)
            widgetUpdater.updateAllWidgets()
        }
    }

    // Default Reminder Settings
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

    // Calendar Sync (S-05 & S-09)
    fun refreshCalendarPermission() {
        _calendarHasPermission.value = calendarSyncManager.hasCalendarPermissions()
    }

    fun onCalendarPermissionsResult(granted: Boolean) {
        refreshCalendarPermission()
        if (granted) {
            viewModelScope.launch {
                preferencesRepository.setCalendarSyncEnabled(true)
                uiEventBus.showMessage("日历权限已授权，正在同步…")
                syncCalendarNow()
            }
        } else {
            uiEventBus.showMessage("未授予日历读写权限，无法写入系统日历")
        }
    }

    fun setCalendarSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setCalendarSyncEnabled(enabled)
            if (enabled && calendarSyncManager.hasCalendarPermissions()) {
                syncCalendarNow()
            } else if (!enabled) {
                uiEventBus.showMessage("已暂停自动同步到系统日历")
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
                uiEventBus.showMessage(
                    when {
                        !res.permissionGranted -> "请先授予日历读写权限"
                        !res.enabled -> "系统日历自动同步已关闭"
                        res.error != null -> "日历同步失败，请重试"
                        else -> "日历同步完成：新增 ${res.created} · 更新 ${res.updated} · 清理 ${res.deleted}"
                    },
                )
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
                // S-05: Also pause auto-sync so cleared events aren't immediately recreated on next change
                preferencesRepository.setCalendarSyncEnabled(false)
                uiEventBus.showMessage(
                    if (res.permissionGranted) {
                        "已清除 ${res.deleted} 条系统日历事件并关闭自动同步"
                    } else {
                        "已清空本地日历映射记录并关闭自动同步"
                    },
                )
            } finally {
                _calendarBusy.value = false
            }
        }
    }

    // Quiet Hours (S-06: reject start == end + multi-window support)
    fun setQuietHoursEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setQuietHoursEnabled(enabled) }
    }

    fun setQuietHoursRange(startMinutes: Int, endMinutes: Int): Boolean {
        if (startMinutes == endMinutes) {
            uiEventBus.showMessage("免打扰开始时间与结束时间不能相同", isError = true)
            return false
        }
        viewModelScope.launch { preferencesRepository.setQuietHoursRange(startMinutes, endMinutes) }
        return true
    }

    fun addExtraQuietWindow(startMinutes: Int, endMinutes: Int): Boolean {
        if (startMinutes == endMinutes) {
            uiEventBus.showMessage("开始时间与结束时间不能相同", isError = true)
            return false
        }
        val current = quietHoursPolicy.value.extraWindows
        if (current.size >= 4) {
            uiEventBus.showMessage("最多添加 4 个额外免打扰时段")
            return false
        }
        viewModelScope.launch {
            preferencesRepository.setQuietHoursExtraWindows(current + QuietHoursWindow(startMinutes, endMinutes))
        }
        return true
    }

    fun removeExtraQuietWindow(index: Int) {
        val current = quietHoursPolicy.value.extraWindows.toMutableList()
        if (index !in current.indices) return
        current.removeAt(index)
        viewModelScope.launch {
            preferencesRepository.setQuietHoursExtraWindows(current)
        }
    }

    fun setQuietHoursAllowAlarmBypass(allow: Boolean) {
        viewModelScope.launch { preferencesRepository.setQuietHoursAllowAlarmBypass(allow) }
    }

    // Daily Digest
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

    // Sync
    fun syncNow() {
        viewModelScope.launch {
            uiEventBus.showMessage("正在与电脑同步…")
            syncEngine.syncNow("settings_manual")
        }
    }

    fun saveManualEndpoint(raw: String?, onResult: (Result<String?>) -> Unit) {
        viewModelScope.launch {
            val result = syncEngine.setManualEndpoint(raw)
            onResult(result)
            if (result.isSuccess) {
                uiEventBus.showMessage(if (raw.isNullOrBlank()) "已恢复自动发现" else "已保存手动同步地址")
                syncEngine.syncNow("manual_endpoint_updated")
            }
        }
    }

    fun unpair() {
        viewModelScope.launch {
            syncEngine.unpair()
            uiEventBus.showMessage("已解除与电脑的局域网配对")
        }
    }

    // AI Assistant (S-07 & S-08: Explicit save; Test Connection NEVER persists unsaved drafts!)
    fun saveAiLlmSettings(baseUrl: String, model: String, optionalApiKey: String) {
        viewModelScope.launch {
            preferencesRepository.setLlmBaseUrl(baseUrl)
            preferencesRepository.setLlmModel(model)
            val trimmedKey = optionalApiKey.trim()
            if (trimmedKey.isNotEmpty()) {
                runCatching { preferencesRepository.saveLlmApiKey(trimmedKey) }
                    .onSuccess { uiEventBus.showMessage("已保存接口配置，API Key 已加密存储于本机") }
                    .onFailure { err -> uiEventBus.showError(err, "保存 API Key 失败") }
            } else {
                uiEventBus.showMessage("已保存模型配置")
            }
        }
    }

    fun clearLlmApiKey() {
        viewModelScope.launch {
            preferencesRepository.clearLlmApiKey()
            uiEventBus.showMessage("已清除本机保存的 API Key")
        }
    }

    fun testAiConnection(baseUrlDraft: String, modelDraft: String, unsavedKeyDraft: String) {
        viewModelScope.launch {
            if (_aiTestingConnection.value) return@launch
            _aiTestingConnection.value = true
            try {
                // S-08: Test using an in-memory transient AiConfig without writing to DataStore!
                val savedConfig = preferencesRepository.getAiConfig()
                val transientConfig = savedConfig.copy(
                    llmBaseUrl = baseUrlDraft.trim().ifBlank { savedConfig.llmBaseUrl },
                    llmModel = modelDraft.trim().ifBlank { savedConfig.llmModel },
                )
                val keyToTest = unsavedKeyDraft.trim().ifBlank { null }
                    ?: preferencesRepository.getLlmApiKey()
                val result = llmTodoClient.testConnection(transientConfig, keyToTest)
                uiEventBus.showMessage(result.message)
            } catch (t: Throwable) {
                uiEventBus.showMessage(ErrorText.from(t, "连通性测试失败"), isError = true)
            } finally {
                _aiTestingConnection.value = false
            }
        }
    }

    fun setAsrProvider(provider: AsrProvider) {
        viewModelScope.launch { preferencesRepository.setAsrProvider(provider) }
    }

    fun saveCustomAsrSettings(baseUrl: String, model: String, optionalApiKey: String) {
        viewModelScope.launch {
            preferencesRepository.setAsrBaseUrl(baseUrl)
            preferencesRepository.setAsrModel(model)
            val trimmedKey = optionalApiKey.trim()
            if (trimmedKey.isNotEmpty()) {
                runCatching { preferencesRepository.saveAsrApiKey(trimmedKey) }
                    .onSuccess { uiEventBus.showMessage("已保存语音配置与独立 ASR Key") }
                    .onFailure { err -> uiEventBus.showError(err, "保存 ASR Key 失败") }
            } else {
                uiEventBus.showMessage("已保存语音识别配置")
            }
        }
    }

    fun clearAsrApiKey() {
        viewModelScope.launch {
            preferencesRepository.clearAsrApiKey()
            uiEventBus.showMessage("已清除本机保存的 ASR API Key")
        }
    }

    fun setPreferOfflineParser(preferOffline: Boolean) {
        viewModelScope.launch { preferencesRepository.setPreferOfflineParser(preferOffline) }
    }

    // JSON Backup Export & Import (02 §9)
    suspend fun exportBackupJson(): String = todoRepository.exportFullBackupJson()

    fun importBackupJson(rawJson: String) {
        viewModelScope.launch {
            runCatching {
                val count = todoRepository.importBackupJson(rawJson)
                widgetUpdater.updateAllWidgets()
                uiEventBus.showMessage("已导入并合并 $count 条记录")
            }.onFailure { err ->
                uiEventBus.showError(err, "备份文件格式无效，导入失败")
            }
        }
    }
}
