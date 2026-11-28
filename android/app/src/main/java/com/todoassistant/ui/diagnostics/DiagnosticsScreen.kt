package com.todoassistant.ui.diagnostics

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.rounded.AlarmAdd
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.SpikeAlarmLog
import com.todoassistant.domain.SpikeAlarmStatus
import com.todoassistant.platform.NetworkEvent
import com.todoassistant.platform.NetworkMonitorState
import com.todoassistant.platform.PermissionBadgeState
import com.todoassistant.platform.PermissionCheckId
import com.todoassistant.platform.PermissionCheckItem
import com.todoassistant.sync.DiscoveredService
import com.todoassistant.sync.LanDiscoveryState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeMillisFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    .withZone(ZoneId.systemDefault())
private val timeShortFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    .withZone(ZoneId.systemDefault())

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiagnosticsScreen(
    onBack: () -> Unit,
    viewModel: DiagnosticsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val deviceId by viewModel.deviceId.collectAsStateWithLifecycle()
    val alarmLogs by viewModel.alarmLogs.collectAsStateWithLifecycle()
    val permissions by viewModel.permissions.collectAsStateWithLifecycle()
    val strongMode by viewModel.strongModeEnabled.collectAsStateWithLifecycle()
    val customMinutes by viewModel.customMinutesInput.collectAsStateWithLifecycle()
    val discoveryState by viewModel.discoveryState.collectAsStateWithLifecycle()
    val manualEndpoint by viewModel.manualEndpointInput.collectAsStateWithLifecycle()
    val pingState by viewModel.pingState.collectAsStateWithLifecycle()
    val networkState by viewModel.networkState.collectAsStateWithLifecycle()
    val feedbackMessage by viewModel.feedbackMessage.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshPermissions()
    }

    LaunchedEffect(feedbackMessage) {
        val msg = feedbackMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeFeedbackMessage()
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refreshPermissions()
        if (!granted) {
            runCatching {
                context.startActivity(viewModel.getPermissionSettingsIntent(PermissionCheckId.NOTIFICATIONS))
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("开发者 / 诊断") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.refreshPermissions() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新状态")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Device Identity
            item {
                DeviceIdentityCard(
                    deviceId = deviceId,
                    deviceName = viewModel.deviceName,
                    processStartEpochMs = viewModel.processStartEpochMs,
                    onCopyId = {
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("deviceId", deviceId))
                        Toast.makeText(context, "已复制 deviceId", Toast.LENGTH_SHORT).show()
                    },
                )
            }

            // 2. Spike 1: Exact Alarms on HyperOS
            item {
                SpikeAlarmControlCard(
                    strongMode = strongMode,
                    customMinutes = customMinutes,
                    onStrongModeChange = viewModel::setStrongModeEnabled,
                    onCustomMinutesChange = viewModel::updateCustomMinutes,
                    onScheduleMinutes = { mins -> viewModel.scheduleQuickMinutes(mins) },
                    onScheduleStrongOneMin = { viewModel.scheduleQuickMinutes(1, forceStrong = true) },
                    onScheduleCustom = viewModel::scheduleCustomMinutes,
                    logCount = alarmLogs.size,
                    onClearLogs = viewModel::clearAlarmLogs,
                )
            }

            if (alarmLogs.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        ),
                    ) {
                        Text(
                            text = "暂无测试闹钟记录。点击上方按钮或通过 ADB 广播 com.todoassistant.DEBUG_SCHEDULE 预约测试。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            } else {
                items(items = alarmLogs, key = { it.id }) { log ->
                    AlarmLogRowCard(
                        log = log,
                        onDone = { viewModel.markAlarmDone(log.id) },
                        onSnooze = { viewModel.snoozeAlarm(log.id) },
                    )
                }
            }

            // 3. Permissions & HyperOS Guide
            item {
                PermissionGuideCard(
                    items = permissions,
                    onActionClick = { item ->
                        if (item.id == PermissionCheckId.NOTIFICATIONS && !viewModel.isNotificationGranted()) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            runCatching {
                                context.startActivity(viewModel.getPermissionSettingsIntent(item.id))
                            }.onFailure { err ->
                                Toast.makeText(
                                    context,
                                    "无法打开设置页: ${err.message}",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                    },
                )
            }

            // 4. Spike 2: LAN mDNS Discovery + Ping
            item {
                LanDiscoveryAndPingCard(
                    discoveryState = discoveryState,
                    manualEndpoint = manualEndpoint,
                    pingState = pingState,
                    onToggleDiscovery = viewModel::toggleLanDiscovery,
                    onManualEndpointChange = viewModel::updateManualEndpoint,
                    onPingManual = viewModel::pingManualEndpoint,
                    onPingService = { svc -> viewModel.pingHostPort(svc.host, svc.port) },
                )
            }

            // 5. NetworkCallback Monitor
            item {
                NetworkMonitorCard(state = networkState)
            }
        }
    }
}

@Composable
private fun DeviceIdentityCard(
    deviceId: String,
    deviceName: String,
    processStartEpochMs: Long,
    onCopyId: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "设备身份 (RFC 9562 UUIDv7)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = deviceId,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCopyId) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = "复制 deviceId")
                }
            }
            Text(
                text = "型号: $deviceName · 平台: android · 进程启动: ${
                    timeMillisFormatter.format(Instant.ofEpochMilli(processStartEpochMs))
                }",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpikeAlarmControlCard(
    strongMode: Boolean,
    customMinutes: String,
    onStrongModeChange: (Boolean) -> Unit,
    onCustomMinutesChange: (String) -> Unit,
    onScheduleMinutes: (Int) -> Unit,
    onScheduleStrongOneMin: () -> Unit,
    onScheduleCustom: () -> Unit,
    logCount: Int,
    onClearLogs: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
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
                        imageVector = Icons.Rounded.AlarmAdd,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Spike 1 · HyperOS 精确闹钟",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (logCount > 0) {
                    TextButton(onClick = onClearLogs) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("清空 ($logCount)")
                    }
                }
            }

            Text(
                text = "底层使用 AlarmManager.setAlarmClock()，通知渠道「提醒」支持完成与 10 分钟后稍后按钮。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(onClick = { onScheduleMinutes(1) }) {
                    Text("+1 分钟")
                }
                FilledTonalButton(onClick = { onScheduleMinutes(5) }) {
                    Text("+5 分钟")
                }
                FilledTonalButton(onClick = { onScheduleMinutes(30) }) {
                    Text("+30 分钟")
                }
                Button(onClick = onScheduleStrongOneMin) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsActive,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("强提醒 (+1分钟)")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "全屏强提醒模式",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "开启后，上方快捷与自定义测试均附加 FullScreenIntent",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = strongMode,
                    onCheckedChange = onStrongModeChange,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = customMinutes,
                    onValueChange = onCustomMinutesChange,
                    label = { Text("自定义分钟") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onScheduleCustom) {
                    Text("预约测试")
                }
            }
        }
    }
}

