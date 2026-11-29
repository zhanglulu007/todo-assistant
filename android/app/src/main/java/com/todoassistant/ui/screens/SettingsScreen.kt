package com.todoassistant.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.AccessTime
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsPaused
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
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
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.BuildConfig
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.MissedSummaryPolicy
import com.todoassistant.domain.QuietHoursPolicy
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.ai.AiConfig
import com.todoassistant.domain.ai.AsrProvider
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle

private enum class SettingsTimePickerTarget {
    QUIET_START,
    QUIET_END,
    SUMMARY_TIME,
}

private enum class ThemeModeOption(val wire: String, val labelZh: String) {
    SYSTEM(DevicePreferencesRepository.THEME_MODE_SYSTEM, "跟随系统"),
    LIGHT(DevicePreferencesRepository.THEME_MODE_LIGHT, "浅色"),
    DARK(DevicePreferencesRepository.THEME_MODE_DARK, "深色"),
}

@Composable
fun SettingsScreen(
    onOpenDiagnostics: () -> Unit,
    onOpenPairing: () -> Unit,
    scrollToTopTrigger: Int = 0,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val deviceId by viewModel.deviceId.collectAsStateWithLifecycle()
    val reminderSettings by viewModel.defaultReminderSettings.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val calendarSyncEnabled by viewModel.calendarSyncEnabled.collectAsStateWithLifecycle()
    val calendarMappedCount by viewModel.calendarMappedCount.collectAsStateWithLifecycle()
    val calendarHasPermission by viewModel.calendarHasPermission.collectAsStateWithLifecycle()
    val calendarBusy by viewModel.calendarBusy.collectAsStateWithLifecycle()
    val quietHoursPolicy by viewModel.quietHoursPolicy.collectAsStateWithLifecycle()
    val missedSummaryPolicy by viewModel.missedSummaryPolicy.collectAsStateWithLifecycle()
    val aiConfig by viewModel.aiConfig.collectAsStateWithLifecycle()
    val aiTestingConnection by viewModel.aiTestingConnection.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()

    val colors = TodoTheme.colors
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }

    var showManualEndpointDialog by remember { mutableStateOf(false) }
    var showUnpairConfirmDialog by remember { mutableStateOf(false) }
    var showClearCalendarConfirm by remember { mutableStateOf(false) }
    var showClearLlmKeyConfirm by remember { mutableStateOf(false) }
    var showClearAsrKeyConfirm by remember { mutableStateOf(false) }
    var activeTimePickerTarget by remember { mutableStateOf<SettingsTimePickerTarget?>(null) }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            listState.animateScrollToItem(0)
        }
    }

    LaunchedEffect(snackbarMessage) {
        val msg = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.consumeSnackbarMessage()
    }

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

    val cleanVersion = remember {
        "v${BuildConfig.VERSION_NAME.substringBefore('-')}"
    }

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            IosPageHeader(
                title = "设置",
                showBottomDivider = isScrolled,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // 1. 外观与提醒偏好
            item(key = "section_appearance_reminder") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    IosSectionHeader(title = "外观与提醒偏好")

                    // Theme Appearance Card
                    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Palette,
                                    contentDescription = null,
                                    tint = colors.accent,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = "外观主题",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.textPrimary,
                                )
                            }
                            val selectedOption = ThemeModeOption.entries.firstOrNull { it.wire == themeMode }
                                ?: ThemeModeOption.SYSTEM
                            IosSegmentedControl(
                                options = ThemeModeOption.entries,
                                selectedOption = selectedOption,
                                onSelect = { viewModel.setThemeMode(it.wire) },
                                labelProvider = { it.labelZh },
                            )
                        }
                    }

                    // Default Reminder Preferences Card
                    DefaultReminderSettingsCard(
                        settings = reminderSettings,
                        onSelectAckMode = viewModel::setDefaultAckMode,
                        onSelectNagInterval = viewModel::setDefaultNagInterval,
                        onSelectNagMaxCount = viewModel::setDefaultNagMaxCount,
                        onSelectCalendarMode = viewModel::setDefaultCalendarMode,
                    )

                    // Quiet Hours & Daily Missed Summary Card
                    QuietHoursAndSummaryCard(
                        quietHoursPolicy = quietHoursPolicy,
                        missedSummaryPolicy = missedSummaryPolicy,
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
            }

            // 2. 智能助手与语音
            item(key = "section_ai_voice") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    IosSectionHeader(title = "智能助手与语音")
                    AiAssistantSettingsCard(
                        config = aiConfig,
                        isTesting = aiTestingConnection,
                        onSaveLlmSettings = viewModel::saveAiLlmSettings,
                        onSelectModelChip = viewModel::selectLlmModel,
                        onRequestClearLlmKey = { showClearLlmKeyConfirm = true },
                        onTestConnection = viewModel::testAiConnection,
                        onSelectAsrProvider = viewModel::setAsrProvider,
                        onSaveCustomAsrSettings = viewModel::saveCustomAsrSettings,
                        onRequestClearAsrKey = { showClearAsrKeyConfirm = true },
                        onTogglePreferOffline = viewModel::setPreferOfflineParser,
                    )
                }
            }

            // 3. 多端同步与系统集成
            item(key = "section_sync_integration") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    IosSectionHeader(title = "多端同步与系统集成")

                    LanSyncSettingsCard(
                        syncState = syncState,
                        onPair = onOpenPairing,
                        onSyncNow = viewModel::syncNow,
                        onEditManualEndpoint = { showManualEndpointDialog = true },
                        onRequestUnpair = { showUnpairConfirmDialog = true },
                    )

                    CalendarIntegrationSettingsCard(
                        hasPermission = calendarHasPermission,
                        enabled = calendarSyncEnabled,
                        mappedCount = calendarMappedCount,
                        isBusy = calendarBusy,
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
                        onRequestClearEvents = { showClearCalendarConfirm = true },
                    )
                }
            }

            // 4. 关于与系统诊断
            item(key = "section_about_diagnostics") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    IosSectionHeader(title = "关于与系统诊断")
                    IosGroupedCard {
                        // Subtle Diagnostics Entry Row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onOpenDiagnostics)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BugReport,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "系统诊断与权限检查",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.textPrimary,
                                )
                                Text(
                                    text = "闹钟准点自检 · 后台保活引导 · 局域网连通测试",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = colors.textTertiary,
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        IosInsetDivider(startIndent = 48.dp)

                        // Device Identity (tap to copy ID)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !deviceId.isNullOrBlank()) {
                                    deviceId?.let { id ->
                                        val cm = context.getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(ClipData.newPlainText("device_id", id))
                                        viewModel.showMessage("已复制本机设备标识")
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Devices,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "本机身份",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.textPrimary,
                                )
                                Text(
                                    text = "${viewModel.deviceName} · Android ${Build.VERSION.RELEASE}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )
                                Text(
                                    text = deviceId ?: "正在初始化…",
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.textTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "复制本机标识",
                                tint = colors.textTertiary,
                                modifier = Modifier.size(17.dp),
                            )
                        }

                        IosInsetDivider(startIndent = 48.dp)

                        // Clean App Version Row
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "应用版本",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = cleanVersion,
                                style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
                                color = colors.textSecondary,
                            )
                        }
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
                    SettingsTimePickerTarget.QUIET_START ->
                        viewModel.setQuietHoursRange(pickedMinutes, quietHoursPolicy.endMinutes)
                    SettingsTimePickerTarget.QUIET_END ->
                        viewModel.setQuietHoursRange(quietHoursPolicy.startMinutes, pickedMinutes)
                    SettingsTimePickerTarget.SUMMARY_TIME ->
                        viewModel.setMissedSummaryTimeMinutes(pickedMinutes)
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
        ConfirmDangerDialog(
            title = "解除电脑配对？",
            message = "解除配对后将停止与「${syncState.serverDeviceName ?: "电脑"}」的局域网同步，本机待办数据不会被删除。",
            confirmLabel = "解除配对",
            onConfirm = {
                showUnpairConfirmDialog = false
                viewModel.unpair()
            },
            onDismiss = { showUnpairConfirmDialog = false },
        )
    }

    if (showClearCalendarConfirm) {
        ConfirmDangerDialog(
            title = "清除系统日历事件？",
            message = "将从本机「待办助手」日历中删除所有已映射的日程（不会删除待办任务本身）。",
            confirmLabel = "确认清除",
            onConfirm = {
                showClearCalendarConfirm = false
                viewModel.clearCalendarEvents()
            },
            onDismiss = { showClearCalendarConfirm = false },
        )
    }

    if (showClearLlmKeyConfirm) {
        ConfirmDangerDialog(
            title = "清除本机 API Key？",
            message = "清除后助手将自动切换为本地离线规则引擎，直到重新配置密钥。",
            confirmLabel = "清除密钥",
            onConfirm = {
                showClearLlmKeyConfirm = false
                viewModel.clearLlmApiKey()
            },
            onDismiss = { showClearLlmKeyConfirm = false },
        )
    }

    if (showClearAsrKeyConfirm) {
        ConfirmDangerDialog(
            title = "清除独立语音 API Key？",
            message = "清除后自定义语音服务将复用上方主 API Key。",
            confirmLabel = "清除密钥",
            onConfirm = {
                showClearAsrKeyConfirm = false
                viewModel.clearAsrApiKey()
            },
            onDismiss = { showClearAsrKeyConfirm = false },
        )
    }
}

