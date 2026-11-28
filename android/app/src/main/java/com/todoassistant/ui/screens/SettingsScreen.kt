package com.todoassistant.ui.screens

import android.os.Build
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
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NotificationsActive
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.todoassistant.BuildConfig
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.SyncUiState
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.StatusPill
import com.todoassistant.ui.components.TodoFormatting
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val syncEngine: SyncEngine,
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
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var showManualEndpointDialog by remember { mutableStateOf(false) }
    var showUnpairConfirmDialog by remember { mutableStateOf(false) }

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
                            text = "默认系统日历策略（M3）",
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
