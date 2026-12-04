package com.todoassistant.ui.settings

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.todoassistant.domain.DndConfirmMode
import com.todoassistant.domain.DndStrategy
import com.todoassistant.domain.DndTimerDoneMode
import com.todoassistant.reminder.notify.NotificationChannelRegistry
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSubPageTopBar
import com.todoassistant.ui.screens.SettingsViewModel
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle

/**
 * T-B3 / `02-勿扰模式提醒策略.md` §5:
 * System DND strategy configuration screen (`settings/dnd`).
 * - Live system DND + ringer mode + alarm stream volume status card
 * - 3-way strategy radio (`按级别分流` / `全部静默` / `不做调整`)
 * - Confirm mode (`振动提醒` / `静默汇总`) & throttle picker (`15 / 30 / 60 / 仅首次`)
 * - Timer done behavior in DND (`保持振动` / `静默显示`)
 * - Single-switch `ACTION_NOTIFICATION_POLICY_ACCESS_DETAIL_SETTINGS` + in-place `alarm_v2`/`confirm_v2` bypass switches
 * - DND end digest toggle (N13) & advanced `confirmNoAlarmClock` toggle (N2-14)
 * - 20-hour continuous DND -> night quiet hours recommendation banner (02 §5.5)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsDndStrategyScreen(
    onBack: () -> Unit,
    onOpenQuietHours: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val dnd by viewModel.dndSnapshot.collectAsStateWithLifecycle()
    val settings by viewModel.dndStrategySettings.collectAsStateWithLifecycle()
    val dndContinuousStartMs by viewModel.dndContinuousStartMs.collectAsStateWithLifecycle()
    val quietHoursPolicy by viewModel.quietHoursPolicy.collectAsStateWithLifecycle()

    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val context = LocalContext.current

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshDndSnapshot()
    }

    val continuousDndHours = if (dnd.active && dndContinuousStartMs > 0L) {
        ((System.currentTimeMillis() - dndContinuousStartMs) / 3_600_000L).coerceAtLeast(0L)
    } else {
        0L
    }
    val showNightQuietSuggestion = dnd.active && continuousDndHours >= 20L && !quietHoursPolicy.enabled

    val alarmBypass = NotificationChannelRegistry.CHANNEL_ALARM_V2 in dnd.bypassChannels
    val confirmBypass = NotificationChannelRegistry.CHANNEL_CONFIRM_V2 in dnd.bypassChannels

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("系统勿扰策略", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Live System DND / Ringer / Alarm Volume Card
            item(key = "live_status") {
                val dangerState = !dnd.canStrongAlarmAudiblyRing
                IosGroupedCard(
                    contentPadding = PaddingValues(14.dp),
                    containerColor = when {
                        dangerState -> colors.dangerContainer
                        dnd.active -> colors.accentContainer.copy(alpha = 0.45f)
                        else -> colors.groupedSurface
                    },
                    borderColor = when {
                        dangerState -> colors.danger.copy(alpha = 0.4f)
                        dnd.active -> colors.accent.copy(alpha = 0.3f)
                        else -> colors.hairline
                    },
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = when {
                                    dangerState -> Icons.Rounded.WarningAmber
                                    dnd.active -> Icons.Rounded.DoNotDisturbOn
                                    else -> Icons.Rounded.CheckCircle
                                },
                                contentDescription = null,
                                tint = when {
                                    dangerState -> colors.danger
                                    dnd.active -> colors.accent
                                    else -> colors.success
                                },
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = when {
                                    dnd.isAlarmStreamMuted -> "系统闹钟音量为 0 · 强提醒无声"
                                    dangerState -> "系统勿扰已拦截闹钟 · 强提醒无声"
                                    dnd.active -> "系统勿扰已开启（${dnd.filterLabelZh}）"
                                    else -> "系统勿扰已关闭"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textPrimary,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IosBadgePill(
                                text = "响铃：${dnd.ringerLabelZh}",
                                containerColor = colors.inputFill,
                                contentColor = colors.textSecondary,
                            )
                            IosBadgePill(
                                text = "闹钟音量 ${dnd.alarmStreamVolume}/${dnd.alarmStreamMaxVolume}",
                                containerColor = if (dnd.isAlarmStreamMuted) colors.danger else colors.inputFill,
                                contentColor = if (dnd.isAlarmStreamMuted) colors.onDanger else colors.textSecondary,
                            )
                        }
                        val allowAlarmFlag = if (dnd.alarmsAllowed) "闹钟 ✓" else "闹钟 ✕"
                        val allowReminderFlag = if (dnd.remindersAllowed) "提醒 ✓" else "提醒 ✕"
                        val effectSummary = when {
                            !dnd.active -> "正常响铃与通知（未触发勿扰分流）"
                            settings.strategy == DndStrategy.ALL_SILENT -> "全部静默入栏 · 勿扰结束后汇总"
                            settings.strategy == DndStrategy.SYSTEM_DEFAULT -> "由系统勿扰规则接管 · 强提醒${if (dnd.canStrongAlarmAudiblyRing) "照常响铃" else "仅亮屏振动"}"
                            else -> {
                                val alarmPart = if (dnd.canStrongAlarmAudiblyRing) "强提醒照常响铃" else "强提醒被静音"
                                val confirmPart = if (settings.confirmMode == DndConfirmMode.VIBRATE_ONLY) "需确认轻振" else "需确认静默"
                                "$alarmPart · $confirmPart · 仅通知静默"
                            }
                        }
                        Text(
                            text = "系统放行：$allowAlarmFlag · $allowReminderFlag",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                        Text(
                            text = "当前效果：$effectSummary",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = if (dangerState) colors.onDangerContainer else colors.textPrimary,
                        )
                        if (dangerState) {
                            Text(
                                text = if (dnd.isAlarmStreamMuted) {
                                    "当前系统闹钟音量为 0，强提醒到点无法发出铃声。建议调高系统「闹钟音量」。"
                                } else {
                                    "当前系统处于「完全静音」或禁止闹钟，强提醒仅能亮屏与振动。建议在系统勿扰中允许「闹钟」。"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onDangerContainer,
                            )
                            FilledTonalButton(
                                onClick = {
                                    haptics.contextClick()
                                    val intent = when {
                                        dnd.isAlarmStreamMuted -> viewModel.createSoundSettingsIntent()
                                        dnd.policyAccessGranted -> viewModel.createZenModeSettingsIntent()
                                        else -> viewModel.createPolicyAccessIntent()
                                    }
                                    runCatching { context.startActivity(intent) }
                                },
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = colors.danger,
                                    contentColor = colors.onDanger,
                                ),
                            ) {
                                Text(
                                    when {
                                        dnd.isAlarmStreamMuted -> "调整系统闹钟音量"
                                        dnd.policyAccessGranted -> "前往系统勿扰设置"
                                        else -> "检查系统勿扰权限"
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // 20-hour continuous DND suggestion banner (02 §5.5)
            if (showNightQuietSuggestion) {
                item(key = "night_quiet_tip") {
                    IosGroupedCard(
                        contentPadding = PaddingValues(14.dp),
                        containerColor = colors.warningContainer,
                        borderColor = colors.warning.copy(alpha = 0.35f),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Rounded.Bedtime, contentDescription = null, tint = colors.warning, modifier = Modifier.size(18.dp))
                                Text(
                                    text = "系统勿扰已连续开启 ${continuousDndHours} 小时",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onWarningContainer,
                                )
                            }
                            Text(
                                text = "如果你只希望在夜间暂停提醒，可以开启应用内「夜间静默时段」，白天关闭系统勿扰即可正常收到提醒。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onWarningContainer,
                            )
                            FilledTonalButton(
                                onClick = {
                                    haptics.contextClick()
                                    onOpenQuietHours()
                                },
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("设置夜间静默时段")
                            }
                        }
                    }
                }
            }

            // 2. Main Strategy Selector
            item(key = "strategy_selector") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("系统勿扰开启时的提醒策略")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        DndStrategy.entries.forEachIndexed { idx, strategy ->
                            if (idx > 0) IosInsetDivider(startIndent = 48.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        haptics.segmentTick()
                                        viewModel.setDndStrategy(strategy)
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(
                                    selected = settings.strategy == strategy,
                                    onClick = {
                                        haptics.segmentTick()
                                        viewModel.setDndStrategy(strategy)
                                    },
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = strategy.labelZh,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (settings.strategy == strategy) FontWeight.SemiBold else FontWeight.Normal,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = when (strategy) {
                                            DndStrategy.TIERED -> "仅通知静默汇总；需确认按节流轻振；强提醒继续按闹钟响铃。"
                                            DndStrategy.ALL_SILENT -> "所有提醒（含强提醒与计时结束）仅静默入栏，结束后汇总提示。"
                                            DndStrategy.SYSTEM_DEFAULT -> "完全交由 Android / HyperOS 系统勿扰规则决定，应用不额外分流。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3. Tiered Sub-options (only shown in TIERED mode)
            if (settings.strategy == DndStrategy.TIERED) {
                item(key = "tiered_confirm") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IosSectionHeader("「需确认」任务在勿扰中的表现")
                        IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    DndConfirmMode.entries.forEach { mode ->
                                        ChoicePill(
                                            label = mode.labelZh,
                                            selected = settings.confirmMode == mode,
                                        ) {
                                            haptics.segmentTick()
                                            viewModel.setDndConfirmMode(mode)
                                        }
                                    }
                                }
                                if (settings.confirmMode == DndConfirmMode.VIBRATE_ONLY) {
                                    Text(
                                        text = "重复催办振动节流间隔（避免勿扰期间频繁打扰）",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = colors.textSecondary,
                                    )
                                    val throttleOptions = listOf(
                                        15 to "每 15 分",
                                        30 to "每 30 分",
                                        60 to "每 60 分",
                                        0 to "仅首次振动",
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        throttleOptions.forEach { (mins, label) ->
                                            ChoicePill(
                                                label = label,
                                                selected = settings.confirmThrottleMinutes == mins,
                                            ) {
                                                haptics.segmentTick()
                                                viewModel.setDndConfirmThrottleMinutes(mins)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "tiered_timer") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        IosSectionHeader("倒计时结束在勿扰中的表现")
                        IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    DndTimerDoneMode.entries.forEach { mode ->
                                        ChoicePill(
                                            label = mode.labelZh,
                                            selected = settings.timerDoneMode == mode,
                                        ) {
                                            haptics.segmentTick()
                                            viewModel.setDndTimerDoneMode(mode)
                                        }
                                    }
                                }
                                Text(
                                    text = "倒计时属于你主动开启的短时任务，默认照常响铃（视同系统倒计时器），也可切换为只轻振。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.textSecondary,
                                )
                            }
                        }
                    }
                }
            }

            // 4. Single-switch Policy Access & In-place Channel Bypass (SP-2)
            item(key = "policy_access") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("系统勿扰穿透权限（原地控制）")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "勿扰模式权限",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = if (dnd.policyAccessGranted) {
                                            "已授权 · 可在下方直接开关各渠道是否忽略系统勿扰（本应用绝不会擅自关闭你的系统勿扰）"
                                        } else {
                                            "授权后无需翻找系统深层渠道菜单，一键设置强提醒穿透系统勿扰。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                                if (!dnd.policyAccessGranted) {
                                    FilledTonalButton(
                                        onClick = {
                                            haptics.contextClick()
                                            runCatching { context.startActivity(viewModel.createPolicyAccessIntent()) }
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                    ) {
                                        Text("去授权")
                                    }
                                } else {
                                    IosBadgePill(
                                        text = "已授权",
                                        containerColor = colors.successContainer,
                                        contentColor = colors.onSuccessContainer,
                                    )
                                }
                            }

                            if (dnd.policyAccessGranted) {
                                IosInsetDivider(startIndent = 0.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("「强提醒」渠道忽略系统勿扰", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                        Text("在优先勿扰模式下强制响铃与悬浮显示", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    }
                                    Switch(
                                        checked = alarmBypass,
                                        onCheckedChange = { enabled ->
                                            haptics.segmentTick()
                                            viewModel.setChannelBypassDnd(NotificationChannelRegistry.CHANNEL_ALARM_V2, enabled)
                                        },
                                    )
                                }
                                IosInsetDivider(startIndent = 0.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("「需确认」渠道忽略系统勿扰", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                        Text("默认关闭；开启后在「仅闹钟」等严格勿扰下也允许需确认卡片突破拦截显示", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    }
                                    Switch(
                                        checked = confirmBypass,
                                        onCheckedChange = { enabled ->
                                            haptics.segmentTick()
                                            viewModel.setChannelBypassDnd(NotificationChannelRegistry.CHANNEL_CONFIRM_V2, enabled)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. DND End Digest & Advanced Alarm Clock Option
            item(key = "digest_and_advanced") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("勿扰结束后与进阶选项")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 4.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("勿扰结束后推送静默汇总", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                Text("关闭系统勿扰时，将期间被静默的提醒合并为 1 条卡片方便补看", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                            Switch(
                                checked = settings.digestOnDndEndEnabled,
                                onCheckedChange = {
                                    haptics.segmentTick()
                                    viewModel.setDndDigestEnabled(it)
                                },
                            )
                        }
                        IosInsetDivider(startIndent = 14.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("「需确认」不显示状态栏闹钟图标", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                Text("改用精确闹钟调度，减少顶部常驻闹钟图标（强提醒仍保留最高级闹钟通道）", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                            }
                            Switch(
                                checked = settings.confirmNoAlarmClock,
                                onCheckedChange = {
                                    haptics.segmentTick()
                                    viewModel.setConfirmNoAlarmClock(it)
                                },
                            )
                        }
                    }
                }
            }

            item(key = "night_quiet_footer_link") {
                IosGroupedCard(
                    contentPadding = PaddingValues(14.dp),
                    modifier = Modifier.clickable {
                        haptics.segmentTick()
                        onOpenQuietHours()
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Bedtime,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "说明：系统勿扰不会推迟催办时间；如需睡眠期间完全不打扰并推迟催办，请配置「夜间静默时段」›",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}