@Composable
private fun ConfirmDangerDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = { Text(title) },
        text = { Text(message, color = colors.textSecondary) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.danger,
                    contentColor = Color.White,
                ),
            ) {
                Text(confirmLabel)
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
private fun DefaultReminderSettingsCard(
    settings: DefaultReminderSettings,
    onSelectAckMode: (AckMode) -> Unit,
    onSelectNagInterval: (Int) -> Unit,
    onSelectNagMaxCount: (Int) -> Unit,
    onSelectCalendarMode: (CalendarMode) -> Unit,
) {
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsActive,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "默认提醒策略",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
            }

            Text(
                text = "新建待办默认确认方式",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
            )
            IosSegmentedControl(
                options = AckMode.entries,
                selectedOption = settings.defaultAckMode,
                onSelect = onSelectAckMode,
                labelProvider = { it.labelZh },
            )

            Text(
                text = "默认追提醒间隔",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(5, 10, 15, 30).forEach { minutes ->
                    SettingsOptionChip(
                        label = "${minutes} 分钟",
                        selected = settings.defaultNagIntervalMinutes == minutes,
                        onClick = { onSelectNagInterval(minutes) },
                    )
                }
            }

            Text(
                text = "默认最多提醒次数",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(3 to "3 次", 6 to "6 次", 10 to "10 次", 0 to "不限").forEach { (count, label) ->
                    SettingsOptionChip(
                        label = label,
                        selected = settings.defaultNagMaxCount == count,
                        onClick = { onSelectNagMaxCount(count) },
                    )
                }
            }

            IosInsetDivider(startIndent = 0.dp)

            Text(
                text = "新建待办默认日历同步",
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
            )
            IosSegmentedControl(
                options = CalendarMode.entries,
                selectedOption = settings.defaultCalendarMode,
                onSelect = onSelectCalendarMode,
                labelProvider = { it.labelZh },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuietHoursAndSummaryCard(
    quietHoursPolicy: QuietHoursPolicy,
    missedSummaryPolicy: MissedSummaryPolicy,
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
    val colors = TodoTheme.colors
    val quietChildrenAlpha by animateFloatAsState(
        targetValue = if (quietHoursPolicy.enabled) 1f else 0.42f,
        animationSpec = TodoMotion.smoothTween(220),
        label = "quiet_alpha",
    )
    val summaryChildrenAlpha by animateFloatAsState(
        targetValue = if (missedSummaryPolicy.enabled) 1f else 0.42f,
        animationSpec = TodoMotion.smoothTween(220),
        label = "summary_alpha",
    )

    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bedtime,
                    contentDescription = null,
                    tint = colors.aiAccent,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "免打扰与每日汇总",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("开启免打扰时段", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                    Text(
                        text = "时段内静默通知，未确认事项纳入次日汇总",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                }
                Switch(
                    checked = quietHoursPolicy.enabled,
                    onCheckedChange = onToggleQuietHours,
                )
            }

            Column(
                modifier = Modifier.alpha(quietChildrenAlpha),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = onPickQuietStart,
                        enabled = quietHoursPolicy.enabled,
                        shape = RoundedCornerShape(12.dp),
                        color = colors.inputFill,
                        modifier = Modifier.weight(1f),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(Icons.Rounded.AccessTime, contentDescription = null, tint = colors.accent, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "开始 ${TodoFormatting.formatTimeOfDay(quietHoursPolicy.startMinutes)}",
                                style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                                color = colors.textPrimary,
                            )
                        }
                    }
                    Surface(
                        onClick = onPickQuietEnd,
                        enabled = quietHoursPolicy.enabled,
                        shape = RoundedCornerShape(12.dp),
                        color = colors.inputFill,
                        modifier = Modifier.weight(1f),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(Icons.Rounded.AccessTime, contentDescription = null, tint = colors.accent, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "结束 ${TodoFormatting.formatTimeOfDay(quietHoursPolicy.endMinutes)}",
                                style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                                color = colors.textPrimary,
                            )
                        }
                    }
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        Triple("23:00 - 07:00", 23 * 60, 7 * 60),
                        Triple("22:30 - 07:30", 22 * 60 + 30, 7 * 60 + 30),
                        Triple("午休 13:00 - 14:30", 13 * 60, 14 * 60 + 30),
                    ).forEach { (label, start, end) ->
                        SettingsOptionChip(
                            label = label,
                            selected = quietHoursPolicy.startMinutes == start && quietHoursPolicy.endMinutes == end,
                            enabled = quietHoursPolicy.enabled,
                            onClick = { onSelectQuietPreset(start, end) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("强提醒穿透免打扰", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                        Text(
                            text = "强提醒到点时正常响铃（提前预警不穿透）",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                    }
                    Switch(
                        checked = quietHoursPolicy.allowAlarmBypass,
                        enabled = quietHoursPolicy.enabled,
                        onCheckedChange = onToggleAlarmBypass,
                    )
                }
            }

            IosInsetDivider(startIndent = 0.dp)

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("每日漏接提醒汇总", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                    Text(
                        text = "定时推送一条汇总通知，列出未确认与昨日逾期事项",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                }
                Switch(
                    checked = missedSummaryPolicy.enabled,
                    onCheckedChange = onToggleMissedSummary,
                )
            }

            Column(
                modifier = Modifier.alpha(summaryChildrenAlpha),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(8 * 60 to "08:00", 8 * 60 + 30 to "08:30", 9 * 60 to "09:00").forEach { (minutes, label) ->
                        SettingsOptionChip(
                            label = label,
                            selected = missedSummaryPolicy.summaryTimeMinutes == minutes,
                            enabled = missedSummaryPolicy.enabled,
                            onClick = { onSelectSummaryTime(minutes) },
                        )
                    }
                    SettingsOptionChip(
                        label = "自定义 ${TodoFormatting.formatTimeOfDay(missedSummaryPolicy.summaryTimeMinutes)}",
                        selected = missedSummaryPolicy.summaryTimeMinutes !in listOf(480, 510, 540),
                        enabled = missedSummaryPolicy.enabled,
                        onClick = onPickSummaryTime,
                    )
                }

                FilledTonalButton(
                    onClick = onTestSummaryNow,
                    enabled = missedSummaryPolicy.enabled,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.inputFill,
                        contentColor = colors.textPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.NotificationsPaused, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("立即测试汇总通知")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AiAssistantSettingsCard(
    config: AiConfig,
    isTesting: Boolean,
    onSaveLlmSettings: (baseUrl: String, model: String, optionalKey: String) -> Unit,
    onSelectModelChip: (String) -> Unit,
    onRequestClearLlmKey: () -> Unit,
    onTestConnection: (baseUrl: String, model: String, unsavedKey: String) -> Unit,
    onSelectAsrProvider: (AsrProvider) -> Unit,
    onSaveCustomAsrSettings: (baseUrl: String, model: String, optionalKey: String) -> Unit,
    onRequestClearAsrKey: () -> Unit,
    onTogglePreferOffline: (Boolean) -> Unit,
) {
    val colors = TodoTheme.colors
    var expanded by rememberSaveable { mutableStateOf(!config.hasLlmApiKey) }
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = TodoMotion.SnappySpring,
        label = "ai_settings_chevron",
    )

    var baseUrlInput by remember { mutableStateOf(config.llmBaseUrl) }
    var modelInput by remember { mutableStateOf(config.llmModel) }
    var llmApiKeyInput by remember { mutableStateOf("") }
    var llmKeyVisible by remember { mutableStateOf(false) }

    var asrBaseUrlInput by remember { mutableStateOf(config.asrBaseUrl) }
    var asrModelInput by remember { mutableStateOf(config.asrModel) }
    var asrApiKeyInput by remember { mutableStateOf("") }
    var asrKeyVisible by remember { mutableStateOf(false) }

    LaunchedEffect(config.llmBaseUrl) { baseUrlInput = config.llmBaseUrl }
    LaunchedEffect(config.llmModel) { modelInput = config.llmModel }
    LaunchedEffect(config.asrBaseUrl) { asrBaseUrlInput = config.asrBaseUrl }
    LaunchedEffect(config.asrModel) { asrModelInput = config.asrModel }

    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = colors.aiAccent,
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = "自然语言与语音识别",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${config.llmModel} · ${config.asrProvider.labelZh}",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                when {
                    config.preferOfflineParser -> IosBadgePill(
                        text = "离线模式",
                        containerColor = colors.inputFill,
                        contentColor = colors.textSecondary,
                    )
                    config.hasLlmApiKey -> IosBadgePill(
                        text = "已配置密钥",
                        containerColor = colors.successContainer,
                        contentColor = colors.onSuccessContainer,
                    )
                    else -> IosBadgePill(
                        text = "未配置密钥",
                        containerColor = colors.warningContainer,
                        contentColor = colors.onWarningContainer,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("默认使用离线规则解析", style = MaterialTheme.typography.bodyMedium, color = colors.textPrimary)
                    Text(
                        text = "本地确定性解析，不向云端发送指令",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                }
                Switch(
                    checked = config.preferOfflineParser,
                    onCheckedChange = onTogglePreferOffline,
                )
            }

            // Collapsible API & Key Config Header
            Surface(
                onClick = { expanded = !expanded },
                shape = RoundedCornerShape(12.dp),
                color = colors.inputFill,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (expanded) "收起接口与密钥配置" else "配置模型接口、API Key 与语音服务",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.accent,
                    )
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier
                            .size(20.dp)
                            .rotate(chevronRotation),
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(TodoMotion.smoothTween(260)) + fadeIn(),
                exit = shrinkVertically(TodoMotion.smoothTween(220)) + fadeOut(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = baseUrlInput,
                        onValueChange = { baseUrlInput = it },
                        label = { Text("接口地址 (Base URL)") },
                        placeholder = { Text(AiConfig.DEFAULT_LLM_BASE_URL) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = settingsFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text(
                        text = "常用模型预设",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.textSecondary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AiConfig.RECOMMENDED_MODELS.forEach { presetModel ->
                            SettingsOptionChip(
                                label = presetModel,
                                selected = modelInput.trim() == presetModel,
                                onClick = {
                                    modelInput = presetModel
                                    onSelectModelChip(presetModel)
                                },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        label = { Text("模型名称") },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = settingsFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = llmApiKeyInput,
                        onValueChange = { llmApiKeyInput = it },
                        label = { Text("API Key") },
                        placeholder = {
                            Text(if (config.hasLlmApiKey) "输入新密钥以替换已有密钥" else "sk-...")
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = settingsFieldColors(),
                        visualTransformation = if (llmKeyVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                        trailingIcon = {
                            IconButton(onClick = { llmKeyVisible = !llmKeyVisible }) {
                                Icon(
                                    imageVector = if (llmKeyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (llmKeyVisible) "隐藏密钥" else "显示密钥",
                                )
                            }
                        },
                        supportingText = {
                            Text(
                                text = if (config.hasLlmApiKey) {
                                    "密钥已通过硬件级 Keystore 加密保存于本机，不参与同步"
                                } else {
                                    "密钥仅加密保存于本机，绝不上传或同步"
                                },
                                color = if (config.hasLlmApiKey) colors.success else colors.textTertiary,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                onSaveLlmSettings(baseUrlInput, modelInput, llmApiKeyInput)
                                llmApiKeyInput = ""
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("保存配置")
                        }
                        if (config.hasLlmApiKey) {
                            OutlinedButton(
                                onClick = {
                                    llmApiKeyInput = ""
                                    onRequestClearLlmKey()
                                },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(0.5.dp, colors.danger.copy(alpha = 0.5f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.danger),
                            ) {
                                Text("清除密钥")
                            }
                        }
                    }

                    FilledTonalButton(
                        onClick = {
                            val draftKey = llmApiKeyInput
                            onTestConnection(baseUrlInput, modelInput, draftKey)
                            if (draftKey.isNotBlank()) {
                                llmApiKeyInput = ""
                            }
                        },
                        enabled = !isTesting && (config.hasLlmApiKey || llmApiKeyInput.isNotBlank()),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.aiAccentContainer,
                            contentColor = colors.onAiAccentContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = LocalContentColor.current,
                            )
                        } else {
                            Icon(Icons.Rounded.WifiTethering, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isTesting) "测试连通性中…" else "测试连通性")
                    }

                    IosInsetDivider(startIndent = 0.dp)

                    Text(
                        text = "语音识别引擎",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.textSecondary,
                    )
                    IosSegmentedControl(
                        options = AsrProvider.entries,
                        selectedOption = config.asrProvider,
                        onSelect = onSelectAsrProvider,
                        labelProvider = {
                            when (it) {
                                AsrProvider.DEEPSEEK -> "原生语音"
                                AsrProvider.OPENAI_COMPATIBLE -> "自定义接口"
                                AsrProvider.SYSTEM -> "系统语音"
                            }
                        },
                    )

                    if (config.asrProvider == AsrProvider.OPENAI_COMPATIBLE) {
                        OutlinedTextField(
                            value = asrBaseUrlInput,
                            onValueChange = { asrBaseUrlInput = it },
                            label = { Text("语音接口地址") },
                            placeholder = { Text("例如 https://api.siliconflow.cn") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = asrModelInput,
                            onValueChange = { asrModelInput = it },
                            label = { Text("语音模型名称") },
                            placeholder = { Text("FunAudioLLM/SenseVoiceSmall") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = settingsFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = asrApiKeyInput,
                            onValueChange = { asrApiKeyInput = it },
                            label = { Text("语音 API Key（留空复用主 Key）") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = settingsFieldColors(),
                            visualTransformation = if (asrKeyVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                            trailingIcon = {
                                IconButton(onClick = { asrKeyVisible = !asrKeyVisible }) {
                                    Icon(
                                        imageVector = if (asrKeyVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = if (asrKeyVisible) "隐藏密钥" else "显示密钥",
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = {
                                    onSaveCustomAsrSettings(asrBaseUrlInput, asrModelInput, asrApiKeyInput)
                                    asrApiKeyInput = ""
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("保存语音配置")
                            }
                            if (config.hasAsrApiKey) {
                                OutlinedButton(
                                    onClick = {
                                        asrApiKeyInput = ""
                                        onRequestClearAsrKey()
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.danger),
                                ) {
                                    Text("清除")
                                }
                            }
                        }
                    }
                }
            }
        }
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
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "局域网同步",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.textPrimary,
                    )
                }

                when {
                    !syncState.isPaired -> IosBadgePill(text = "未配对")
                    syncState.isSyncing -> IosBadgePill(
                        text = "同步中…",
                        containerColor = colors.accentContainer,
                        contentColor = colors.onAccentContainer,
                    )
                    syncState.wsConnected -> IosBadgePill(
                        text = "实时在线",
                        dotColor = colors.success,
                        containerColor = colors.successContainer,
                        contentColor = colors.onSuccessContainer,
                    )
                    syncState.lastError != null -> IosBadgePill(
                        text = "未连接",
                        containerColor = colors.dangerContainer,
                        contentColor = colors.onDangerContainer,
                    )
                    else -> IosBadgePill(
                        text = "已配对",
                        containerColor = colors.accentContainer,
                        contentColor = colors.onAccentContainer,
                    )
                }
            }

            if (!syncState.isPaired) {
                Text(
                    text = "通过局域网或 Tailscale 与 Windows 电脑双向加密同步。一端完成提醒，另一端自动同步取消。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
                Button(
                    onClick = onPair,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("扫码配对电脑")
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.inputFill,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Computer,
                            contentDescription = null,
                            tint = colors.accent,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = syncState.serverDeviceName ?: "Windows 电脑",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.textPrimary,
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
                                    append("自动发现中")
                                }
                            }
                            Text(
                                text = endpointText,
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = colors.textSecondary,
                            )
                        }
                    }
                }

                val lastSyncLine = buildString {
                    val at = syncState.lastSyncAtMs
                    append(if (at != null) "上次同步：${TodoFormatting.formatEpochDateTime(at)}" else "尚未完成首次同步")
                    syncState.lastSyncSummary?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                }
                Text(
                    text = lastSyncLine,
                    style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                    color = colors.textSecondary,
                )

                syncState.lastError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.danger,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = onSyncNow,
                        enabled = !syncState.isSyncing,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        if (syncState.isSyncing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = LocalContentColor.current,
                            )
                        } else {
                            Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("立即同步")
                    }

                    FilledTonalButton(
                        onClick = onPair,
                        enabled = !syncState.isSyncing,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                    ) {
                        Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("重新配对")
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = onEditManualEndpoint,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.5.dp, colors.divider),
                    ) {
                        Icon(Icons.Rounded.Router, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("手动地址 (Tailscale)")
                    }
                    TextButton(
                        onClick = onRequestUnpair,
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.danger),
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("解除配对")
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarIntegrationSettingsCard(
    hasPermission: Boolean,
    enabled: Boolean,
    mappedCount: Int,
    isBusy: Boolean,
    onRequestPermission: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onRequestClearEvents: () -> Unit,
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
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CalendarMonth,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = "系统日历集成",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.textPrimary,
                    )
                }
                IosBadgePill(
                    text = if (hasPermission) "已授权" else "未授权",
                    containerColor = if (hasPermission) colors.successContainer else colors.warningContainer,
                    contentColor = if (hasPermission) colors.onSuccessContainer else colors.onWarningContainer,
                )
            }

            Text(
                text = "将未来 30 天内开启日历显示的待办写入独立本地日历「待办助手」，不上传外部云日历。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )

            if (!hasPermission) {
                Button(
                    onClick = onRequestPermission,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("授予系统日历权限")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("自动同步到系统日历", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                    Text(
                        text = "当前已同步 $mappedCount 条日程",
                        style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                        color = colors.textSecondary,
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
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.inputFill,
                        contentColor = colors.textPrimary,
                    ),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("立即同步")
                }
                OutlinedButton(
                    onClick = onRequestClearEvents,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.5.dp, colors.divider),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.danger),
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("清除事件")
                }
            }
        }
    }
}

@Composable
private fun SettingsOptionChip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) colors.accent else colors.inputFill,
        contentColor = if (selected) Color.White else colors.textPrimary,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.tnumTextStyle(),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun settingsFieldColors() = OutlinedTextFieldDefaults.colors(
    unfocusedContainerColor = TodoTheme.colors.inputFill,
    focusedContainerColor = TodoTheme.colors.inputFill,
    unfocusedBorderColor = Color.Transparent,
    focusedBorderColor = TodoTheme.colors.accent,
)

@Composable
private fun SettingsTimePickerDialog(
    title: String,
    initialMinutes: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    val colors = TodoTheme.colors
    val clamped = initialMinutes.coerceIn(0, 1439)
    val state = rememberTimePickerState(
        initialHour = clamped / 60,
        initialMinute = clamped % 60,
        is24Hour = true,
    )
    var useKeyboardInput by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = { useKeyboardInput = !useKeyboardInput }) {
                    Icon(
                        imageVector = if (useKeyboardInput) Icons.Rounded.Schedule else Icons.Rounded.Keyboard,
                        contentDescription = if (useKeyboardInput) "切换表盘" else "切换键盘输入",
                        tint = colors.accent,
                    )
                }
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                contentAlignment = Alignment.Center,
            ) {
                if (useKeyboardInput) {
                    TimeInput(state = state)
                } else {
                    TimePicker(state = state)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(state.hour * 60 + state.minute) },
                shape = RoundedCornerShape(10.dp),
            ) {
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

@Composable
private fun ManualEndpointDialog(
    initialEndpoint: String,
    onDismiss: () -> Unit,
    onSave: (raw: String?, onError: (String) -> Unit) -> Unit,
) {
    val colors = TodoTheme.colors
    var input by remember { mutableStateOf(initialEndpoint) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = { Text("手动地址 (Tailscale / 固定 IP)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "填写电脑的 Tailscale IP 或固定局域网地址（默认端口 52817）。留空恢复自动发现。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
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
                    shape = RoundedCornerShape(12.dp),
                    isError = errorText != null,
                    supportingText = errorText?.let { err -> { Text(err) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(input.trim().ifBlank { null }) { err -> errorText = err } },
                shape = RoundedCornerShape(10.dp),
            ) {
                Text("保存")
            }
        },
        dismissButton = {
            Row {
                if (initialEndpoint.isNotBlank()) {
                    TextButton(onClick = { onSave(null) { err -> errorText = err } }) {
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
