package com.todoassistant.ui.navigation

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Today
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.todoassistant.data.AttentionCounter
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.DndSilencedLogDao
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.DefaultReminderSettings
import com.todoassistant.domain.TodoJson
import com.todoassistant.domain.TriggerType
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.platform.SystemIntegrationCoordinator
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.reminder.notify.DigestNotifier
import com.todoassistant.reminder.notify.ReminderNotifier
import com.todoassistant.ui.ai.AiAssistantScreen
import com.todoassistant.ui.common.UiEvent
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.ui.common.rememberTodoHaptics
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.detail.TaskDetailSheet
import com.todoassistant.ui.diagnostics.DiagnosticsScreen
import com.todoassistant.ui.editor.TaskEditorScreen
import com.todoassistant.ui.onboarding.OnboardingScreen
import com.todoassistant.ui.plan.PlanScreen
import com.todoassistant.ui.quickadd.QuickAddPresetKind
import com.todoassistant.ui.quickadd.QuickAddResult
import com.todoassistant.ui.quickadd.QuickAddSheetBody
import com.todoassistant.ui.screens.SettingsRoutes
import com.todoassistant.ui.screens.SettingsScreen
import com.todoassistant.ui.settings.SettingsAboutScreen
import com.todoassistant.ui.settings.SettingsAiKeyScreen
import com.todoassistant.ui.settings.SettingsAssistantScreen
import com.todoassistant.ui.settings.SettingsCalendarScreen
import com.todoassistant.ui.settings.SettingsDigestScreen
import com.todoassistant.ui.settings.SettingsDisplayScreen
import com.todoassistant.ui.settings.SettingsDndStrategyScreen
import com.todoassistant.ui.settings.SettingsQuietHoursScreen
import com.todoassistant.ui.settings.SettingsReminderDefaultsScreen
import com.todoassistant.ui.settings.SettingsSoundScreen
import com.todoassistant.ui.settings.SettingsSyncScreen
import com.todoassistant.ui.settings.SettingsWidgetsScreen
import com.todoassistant.ui.settings.reliability.ReliabilityScreen
import com.todoassistant.ui.sync.PairingScreen
import com.todoassistant.ui.theme.TodoTheme
import com.todoassistant.ui.timer.TimerScreen
import com.todoassistant.ui.today.TodayScreen
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

data class NavBadgeState(
    val overdueCount: Int = 0,
    val activeTimerCount: Int = 0,
    val overtimeTimerCount: Int = 0,
    val hasReliabilityWarning: Boolean = false,
)

private data class InAppQuickAddRequest(
    val mode: String = "task",
    val initialText: String = "",
    val initialDate: LocalDate? = null,
)

