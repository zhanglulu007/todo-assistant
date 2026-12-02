package com.todoassistant.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Summarize
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.BuildConfig
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosPageHeader
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle

object SettingsRoutes {
    const val RELIABILITY = "settings/reliability"
    const val REMINDER_DEFAULTS = "settings/defaults"
    const val SOUND = "settings/sound"
    const val QUIET_HOURS = "settings/quiet_hours"
    const val DIGEST = "settings/digest"
    const val WIDGETS = "settings/widgets"
    const val SYNC = "settings/sync"
    const val CALENDAR = "settings/calendar"
    const val ASSISTANT = "settings/assistant"
    const val ABOUT = "settings/about"
}

private enum class ThemeModeOption(val wire: String, val labelZh: String) {
    SYSTEM(DevicePreferencesRepository.THEME_MODE_SYSTEM, "跟随系统"),
    LIGHT(DevicePreferencesRepository.THEME_MODE_LIGHT, "浅色"),
    DARK(DevicePreferencesRepository.THEME_MODE_DARK, "深色"),
}

/**
 * T-E4 / `02-交互与易用性改造.md` §9:
 * iOS Settings-style 1st-level list linking cleanly to focused secondary screens.
 */
@Composable
fun SettingsScreen(
    onOpenDiagnostics: () -> Unit,
    onOpenPairing: () -> Unit,
    onNavigateSubPage: (String) -> Unit = {},
    scrollToTopTrigger: Int = 0,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val lockscreenPrivacy by viewModel.lockscreenPrivacyMode.collectAsStateWithLifecycle()
    val hyperIslandEnabled by viewModel.hyperIslandEnabled.collectAsStateWithLifecycle()
    val hapticsEnabled by viewModel.hapticsEnabled.collectAsStateWithLifecycle()
    val reminderSettings by viewModel.defaultReminderSettings.collectAsStateWithLifecycle()
    val quietHoursPolicy by viewModel.quietHoursPolicy.collectAsStateWithLifecycle()
    val missedSummaryPolicy by viewModel.missedSummaryPolicy.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val calendarSyncEnabled by viewModel.calendarSyncEnabled.collectAsStateWithLifecycle()
    val calendarHasPermission by viewModel.calendarHasPermission.collectAsStateWithLifecycle()
    val aiConfig by viewModel.aiConfig.collectAsStateWithLifecycle()
    val developerOptionsEnabled by viewModel.developerOptionsEnabled.collectAsStateWithLifecycle()
    val reliability by viewModel.reliabilityReport.collectAsStateWithLifecycle()

    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val listState = rememberLazyListState()
    var versionTapCount by remember { mutableIntStateOf(0) }

    val isScrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8 }
    }

    LaunchedEffect(scrollToTopTrigger) {
        if (scrollToTopTrigger > 0) {
            listState.animateScrollToItem(0)
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshReliability()
    }

    val cleanVersion = remember { BuildConfig.VERSION_NAME.substringBefore('-') }
    val showDeveloperRow = developerOptionsEnabled || BuildConfig.DEBUG

    Scaffold(
        containerColor = colors.canvas,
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
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Pinned Reliability Center Entry
            item(key = "reliability_top") {
                val allReady = reliability.allScoredReady
                val hasRequiredIssue = !reliability.allRequiredReady
                IosGroupedCard(
                    containerColor = when {
                        hasRequiredIssue -> colors.dangerContainer
                        !allReady -> colors.warningContainer
                        else -> colors.groupedSurface
                    },
                    borderColor = when {
                        hasRequiredIssue -> colors.danger.copy(alpha = 0.35f)
                        !allReady -> colors.warning.copy(alpha = 0.35f)
                        else -> colors.hairline
                    },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onNavigateSubPage(SettingsRoutes.RELIABILITY) }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = if (allReady) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = when {
                                hasRequiredIssue -> colors.danger
                                !allReady -> colors.warning
                                else -> colors.success
                            },
                            modifier = Modifier.size(24.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "提醒可靠性",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textPrimary,
                            )
                            Text(
                                text = when {
                                    hasRequiredIssue -> "${reliability.requiredMissingCount} 项必需权限待开启，点击立即修复"
                                    allReady -> "核心与保活权限全部就绪"
                                    else -> "部分推荐项未开启，点击查看详情"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textSecondary,
                            )
                        }
                        IosBadgePill(
                            text = "${reliability.scoredReadyCount}/${reliability.scoredTotalCount}",
                            containerColor = when {
                                hasRequiredIssue -> colors.danger
                                !allReady -> colors.warning
                                else -> colors.successContainer
                            },
                            contentColor = when {
                                hasRequiredIssue -> colors.onDanger
                                !allReady -> colors.onWarning
                                else -> colors.onSuccessContainer
                            },
                        )
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.textTertiary)
                    }
                }
            }

            // 2. Reminders Group
            item(key = "group_reminders") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "提醒")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        SettingsNavRow(
                            icon = Icons.Rounded.NotificationsActive,
                            iconTint = colors.accent,
                            title = "默认提醒与快速添加",
                            value = reminderSettings.defaultAckMode.labelZh,
                            onClick = { onNavigateSubPage(SettingsRoutes.REMINDER_DEFAULTS) },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        SettingsNavRow(
                            icon = Icons.AutoMirrored.Rounded.VolumeUp,
                            iconTint = colors.danger,
                            title = "提醒声音与振动",
                            value = "渠道与响铃",
                            onClick = { onNavigateSubPage(SettingsRoutes.SOUND) },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        val quietValue = if (quietHoursPolicy.enabled) {
                            "${TodoFormatting.formatTimeOfDay(quietHoursPolicy.startMinutes)}–${TodoFormatting.formatTimeOfDay(quietHoursPolicy.endMinutes)}"
                        } else {
                            "已关闭"
                        }
                        SettingsNavRow(
                            icon = Icons.Rounded.Bedtime,
                            iconTint = colors.aiAccent,
                            title = "免打扰时段",
                            value = quietValue,
                            onClick = { onNavigateSubPage(SettingsRoutes.QUIET_HOURS) },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        val digestValue = if (missedSummaryPolicy.enabled) {
                            "每日 ${TodoFormatting.formatTimeOfDay(missedSummaryPolicy.summaryTimeMinutes)}"
                        } else {
                            "已关闭"
                        }
                        SettingsNavRow(
                            icon = Icons.Rounded.Summarize,
                            iconTint = colors.warning,
                            title = "每日待办汇总",
                            value = digestValue,
                            onClick = { onNavigateSubPage(SettingsRoutes.DIGEST) },
                        )
                    }
                }
            }

            // 3. Display & Experience Group
            item(key = "group_display") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "显示与交互")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(Icons.Rounded.Palette, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                                Text("外观主题", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            }
                            val selectedTheme = ThemeModeOption.entries.firstOrNull { it.wire == themeMode } ?: ThemeModeOption.SYSTEM
                            IosSegmentedControl(
                                options = ThemeModeOption.entries,
                                selectedOption = selectedTheme,
                                onSelect = { viewModel.setThemeMode(it.wire) },
                                labelProvider = { it.labelZh },
                            )
                        }
                        IosInsetDivider(startIndent = 48.dp)
                        SettingsSwitchRow(
                            icon = Icons.Rounded.Lock,
                            iconTint = colors.textSecondary,
                            title = "锁屏隐藏通知详情",
                            subtitle = "锁屏时仅显示「有 1 条待办提醒」，解锁后查看标题",
                            checked = lockscreenPrivacy == DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE,
                            onCheckedChange = { hide ->
                                haptics.segmentTick()
                                viewModel.setLockscreenPrivacyMode(
                                    if (hide) DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PRIVATE
                                    else DevicePreferencesRepository.LOCKSCREEN_PRIVACY_PUBLIC,
                                )
                            },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        val context = LocalContext.current
                        val hyperCap = remember(context) { HyperIslandSupport.inspect(context) }
                        val hyperSupported = hyperCap.protocolVersion >= 3
                        SettingsSwitchRow(
                            icon = Icons.Rounded.NotificationsNone,
                            iconTint = colors.warning,
                            title = "在超级岛显示计时（实验）",
                            subtitle = if (hyperSupported) {
                                "HyperOS 超级岛不可用时自动使用标准实时活动"
                            } else {
                                "当前设备不支持 HyperOS 超级岛，已使用标准实时活动"
                            },
                            checked = hyperSupported && hyperIslandEnabled,
                            enabled = hyperSupported,
                            onCheckedChange = {
                                haptics.segmentTick()
                                viewModel.setHyperIslandEnabled(it)
                            },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        SettingsSwitchRow(
                            icon = Icons.Rounded.Vibration,
                            iconTint = colors.success,
                            title = "触感反馈",
                            subtitle = "勾选、滑动、计时与开关操作时提供轻震动反馈",
                            checked = hapticsEnabled,
                            onCheckedChange = { viewModel.setHapticsEnabled(it) },
                        )
                    }
                }
            }

            // 4. Widgets & Tiles
            item(key = "group_widgets") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "桌面与快捷入口")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        SettingsNavRow(
                            icon = Icons.Rounded.Widgets,
                            iconTint = colors.accent,
                            title = "小部件与磁贴",
                            value = "模板与显示项",
                            onClick = { onNavigateSubPage(SettingsRoutes.WIDGETS) },
                        )
                    }
                }
            }

            // 5. Sync & Calendar
            item(key = "group_sync") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "同步与设备")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        val syncStatusWord = when {
                            !syncState.isPaired -> "未配对"
                            syncState.isSyncing -> "连接中"
                            syncState.wsConnected -> "在线"
                            else -> "离线"
                        }
                        SettingsNavRow(
                            icon = Icons.Rounded.Computer,
                            iconTint = if (syncState.wsConnected) colors.success else colors.accent,
                            title = "电脑同步",
                            value = syncStatusWord,
                            onClick = { onNavigateSubPage(SettingsRoutes.SYNC) },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        val calValue = if (calendarHasPermission && calendarSyncEnabled) "已开启" else "已关闭"
                        SettingsNavRow(
                            icon = Icons.Rounded.CalendarMonth,
                            iconTint = colors.danger,
                            title = "系统日历",
                            value = calValue,
                            onClick = { onNavigateSubPage(SettingsRoutes.CALENDAR) },
                        )
                    }
                }
            }

            // 6. AI Assistant
            item(key = "group_ai") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "智能助手")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        val aiValue = if (aiConfig.isOnlineLlmReady) aiConfig.llmModel else "离线规则"
                        SettingsNavRow(
                            icon = Icons.Rounded.AutoAwesome,
                            iconTint = colors.aiAccent,
                            title = "模型与语音识别",
                            value = aiValue,
                            onClick = { onNavigateSubPage(SettingsRoutes.ASSISTANT) },
                        )
                    }
                }
            }

            // 7. About & Developer Options
            item(key = "group_about") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader(title = "关于与数据")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        SettingsNavRow(
                            icon = Icons.Rounded.Info,
                            iconTint = colors.textSecondary,
                            title = "关于、帮助与数据备份",
                            value = null,
                            onClick = { onNavigateSubPage(SettingsRoutes.ABOUT) },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        // 7-tap version row unlocks Developer Options (02 §9)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    versionTapCount++
                                    if (!developerOptionsEnabled && versionTapCount >= 7) {
                                        haptics.confirm()
                                        viewModel.enableDeveloperOptions()
                                    } else if (!developerOptionsEnabled && versionTapCount >= 4) {
                                        viewModel.showMessage("再点击 ${7 - versionTapCount} 次开启开发者选项")
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(Icons.Rounded.Schedule, contentDescription = null, tint = colors.textTertiary, modifier = Modifier.size(20.dp))
                                Text("版本", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            }
                            Text(
                                text = "v$cleanVersion",
                                style = MaterialTheme.typography.bodyMedium.tnumTextStyle(),
                                color = colors.textSecondary,
                            )
                        }
                        if (showDeveloperRow) {
                            IosInsetDivider(startIndent = 48.dp)
                            SettingsNavRow(
                                icon = Icons.Rounded.BugReport,
                                iconTint = colors.warning,
                                title = "开发者选项",
                                value = "诊断与自检",
                                onClick = onOpenDiagnostics,
                            )
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

@Composable
internal fun SettingsNavRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    value: String? = null,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 136.dp),
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = colors.textTertiary,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
internal fun SettingsSwitchRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) colors.textPrimary else colors.textDisabled,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}
