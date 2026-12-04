package com.todoassistant.ui.onboarding

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlarmOn
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.platform.ReliabilityCheckId
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.platform.ReliabilityReport
import com.todoassistant.platform.ReliabilityStatus
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.theme.TodoTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val inspector: ReliabilityInspector,
    private val preferencesRepository: DevicePreferencesRepository,
) : ViewModel() {

    private val _report = MutableStateFlow(ReliabilityReport())
    val report: StateFlow<ReliabilityReport> = _report.asStateFlow()

    val isXiaomiDevice: Boolean = inspector.isXiaomiFamily

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _report.value = inspector.inspectAll()
        }
    }

    fun createActionIntent(id: ReliabilityCheckId) = inspector.createActionIntent(id)

    fun setKeepAliveConfirmed(confirmed: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setHyperosAutostartConfirmed(confirmed)
            preferencesRepository.setHyperosLockscreenConfirmed(confirmed)
            preferencesRepository.setHyperosBgPopupConfirmed(confirmed)
            refresh()
        }
    }

    fun finishOnboarding(onCompleted: () -> Unit) {
        viewModelScope.launch {
            preferencesRepository.setOnboardingVersion(DevicePreferencesRepository.CURRENT_ONBOARDING_VERSION)
            onCompleted()
        }
    }
}

/**
 * T-E1 / `02-交互与易用性改造.md` §3.1:
 * 4-screen skippable first-launch Onboarding flow requesting `POST_NOTIFICATIONS`,
 * full-screen intent, and HyperOS background keep-alive permissions.
 */