@HiltViewModel
class RootNavViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
    private val attentionCounter: AttentionCounter,
    private val preferencesRepository: DevicePreferencesRepository,
    private val reliabilityInspector: ReliabilityInspector,
    private val systemDndMonitor: SystemDndMonitor,
    private val dndSilencedLogDao: DndSilencedLogDao,
    private val reminderNotifier: ReminderNotifier,
    private val digestNotifier: DigestNotifier,
    private val systemIntegrationCoordinator: dagger.Lazy<SystemIntegrationCoordinator>,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val widgetUpdater: WidgetUpdater,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    private val currentDateFlow = MutableStateFlow(LocalDate.now())
    private val reliabilityWarningFlow = MutableStateFlow(false)

    val cachedTimerDefaultAckMode: AckMode
        get() = preferencesRepository.cachedTimerDefaultAckMode

    /** Null while loading from DataStore so returning users never flash Onboarding. */
    val onboardingVersionFlow: StateFlow<Int?> = preferencesRepository.onboardingVersionFlow
        .map<Int, Int?> { it }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = null,
        )

    val defaultReminderSettings: StateFlow<DefaultReminderSettings> =
        preferencesRepository.defaultReminderSettingsFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = preferencesRepository.cachedDefaultReminderSettings,
        )

    val quickAddDefaultPreset: StateFlow<String> =
        preferencesRepository.quickAddDefaultPresetFlow.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000L),
            initialValue = preferencesRepository.cachedQuickAddDefaultPreset,
        )

    val v2ChannelsNoticePending: StateFlow<Boolean> = preferencesRepository.v2ChannelsNoticePendingFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = false,
    )

    val badgeState: StateFlow<NavBadgeState> = combine(
        attentionCounter.observeCounts(),
        reliabilityWarningFlow,
    ) { counts, relWarn ->
        NavBadgeState(
            overdueCount = counts.needsAttention,
            activeTimerCount = counts.activeTimersTotal,
            overtimeTimerCount = counts.overtimeTimers,
            hasReliabilityWarning = relWarn,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = NavBadgeState(),
    )

    init {
        refreshOnResume()
    }

    fun refreshOnResume() {
        val today = LocalDate.now()
        if (currentDateFlow.value != today) {
            currentDateFlow.value = today
        }
        systemDndMonitor.refreshSnapshot(reason = "app_resume")
        viewModelScope.launch {
            val report = runCatching { reliabilityInspector.inspectAll() }.getOrNull()
            if (report != null) {
                reliabilityWarningFlow.value = !report.allRequiredReady
            }
        }
    }

    fun consumeDigestClear(clearDigest: String?) {
        when (clearDigest) {
            "notified_digest" -> reminderNotifier.dismissNotifiedDigestAll()
            "dnd_digest" -> {
                digestNotifier.cancelDndDigest()
                systemIntegrationCoordinator.get().resetDndDigestLatch()
                viewModelScope.launch {
                    runCatching { dndSilencedLogDao.deleteAll() }
                }
            }
        }
    }

    fun consumeV2ChannelsNotice() {
        viewModelScope.launch {
            preferencesRepository.setV2ChannelsNoticePending(false)
        }
    }

    fun submitQuickAdd(result: QuickAddResult) {
        viewModelScope.launch {
            runCatching {
                when (result) {
                    is QuickAddResult.CreateTask -> {
                        val created = todoRepository.createTask(result.draft)
                        widgetUpdater.updateAllWidgets()
                        uiEventBus.showMessage(
                            message = "已添加 · ${result.feedbackLabel}",
                            undoToken = UndoToken.TaskCreateUndo(created.id),
                            actionLabel = "撤销",
                        )
                    }

                    is QuickAddResult.StartAdhocTimer -> {
                        todoRepository.startAdhocTimer(
                            title = result.title,
                            minutes = result.minutes,
                            ackMode = result.ackMode,
                        )
                        timerLiveUpdateController.syncLiveTimerState()
                        widgetUpdater.updateAllWidgets()
                        uiEventBus.showMessage("已开始临时计时：${result.title} (${result.minutes}分钟)")
                    }
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "添加失败，请重试")
            }
        }
    }

    fun restoreUndo(token: UndoToken) {
        viewModelScope.launch {
            runCatching {
                val restored = todoRepository.restore(token)
                if (restored) {
                    timerLiveUpdateController.syncLiveTimerState()
                    widgetUpdater.updateAllWidgets()
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "撤销失败")
            }
        }
    }

    suspend fun findNextOccurrenceIdForTask(taskId: String): String? {
        val all = todoRepository.observeAllTasksWithDetails().firstOrNull().orEmpty()
        return all.firstOrNull { it.task.id == taskId }?.nextOccurrence?.id
    }

    suspend fun findOccurrenceLocalDate(occurrenceId: String): LocalDate? {
        val data = todoRepository.observeOccurrenceWithTask(occurrenceId).firstOrNull() ?: return null
        val epochMs = data.occurrence.snoozeUntilMs ?: data.occurrence.scheduledAtMs ?: return null
        return Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate()
    }
}

private enum class TopLevelTab(
    val route: String,
    val label: String,
    val unselectedIcon: ImageVector,
    val selectedIcon: ImageVector,
) {
    TODAY("today", "今日", Icons.Outlined.Today, Icons.Filled.Today),
    PLAN("plan", "计划", Icons.AutoMirrored.Outlined.FactCheck, Icons.AutoMirrored.Filled.FactCheck),
    TIMER("timer", "计时", Icons.Outlined.Timer, Icons.Filled.Timer),
    AI("ai", "助手", Icons.Outlined.AutoAwesome, Icons.Filled.AutoAwesome),
    SETTINGS("settings", "设置", Icons.Outlined.Settings, Icons.Filled.Settings),
}

private const val ROUTE_DIAGNOSTICS = "diagnostics"
private const val ROUTE_PAIRING = "pairing"
private const val ROUTE_TASK_EDITOR = "task_editor?taskId={taskId}&defaultType={defaultType}&draft={draft}"

