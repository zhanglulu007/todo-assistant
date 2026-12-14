package com.todoassistant.ui.settings

import android.content.Intent
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.hyperos.aikey.AiKeyAction
import com.todoassistant.platform.hyperos.aikey.AiKeyActionType
import com.todoassistant.platform.hyperos.aikey.AiKeyConfig
import com.todoassistant.platform.hyperos.aikey.AiKeyController
import com.todoassistant.platform.hyperos.aikey.AiKeyDaemonStatus
import com.todoassistant.platform.hyperos.aikey.AiKeyHapticStyle
import com.todoassistant.platform.hyperos.aikey.LaunchableAppItem
import com.todoassistant.platform.hyperos.aikey.PinnedShortcutItem
import com.todoassistant.platform.hyperos.shizuku.ShizukuAvailability
import com.todoassistant.platform.hyperos.shizuku.ShizukuState
import com.todoassistant.platform.hyperos.shizuku.ShizukuStatusSnapshot
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosBadgePill
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosInsetDivider
import com.todoassistant.ui.components.IosSectionHeader
import com.todoassistant.ui.components.IosSubPageTopBar
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.theme.tnumTextStyle
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class AiKeyGestureSlot(val labelZh: String, val supportsSystemDefault: Boolean) {
    DOUBLE_CLICK("双击 AI 键", true),
    LONG_PRESS("长按 AI 键", true),
    SINGLE_CLICK("单击 AI 键", false),
}

