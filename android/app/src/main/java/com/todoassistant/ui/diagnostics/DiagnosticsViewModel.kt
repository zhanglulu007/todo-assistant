package com.todoassistant.ui.diagnostics

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.local.SpikeAlarmLogDao
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.PingResult
import com.todoassistant.domain.SpikeAlarmLog
import com.todoassistant.platform.NetworkMonitor
import com.todoassistant.platform.NetworkMonitorState
import com.todoassistant.platform.PermissionCheckItem
import com.todoassistant.platform.PermissionStatusChecker
import com.todoassistant.platform.ProcessStartTracker
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.platform.hyperos.shizuku.ShizukuAvailability
import com.todoassistant.platform.hyperos.shizuku.ShizukuStatusSnapshot
import com.todoassistant.platform.hyperos.shizuku.XmsfFirewallController
import com.todoassistant.platform.hyperos.shizuku.XmsfNetworkStatus
import com.todoassistant.reminder.MissedSummaryScheduler
import com.todoassistant.reminder.SpikeAlarmScheduler
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.LanDiscoveryManager
import com.todoassistant.sync.LanDiscoveryState
import com.todoassistant.sync.PingClient
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface PingUiState {
    data object Idle : PingUiState
    data class Loading(val target: String) : PingUiState
    data class Success(val result: PingResult) : PingUiState
    data class Error(val target: String, val message: String) : PingUiState
}

