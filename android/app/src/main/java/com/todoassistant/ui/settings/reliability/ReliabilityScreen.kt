package com.todoassistant.ui.settings.reliability

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.platform.ReliabilityCheckId
import com.todoassistant.platform.ReliabilityCheckItem
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.platform.ReliabilityReport
import com.todoassistant.platform.ReliabilityStatus
import com.todoassistant.platform.ReliabilityTier
import com.todoassistant.reminder.delivery.AlertLevel
import com.todoassistant.reminder.delivery.DeliveryPlanner
import com.todoassistant.reminder.delivery.DeliveryTriggerKind
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSubPageTopBar
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class ReliabilityViewModel @Inject constructor(
    private val inspector: ReliabilityInspector,
    private val preferencesRepository: DevicePreferencesRepository,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    private val _report = MutableStateFlow(ReliabilityReport())
    val report: StateFlow<ReliabilityReport> = _report.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _report.value = inspector.inspectAll()
        }
    }

    fun isNotificationGranted(): Boolean = inspector.isNotificationPermissionGranted()

    fun createActionIntent(id: ReliabilityCheckId) = inspector.createActionIntent(id)

    fun setManualConfirmed(id: ReliabilityCheckId, confirmed: Boolean) {
        viewModelScope.launch {
            when (id) {
                ReliabilityCheckId.HYPEROS_AUTOSTART ->
                    preferencesRepository.setHyperosAutostartConfirmed(confirmed)
                ReliabilityCheckId.HYPEROS_LOCKSCREEN_AND_POPUP -> {
                    preferencesRepository.setHyperosLockscreenConfirmed(confirmed)
                    preferencesRepository.setHyperosBgPopupConfirmed(confirmed)
                }
                else -> Unit
            }
            refresh()
        }
    }

    fun scheduleTestReminder(): Boolean {
        return runCatching {
            inspector.scheduleTestReminder(10)
            uiEventBus.showMessage("已预约 10 秒后发送测试提醒，可锁屏观察")
            true
        }.onFailure { err ->
            uiEventBus.showError(err, "预约测试提醒失败")
        }.getOrDefault(false)
    }

    fun recordTestResult(received: Boolean) {
        viewModelScope.launch {
            // P2-5: Store structured epoch-ms ("OK|<ms>" / "FAIL|<ms>") so "今天/昨天" stays accurate across days.
            val payload = "${if (received) "OK" else "FAIL"}|${System.currentTimeMillis()}"
            preferencesRepository.setLastTestReminderResult(payload)
            refresh()
            uiEventBus.showMessage(if (received) "太棒了！提醒通道验证通过" else "请依次开启上方标红权限后再试")
        }
    }
}