@HiltViewModel
class SettingsAiKeyViewModel @Inject constructor(
    private val preferencesRepository: DevicePreferencesRepository,
    private val shizukuAvailability: ShizukuAvailability,
    private val aiKeyController: AiKeyController,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    val config: StateFlow<AiKeyConfig> = preferencesRepository.aiKeyConfigFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AiKeyConfig(),
    )

    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = shizukuAvailability.snapshot
    val daemonStatus: StateFlow<AiKeyDaemonStatus> = aiKeyController.daemonStatus
    val pinnedShortcuts: StateFlow<List<PinnedShortcutItem>> = aiKeyController.pinnedShortcuts
    val busy: StateFlow<Boolean> = aiKeyController.busy

    private val _launchableApps = MutableStateFlow<List<LaunchableAppItem>>(emptyList())
    val launchableApps: StateFlow<List<LaunchableAppItem>> = _launchableApps.asStateFlow()

    fun refreshAll() {
        viewModelScope.launch {
            aiKeyController.refreshStatus()
            aiKeyController.refreshPinnedShortcuts()
        }
    }

    fun loadLaunchableAppsIfNeeded() {
        if (_launchableApps.value.isNotEmpty()) return
        viewModelScope.launch {
            _launchableApps.value = aiKeyController.listLaunchableApps()
        }
    }

    fun setEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled && !shizukuAvailability.isReady()) {
                val snap = shizukuAvailability.refresh()
                if (snap.state == ShizukuState.UNAUTHORIZED) {
                    shizukuAvailability.requestPermission()
                }
                uiEventBus.showMessage("请先启动并授权 Shizuku，再开启 AI 实体键接管")
                return@launch
            }
            aiKeyController.updateConfig { it.copy(enabled = enabled) }
            uiEventBus.showMessage(
                if (enabled) "已开启 AI 实体键接管，后台常驻监听已就绪" else "已关闭 AI 实体键接管并恢复系统默认",
            )
        }
    }

    fun setSlotAction(slot: AiKeyGestureSlot, action: AiKeyAction) {
        viewModelScope.launch {
            aiKeyController.updateConfig { cfg ->
                when (slot) {
                    AiKeyGestureSlot.SINGLE_CLICK -> cfg.copy(singleClickAction = action)
                    AiKeyGestureSlot.DOUBLE_CLICK -> cfg.copy(doubleClickAction = action)
                    AiKeyGestureSlot.LONG_PRESS -> cfg.copy(longPressAction = action)
                }
            }
            uiEventBus.showMessage("${slot.labelZh}已设为「${action.displaySummary()}」")
        }
    }

    fun setPangguaiAutoScan(enabled: Boolean) {
        viewModelScope.launch {
            val replacement = if (enabled) AiKeyAction.PANGGUAI_ALIPAY_SCAN else AiKeyAction.PANGGUAI_ALIPAY
            aiKeyController.updateConfig { cfg ->
                cfg.copy(
                    singleClickAction = if (cfg.singleClickAction.target == AiKeyAction.PANGGUAI_ALIPAY_URI) replacement else cfg.singleClickAction,
                    doubleClickAction = if (cfg.doubleClickAction.target == AiKeyAction.PANGGUAI_ALIPAY_URI) replacement else cfg.doubleClickAction,
                    longPressAction = if (cfg.longPressAction.target == AiKeyAction.PANGGUAI_ALIPAY_URI) replacement else cfg.longPressAction,
                )
            }
            uiEventBus.showMessage(
                if (enabled) "已开启：打开胖乖生活后自动点击「扫一扫」" else "已关闭自动扫一扫（仅打开胖乖生活主页）",
            )
        }
    }

    fun setHapticFeedbackEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val updated = aiKeyController.updateConfig { it.copy(hapticFeedbackEnabled = enabled) }
            if (enabled) {
                aiKeyController.previewHapticStyle(updated.hapticStyle, isLongPress = false)
            }
        }
    }

    fun setHapticStyle(style: AiKeyHapticStyle) {
        viewModelScope.launch {
            aiKeyController.updateConfig { it.copy(hapticStyle = style) }
            aiKeyController.previewHapticStyle(style, isLongPress = false)
        }
    }

    fun previewCurrentLongPressHaptic() {
        val style = config.value.hapticStyle
        viewModelScope.launch {
            aiKeyController.previewHapticStyle(style, isLongPress = true)
        }
    }

    fun setVoiceFloatingCardEnabled(enabled: Boolean) {
        viewModelScope.launch {
            aiKeyController.updateConfig { it.copy(voiceFloatingCardEnabled = enabled) }
        }
    }

    fun setAllowWhenScreenOff(enabled: Boolean) {
        viewModelScope.launch {
            aiKeyController.updateConfig { it.copy(allowWhenScreenOff = enabled) }
        }
    }

    fun setHoldToStopVoiceEnabled(enabled: Boolean) {
        viewModelScope.launch {
            aiKeyController.updateConfig { it.copy(holdToStopVoiceEnabled = enabled) }
        }
    }

    fun setLongPressTimeoutMs(timeoutMs: Long) {
        viewModelScope.launch {
            aiKeyController.updateConfig { it.copy(longPressTimeoutMs = timeoutMs) }
        }
    }

    fun testAction(slot: AiKeyGestureSlot) {
        val cfg = config.value
        val action = when (slot) {
            AiKeyGestureSlot.SINGLE_CLICK -> cfg.singleClickAction
            AiKeyGestureSlot.DOUBLE_CLICK -> cfg.doubleClickAction
            AiKeyGestureSlot.LONG_PRESS -> cfg.longPressAction
        }
        if (!action.isCustomHandled) {
            uiEventBus.showMessage("${slot.labelZh}当前未绑定自定义动作")
            return
        }
        viewModelScope.launch {
            val ok = aiKeyController.testAction(action)
            if (!ok) {
                uiEventBus.showMessage("未能触发「${action.displaySummary()}」，请检查目标应用是否已安装")
            }
        }
    }

    fun restoreSystemDefaults() {
        viewModelScope.launch {
            val ok = aiKeyController.restoreSystemDefaults()
            uiEventBus.showMessage(
                if (ok) "已恢复小米系统默认 AI 键设置" else "已关闭接管，但 Shizuku 未就绪无法写入系统设置",
            )
        }
    }

    fun requestShizukuPermission() {
        if (!shizukuAvailability.requestPermission()) {
            uiEventBus.showMessage("Shizuku 未运行，请先打开 Shizuku 并启动无线调试服务")
        }
    }

    fun createLaunchShizukuIntent(): Intent? = shizukuAvailability.createLaunchShizukuIntent()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAiKeyScreen(
    onBack: () -> Unit,
    viewModel: SettingsAiKeyViewModel = hiltViewModel(),
) {
    val config by viewModel.config.collectAsStateWithLifecycle()
    val shizukuStatus by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val daemonStatus by viewModel.daemonStatus.collectAsStateWithLifecycle()
    val pinnedShortcuts by viewModel.pinnedShortcuts.collectAsStateWithLifecycle()
    val launchableApps by viewModel.launchableApps.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()

    val colors = TodoTheme.colors
    val context = LocalContext.current
    val haptics = rememberTodoHaptics()

    var editingSlot by remember { mutableStateOf<AiKeyGestureSlot?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refreshAll()
    }

    LaunchedEffect(editingSlot) {
        if (editingSlot != null) {
            viewModel.loadLaunchableAppsIfNeeded()
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = { IosSubPageTopBar("AI 实体键快捷动作", parentLabel = "设置", onBack = onBack) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 1. Master Switch & Live Daemon Status
            item(key = "master_status") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("总开关与后台守护状态")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "启用 AI 实体键接管",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = "通过 Shizuku 在 UID 2000 后台常驻读取硬件按键（空载零耗电），即使应用划掉仍可触发。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                                Spacer(modifier = Modifier.width(10.dp))
                                Switch(
                                    checked = config.enabled,
                                    onCheckedChange = {
                                        haptics.segmentTick()
                                        viewModel.setEnabled(it)
                                    },
                                )
                            }

                            IosInsetDivider(startIndent = 0.dp)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "守护进程",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.textSecondary,
                                )
                                val (badgeText, badgeBg, badgeFg) = when {
                                    daemonStatus.listening -> Triple(
                                        "监听中 · ${daemonStatus.devicePath?.substringAfterLast('/') ?: "evdev"}",
                                        colors.successContainer,
                                        colors.onSuccessContainer,
                                    )

                                    config.enabled && shizukuStatus.isReady -> Triple(
                                        "连接中",
                                        colors.warningContainer,
                                        colors.onWarningContainer,
                                    )

                                    config.enabled -> Triple(
                                        "等待 Shizuku",
                                        colors.warningContainer,
                                        colors.onWarningContainer,
                                    )

                                    else -> Triple(
                                        "未启动",
                                        colors.inputFill,
                                        colors.textSecondary,
                                    )
                                }
                                IosBadgePill(
                                    text = badgeText,
                                    containerColor = badgeBg,
                                    contentColor = badgeFg,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Shizuku 状态",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = colors.textSecondary,
                                )
                                val shizukuColor = when (shizukuStatus.state) {
                                    ShizukuState.READY -> colors.success
                                    ShizukuState.UNAUTHORIZED -> colors.warning
                                    else -> colors.textSecondary
                                }
                                Text(
                                    text = shizukuStatus.state.labelZh,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = shizukuColor,
                                )
                            }

                            val sysDoubleLabel = formatSystemKeyState(daemonStatus.systemDoubleClickValue)
                            val sysLongLabel = formatSystemKeyState(daemonStatus.systemLongPressValue)
                            Text(
                                text = "HyperOS 槽位：双击=$sysDoubleLabel · 长按=$sysLongLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.textTertiary,
                            )

                            if (!daemonStatus.lastGesture.isNullOrBlank() && daemonStatus.lastTriggerAtMs > 0L) {
                                Text(
                                    text = "最近触发：${daemonStatus.lastGesture}（${TodoFormatting.formatEpochDateTime(daemonStatus.lastTriggerAtMs)}）",
                                    style = MaterialTheme.typography.bodySmall.tnumTextStyle(),
                                    color = colors.textSecondary,
                                )
                            }

                            if (!daemonStatus.error.isNullOrBlank()) {
                                Text(
                                    text = daemonStatus.error!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.warning,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                when (shizukuStatus.state) {
                                    ShizukuState.UNAUTHORIZED -> {
                                        FilledTonalButton(
                                            onClick = viewModel::requestShizukuPermission,
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text("申请 Shizuku 授权", maxLines = 1)
                                        }
                                    }

                                    ShizukuState.NOT_RUNNING -> {
                                        FilledTonalButton(
                                            onClick = {
                                                val intent = viewModel.createLaunchShizukuIntent()
                                                if (intent != null) {
                                                    runCatching { context.startActivity(intent) }
                                                }
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Text("打开 Shizuku", maxLines = 1)
                                        }
                                    }

                                    else -> {
                                        OutlinedButton(
                                            onClick = {
                                                haptics.contextClick()
                                                viewModel.refreshAll()
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("刷新状态", maxLines = 1)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Gesture Mapping Card
            item(key = "gesture_mappings") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("按键手势绑定")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        AiKeySlotRow(
                            icon = Icons.Rounded.Bolt,
                            iconTint = colors.accent,
                            title = "双击 AI 键",
                            subtitle = actionTypeSubtitle(config.doubleClickAction),
                            value = config.doubleClickAction.displaySummary(),
                            onClick = { editingSlot = AiKeyGestureSlot.DOUBLE_CLICK },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        AiKeySlotRow(
                            icon = Icons.Rounded.Mic,
                            iconTint = colors.aiAccent,
                            title = "长按 AI 键",
                            subtitle = actionTypeSubtitle(config.longPressAction),
                            value = config.longPressAction.displaySummary(),
                            onClick = { editingSlot = AiKeyGestureSlot.LONG_PRESS },
                        )
                        IosInsetDivider(startIndent = 48.dp)
                        AiKeySlotRow(
                            icon = Icons.Rounded.TouchApp,
                            iconTint = colors.textSecondary,
                            title = "单击 AI 键（扩展）",
                            subtitle = "HyperOS 原生未占用单击，可零冲突绑定任意快捷功能",
                            value = config.singleClickAction.displaySummary(),
                            onClick = { editingSlot = AiKeyGestureSlot.SINGLE_CLICK },
                        )
                        val pangguaiSlot = listOf(
                            config.doubleClickAction,
                            config.longPressAction,
                            config.singleClickAction,
                        ).firstOrNull { it.target == AiKeyAction.PANGGUAI_ALIPAY_URI }
                        if (pangguaiSlot != null) {
                            IosInsetDivider(startIndent = 14.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "打开胖乖生活后自动点「扫一扫」",
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.textPrimary,
                                    )
                                    Text(
                                        text = "等待小程序加载完成后自动定位并点击底部「扫一扫」直接进扫码页",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.textSecondary,
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = pangguaiSlot.hasAutoTap,
                                    onCheckedChange = {
                                        haptics.segmentTick()
                                        viewModel.setPangguaiAutoScan(it)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // 3. Feel & Behavior Card
            item(key = "behavior") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("手感与场景选项")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("触发时提供震动反馈", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                    Text("使用 X 轴马达硬件预置波形（Prebaked），点击下方风格可实时试震", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = config.hapticFeedbackEnabled,
                                    onCheckedChange = viewModel::setHapticFeedbackEnabled,
                                )
                            }

                            if (config.hapticFeedbackEnabled) {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "震感风格 · ${config.hapticStyle.descriptionZh}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.textSecondary,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = viewModel::previewCurrentLongPressHaptic,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        ) {
                                            Text("试震长按", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        AiKeyHapticStyle.entries.forEach { style ->
                                            ChoicePill(
                                                label = style.labelZh,
                                                selected = config.hapticStyle == style,
                                            ) {
                                                viewModel.setHapticStyle(style)
                                            }
                                        }
                                    }
                                }
                            }

                            IosInsetDivider(startIndent = 0.dp)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("语音录入使用顶部悬浮卡片", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                    Text("触发语音时在状态栏下方弹出通知卡片样式悬浮窗，不离开当前应用；关闭则进入完整助手页", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = config.voiceFloatingCardEnabled,
                                    onCheckedChange = {
                                        haptics.segmentTick()
                                        viewModel.setVoiceFloatingCardEnabled(it)
                                    },
                                )
                            }

                            IosInsetDivider(startIndent = 0.dp)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("按住说话松手自动结束", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                    Text("长按触发语音后若继续按住说话超过 1.2 秒，松手即刻结束并转写；短按松手后自动静音停录", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = config.holdToStopVoiceEnabled,
                                    onCheckedChange = viewModel::setHoldToStopVoiceEnabled,
                                )
                            }

                            IosInsetDivider(startIndent = 0.dp)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("息屏时允许唤醒并触发", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                                    Text("默认关闭以防止放口袋误触；开启后息屏按 AI 键将自动点亮屏幕并执行", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Switch(
                                    checked = config.allowWhenScreenOff,
                                    onCheckedChange = viewModel::setAllowWhenScreenOff,
                                )
                            }

                            IosInsetDivider(startIndent = 0.dp)

                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("长按判定时长", style = MaterialTheme.typography.labelLarge, color = colors.textSecondary)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    listOf(
                                        450L to "450 ms（灵敏）",
                                        480L to "480 ms（推荐）",
                                        550L to "550 ms（防误触）",
                                    ).forEach { (ms, label) ->
                                        ChoicePill(
                                            label = label,
                                            selected = config.longPressTimeoutMs == ms,
                                        ) {
                                            haptics.segmentTick()
                                            viewModel.setLongPressTimeoutMs(ms)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Test & Safety Restore Card
            item(key = "test_restore") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    IosSectionHeader("调试与安全恢复")
                    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = {
                                        haptics.contextClick()
                                        viewModel.testAction(AiKeyGestureSlot.DOUBLE_CLICK)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("测试双击动作", maxLines = 1)
                                }
                                FilledTonalButton(
                                    onClick = {
                                        haptics.contextClick()
                                        viewModel.testAction(AiKeyGestureSlot.LONG_PRESS)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("测试长按动作", maxLines = 1)
                                }
                            }

                            OutlinedButton(
                                onClick = {
                                    haptics.reject()
                                    viewModel.restoreSystemDefaults()
                                },
                                enabled = !busy,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.5.dp, colors.danger.copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                if (busy) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Rounded.RestartAlt, contentDescription = null, tint = colors.danger, modifier = Modifier.size(17.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("关闭接管并恢复系统默认 AI 键", color = colors.danger)
                                }
                            }
                        }
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }

    val activeSlot = editingSlot
    if (activeSlot != null) {
        val currentAction = when (activeSlot) {
            AiKeyGestureSlot.SINGLE_CLICK -> config.singleClickAction
            AiKeyGestureSlot.DOUBLE_CLICK -> config.doubleClickAction
            AiKeyGestureSlot.LONG_PRESS -> config.longPressAction
        }
        AiKeyActionPickerSheet(
            slot = activeSlot,
            currentAction = currentAction,
            pinnedShortcuts = pinnedShortcuts,
            launchableApps = launchableApps,
            onRefreshShortcuts = viewModel::refreshAll,
            onSelect = { chosen ->
                haptics.confirm()
                viewModel.setSlotAction(activeSlot, chosen)
                editingSlot = null
            },
            onDismiss = { editingSlot = null },
        )
    }
}

@Composable
private fun AiKeySlotRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    title: String,
    subtitle: String,
    value: String,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = colors.textPrimary,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            color = colors.accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = colors.textTertiary,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun AiKeyActionPickerSheet(
    slot: AiKeyGestureSlot,
    currentAction: AiKeyAction,
    pinnedShortcuts: List<PinnedShortcutItem>,
    launchableApps: List<LaunchableAppItem>,
    onRefreshShortcuts: () -> Unit,
    onSelect: (AiKeyAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    var showAppPicker by remember { mutableStateOf(false) }
    var showCustomUriDialog by remember { mutableStateOf(false) }

    val builtInPresets = remember(slot) {
        buildList {
            add(AiKeyAction.PANGGUAI_ALIPAY_SCAN)
            add(AiKeyAction.PANGGUAI_ALIPAY)
            add(AiKeyAction.TODO_VOICE_INPUT)
            add(AiKeyAction.TODO_QUICK_ADD)
            add(AiKeyAction.TODO_QUICK_TIMER)
            add(AiKeyAction.NONE)
            if (slot.supportsSystemDefault) {
                add(AiKeyAction.SYSTEM_DEFAULT)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.canvas,
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "header") {
                Text(
                    text = "选择「${slot.labelZh}」动作",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
            }

            item(key = "presets") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    IosSectionHeader("内置快捷动作")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        builtInPresets.forEachIndexed { idx, preset ->
                            if (idx > 0) IosInsetDivider(startIndent = 14.dp)
                            val selected = currentAction.type == preset.type &&
                                currentAction.target == preset.target &&
                                currentAction.autoTapText == preset.autoTapText
                            PickerOptionRow(
                                title = preset.displaySummary(),
                                subtitle = actionTypeSubtitle(preset),
                                selected = selected,
                                onClick = { onSelect(preset) },
                            )
                        }
                    }
                }
            }

            val extraShortcuts = pinnedShortcuts.filterNot {
                it.launchUri == AiKeyAction.PANGGUAI_ALIPAY_URI
            }
            if (extraShortcuts.isNotEmpty()) {
                item(key = "pinned") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        IosSectionHeader(
                            title = "已发现的桌面快捷方式",
                            trailing = {
                                TextButton(onClick = onRefreshShortcuts) {
                                    Text("刷新")
                                }
                            },
                        )
                        IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                            extraShortcuts.forEachIndexed { idx, shortcut ->
                                if (idx > 0) IosInsetDivider(startIndent = 14.dp)
                                val selected = currentAction.type == AiKeyActionType.LAUNCH_URI &&
                                    currentAction.target == shortcut.launchUri
                                PickerOptionRow(
                                    title = shortcut.label,
                                    subtitle = shortcut.packageName,
                                    selected = selected,
                                    onClick = { onSelect(shortcut.toAiKeyAction()) },
                                )
                            }
                        }
                    }
                }
            }

            item(key = "more_targets") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    IosSectionHeader("更多目标")
                    IosGroupedCard(contentPadding = PaddingValues(vertical = 2.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showAppPicker = true }
                                .padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(Icons.Rounded.Apps, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                            Text("选择手机已安装应用…", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary, modifier = Modifier.weight(1f))
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.textTertiary)
                        }
                        IosInsetDivider(startIndent = 48.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showCustomUriDialog = true }
                                .padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(Icons.Rounded.Link, contentDescription = null, tint = colors.aiAccent, modifier = Modifier.size(20.dp))
                            Text("自定义 Scheme / 小程序链接…", style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary, modifier = Modifier.weight(1f))
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = colors.textTertiary)
                        }
                    }
                }
            }
        }
    }

    if (showAppPicker) {
        AppPickerDialog(
            apps = launchableApps,
            onSelect = { app ->
                showAppPicker = false
                onSelect(
                    AiKeyAction(
                        type = AiKeyActionType.LAUNCH_APP,
                        label = app.label,
                        target = app.packageName,
                        component = app.component,
                    ),
                )
            },
            onDismiss = { showAppPicker = false },
        )
    }

    if (showCustomUriDialog) {
        CustomUriDialog(
            initialLabel = if (currentAction.type == AiKeyActionType.LAUNCH_URI) currentAction.label else "",
            initialUri = if (currentAction.type == AiKeyActionType.LAUNCH_URI) currentAction.target else "",
            onConfirm = { label, uri ->
                showCustomUriDialog = false
                onSelect(
                    AiKeyAction(
                        type = AiKeyActionType.LAUNCH_URI,
                        label = label.ifBlank { "自定义快捷方式" },
                        target = uri,
                        fromDesktop = uri.startsWith("alipays://", ignoreCase = true),
                    ),
                )
            },
            onDismiss = { showCustomUriDialog = false },
        )
    }
}

@Composable
private fun PickerOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = TodoTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) colors.accent else colors.textPrimary,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun AppPickerDialog(
    apps: List<LaunchableAppItem>,
    onSelect: (LaunchableAppItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) {
        val q = query.trim()
        if (q.isEmpty()) apps else apps.filter {
            it.label.contains(q, ignoreCase = true) || it.packageName.contains(q, ignoreCase = true)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = { Text("选择要打开的应用", color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索应用名称或包名") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(app) }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                        ) {
                            Text(app.label, style = MaterialTheme.typography.bodyLarge, color = colors.textPrimary)
                            Text(app.packageName, style = MaterialTheme.typography.labelSmall, color = colors.textTertiary)
                        }
                        IosInsetDivider(startIndent = 0.dp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun CustomUriDialog(
    initialLabel: String,
    initialUri: String,
    onConfirm: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = TodoTheme.colors
    var label by remember { mutableStateOf(initialLabel) }
    var uri by remember { mutableStateOf(initialUri) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.elevatedSurface,
        title = { Text("自定义 Scheme / 小程序链接", color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("名称") },
                    placeholder = { Text("例如：胖乖生活") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = uri,
                    onValueChange = { uri = it },
                    label = { Text("跳转链接 (URI)") },
                    placeholder = { Text("alipays://platformapi/startapp?appId=...") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(label.trim(), uri.trim()) },
                enabled = uri.trim().isNotEmpty(),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text("确定")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

private fun actionTypeSubtitle(action: AiKeyAction): String = when (action.type) {
    AiKeyActionType.SYSTEM_DEFAULT -> "保持小米 HyperOS 原生设置"
    AiKeyActionType.NONE -> "静默屏蔽系统默认动作"
    AiKeyActionType.TODO_VOICE_INPUT -> "打开待办助手并立即开始语音录入"
    AiKeyActionType.TODO_QUICK_ADD -> "弹出半透明快速新建待办浮层"
    AiKeyActionType.TODO_QUICK_TIMER -> "弹出半透明临时计时浮层"
    AiKeyActionType.LAUNCH_APP -> "打开应用 · ${action.target}"
    AiKeyActionType.LAUNCH_URI -> when {
        action.hasAutoTap -> "打开后自动定位并点击「${action.autoTapText}」"
        action.target == AiKeyAction.PANGGUAI_ALIPAY_URI ->
            "支付宝桌面小程序快捷方式（仅打开主页）"
        else -> action.target
    }
}

private fun formatSystemKeyState(value: String?): String = when {
    value == "none" -> "已静音接管"
    value.isNullOrBlank() -> "系统默认"
    else -> value
}
