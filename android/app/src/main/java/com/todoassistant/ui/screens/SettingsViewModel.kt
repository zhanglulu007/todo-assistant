package com.todoassistant.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.sync.SyncEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val syncEngine: SyncEngine,
    private val calendarSyncManager: CalendarSyncManager,
    private val missedSummaryScheduler: MissedSummaryScheduler,
    private val llmTodoClient: LlmTodoClient,
) : ViewModel() {

    val themeMode: StateFlow<String> = preferencesRepository.themeModeFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DevicePreferencesRepository.THEME_MODE_SYSTEM,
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

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    val syncState: StateFlow<SyncUiState> = syncEngine.uiState

    val deviceName: String = preferencesRepository.deviceName

    init {
        viewModelScope.launch {
            preferencesRepository.getOrCreateDeviceId()
        }
    }

    fun consumeSnackbarMessage() {
        _snackbarMessage.value = null
    }

    fun showMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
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
            _snackbarMessage.value = "日历权限已授权，正在同步…"
            syncCalendarNow()
        } else {
            _snackbarMessage.value = "未授予日历读写权限，无法写入系统日历"
        }
    }

    fun setCalendarSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setCalendarSyncEnabled(enabled)
            if (enabled && calendarSyncManager.hasCalendarPermissions()) {
                syncCalendarNow()
            } else if (!enabled) {
                _snackbarMessage.value = "已暂停自动同步到系统日历"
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
                _snackbarMessage.value = when {
                    !res.permissionGranted -> "请先授予日历读写权限"
                    !res.enabled -> "系统日历自动同步已关闭"
                    res.error != null -> "日历同步失败：${res.error}"
                    else -> "日历同步完成：新增 ${res.created} · 更新 ${res.updated} · 清理 ${res.deleted}"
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
                _snackbarMessage.value = if (res.permissionGranted) {
                    "已清除 ${res.deleted} 条系统日历事件"
                } else {
                    "已清空本地日历映射记录"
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
            _snackbarMessage.value = if (result.posted) {
                "已发送汇总通知（共 ${result.itemCount} 项未确认/错过提醒）"
            } else {
                "当前暂无未确认、已错过或昨日逾期的待办"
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
                _snackbarMessage.value = if (raw.isNullOrBlank()) "已恢复自动发现" else "已保存手动同步地址"
                syncEngine.syncNow("manual_endpoint_updated")
            }
        }
    }

    fun unpair() {
        viewModelScope.launch {
            syncEngine.unpair()
            _snackbarMessage.value = "已解除与电脑的局域网配对"
        }
    }

    // -------------------------------------------------------------------------
    // AI Assistant & Voice Settings
    // -------------------------------------------------------------------------

    fun saveAiLlmSettings(baseUrl: String, model: String, optionalApiKey: String) {
        viewModelScope.launch {
            preferencesRepository.setLlmBaseUrl(baseUrl)
            preferencesRepository.setLlmModel(model)
            val trimmedKey = optionalApiKey.trim()
            if (trimmedKey.isNotEmpty()) {
                runCatching {
                    preferencesRepository.saveLlmApiKey(trimmedKey)
                }.onSuccess {
                    _snackbarMessage.value = "已保存接口配置，API Key 已加密存储于本机"
                }.onFailure { err ->
                    _snackbarMessage.value = "保存 API Key 失败：${err.message ?: "密钥存储异常"}"
                }
            } else {
                _snackbarMessage.value = "已保存模型接口与参数配置"
            }
        }
    }

    fun selectLlmModel(model: String) {
        viewModelScope.launch {
            preferencesRepository.setLlmModel(model)
        }
    }

    fun clearLlmApiKey() {
        viewModelScope.launch {
            preferencesRepository.clearLlmApiKey()
            _snackbarMessage.value = "已清除本机保存的 API Key"
        }
    }

    fun testAiConnection(baseUrlDraft: String, modelDraft: String, unsavedKeyDraft: String) {
        viewModelScope.launch {
            if (_aiTestingConnection.value) return@launch
            _aiTestingConnection.value = true
            try {
                preferencesRepository.setLlmBaseUrl(baseUrlDraft)
                preferencesRepository.setLlmModel(modelDraft)
                val trimmedDraftKey = unsavedKeyDraft.trim()
                if (trimmedDraftKey.isNotEmpty()) {
                    preferencesRepository.saveLlmApiKey(trimmedDraftKey)
                }
                val config = preferencesRepository.getAiConfig()
                val key = preferencesRepository.getLlmApiKey()
                val result = llmTodoClient.testConnection(config, key)
                _snackbarMessage.value = result.message
            } catch (t: Throwable) {
                _snackbarMessage.value = "连通性测试失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _aiTestingConnection.value = false
            }
        }
    }

    fun setAsrProvider(provider: AsrProvider) {
        viewModelScope.launch {
            preferencesRepository.setAsrProvider(provider)
        }
    }

    fun saveCustomAsrSettings(baseUrl: String, model: String, optionalApiKey: String) {
        viewModelScope.launch {
            preferencesRepository.setAsrBaseUrl(baseUrl)
            preferencesRepository.setAsrModel(model)
            val trimmedKey = optionalApiKey.trim()
            if (trimmedKey.isNotEmpty()) {
                runCatching {
                    preferencesRepository.saveAsrApiKey(trimmedKey)
                }.onSuccess {
                    _snackbarMessage.value = "已保存语音服务配置与独立 ASR Key"
                }.onFailure { err ->
                    _snackbarMessage.value = "保存 ASR Key 失败：${err.message ?: "密钥存储异常"}"
                }
            } else {
                _snackbarMessage.value = "已保存语音服务配置"
            }
        }
    }

    fun clearAsrApiKey() {
        viewModelScope.launch {
            preferencesRepository.clearAsrApiKey()
            _snackbarMessage.value = "已清除本机保存的 ASR API Key"
        }
    }

    fun setPreferOfflineParser(preferOffline: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setPreferOfflineParser(preferOffline)
        }
    }
}