private fun taskEditorRoute(
    taskId: String? = null,
    defaultType: TriggerType? = null,
    draftJson: String? = null,
): String {
    val parts = ArrayList<String>()
    if (!taskId.isNullOrBlank()) parts.add("taskId=${Uri.encode(taskId)}")
    if (defaultType != null) parts.add("defaultType=${Uri.encode(defaultType.wireName)}")
    if (!draftJson.isNullOrBlank()) parts.add("draft=${Uri.encode(draftJson)}")
    return if (parts.isEmpty()) "task_editor" else "task_editor?${parts.joinToString("&")}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TodoAssistantRoot(
    launchRequest: LaunchRequest? = null,
    onConsumeLaunchRequest: () -> Unit = {},
    rootViewModel: RootNavViewModel = hiltViewModel(),
) {
    val onboardingVersion by rootViewModel.onboardingVersionFlow.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors

    // Wait briefly for DataStore onboarding version before deciding whether to show Onboarding
    if (onboardingVersion == null) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    var pendingQuickAddAfterOnboarding by rememberSaveable { mutableStateOf(false) }

    if ((onboardingVersion ?: 0) < DevicePreferencesRepository.CURRENT_ONBOARDING_VERSION) {
        OnboardingScreen(
            onFinish = { openQuickAdd ->
                pendingQuickAddAfterOnboarding = openQuickAdd
                rootViewModel.refreshOnResume()
            },
        )
        return
    }

    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    var planInSelectionMode by remember { mutableStateOf(false) }
    val showBottomBar = TopLevelTab.entries.any { it.route == currentRoute } &&
        !(currentRoute == TopLevelTab.PLAN.route && planInSelectionMode)
    val badgeState by rootViewModel.badgeState.collectAsStateWithLifecycle()
    val v2ChannelsNotice by rootViewModel.v2ChannelsNoticePending.collectAsStateWithLifecycle()
    val defaultReminderSettings by rootViewModel.defaultReminderSettings.collectAsStateWithLifecycle()
    val quickAddDefaultPresetWire by rootViewModel.quickAddDefaultPreset.collectAsStateWithLifecycle()
    val haptics = rememberTodoHaptics()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var snackbarAutoDismissJob by remember { mutableStateOf<Job?>(null) }

    // Root-level TaskDetailSheet & in-app QuickAdd modal states
    var selectedOccurrenceId by rememberSaveable { mutableStateOf<String?>(null) }
    var requestedTodayDate by remember { mutableStateOf<Pair<Long, LocalDate>?>(null) }
    var requestedPlanSegment by rememberSaveable { mutableStateOf<String?>(null) }
    var inAppQuickAddRequest by remember { mutableStateOf<InAppQuickAddRequest?>(null) }
    var autoStartVoiceTrigger by remember { mutableIntStateOf(0) }
    var consumedAutoStartVoiceTrigger by remember { mutableIntStateOf(0) }
    var stopVoiceTrigger by remember { mutableIntStateOf(0) }
    var consumedStopVoiceTrigger by remember { mutableIntStateOf(0) }

    val scrollToTopTicks = remember {
        mutableStateMapOf(
            TopLevelTab.TODAY.route to 0,
            TopLevelTab.PLAN.route to 0,
            TopLevelTab.TIMER.route to 0,
            TopLevelTab.AI.route to 0,
            TopLevelTab.SETTINGS.route to 0,
        )
    }

    LaunchedEffect(pendingQuickAddAfterOnboarding) {
        if (pendingQuickAddAfterOnboarding) {
            pendingQuickAddAfterOnboarding = false
            inAppQuickAddRequest = InAppQuickAddRequest()
        }
    }

    fun navigateToTab(tab: TopLevelTab) {
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun showTimedSnackbar(
        message: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        snackbarAutoDismissJob?.cancel()
        snackbarHostState.currentSnackbarData?.dismiss()
        val showJob = scope.launch {
            val result = snackbarHostState.showSnackbar(
                message = message,
                actionLabel = actionLabel,
                withDismissAction = actionLabel == null,
                duration = SnackbarDuration.Indefinite,
            )
            if (result == SnackbarResult.ActionPerformed) {
                onAction?.invoke()
            }
        }
        snackbarAutoDismissJob = scope.launch {
            delay(5_000L)
            snackbarHostState.currentSnackbarData?.dismiss()
            showJob.cancel()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        rootViewModel.refreshOnResume()
    }

    // One-time v2 channels upgrade notice (01 §2.1)
    LaunchedEffect(v2ChannelsNotice) {
        if (v2ChannelsNotice) {
            rootViewModel.consumeV2ChannelsNotice()
            showTimedSnackbar(
                message = "提醒声音设置已重置，可在 设置 › 提醒声音 中调整",
                actionLabel = "前往",
                onAction = {
                    navigateToTab(TopLevelTab.SETTINGS)
                    navController.navigate(SettingsRoutes.SOUND) { launchSingleTop = true }
                },
            )
        }
    }

    // Root-level UiEventBus listener (Undo survives tab switches, 02 §2.1)
    LaunchedEffect(rootViewModel) {
        rootViewModel.uiEventBus.events.collect { event ->
            when (event) {
                is UiEvent.ShowSnackbar -> {
                    val label = event.actionLabel ?: if (event.undoToken != null) "撤销" else null
                    showTimedSnackbar(
                        message = event.message,
                        actionLabel = label,
                        onAction = {
                            if (event.undoToken != null) {
                                haptics.contextClick()
                                rootViewModel.restoreUndo(event.undoToken)
                            } else {
                                event.onAction?.invoke()
                            }
                        },
                    )
                }

                is UiEvent.OpenOccurrenceDetail -> {
                    selectedOccurrenceId = event.occurrenceId
                }

                is UiEvent.OpenQuickAdd -> {
                    inAppQuickAddRequest = InAppQuickAddRequest(
                        mode = event.mode,
                        initialText = event.initialText.orEmpty(),
                        initialDate = event.initialDate,
                    )
                }

                is UiEvent.OpenTimerTemplateEditor -> {
                    navController.navigate(taskEditorRoute(taskId = event.taskId, defaultType = TriggerType.TIMER))
                }

                is UiEvent.Navigate -> {
                    navController.navigate(event.route) {
                        launchSingleTop = true
                    }
                }
            }
        }
    }

    // Handle one-shot deep links / launch requests (02 §1.3, U-06, U-14)
    LaunchedEffect(launchRequest) {
        val req = launchRequest ?: return@LaunchedEffect
        when (req) {
            is LaunchRequest.OpenOccurrence -> {
                rootViewModel.consumeDigestClear(req.clearDigest)
                val occDate = rootViewModel.findOccurrenceLocalDate(req.occurrenceId)
                if (occDate != null) {
                    requestedTodayDate = System.nanoTime() to occDate
                }
                navigateToTab(TopLevelTab.TODAY)
                selectedOccurrenceId = req.occurrenceId
            }

            is LaunchRequest.OpenTask -> {
                val occId = rootViewModel.findNextOccurrenceIdForTask(req.taskId)
                if (occId != null) {
                    val occDate = rootViewModel.findOccurrenceLocalDate(occId)
                    if (occDate != null) {
                        requestedTodayDate = System.nanoTime() to occDate
                        navigateToTab(TopLevelTab.TODAY)
                    }
                    selectedOccurrenceId = occId
                } else {
                    navController.navigate(taskEditorRoute(taskId = req.taskId)) {
                        launchSingleTop = true
                    }
                }
            }

            is LaunchRequest.OpenTab -> {
                rootViewModel.consumeDigestClear(req.clearDigest)
                val target = when (req.tab.lowercase()) {
                    "plan", "all" -> {
                        if (!req.segment.isNullOrBlank()) {
                            requestedPlanSegment = req.segment
                        }
                        TopLevelTab.PLAN
                    }
                    "timer" -> TopLevelTab.TIMER
                    "ai", "assistant" -> TopLevelTab.AI
                    "settings" -> TopLevelTab.SETTINGS
                    else -> TopLevelTab.TODAY
                }
                navigateToTab(target)
            }

            is LaunchRequest.OpenQuickAdd -> {
                inAppQuickAddRequest = InAppQuickAddRequest(
                    mode = req.mode,
                    initialText = req.text.orEmpty(),
                )
            }

            is LaunchRequest.OpenAssistantVoice -> {
                navigateToTab(TopLevelTab.AI)
                if (req.autoStartVoice) {
                    autoStartVoiceTrigger += 1
                }
            }

            LaunchRequest.StopAssistantVoice -> {
                stopVoiceTrigger += 1
            }

            is LaunchRequest.OpenEditorWithDraft -> {
                navController.navigate(taskEditorRoute(draftJson = req.draftJson)) {
                    launchSingleTop = true
                }
            }

            LaunchRequest.OpenReliability -> {
                navigateToTab(TopLevelTab.SETTINGS)
                navController.navigate(SettingsRoutes.RELIABILITY) {
                    launchSingleTop = true
                }
            }

            LaunchRequest.OpenDndSettings -> {
                navigateToTab(TopLevelTab.SETTINGS)
                navController.navigate(SettingsRoutes.DND_STRATEGY) {
                    launchSingleTop = true
                }
            }

            LaunchRequest.OpenAiKeySettings -> {
                navigateToTab(TopLevelTab.SETTINGS)
                navController.navigate(SettingsRoutes.AI_KEY) {
                    launchSingleTop = true
                }
            }
        }
        onConsumeLaunchRequest()
    }

    Scaffold(
        containerColor = colors.canvas,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = {
            val hasFloatingFab = currentRoute == TopLevelTab.TODAY.route ||
                currentRoute == TopLevelTab.PLAN.route ||
                currentRoute == TopLevelTab.TIMER.route
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    modifier = Modifier.padding(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = if (hasFloatingFab) 72.dp else 8.dp,
                    ),
                    shape = RoundedCornerShape(14.dp),
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    action = data.visuals.actionLabel?.let { label ->
                        {
                            TextButton(onClick = { data.performAction() }) {
                                Text(
                                    text = label,
                                    color = MaterialTheme.colorScheme.inversePrimary,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    },
                ) {
                    Text(
                        text = data.visuals.message,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        bottomBar = {
            AnimatedVisibility(
                visible = showBottomBar,
                enter = slideInVertically(
                    animationSpec = TodoMotion.NavSlideTween,
                    initialOffsetY = { it },
                ) + fadeIn(TodoMotion.NavFadeTween),
                exit = slideOutVertically(
                    animationSpec = TodoMotion.NavSlideTween,
                    targetOffsetY = { it },
                ) + fadeOut(TodoMotion.NavFadeTween),
            ) {
                Surface(
                    color = colors.elevatedSurface.copy(alpha = 0.96f),
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                ) {
                    Column {
                        HorizontalDivider(thickness = 0.5.dp, color = colors.hairline)
                        NavigationBar(
                            containerColor = Color.Transparent,
                            tonalElevation = 0.dp,
                        ) {
                            TopLevelTab.entries.forEach { tab ->
                                val selected = currentRoute == tab.route
                                val badgeCount = when (tab) {
                                    TopLevelTab.TODAY -> badgeState.overdueCount
                                    TopLevelTab.TIMER -> badgeState.activeTimerCount
                                    else -> 0
                                }
                                val showDot = tab == TopLevelTab.SETTINGS && badgeState.hasReliabilityWarning
                                val badgeColor = when (tab) {
                                    TopLevelTab.TODAY -> colors.danger
                                    TopLevelTab.TIMER -> if (badgeState.overtimeTimerCount > 0) colors.danger else colors.warning
                                    else -> colors.danger
                                }

                                NavigationBarItem(
                                    selected = selected,
                                    onClick = {
                                        if (selected) {
                                            scrollToTopTicks[tab.route] = (scrollToTopTicks[tab.route] ?: 0) + 1
                                        } else {
                                            haptics.segmentTick()
                                            navigateToTab(tab)
                                        }
                                    },
                                    icon = {
                                        if (badgeCount > 0 || showDot) {
                                            BadgedBox(
                                                badge = {
                                                    if (badgeCount > 0) {
                                                        Badge(
                                                            containerColor = badgeColor,
                                                            contentColor = colors.onDanger,
                                                        ) {
                                                            Text(
                                                                text = if (badgeCount > 99) "99+" else badgeCount.toString(),
                                                                style = MaterialTheme.typography.labelSmall,
                                                            )
                                                        }
                                                    } else {
                                                        Badge(containerColor = badgeColor)
                                                    }
                                                },
                                            ) {
                                                Icon(
                                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                    contentDescription = when {
                                                        tab == TopLevelTab.TODAY && badgeCount > 0 -> "${tab.label}，${badgeCount} 项待处理"
                                                        tab == TopLevelTab.TIMER && badgeState.overtimeTimerCount > 0 -> "${tab.label}，${badgeState.overtimeTimerCount} 项已超时"
                                                        tab == TopLevelTab.TIMER && badgeCount > 0 -> "${tab.label}，${badgeCount} 项进行中"
                                                        tab == TopLevelTab.SETTINGS && showDot -> "${tab.label}，提醒权限需要检查"
                                                        else -> tab.label
                                                    },
                                                )
                                            }
                                        } else {
                                            Icon(
                                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                contentDescription = tab.label,
                                            )
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = tab.label,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = colors.accent,
                                        selectedTextColor = colors.accent,
                                        indicatorColor = Color.Transparent,
                                        unselectedIconColor = colors.textTertiary,
                                        unselectedTextColor = colors.textTertiary,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = TopLevelTab.TODAY.route,
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
            enterTransition = { fadeIn(TodoMotion.NavFadeTween) },
            exitTransition = { fadeOut(TodoMotion.NavFadeTween) },
            popEnterTransition = { fadeIn(TodoMotion.NavFadeTween) },
            popExitTransition = { fadeOut(TodoMotion.NavFadeTween) },
        ) {
            composable(TopLevelTab.TODAY.route) {
                TodayScreen(
                    onCreateTask = {
                        navController.navigate(taskEditorRoute())
                    },
                    onEditTask = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                    onOpenPairing = {
                        navController.navigate(ROUTE_PAIRING) {
                            launchSingleTop = true
                        }
                    },
                    onOpenReliability = {
                        navController.navigate(SettingsRoutes.RELIABILITY) {
                            launchSingleTop = true
                        }
                    },
                    onOpenDndStrategy = {
                        navController.navigate(SettingsRoutes.DND_STRATEGY) {
                            launchSingleTop = true
                        }
                    },
                    onOpenPlan = { segment ->
                        requestedPlanSegment = segment
                        navigateToTab(TopLevelTab.PLAN)
                    },
                    requestedDate = requestedTodayDate,
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.TODAY.route] ?: 0,
                )
            }
            composable(TopLevelTab.PLAN.route) {
                PlanScreen(
                    onCreateTask = { defaultType ->
                        navController.navigate(taskEditorRoute(defaultType = defaultType))
                    },
                    onEditTask = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                    initialSegment = requestedPlanSegment,
                    onConsumeInitialSegment = { requestedPlanSegment = null },
                    onSelectionModeChange = { planInSelectionMode = it },
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.PLAN.route] ?: 0,
                )
            }
            composable(TopLevelTab.TIMER.route) {
                TimerScreen(
                    onCreateTimerTemplate = {
                        navController.navigate(taskEditorRoute(defaultType = TriggerType.TIMER))
                    },
                    onEditTemplate = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.TIMER.route] ?: 0,
                )
            }
            composable(TopLevelTab.AI.route) {
                AiAssistantScreen(
                    onOpenSettings = {
                        navController.navigate(SettingsRoutes.ASSISTANT) {
                            launchSingleTop = true
                        }
                    },
                    onEditTask = { taskId ->
                        navController.navigate(taskEditorRoute(taskId = taskId))
                    },
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.AI.route] ?: 0,
                    autoStartVoiceTrigger = if (autoStartVoiceTrigger > consumedAutoStartVoiceTrigger) {
                        autoStartVoiceTrigger
                    } else {
                        0
                    },
                    onConsumeAutoStartVoice = { token ->
                        if (token > consumedAutoStartVoiceTrigger) {
                            consumedAutoStartVoiceTrigger = token
                        }
                    },
                    stopVoiceTrigger = if (stopVoiceTrigger > consumedStopVoiceTrigger) {
                        stopVoiceTrigger
                    } else {
                        0
                    },
                    onConsumeStopVoice = { token ->
                        if (token > consumedStopVoiceTrigger) {
                            consumedStopVoiceTrigger = token
                        }
                    },
                )
            }
            composable(TopLevelTab.SETTINGS.route) {
                SettingsScreen(
                    onOpenDiagnostics = {
                        navController.navigate(ROUTE_DIAGNOSTICS) {
                            launchSingleTop = true
                        }
                    },
                    onOpenPairing = {
                        navController.navigate(ROUTE_PAIRING) {
                            launchSingleTop = true
                        }
                    },
                    onNavigateSubPage = { route ->
                        navController.navigate(route) {
                            launchSingleTop = true
                        }
                    },
                    scrollToTopTrigger = scrollToTopTicks[TopLevelTab.SETTINGS.route] ?: 0,
                )
            }

            // Settings Secondary Pages (02 §9)
            composable(
                route = SettingsRoutes.RELIABILITY,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                ReliabilityScreen(
                    onBack = { navController.popBackStack() },
                    onOpenDndStrategy = {
                        navController.navigate(SettingsRoutes.DND_STRATEGY) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(
                route = SettingsRoutes.REMINDER_DEFAULTS,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsReminderDefaultsScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.SOUND,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsSoundScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.DND_STRATEGY,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsDndStrategyScreen(
                    onBack = { navController.popBackStack() },
                    onOpenQuietHours = {
                        navController.navigate(SettingsRoutes.QUIET_HOURS) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(
                route = SettingsRoutes.DISPLAY,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsDisplayScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.QUIET_HOURS,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsQuietHoursScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.DIGEST,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsDigestScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.WIDGETS,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsWidgetsScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.SYNC,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsSyncScreen(
                    onBack = { navController.popBackStack() },
                    onOpenPairing = {
                        navController.navigate(ROUTE_PAIRING) {
                            launchSingleTop = true
                        }
                    },
                )
            }
            composable(
                route = SettingsRoutes.CALENDAR,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsCalendarScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.ASSISTANT,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsAssistantScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.AI_KEY,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsAiKeyScreen(onBack = { navController.popBackStack() })
            }
            composable(
                route = SettingsRoutes.ABOUT,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                SettingsAboutScreen(onBack = { navController.popBackStack() })
            }

            composable(
                route = ROUTE_PAIRING,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                PairingScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(
                route = ROUTE_DIAGNOSTICS,
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                DiagnosticsScreen(
                    onBack = { navController.popBackStack() },
                )
            }
            composable(
                route = ROUTE_TASK_EDITOR,
                arguments = listOf(
                    navArgument("taskId") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument("defaultType") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                    navArgument("draft") {
                        type = NavType.StringType
                        nullable = true
                        defaultValue = null
                    },
                ),
                enterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { it } + fadeIn(TodoMotion.NavFadeTween) },
                exitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeOut(TodoMotion.NavFadeTween) },
                popEnterTransition = { slideInHorizontally(TodoMotion.NavSlideTween) { -it / 4 } + fadeIn(TodoMotion.NavFadeTween) },
                popExitTransition = { slideOutHorizontally(TodoMotion.NavSlideTween) { it } + fadeOut(TodoMotion.NavFadeTween) },
            ) {
                TaskEditorScreen(
                    onBack = { navController.popBackStack() },
                )
            }
        }
    }

    // Root-level TaskDetailSheet
    val activeOccId = selectedOccurrenceId
    if (activeOccId != null) {
        TaskDetailSheet(
            occurrenceId = activeOccId,
            onDismiss = { selectedOccurrenceId = null },
            onEditTask = { taskId ->
                selectedOccurrenceId = null
                navController.navigate(taskEditorRoute(taskId = taskId)) {
                    launchSingleTop = true
                }
            },
        )
    }

    // Root-level in-app QuickAdd ModalBottomSheet (zero Activity transition flicker!)
    val qaReq = inAppQuickAddRequest
    if (qaReq != null) {
        ModalBottomSheet(
            onDismissRequest = { inAppQuickAddRequest = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.canvas,
        ) {
            QuickAddSheetBody(
                initialMode = qaReq.mode,
                initialTitle = qaReq.initialText,
                initialDate = qaReq.initialDate,
                defaultPreset = QuickAddPresetKind.fromPrefWire(quickAddDefaultPresetWire),
                defaultSettings = defaultReminderSettings,
                timerDefaultAckMode = rootViewModel.cachedTimerDefaultAckMode,
                onDismiss = { inAppQuickAddRequest = null },
                onSubmit = { result ->
                    inAppQuickAddRequest = null
                    rootViewModel.submitQuickAdd(result)
                },
                onOpenFullEditor = { payload ->
                    inAppQuickAddRequest = null
                    val draftJson = TodoJson.json.encodeToString(payload)
                    navController.navigate(taskEditorRoute(draftJson = draftJson)) {
                        launchSingleTop = true
                    }
                },
            )
        }
    }
}