@Composable
fun ReliabilityScreen(
    onBack: () -> Unit,
    parentLabel: String = "设置",
    onOpenDndStrategy: (() -> Unit)? = null,
    viewModel: ReliabilityViewModel = hiltViewModel(),
) {
    val report by viewModel.report.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val context = LocalContext.current

    var testCountdownSec by remember { mutableIntStateOf(0) }
    var awaitingTestConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(testCountdownSec) {
        if (testCountdownSec > 0) {
            delay(1_000L)
            testCountdownSec -= 1
            if (testCountdownSec == 0) {
                awaitingTestConfirm = true
            }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refresh()
        if (!granted) {
            runCatching { context.startActivity(viewModel.createActionIntent(ReliabilityCheckId.NOTIFICATIONS)) }
        }
    }

    val pinDndToTop = report.dndSnapshot.active || report.dndSnapshot.isAlarmStreamMuted
    val requiredAndRecommended = remember(report.items, pinDndToTop) {
        report.items.filter { item ->
            item.tier != ReliabilityTier.OPTIONAL || (pinDndToTop && item.id == ReliabilityCheckId.SYSTEM_DND)
        }
    }
    val optionalItems = remember(report.items, pinDndToTop) {
        report.items.filter { item ->
            item.tier == ReliabilityTier.OPTIONAL && !(pinDndToTop && item.id == ReliabilityCheckId.SYSTEM_DND)
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            IosSubPageTopBar(
                title = "提醒可靠性",
                parentLabel = parentLabel,
                onBack = onBack,
                actions = {
                    IconButton(onClick = { viewModel.refresh() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "重新检测", tint = colors.accent)
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Score Ring Header Card
            item(key = "score_card") {
                ReliabilityScoreCard(report = report)
            }

            // 2. Promoted 10s Test Reminder Card (S2-05: accessible without scrolling past 10+ items)
            item(key = "test_reminder") {
                IosGroupedCard(
                    contentPadding = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                text = "实测提醒通道",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textPrimary,
                            )
                        }
                        Text(
                            text = "按当前勿扰与音量演练提醒：10 秒后通过精确闹钟发测试通知，可锁屏或切桌面观察。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.textSecondary,
                        )
                        val rehearsalPreview = remember(report.dndSnapshot, report.dndStrategySettings) {
                            val now = System.currentTimeMillis()
                            val pNotify = DeliveryPlanner.plan(
                                kind = DeliveryTriggerKind.NORMAL_NOTIFY,
                                ackMode = AckMode.NOTIFY,
                                appQuietHoursSuppressed = false,
                                dnd = report.dndSnapshot,
                                settings = report.dndStrategySettings,
                                nowMs = now,
                            )
                            val pConfirm = DeliveryPlanner.plan(
                                kind = DeliveryTriggerKind.CONFIRM_MAIN,
                                ackMode = AckMode.CONFIRM,
                                appQuietHoursSuppressed = false,
                                dnd = report.dndSnapshot,
                                settings = report.dndStrategySettings,
                                nowMs = now,
                            )
                            val pAlarm = DeliveryPlanner.plan(
                                kind = DeliveryTriggerKind.ALARM_MAIN,
                                ackMode = AckMode.ALARM,
                                appQuietHoursSuppressed = false,
                                dnd = report.dndSnapshot,
                                settings = report.dndStrategySettings,
                                nowMs = now,
                            )
                            fun describe(level: AlertLevel, isAlarm: Boolean): String = when (level) {
                                AlertLevel.SOUND_AND_VIBRATE -> if (isAlarm) "响铃+置顶" else "有声弹出"
                                AlertLevel.VIBRATE_PULSE_ONLY -> "轻振常驻"
                                AlertLevel.SILENT -> if (isAlarm) "静音降级" else "静默入栏"
                            }
                            "当前分支：仅通知(${describe(pNotify.alertLevel, false)}) · " +
                                "需确认(${describe(pConfirm.alertLevel, false)}) · " +
                                "强提醒(${describe(pAlarm.alertLevel, true)})"
                        }
                        Text(
                            text = rehearsalPreview,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.accent,
                        )
                        val formattedLastTest = remember(report.lastTestResult) {
                            formatLastTestResult(report.lastTestResult)
                        }
                        if (!formattedLastTest.isNullOrBlank()) {
                            Text(
                                text = "最近测试：$formattedLastTest",
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.textSecondary,
                            )
                        }
                        Button(
                            onClick = {
                                haptics.contextClick()
                                if (viewModel.scheduleTestReminder()) {
                                    testCountdownSec = 10
                                    awaitingTestConfirm = false
                                }
                            },
                            enabled = testCountdownSec == 0,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.onAccent,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                        ) {
                            Text(
                                text = if (testCountdownSec > 0) "测试提醒倒计时 ${testCountdownSec}s…" else "发送测试提醒（10 秒后）",
                                style = MaterialTheme.typography.labelLarge.tnumTextStyle(),
                            )
                        }
                        if (awaitingTestConfirm) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = {
                                        awaitingTestConfirm = false
                                        haptics.confirm()
                                        viewModel.recordTestResult(true)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("收到了 ✓")
                                }
                                OutlinedButton(
                                    onClick = {
                                        awaitingTestConfirm = false
                                        haptics.reject()
                                        viewModel.recordTestResult(false)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("没收到", color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            // 3. Core & Recommended Checks
            item(key = "hdr_core") {
                IosSectionHeader(title = "核心保障（必需与推荐）")
            }
            items(requiredAndRecommended, key = { "chk_${it.id.name}" }) { item ->
                ReliabilityCheckRowCard(
                    item = item,
                    onAction = {
                        haptics.contextClick()
                        when {
                            item.id == ReliabilityCheckId.NOTIFICATIONS && !viewModel.isNotificationGranted() -> {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            item.id == ReliabilityCheckId.SYSTEM_DND &&
                                item.actionLabel == "勿扰策略" &&
                                onOpenDndStrategy != null -> {
                                onOpenDndStrategy()
                            }
                            else -> {
                                runCatching { context.startActivity(viewModel.createActionIntent(item.id)) }
                            }
                        }
                    },
                    onManualConfirm = { checked ->
                        haptics.confirm()
                        viewModel.setManualConfirmed(item.id, checked)
                    },
                )
            }

            // 4. Optional System Features
            item(key = "hdr_optional") {
                IosSectionHeader(
                    title = "进阶与系统能力",
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(optionalItems, key = { "opt_${it.id.name}" }) { item ->
                ReliabilityCheckRowCard(
                    item = item,
                    onAction = {
                        haptics.contextClick()
                        if ((item.id == ReliabilityCheckId.SYSTEM_DND || item.id == ReliabilityCheckId.ALARM_BYPASS_DND) &&
                            item.actionLabel == "勿扰策略" &&
                            onOpenDndStrategy != null
                        ) {
                            onOpenDndStrategy()
                        } else {
                            runCatching { context.startActivity(viewModel.createActionIntent(item.id)) }
                        }
                    },
                    onManualConfirm = {},
                )
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun ReliabilityScoreCard(report: ReliabilityReport) {
    val colors = TodoTheme.colors
    val progress = if (report.scoredTotalCount > 0) {
        (report.scoredReadyCount.toFloat() / report.scoredTotalCount.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val ringColor = when {
        report.allScoredReady -> colors.success
        report.allRequiredReady -> colors.accent
        else -> colors.danger
    }

    IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(modifier = Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.size(64.dp)) {
                    val stroke = 6.dp.toPx()
                    drawArc(
                        color = colors.inputFill,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = ringColor,
                        startAngle = -90f,
                        sweepAngle = 360f * progress,
                        useCenter = false,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
                Text(
                    text = "${report.scoredReadyCount}/${report.scoredTotalCount}",
                    style = MaterialTheme.typography.titleSmall.tnumTextStyle(),
                    fontWeight = FontWeight.Bold,
                    color = ringColor,
                )
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = when {
                        report.allScoredReady -> "提醒已就绪"
                        report.allRequiredReady -> "核心可用 · 建议补全推荐项"
                        else -> "${report.requiredMissingCount} 项必需权限待开启"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (report.allScoredReady) colors.onSuccessContainer else colors.textPrimary,
                )
                Text(
                    text = if (report.isXiaomiDevice) {
                        "已识别为小米 / HyperOS 设备，已列出锁屏与后台保活关键项。"
                    } else {
                        "保持下方核心与推荐项开启，确保熄屏与后台准点响铃。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun ReliabilityCheckRowCard(
    item: ReliabilityCheckItem,
    onAction: () -> Unit,
    onManualConfirm: (Boolean) -> Unit,
) {
    val colors = TodoTheme.colors
    val (statusIcon, statusTint, badgeBg, badgeFg) = when (item.status) {
        ReliabilityStatus.READY -> Quad(Icons.Rounded.CheckCircle, colors.success, colors.successContainer, colors.onSuccessContainer)
        ReliabilityStatus.MISSING -> Quad(Icons.Rounded.WarningAmber, colors.danger, colors.dangerContainer, colors.onDangerContainer)
        ReliabilityStatus.WARNING -> Quad(Icons.Rounded.WarningAmber, colors.warning, colors.warningContainer, colors.onWarningContainer)
        ReliabilityStatus.INFO -> Quad(Icons.Rounded.Info, colors.textTertiary, colors.inputFill, colors.textSecondary)
    }

    IosGroupedCard(
        contentPadding = PaddingValues(14.dp),
        borderColor = if (item.status == ReliabilityStatus.MISSING) colors.danger.copy(alpha = 0.35f) else colors.hairline,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(statusIcon, contentDescription = null, tint = statusTint, modifier = Modifier.size(18.dp))
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f),
                )
                IosBadgePill(
                    text = item.tier.labelZh,
                    containerColor = colors.inputFill,
                    contentColor = colors.textSecondary,
                )
            }

            Text(
                text = item.description,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                IosBadgePill(
                    text = item.statusText,
                    containerColor = badgeBg,
                    contentColor = badgeFg,
                )
                if (item.actionLabel != null) {
                    FilledTonalButton(
                        onClick = onAction,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = if (item.status == ReliabilityStatus.MISSING) colors.dangerContainer else colors.accentContainer,
                            contentColor = if (item.status == ReliabilityStatus.MISSING) colors.onDangerContainer else colors.onAccentContainer,
                        ),
                    ) {
                        Text(item.actionLabel, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (item.supportsManualConfirm) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = item.manualConfirmed,
                        onCheckedChange = onManualConfirm,
                    )
                    Text(
                        text = "我已在系统设置中开启此项",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textSecondary,
                    )
                }
            }
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

private fun formatLastTestResult(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val parts = trimmed.split('|', limit = 2)
    if (parts.size == 2) {
        val epochMs = parts[1].toLongOrNull()
        if (epochMs != null && epochMs > 0L) {
            val stamp = TodoFormatting.formatEpochDateTime(epochMs)
            return when (parts[0]) {
                "OK" -> "已收到测试提醒（$stamp）"
                "FAIL" -> "未收到测试提醒（$stamp），请检查上方标红项"
                else -> trimmed
            }
        }
    }
    return trimmed
}
