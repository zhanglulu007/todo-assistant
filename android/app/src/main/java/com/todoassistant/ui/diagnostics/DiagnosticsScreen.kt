package com.todoassistant.ui.diagnostics

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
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
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosSubPageTopBar
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val timeMillisPattern: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
private val timeShortPattern: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun formatLocalTimeMillis(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(timeMillisPattern)

private fun formatLocalTimeShort(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(timeShortPattern)

@Composable
fun DiagnosticsScreen(
    onBack: () -> Unit,
    viewModel: DiagnosticsViewModel = hiltViewModel(),
) {
    val colors = TodoTheme.colors
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val deviceId by viewModel.deviceId.collectAsStateWithLifecycle()
    val alarmLogs by viewModel.alarmLogs.collectAsStateWithLifecycle()
    val permissions by viewModel.permissions.collectAsStateWithLifecycle()
    val strongMode by viewModel.strongModeEnabled.collectAsStateWithLifecycle()
    val customMinutes by viewModel.customMinutesInput.collectAsStateWithLifecycle()
    val discoveryState by viewModel.discoveryState.collectAsStateWithLifecycle()
    val manualEndpoint by viewModel.manualEndpointInput.collectAsStateWithLifecycle()
    val pingState by viewModel.pingState.collectAsStateWithLifecycle()
    val networkState by viewModel.networkState.collectAsStateWithLifecycle()
    val hyperIslandEnabled by viewModel.hyperIslandEnabled.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val xmsfStatus by viewModel.xmsfNetworkStatus.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshPermissions()
    }

    // S-12: Stop mDNS/UDP discovery when leaving foreground to save battery
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        viewModel.stopLanDiscovery()
    }

    // S-13: Collect Channel-based feedback events so repeated messages always display
    LaunchedEffect(viewModel) {
        viewModel.feedbackEvents.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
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
        containerColor = colors.canvas,
        topBar = {
            IosSubPageTopBar(
                title = "开发者选项",
                parentLabel = "设置",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { viewModel.refreshPermissions() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新状态", tint = colors.accent)
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Device Identity
            item(key = "device_identity") {
                Box(modifier = Modifier.animateItem()) {
                    DeviceIdentityCard(
                        deviceId = deviceId,
                        deviceName = viewModel.deviceName,
                        processStartEpochMs = viewModel.processStartEpochMs,
                        onCopyId = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText("deviceId", deviceId))
                            scope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                snackbarHostState.showSnackbar("已复制设备标识")
                            }
                        },
                    )
                }
            }

            // 1b. Experimental HyperOS Super Island (Path A / Shizuku) diagnostics card
            item(key = "hyper_island_experimental") {
                val hyperCap = remember(context, shizukuStatus) {
                    com.todoassistant.platform.hyperos.HyperIslandSupport.inspect(context, forceRefresh = true)
                }
                val hyperSupported = hyperCap.protocolVersion >= 3
                IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("HyperOS 私有超级岛增强（Shizuku）", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                                Text(
                                    text = if (hyperSupported) {
                                        "协议 v${hyperCap.protocolVersion} · 超级岛开关=${if (hyperCap.supportDynamicIsland) "开" else "关"} · 焦点开关=${if (hyperCap.canShowFocus) "开" else "关"}；默认关闭，开启且 Shizuku 就绪时启用 param_v2。"
                                    } else {
                                        "当前设备不支持 HyperOS 超级岛协议 v3，自动使用标准实时活动。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )
                            }
                            Switch(
                                checked = hyperSupported && hyperIslandEnabled,
                                enabled = hyperSupported,
                                onCheckedChange = viewModel::setHyperIslandEnabled,
                            )
                        }
                        if (hyperSupported) {
                            Text(
                                text = "Shizuku：${shizukuStatus.state.labelZh}（${shizukuStatus.detail}）\n小米推送 (xmsf)：${xmsfStatus.detail}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = viewModel::refreshShizukuAndXmsf,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("刷新探测")
                                }
                                OutlinedButton(
                                    onClick = viewModel::emergencyRestoreXmsf,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("恢复小米推送")
                                }
                            }
                        }
                    }
                }
            }

            // 2. Exact Alarm & Digest Self-Test
            item(key = "digest_test_card") {
                IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("测试每日待办汇总通知", style = MaterialTheme.typography.titleSmall, color = colors.textPrimary)
                            Text("立即汇总当前未确认、已错过与昨日逾期事项", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        }
                        FilledTonalButton(onClick = viewModel::triggerTestDigest, shape = RoundedCornerShape(10.dp)) {
                            Text("立即发送")
                        }
                    }
                }
            }

            // 2. Exact Alarm Self-Test
            item(key = "alarm_control") {
                Box(modifier = Modifier.animateItem()) {
                    AlarmDiagnosticControlCard(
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
            }

            if (alarmLogs.isEmpty()) {
                item(key = "alarm_logs_empty") {
                    IosGroupedCard(
                        contentPadding = PaddingValues(16.dp),
                        modifier = Modifier.animateItem(),
                    ) {
                        Text(
                            text = "暂无测试闹钟记录。点击上方快捷按钮预约测试以验证系统准点唤醒能力。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }
                }
            } else {
                items(items = alarmLogs, key = { "alarm_${it.id}" }) { log ->
                    Box(modifier = Modifier.animateItem()) {
                        AlarmLogRowCard(
                            log = log,
                            onDone = { viewModel.markAlarmDone(log.id) },
                            onSnooze = { viewModel.snoozeAlarm(log.id) },
                        )
                    }
                }
            }

            // 3. Permissions & Background Keep-Alive Guide
            item(key = "permission_guide") {
                Box(modifier = Modifier.animateItem()) {
                    PermissionGuideCard(
                        items = permissions,
                        onActionClick = { item ->
                            if (item.id == PermissionCheckId.NOTIFICATIONS && !viewModel.isNotificationGranted()) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                runCatching {
                                    context.startActivity(viewModel.getPermissionSettingsIntent(item.id))
                                }.onFailure { err ->
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar("无法打开设置页：${err.message ?: "未知错误"}")
                                    }
                                }
                            }
                        },
                    )
                }
            }

            // 4. LAN Discovery & Ping Test
            item(key = "lan_ping") {
                Box(modifier = Modifier.animateItem()) {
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
            }

            // 5. Network Status Monitor
            item(key = "network_monitor") {
                Box(modifier = Modifier.animateItem()) {
                    NetworkMonitorCard(state = networkState)
                }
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
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "本机设备标识",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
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
                    color = colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCopyId) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = "复制设备标识",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Text(
                text = "当前设备：$deviceName · 进程启动：${formatLocalTimeMillis(processStartEpochMs)}",
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.textSecondary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlarmDiagnosticControlCard(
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
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AlarmAdd,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "精确闹钟自检",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (logCount > 0) {
                    TextButton(onClick = onClearLogs) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteSweep,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("清空 ($logCount)")
                    }
                }
            }

            Text(
                text = "底层使用系统精确闹钟接口（setAlarmClock），用于测试锁屏、息屏与重启后的准点触发偏差。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(1, 5, 30).forEach { mins ->
                    FilledTonalButton(
                        onClick = { onScheduleMinutes(mins) },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                    ) {
                        Text("+${mins} 分钟")
                    }
                }
                Button(
                    onClick = onScheduleStrongOneMin,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.onAccent,
                    ),
                ) {
                    Icon(Icons.Rounded.NotificationsActive, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("强提醒 (+1分)")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("全屏强提醒模式", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                    Text(
                        text = "开启后测试闹钟将附加全屏唤醒页面",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                }
                Switch(checked = strongMode, onCheckedChange = onStrongModeChange)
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
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = colors.inputFill,
                        focusedContainerColor = colors.inputFill,
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderColor = colors.accent,
                    ),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onScheduleCustom,
                    shape = RoundedCornerShape(12.dp),
                ) {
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
    val colors = TodoTheme.colors
    val (statusLabel, statusBg, statusFg) = when (log.status) {
        SpikeAlarmStatus.SCHEDULED -> Triple("已预约", colors.accentContainer, colors.onAccentContainer)
        SpikeAlarmStatus.FIRED -> Triple("已触发", colors.warningContainer, colors.onWarningContainer)
        SpikeAlarmStatus.DONE -> Triple("已完成", colors.successContainer, colors.onSuccessContainer)
        SpikeAlarmStatus.SNOOZED -> Triple("已稍后", colors.aiAccentContainer, colors.onAiAccentContainer)
        else -> Triple(log.status, colors.inputFill, colors.textSecondary)
    }

    val delayColor = when {
        log.delayMs == null -> colors.textSecondary
        kotlin.math.abs(log.delayMs) <= 1_000L -> colors.success
        kotlin.math.abs(log.delayMs) <= 5_000L -> colors.warning
        else -> colors.danger
    }

    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "#${log.id} ${log.label}",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (log.strongReminder) {
                    IosBadgePill(
                        text = "强提醒",
                        containerColor = colors.dangerContainer,
                        contentColor = colors.onDangerContainer,
                    )
                }
                IosBadgePill(
                    text = statusLabel,
                    containerColor = statusBg,
                    contentColor = statusFg,
                )
            }

            val scheduledStr = formatLocalTimeMillis(log.scheduledAt)
            val firedStr = log.firedAt?.let { formatLocalTimeMillis(it) } ?: "等待触发"
            Text(
                text = "计划：$scheduledStr  ·  触发：$firedStr",
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.textSecondary,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val delayText = log.delayMs?.let {
                    val sign = if (it >= 0) "+" else ""
                    "偏差：${sign}${it} ms"
                } ?: "偏差：—"
                Text(
                    text = delayText,
                    style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                    fontWeight = FontWeight.SemiBold,
                    color = delayColor,
                )

                val coldText = when (log.wasColdStart) {
                    true -> "冷启动 (${log.processAgeAtFireMs ?: 0}ms)"
                    false -> "热进程 (${log.processAgeAtFireMs ?: 0}ms)"
                    null -> "待触发"
                }
                Text(
                    text = coldText,
                    style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                    color = colors.textTertiary,
                )
            }

            if (log.status == SpikeAlarmStatus.FIRED) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = onDone,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("完成")
                    }
                    OutlinedButton(
                        onClick = onSnooze,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("10 分钟后")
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
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "提醒权限与后台保活引导",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.textPrimary,
            )
            Text(
                text = "为保证当前设备锁屏、后台与重启后准点提醒，建议全部设为允许；部分国产系统（如 HyperOS / MIUI）可在最近任务中锁定本应用。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )

            items.forEachIndexed { index, item ->
                if (index > 0) {
                    IosInsetDivider(startIndent = 0.dp)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val (icon, tint, pillBg, pillFg) = when (item.state) {
                        PermissionBadgeState.GRANTED -> Quadruple(
                            Icons.Rounded.CheckCircle,
                            colors.success,
                            colors.successContainer,
                            colors.onSuccessContainer,
                        )
                        PermissionBadgeState.MISSING -> Quadruple(
                            Icons.Rounded.ErrorOutline,
                            colors.danger,
                            colors.dangerContainer,
                            colors.onDangerContainer,
                        )
                        PermissionBadgeState.MANUAL_CHECK -> Quadruple(
                            Icons.AutoMirrored.Rounded.HelpOutline,
                            colors.warning,
                            colors.warningContainer,
                            colors.onWarningContainer,
                        )
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        IosBadgePill(
                            text = item.statusText,
                            containerColor = pillBg,
                            contentColor = pillFg,
                        )
                        Text(
                            text = item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }
                    OutlinedButton(
                        onClick = { onActionClick(item) },
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.5.dp, colors.divider),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(item.actionLabel, style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

private data class Quadruple<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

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
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Radar,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "局域网发现与连通测试",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onToggleDiscovery,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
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
                    color = colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                if (discoveryState.multicastLockHeld) {
                    IosBadgePill(
                        text = "MulticastLock",
                        containerColor = colors.accentContainer,
                        contentColor = colors.onAccentContainer,
                    )
                }
            }

            discoveryState.lastError?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.danger,
                )
            }

            if (discoveryState.services.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    discoveryState.services.forEach { svc ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.inputFill,
                            modifier = Modifier.fillMaxWidth(),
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
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "${svc.host}:${svc.port}",
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                    if (svc.txtAttributes.isNotEmpty()) {
                                        val txtLine = svc.txtAttributes.entries.joinToString(" · ") { (k, v) -> "$k=$v" }
                                        Text(
                                            text = txtLine,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.textTertiary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                FilledTonalButton(
                                    onClick = { onPingService(svc) },
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text("Ping")
                                }
                            }
                        }
                    }
                }
            }

            IosInsetDivider(startIndent = 0.dp)

            Text(
                text = "手动地址连通测试",
                style = MaterialTheme.typography.labelLarge,
                color = colors.textPrimary,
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
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = colors.inputFill,
                        focusedContainerColor = colors.inputFill,
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderColor = colors.accent,
                    ),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = onPingManual,
                    shape = RoundedCornerShape(12.dp),
                ) {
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
                        Text("正在 Ping ${pingState.target} …", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    }
                }

                is PingUiState.Success -> {
                    val res = pingState.result
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.successContainer,
                        contentColor = colors.onSuccessContainer,
                        modifier = Modifier.fillMaxWidth(),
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
                                text = "设备：${res.response.deviceName} (${res.response.platform}, v${res.response.protocol})",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = "ID：${res.response.deviceId}",
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.labelSmall,
                            )
                            val offsetSign = if (res.clockOffsetMs >= 0) "+" else ""
                            Text(
                                text = "RTT：${res.rttMs} ms · 时钟偏差：${offsetSign}${res.clockOffsetMs} ms",
                                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }

                is PingUiState.Error -> {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.dangerContainer,
                        contentColor = colors.onDangerContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = if (state.isWifi) Icons.Rounded.Wifi else Icons.Rounded.NetworkCheck,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "网络状态监控",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
            }
            Text(
                text = "当前状态：${state.summary}",
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textSecondary,
            )

            if (state.events.isNotEmpty()) {
                IosInsetDivider(startIndent = 0.dp)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = formatLocalTimeShort(event.timestampMs),
            style = MaterialTheme.typography.labelSmall.tnumTextStyle(),
            color = colors.textTertiary,
        )
        IosBadgePill(
            text = event.type,
            containerColor = colors.inputFill,
            contentColor = colors.textSecondary,
        )
        Text(
            text = event.detail,
            style = MaterialTheme.typography.bodySmall,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}