@HiltViewModel
class DiagnosticsViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val alarmLogDao: SpikeAlarmLogDao,
    private val alarmScheduler: SpikeAlarmScheduler,
    private val permissionStatusChecker: PermissionStatusChecker,
    private val lanDiscoveryManager: LanDiscoveryManager,
    private val pingClient: PingClient,
    private val missedSummaryScheduler: MissedSummaryScheduler,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val shizukuAvailability: ShizukuAvailability,
    private val xmsfFirewallController: XmsfFirewallController,
    networkMonitor: NetworkMonitor,
) : ViewModel() {

    val deviceName: String = preferencesRepository.deviceName
    val processStartEpochMs: Long = ProcessStartTracker.processStartEpochMs

    val deviceId: StateFlow<String> = preferencesRepository.deviceIdFlow
        .map { it ?: "生成中…" }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = "生成中…",
        )

    val alarmLogs: StateFlow<List<SpikeAlarmLog>> = alarmLogDao.observeAll()
        .map { entities -> entities.map { it.toDomain() } }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = emptyList(),
        )

    val discoveryState: StateFlow<LanDiscoveryState> = lanDiscoveryManager.state

    val networkState: StateFlow<NetworkMonitorState> = networkMonitor.observeNetworkState()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = NetworkMonitorState(),
        )

    val hyperIslandEnabled: StateFlow<Boolean> = preferencesRepository.hyperIslandEnabledFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = false,
        )

    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = shizukuAvailability.snapshot

    private val _xmsfNetworkStatus = MutableStateFlow(XmsfNetworkStatus(reachable = false))
    val xmsfNetworkStatus: StateFlow<XmsfNetworkStatus> = _xmsfNetworkStatus.asStateFlow()

    fun setHyperIslandEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setHyperIslandEnabled(enabled)
            if (!enabled) {
                runCatching { xmsfFirewallController.releaseActiveSessionIfNeeded() }
            }
            runCatching { timerLiveUpdateController.syncLiveTimerState() }
            refreshShizukuAndXmsf()
            emitFeedback(
                if (enabled) {
                    "已开启 HyperOS 私有超级岛增强（Shizuku 就绪时生效，否则回退标准实时活动）"
                } else {
                    "已关闭 HyperOS 私有超级岛增强，使用标准实时活动"
                },
            )
        }
    }

    fun refreshShizukuAndXmsf() {
        HyperIslandSupport.clearCache()
        shizukuAvailability.refresh()
        viewModelScope.launch {
            _xmsfNetworkStatus.value = xmsfFirewallController.inspectStatus()
        }
    }

    fun emergencyRestoreXmsf() {
        viewModelScope.launch {
            val status = xmsfFirewallController.emergencyRestoreXmsf()
            _xmsfNetworkStatus.value = status
            emitFeedback(
                if (status.reachable && !status.isCurrentlyBlocked) {
                    "已恢复小米推送服务（com.xiaomi.xmsf）联网"
                } else {
                    status.detail
                },
            )
        }
    }

    private val _permissions = MutableStateFlow<List<PermissionCheckItem>>(emptyList())
    val permissions: StateFlow<List<PermissionCheckItem>> = _permissions.asStateFlow()

    private val _strongModeEnabled = MutableStateFlow(false)
    val strongModeEnabled: StateFlow<Boolean> = _strongModeEnabled.asStateFlow()

    private val _customMinutesInput = MutableStateFlow("2")
    val customMinutesInput: StateFlow<String> = _customMinutesInput.asStateFlow()

    private val _manualEndpointInput = MutableStateFlow(DevicePreferencesRepository.DEFAULT_PING_ENDPOINT)
    val manualEndpointInput: StateFlow<String> = _manualEndpointInput.asStateFlow()

    private val _pingState = MutableStateFlow<PingUiState>(PingUiState.Idle)
    val pingState: StateFlow<PingUiState> = _pingState.asStateFlow()

    // S-13: Channel-based one-shot feedback events so consecutive identical messages are never dropped
    private val _feedbackChannel = Channel<String>(Channel.BUFFERED)
    val feedbackEvents: Flow<String> = _feedbackChannel.receiveAsFlow()

    private fun emitFeedback(message: String) {
        _feedbackChannel.trySend(message)
    }

    init {
        refreshPermissions()
        viewModelScope.launch {
            preferencesRepository.getOrCreateDeviceId()
        }
        viewModelScope.launch {
            preferencesRepository.lastPingEndpointFlow.collect { saved ->
                if (_manualEndpointInput.value == DevicePreferencesRepository.DEFAULT_PING_ENDPOINT &&
                    saved.isNotBlank()
                ) {
                    _manualEndpointInput.value = saved
                }
            }
        }
    }

    fun refreshPermissions() {
        _permissions.value = permissionStatusChecker.inspectAll()
        refreshShizukuAndXmsf()
    }

    fun getPermissionSettingsIntent(id: com.todoassistant.platform.PermissionCheckId) =
        permissionStatusChecker.createSettingsIntent(id)

    fun isNotificationGranted(): Boolean = permissionStatusChecker.isNotificationPermissionGranted()

    fun setStrongModeEnabled(enabled: Boolean) {
        _strongModeEnabled.value = enabled
    }

    fun updateCustomMinutes(value: String) {
        _customMinutesInput.value = value.filter { it.isDigit() }.take(4)
    }

    fun updateManualEndpoint(value: String) {
        _manualEndpointInput.value = value
    }

    fun scheduleQuickMinutes(minutes: Int, forceStrong: Boolean? = null) {
        val strong = forceStrong ?: _strongModeEnabled.value
        val label = if (strong) "强提醒 (+${minutes}分钟)" else "测试闹钟 (+${minutes}分钟)"
        scheduleDelay(delayMs = minutes * 60_000L, label = label, strong = strong)
    }

    fun scheduleCustomMinutes() {
        val minutes = _customMinutesInput.value.toIntOrNull()
        if (minutes == null || minutes <= 0) {
            emitFeedback("请输入大于 0 的分钟数")
            return
        }
        val strong = _strongModeEnabled.value
        val label = if (strong) "自定义强提醒 (+${minutes}分钟)" else "自定义测试 (+${minutes}分钟)"
        scheduleDelay(delayMs = minutes * 60_000L, label = label, strong = strong)
    }

    private fun scheduleDelay(delayMs: Long, label: String, strong: Boolean) {
        viewModelScope.launch {
            runCatching {
                alarmScheduler.scheduleTestAlarm(
                    delayMillis = delayMs,
                    label = label,
                    strongReminder = strong,
                )
            }.onSuccess { saved ->
                emitFeedback("已预约 #${saved.id}：$label")
                refreshPermissions()
            }.onFailure { err ->
                emitFeedback("预约失败：${err.message ?: err.javaClass.simpleName}")
            }
        }
    }

    fun markAlarmDone(alarmId: Long) {
        viewModelScope.launch {
            alarmScheduler.markDone(alarmId)
            emitFeedback("已将 #$alarmId 标记完成")
        }
    }

    fun snoozeAlarm(alarmId: Long) {
        viewModelScope.launch {
            val next = alarmScheduler.snooze(alarmId)
            emitFeedback("已推迟 #$alarmId，新闹钟 #${next.id} (+10分钟)")
        }
    }

    fun clearAlarmLogs() {
        viewModelScope.launch {
            alarmScheduler.clearAllLogs()
            emitFeedback("已清空闹钟日志并取消未触发的测试闹钟")
        }
    }

    fun triggerTestDigest() {
        viewModelScope.launch {
            val result = missedSummaryScheduler.triggerDigestNow(force = true)
            emitFeedback(
                if (result.posted) {
                    "已发送测试汇总通知（共 ${result.itemCount} 项）"
                } else {
                    "当前暂无未确认、已错过或昨日逾期的待办"
                },
            )
        }
    }

    fun stopLanDiscovery() {
        if (lanDiscoveryManager.state.value.isDiscovering) {
            lanDiscoveryManager.stopDiscovery()
        }
    }

    fun toggleLanDiscovery() {
        if (lanDiscoveryManager.state.value.isDiscovering) {
            lanDiscoveryManager.stopDiscovery()
        } else {
            lanDiscoveryManager.startDiscovery()
        }
    }

    fun pingManualEndpoint() {
        val raw = _manualEndpointInput.value.trim()
        val parsed = PingProtocol.parseHostPort(raw)
        if (parsed == null) {
            _pingState.value = PingUiState.Error(raw, "地址格式无效，请输入 host:port（例如 192.168.50.118:52817）")
            return
        }
        val (host, port) = parsed
        viewModelScope.launch {
            preferencesRepository.saveLastPingEndpoint("$host:$port")
        }
        pingHostPort(host, port)
    }

    fun pingHostPort(host: String, port: Int) {
        val target = "$host:$port"
        _pingState.value = PingUiState.Loading(target)
        viewModelScope.launch {
            val result = pingClient.ping(host, port)
            result.onSuccess { pingResult ->
                _pingState.value = PingUiState.Success(pingResult)
            }.onFailure { err ->
                _pingState.value = PingUiState.Error(
                    target = target,
                    message = err.message ?: err.javaClass.simpleName,
                )
            }
        }
    }

    override fun onCleared() {
        if (lanDiscoveryManager.state.value.isDiscovering) {
            lanDiscoveryManager.stopDiscovery()
        }
    }
}