@Composable
private fun AlarmLogRowCard(
    log: SpikeAlarmLog,
    onDone: () -> Unit,
    onSnooze: () -> Unit,
) {
    val statusDisplay = when (log.status) {
        SpikeAlarmStatus.SCHEDULED -> "已预约" to MaterialTheme.colorScheme.primary
        SpikeAlarmStatus.FIRED -> "已触发" to Color(0xFFE65100)
        SpikeAlarmStatus.DONE -> "已完成" to Color(0xFF2E7D32)
        SpikeAlarmStatus.SNOOZED -> "已稍后" to MaterialTheme.colorScheme.tertiary
        else -> log.status to MaterialTheme.colorScheme.onSurfaceVariant
    }

    val delayColor = when {
        log.delayMs == null -> MaterialTheme.colorScheme.onSurfaceVariant
        kotlin.math.abs(log.delayMs) <= 1_000L -> Color(0xFF2E7D32)
        kotlin.math.abs(log.delayMs) <= 5_000L -> Color(0xFFEF6C00)
        else -> MaterialTheme.colorScheme.error
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "#${log.id} ${log.label}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (log.strongReminder) {
                        StatusBadge(text = "强提醒", color = MaterialTheme.colorScheme.error)
                    }
                    StatusBadge(text = statusDisplay.first, color = statusDisplay.second)
                }
            }

            val scheduledStr = timeMillisFormatter.format(Instant.ofEpochMilli(log.scheduledAt))
            val firedStr = log.firedAt?.let { timeMillisFormatter.format(Instant.ofEpochMilli(it)) } ?: "等待触发"
            Text(
                text = "计划: $scheduledStr   触发: $firedStr",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val delayText = log.delayMs?.let {
                    val sign = if (it >= 0) "+" else ""
                    "偏差: ${sign}${it} ms"
                } ?: "偏差: —"
                Text(
                    text = delayText,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = delayColor,
                )

                val coldText = when (log.wasColdStart) {
                    true -> "冷启动 (进程年龄 ${log.processAgeAtFireMs ?: 0}ms)"
                    false -> "热进程 (进程年龄 ${log.processAgeAtFireMs ?: 0}ms)"
                    null -> "进程状态待触发"
                }
                Text(
                    text = coldText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (log.status == SpikeAlarmStatus.FIRED) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onDone,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("完成")
                    }
                    OutlinedButton(
                        onClick = onSnooze,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("10分钟后")
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionGuideCard(
    items: List<PermissionCheckItem>,
    onActionClick: (PermissionCheckItem) -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "权限与 HyperOS 后台保活引导",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "为保证锁屏/后台/重启后准点提醒，建议在小米 15 上全部设为允许，并在最近任务中锁定本应用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            items.forEachIndexed { index, item ->
                if (index > 0) {
                    HorizontalDivider()
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val (icon, tint) = when (item.state) {
                        PermissionBadgeState.GRANTED -> Icons.Rounded.CheckCircle to Color(0xFF2E7D32)
                        PermissionBadgeState.MISSING -> Icons.Rounded.ErrorOutline to MaterialTheme.colorScheme.error
                        PermissionBadgeState.MANUAL_CHECK -> Icons.AutoMirrored.Rounded.HelpOutline to Color(0xFFEF6C00)
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(22.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            StatusBadge(text = item.statusText, color = tint)
                        }
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = { onActionClick(item) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(item.actionLabel, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun LanDiscoveryAndPingCard(
    discoveryState: LanDiscoveryState,
    manualEndpoint: String,
    pingState: PingUiState,
    onToggleDiscovery: () -> Unit,
    onManualEndpointChange: (String) -> Unit,
    onPingManual: () -> Unit,
    onPingService: (DiscoveredService) -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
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
                        imageVector = Icons.Rounded.Radar,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Spike 2 · 局域网发现与 Ping",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Button(onClick = onToggleDiscovery) {
                    Text(if (discoveryState.isDiscovering) "停止发现" else "开始发现")
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = discoveryState.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (discoveryState.multicastLockHeld) {
                    StatusBadge(text = "MulticastLock", color = MaterialTheme.colorScheme.primary)
                }
            }

            discoveryState.lastError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (discoveryState.services.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    discoveryState.services.forEach { svc ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = svc.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "${svc.host}:${svc.port}",
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    if (svc.txtAttributes.isNotEmpty()) {
                                        val txtLine = svc.txtAttributes.entries.joinToString(" · ") { (k, v) -> "$k=$v" }
                                        Text(
                                            text = txtLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                FilledTonalButton(onClick = { onPingService(svc) }) {
                                    Text("Ping")
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            Text(
                text = "手动地址测试 (GET /api/v1/ping)",
                style = MaterialTheme.typography.labelLarge,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = manualEndpoint,
                    onValueChange = onManualEndpointChange,
                    label = { Text("host:port") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onPingManual) {
                    Text("Ping")
                }
            }

            when (pingState) {
                PingUiState.Idle -> Unit
                is PingUiState.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在 Ping ${pingState.target} …", style = MaterialTheme.typography.bodySmall)
                    }
                }

                is PingUiState.Success -> {
                    val res = pingState.result
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        ),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "Ping 成功 · ${res.host}:${res.port}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "设备: ${res.response.deviceName} (${res.response.platform}, v${res.response.protocol})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = "ID: ${res.response.deviceId}",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                            )
                            val offsetSign = if (res.clockOffsetMs >= 0) "+" else ""
                            Text(
                                text = "RTT: ${res.rttMs} ms · 时钟偏差: ${offsetSign}${res.clockOffsetMs} ms",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }

                is PingUiState.Error -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = "Ping 失败 · ${pingState.target}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = pingState.message,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NetworkMonitorCard(state: NetworkMonitorState) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (state.isWifi) Icons.Rounded.Wifi else Icons.Rounded.NetworkCheck,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "网络状态监控 (NetworkCallback)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
            }
            Text(
                text = "当前状态：${state.summary}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )

            if (state.events.isNotEmpty()) {
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    state.events.take(10).forEach { event ->
                        NetworkEventRow(event = event)
                    }
                }
            }
        }
    }
}

@Composable
private fun NetworkEventRow(event: NetworkEvent) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = timeShortFormatter.format(Instant.ofEpochMilli(event.timestampMs)),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        AssistChip(
            onClick = {},
            label = { Text(event.type, style = MaterialTheme.typography.labelSmall) },
        )
        Text(
            text = event.detail,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StatusBadge(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.14f),
        contentColor = color,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