@Composable
fun OnboardingScreen(
    onFinish: (openQuickAddAfter: Boolean) -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val report by viewModel.report.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val haptics = rememberTodoHaptics()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(pageCount = { 4 })

    var notifRequestedDenied by remember { mutableStateOf(false) }
    var keepAliveChecked by remember { mutableStateOf(false) }

    val notifGranted = report.items.firstOrNull { it.id == ReliabilityCheckId.NOTIFICATIONS }?.status == ReliabilityStatus.READY
    val fullScreenReady = report.items.firstOrNull { it.id == ReliabilityCheckId.FULL_SCREEN_AND_ALARM }?.status == ReliabilityStatus.READY
    val batteryReady = report.items.firstOrNull { it.id == ReliabilityCheckId.BATTERY_OPTIMIZATION }?.status == ReliabilityStatus.READY
    val hyperLockAndPopupItem = report.items.firstOrNull { it.id == ReliabilityCheckId.HYPEROS_LOCKSCREEN_AND_POPUP }
    val hyperLockAndPopupReady = hyperLockAndPopupItem?.status == ReliabilityStatus.READY
    val hyperAutoStartItem = report.items.firstOrNull { it.id == ReliabilityCheckId.HYPEROS_AUTOSTART }
    val hyperAutoStartReady = hyperAutoStartItem?.status == ReliabilityStatus.READY
    val needsManualKeepAliveCheck = hyperAutoStartItem?.supportsManualConfirm == true

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        viewModel.refresh()
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notifRequestedDenied = !granted
        viewModel.refresh()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Top Skip Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = {
                    haptics.segmentTick()
                    viewModel.finishOnboarding { onFinish(false) }
                },
            ) {
                Text("跳过", color = colors.textSecondary)
            }
        }

        // 4-Page Pager
        HorizontalPager(
            state = pagerState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) { page ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                when (page) {
                    // Screen 1: Welcome
                    0 -> {
                        OnboardingHeroIcon(Icons.Rounded.AlarmOn, colors.accent, colors.accentContainer)
                        Text(
                            text = "不会漏掉的提醒",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "把容易忘记的小事交给待办助手，重要事项确认前持续提醒。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        OnboardingHighlightCard(
                            icon = Icons.Rounded.NotificationsActive,
                            title = "确认型与强提醒",
                            subtitle = "普通待办不打扰，重要事项支持超时催办与锁屏全屏响铃。",
                        )
                        OnboardingHighlightCard(
                            icon = Icons.Rounded.Timer,
                            title = "一键倒计时与实时活动",
                            subtitle = "洗衣服、煮饭一点即开，状态栏实时显示剩余时间。",
                        )
                        OnboardingHighlightCard(
                            icon = Icons.Rounded.Computer,
                            title = "局域网电脑实时同步",
                            subtitle = "手机与 Windows 端扫码直连，无需云账号，数据留在本地。",
                        )
                    }

                    // Screen 2: Notifications Permission
                    1 -> {
                        OnboardingHeroIcon(
                            icon = Icons.Rounded.NotificationsActive,
                            tint = if (notifGranted) colors.success else colors.accent,
                            bg = if (notifGranted) colors.successContainer else colors.accentContainer,
                        )
                        Text(
                            text = "开启通知权限",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "需要通知权限才能按时提醒你。未开启时所有到点提醒和倒计时结束都无法弹出。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (notifGranted) {
                            IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = colors.success)
                                    Text(
                                        text = "通知权限已开启，提醒通道就绪",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.onSuccessContainer,
                                    )
                                }
                            }
                        } else {
                            Button(
                                onClick = {
                                    haptics.contextClick()
                                    if (notifRequestedDenied) {
                                        runCatching {
                                            context.startActivity(viewModel.createActionIntent(ReliabilityCheckId.NOTIFICATIONS))
                                        }
                                    } else {
                                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = colors.onAccent,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp),
                            ) {
                                Text(if (notifRequestedDenied) "去系统设置开启通知" else "允许发送通知")
                            }
                        }
                    }

                    // Screen 3: Strong Reminder & Lockscreen
                    2 -> {
                        OnboardingHeroIcon(Icons.Rounded.Shield, colors.warning, colors.warningContainer)
                        Text(
                            text = "强提醒与锁屏弹出",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "开启后，强提醒在锁屏状态下也会像闹钟一样弹出；返回后状态会自动刷新。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        OnboardingPermissionActionRow(
                            title = "全屏通知权限",
                            subtitle = "允许强提醒在锁屏时全屏亮屏弹出",
                            ready = fullScreenReady,
                            onOpen = {
                                runCatching {
                                    context.startActivity(viewModel.createActionIntent(ReliabilityCheckId.FULL_SCREEN_AND_ALARM))
                                }
                            },
                        )
                        if (viewModel.isXiaomiDevice) {
                            OnboardingPermissionActionRow(
                                title = "锁屏显示与后台弹出界面",
                                subtitle = "HyperOS 需在权限管理中同时勾选这两项",
                                ready = hyperLockAndPopupReady,
                                actionLabel = "去权限页",
                                onOpen = {
                                    runCatching {
                                        context.startActivity(viewModel.createActionIntent(ReliabilityCheckId.HYPEROS_LOCKSCREEN_AND_POPUP))
                                    }
                                },
                            )
                        }
                    }

                    // Screen 4: Background Keep-Alive (HyperOS)
                    3 -> {
                        OnboardingHeroIcon(Icons.Rounded.CheckCircle, colors.success, colors.successContainer)
                        Text(
                            text = "后台保活设置",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "防止系统清理后台进程导致闹钟延迟。稍后也可随时在「设置 › 提醒可靠性」检查。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textSecondary,
                            textAlign = TextAlign.Center,
                        )
                        OnboardingPermissionActionRow(
                            title = "省电策略设为「无限制」",
                            subtitle = "忽略电池优化，保证熄屏准点唤醒",
                            ready = batteryReady,
                            onOpen = {
                                runCatching {
                                    context.startActivity(viewModel.createActionIntent(ReliabilityCheckId.BATTERY_OPTIMIZATION))
                                }
                            },
                        )
                        if (viewModel.isXiaomiDevice) {
                            OnboardingPermissionActionRow(
                                title = "允许自启动",
                                subtitle = "开机或被系统清理后自动恢复闹钟",
                                ready = hyperAutoStartReady || keepAliveChecked,
                                actionLabel = "去开启",
                                onOpen = {
                                    runCatching {
                                        context.startActivity(viewModel.createActionIntent(ReliabilityCheckId.HYPEROS_AUTOSTART))
                                    }
                                },
                            )
                            if (needsManualKeepAliveCheck) {
                                IosGroupedCard(contentPadding = PaddingValues(12.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = keepAliveChecked,
                                            onCheckedChange = { checked ->
                                                keepAliveChecked = checked
                                                haptics.confirm()
                                                viewModel.setKeepAliveConfirmed(checked)
                                            },
                                        )
                                        Text(
                                            text = "我已完成自启动与最近任务锁定设置",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.textPrimary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom Dots & Primary CTA
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(4) { idx ->
                    val active = pagerState.currentPage == idx
                    Box(
                        modifier = Modifier
                            .height(7.dp)
                            .width(if (active) 22.dp else 7.dp)
                            .clip(CircleShape)
                            .background(if (active) colors.accent else colors.divider),
                    )
                }
            }

            Button(
                onClick = {
                    if (pagerState.currentPage < 3) {
                        haptics.segmentTick()
                        scope.launch { pagerState.animateScrollToPage(pagerState.currentPage + 1) }
                    } else {
                        haptics.confirm()
                        viewModel.finishOnboarding { onFinish(true) }
                    }
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accent,
                    contentColor = colors.onAccent,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
            ) {
                Text(
                    text = when (pagerState.currentPage) {
                        0 -> "开始配置"
                        3 -> "进入应用并记录第一条待办"
                        else -> "下一步"
                    },
                    style = MaterialTheme.typography.titleSmall,
                )
            }
        }
    }
}

@Composable
private fun OnboardingHeroIcon(
    icon: ImageVector,
    tint: androidx.compose.ui.graphics.Color,
    bg: androidx.compose.ui.graphics.Color,
) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(36.dp))
    }
}

@Composable
private fun OnboardingHighlightCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
) {
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.accentContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(22.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
        }
    }
}

@Composable
private fun OnboardingPermissionActionRow(
    title: String,
    subtitle: String,
    ready: Boolean,
    actionLabel: String = "去开启",
    onOpen: () -> Unit,
) {
    val colors = TodoTheme.colors
    IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                )
            }
            if (ready) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.successContainer,
                ) {
                    Text(
                        text = "已开启 ✓",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSuccessContainer,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            } else {
                FilledTonalButton(
                    onClick = onOpen,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(actionLabel, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
