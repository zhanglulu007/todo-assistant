package com.todoassistant.ui.screens

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.TileService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.calendar.CalendarSyncManager
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.ai.LlmTodoClient
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.DndConfirmMode
import com.todoassistant.domain.DndStrategy
import com.todoassistant.domain.DndStrategySettings
import com.todoassistant.domain.DndTimerDoneMode
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.QuietHoursWindow
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.Task
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.platform.ReliabilityReport
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.platform.hyperos.aikey.AiKeyConfig
import com.todoassistant.platform.hyperos.shizuku.ShizukuAvailability
import com.todoassistant.platform.hyperos.shizuku.ShizukuStatusSnapshot
import com.todoassistant.platform.hyperos.shizuku.XmsfBlockStrategy
import com.todoassistant.platform.hyperos.shizuku.XmsfFirewallController
import com.todoassistant.platform.hyperos.shizuku.XmsfNetworkStatus
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.OccurrenceAlarmScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.reminder.notify.ChannelBypassUpdateResult
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.sync.SyncEngine
import com.todoassistant.tile.QuickTimerTileService
import com.todoassistant.ui.common.ErrorText
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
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
    private val occurrenceAlarmScheduler: OccurrenceAlarmScheduler,
    private val llmTodoClient: LlmTodoClient,
    private val reliabilityInspector: ReliabilityInspector,
    private val systemDndMonitor: SystemDndMonitor,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val widgetUpdater: WidgetUpdater,
    private val shizukuAvailability: ShizukuAvailability,
    private val xmsfFirewallController: XmsfFirewallController,
    @ApplicationScope private val appScope: CoroutineScope,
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
        initialValue = preferencesRepository.cachedLockscreenPrivacyMode,
    )

    val liveDisplayMode: StateFlow<String> = preferencesRepository.liveDisplayModeFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = preferencesRepository.cachedLiveDisplayMode,
    )

    val liveUpdateCapsuleEnabled: StateFlow<Boolean> = preferencesRepository.liveUpdateCapsuleEnabledFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = preferencesRepository.cachedLiveUpdateCapsuleEnabled,
    )

    val hyperIslandEnabled: StateFlow<Boolean> = preferencesRepository.hyperIslandEnabledFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = false,
    )

    val hyperIslandShizukuStrategy: StateFlow<XmsfBlockStrategy> =
        preferencesRepository.hyperIslandShizukuStrategyFlow
            .map { XmsfBlockStrategy.fromWireName(it) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = XmsfBlockStrategy.TRANSIENT_WINDOW,
            )

    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = shizukuAvailability.snapshot

    private val _xmsfNetworkStatus = MutableStateFlow(XmsfNetworkStatus(reachable = false))
    val xmsfNetworkStatus: StateFlow<XmsfNetworkStatus> = _xmsfNetworkStatus.asStateFlow()

    private val _xmsfBusy = MutableStateFlow(false)
    val xmsfBusy: StateFlow<Boolean> = _xmsfBusy.asStateFlow()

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

    val alarmRingtoneUri: StateFlow<String?> = preferencesRepository.alarmRingtoneUriFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = null,
    )

    val timerDefaultAckMode: StateFlow<AckMode> = preferencesRepository.timerDefaultAckModeFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = preferencesRepository.cachedTimerDefaultAckMode,
    )

    val dndSnapshot: StateFlow<DndSnapshot> = systemDndMonitor.snapshot

    val dndStrategySettings: StateFlow<DndStrategySettings> = preferencesRepository.dndStrategySettingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = DndStrategySettings(),
    )

    val dndContinuousStartMs: StateFlow<Long> = preferencesRepository.dndContinuousStartMsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = 0L,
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

    val aiKeyConfig: StateFlow<AiKeyConfig> = preferencesRepository.aiKeyConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AiKeyConfig(),
    )

    /** S2-06: Emits `null` until real DataStore value arrives so edit drafts never hydrate from synthetic defaults. */
    val aiConfigLoaded: StateFlow<AiConfig?> = preferencesRepository.aiConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = null,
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
        viewModelScope.launch {
            preferencesRepository.setThemeMode(mode)
            widgetUpdater.updateAllWidgets()
        }
    }

    fun setLockscreenPrivacyMode(mode: String) {
        viewModelScope.launch {
            preferencesRepository.setLockscreenPrivacyMode(mode)
            runCatching { timerLiveUpdateController.syncLiveTimerState() }
            runCatching { widgetUpdater.updateAllWidgets() }
            runCatching {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, QuickTimerTileService::class.java),
                )
            }
        }
    }

    fun setLiveDisplayMode(mode: String) {
        viewModelScope.launch {
            preferencesRepository.setLiveDisplayMode(mode)
            runCatching { timerLiveUpdateController.syncLiveTimerState() }
            refreshReliability()
            val label = when (DevicePreferencesRepository.normalizeLiveDisplayMode(mode)) {
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_ISLAND_ONLY -> "已切换为仅超级岛（点击直达应用详情）"
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE -> "已切换为超级岛 + 顶部悬浮卡"
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_COEXIST -> "已切换为超级岛与通知栏卡片双卡共存"
                else -> "已切换为仅自定义彩色卡片"
            }
            uiEventBus.showMessage(label)
        }
    }

    fun setLiveUpdateCapsuleEnabled(enabled: Boolean) {
        setLiveDisplayMode(
            if (enabled) {
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_NATIVE
            } else {
                DevicePreferencesRepository.LIVE_DISPLAY_MODE_CUSTOM
            },
        )
    }

    fun setHyperIslandEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setHyperIslandEnabled(enabled)
            if (!enabled) {
                runCatching { xmsfFirewallController.releaseActiveSessionIfNeeded() }
            }
            runCatching { timerLiveUpdateController.syncLiveTimerState() }
            refreshShizukuAndXmsf()
            refreshReliability()
            val shizukuReady = shizukuAvailability.isReady()
            uiEventBus.showMessage(
                when {
                    !enabled -> "已关闭 HyperOS 私有超级岛增强，已恢复标准实时活动"
                    shizukuReady -> "已开启 HyperOS 私有超级岛增强（Shizuku 就绪）"
                    else -> "已开启开关；当前 Shizuku 未就绪，将自动平滑回退标准实时活动"
                },
            )
        }
    }

    fun setHyperIslandShizukuStrategy(strategy: XmsfBlockStrategy) {
        viewModelScope.launch {
            preferencesRepository.setHyperIslandShizukuStrategy(strategy.wireName)
            if (strategy != XmsfBlockStrategy.ACTIVE_SESSION) {
                runCatching { xmsfFirewallController.releaseActiveSessionIfNeeded() }
            }
            runCatching { timerLiveUpdateController.syncLiveTimerState() }
            refreshShizukuAndXmsf()
            uiEventBus.showMessage("已切换策略为「${strategy.labelZh}」")
        }
    }

    fun refreshShizukuAndXmsf() {
        HyperIslandSupport.clearCache()
        shizukuAvailability.refresh()
        viewModelScope.launch {
            _xmsfNetworkStatus.value = xmsfFirewallController.inspectStatus()
        }
    }

    fun requestShizukuPermission() {
        val snap = shizukuAvailability.refresh()
        when {
            snap.isReady -> uiEventBus.showMessage("Shizuku 已授权就绪")
            shizukuAvailability.requestPermission() -> uiEventBus.showMessage("已拉起 Shizuku 授权弹窗")
            else -> uiEventBus.showMessage(snap.detail)
        }
    }

    fun createLaunchShizukuIntent(): Intent? = shizukuAvailability.createLaunchShizukuIntent()

    fun emergencyRestoreXmsf() {
        if (_xmsfBusy.value) return
        viewModelScope.launch {
            _xmsfBusy.value = true
            try {
                val status = xmsfFirewallController.emergencyRestoreXmsf()
                _xmsfNetworkStatus.value = status
                uiEventBus.showMessage(
                    if (status.reachable && !status.isCurrentlyBlocked) {
                        "已恢复小米推送服务（com.xiaomi.xmsf）联网"
                    } else {
                        status.detail
                    },
                )
            } finally {
                _xmsfBusy.value = false
            }
        }
    }

    fun setHapticsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setHapticsEnabled(enabled) }
    }

    fun setAlarmRingTimeoutSeconds(seconds: Int) {
        viewModelScope.launch { preferencesRepository.setAlarmRingTimeoutSeconds(seconds) }
    }

    fun setAlarmRingtoneUri(uri: String?) {
        viewModelScope.launch {
            preferencesRepository.setAlarmRingtoneUri(uri)
            uiEventBus.showMessage(if (uri.isNullOrBlank()) "已恢复默认闹钟铃声" else "已更新强提醒铃声")
        }
    }

    fun setTimerDefaultAckMode(ackMode: AckMode) {
        viewModelScope.launch { preferencesRepository.setTimerDefaultAckMode(ackMode) }
    }

    // v1.2 System DND Strategy (02 §5)
    fun refreshDndSnapshot() {
        systemDndMonitor.refreshSnapshot(reason = "settings_dnd")
    }

    fun createPolicyAccessIntent(): Intent = systemDndMonitor.createPolicyAccessIntent()

    fun createSoundSettingsIntent(): Intent = systemDndMonitor.createSoundSettingsIntent()

    fun createZenModeSettingsIntent(): Intent = systemDndMonitor.createZenModeSettingsIntent()

    fun setDndStrategy(strategy: DndStrategy) {
        viewModelScope.launch { preferencesRepository.setDndStrategy(strategy) }
    }

    fun setDndConfirmMode(mode: DndConfirmMode) {
        viewModelScope.launch { preferencesRepository.setDndConfirmMode(mode) }
    }

    fun setDndConfirmThrottleMinutes(minutes: Int) {
        viewModelScope.launch { preferencesRepository.setDndConfirmThrottleMinutes(minutes) }
    }

    fun setDndTimerDoneMode(mode: DndTimerDoneMode) {
        viewModelScope.launch { preferencesRepository.setDndTimerDoneMode(mode) }
    }

    fun setDndDigestEnabled(enabled: Boolean) {
        viewModelScope.launch { preferencesRepository.setDndDigestEnabled(enabled) }
    }

    fun setConfirmNoAlarmClock(noAlarmClock: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setConfirmNoAlarmClock(noAlarmClock)
            runCatching { occurrenceAlarmScheduler.syncAllAlarms() }
        }
    }

    fun setChannelBypassDnd(channelId: String, bypass: Boolean) {
        val result = NotificationChannelRegistry.setChannelBypassDndResult(context, channelId, bypass)
        systemDndMonitor.refreshSnapshot(reason = "channel_bypass_toggle")
        when (result) {
            ChannelBypassUpdateResult.UPDATED -> Unit
            ChannelBypassUpdateResult.MISSING_POLICY_ACCESS -> {
                uiEventBus.showMessage("请先授予「勿扰模式权限」", isError = true)
            }
            ChannelBypassUpdateResult.LOCKED_BY_USER_SETTINGS -> {
                uiEventBus.showMessage(
                    "该渠道已保留你的系统悬浮/锁屏设置，系统不允许原地改写「忽略勿扰」；优先勿扰已默认放行强提醒闹钟",
                )
            }
        }
    }

    fun triggerTestDigestNow() {
        viewModelScope.launch {
            val res = runCatching { missedSummaryScheduler.triggerDigestNow(force = true) }.getOrNull()
            when {
                res == null -> uiEventBus.showMessage("发送测试汇总失败", isError = true)
                res.missingNotificationPermission -> uiEventBus.showMessage("请先开启系统通知权限", isError = true)
                res.posted -> uiEventBus.showMessage("已发送测试每日待办汇总通知（${res.itemCount} 项）")
                else -> uiEventBus.showMessage("当前没有未处理或昨日逾期事项，无需汇总")
            }
        }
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
            uiEventBus.showMessage("夜间静默开始时间与结束时间不能相同", isError = true)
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
            uiEventBus.showMessage("最多添加 4 个额外静默时段")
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
    // Uses appScope so "保存并退出" never cancels DataStore/Keystore persistence when popping the route.
    fun saveAiLlmSettings(baseUrl: String, model: String, optionalApiKey: String) {
        appScope.launch {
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
        appScope.launch {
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
                val outcome = todoRepository.importBackupJson(rawJson)
                widgetUpdater.updateAllWidgets()
                uiEventBus.showMessage("已导入并合并 ${outcome.appliedCount} 条记录")
            }.onFailure { err ->
                uiEventBus.showError(err, "备份文件格式无效，导入失败")
            }
        }
    }
}
