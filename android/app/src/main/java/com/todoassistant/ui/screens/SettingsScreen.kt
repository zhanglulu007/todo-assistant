package com.todoassistant.ui.screens

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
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
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onOpenDiagnostics: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val deviceId by viewModel.deviceId.collectAsStateWithLifecycle()
    val reminderSettings by viewModel.defaultReminderSettings.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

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
                                Icon(Icons.Rounded.Sync, contentDescription = null)
                            },
                            headlineContent = { Text("局域网同步（M2）") },
                            supportingContent = { Text("扫码配对、HLC 合并、WebSocket 实时同步与提醒前快速核对") },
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
}
