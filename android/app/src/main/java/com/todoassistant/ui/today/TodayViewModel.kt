package com.todoassistant.ui.today

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.HolidayCalendarProvider
import com.todoassistant.data.TodaySnapshot
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.data.undo.UndoToken
import com.todoassistant.domain.DayCategory
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.ReminderStateMachine
import com.todoassistant.domain.SyncUiState
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TriggerType
import com.todoassistant.platform.ReliabilityInspector
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.platform.dnd.SystemDndMonitor
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.common.UiEvent
import com.todoassistant.ui.common.UiEventBus
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

/**
 * Grouped entry in the "需要处理" section so repeated overdue occurrences of the same recurring task
 * merge cleanly into one row ("已错过 N 次") (`02-交互与易用性改造.md` §4.1).
 */
data class AttentionEntry(
    val primary: OccurrenceWithTask,
    val duplicateOccurrenceIds: List<String> = emptyList(),
) {
    val missedCount: Int get() = 1 + duplicateOccurrenceIds.size
    val allOccurrenceIds: List<String> get() = listOf(primary.occurrence.id) + duplicateOccurrenceIds
}

data class TodayUiState(
    val isLoaded: Boolean = false,
    val todayDate: LocalDate = LocalDate.now(),
    val selectedDate: LocalDate = LocalDate.now(),
    val nowMs: Long = System.currentTimeMillis(),
    val solarText: String = TodoFormatting.formatSolarHeader(LocalDate.now()),
    val lunarText: String = TodoFormatting.formatLunarHeader(LocalDate.now()),
    val dayCategory: DayCategory = DayCategory.WORKDAY,
    val weekDates: List<LocalDate> = emptyList(),
    val dateDotCounts: Map<LocalDate, Int> = emptyMap(),
    val snapshot: TodaySnapshot = TodaySnapshot(),
    val attentionEntries: List<AttentionEntry> = emptyList(),
    val tagsByTaskId: Map<String, List<Tag>> = emptyMap(),
    val showReliabilityBanner: Boolean = false,
    val reliabilityMissingCount: Int = 0,
    val dndSnapshot: DndSnapshot = DndSnapshot(),
    val dndBannerDismissedToday: Boolean = false,
) {
    val isViewingToday: Boolean get() = selectedDate == todayDate
}

@HiltViewModel
class TodayViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val todoRepository: TodoRepository,
    private val holidayCalendarProvider: HolidayCalendarProvider,
    private val preferencesRepository: DevicePreferencesRepository,
    private val reliabilityInspector: ReliabilityInspector,
    private val systemDndMonitor: SystemDndMonitor,
    private val syncEngine: SyncEngine,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val widgetUpdater: WidgetUpdater,
    val uiEventBus: UiEventBus,
) : ViewModel() {

    private val todayDateFlow = MutableStateFlow(LocalDate.now())
    private val selectedDateFlow = MutableStateFlow(LocalDate.now())
    private val permissionRefreshTick = MutableStateFlow(0)

    private val _isPullRefreshing = MutableStateFlow(false)
    val isPullRefreshing: StateFlow<Boolean> = _isPullRefreshing.asStateFlow()

    val syncState: StateFlow<SyncUiState> = syncEngine.uiState

    /**
     * U-05: Minute-level ticker aligned to :00 seconds, active only while collectors are subscribed (RESUMED).
     */
    private val minuteTickerFlow: Flow<Long> = flow {
        while (true) {
            val now = System.currentTimeMillis()
            emit(now)
            val delayToNextMinute = (60_000L - (now % 60_000L)).coerceAtLeast(1_000L)
            delay(delayToNextMinute)
        }
    }

    private val dateTimeReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            refreshDateAndExpand()
        }
    }

    private val weekDatesFlow = todayDateFlow.flatMapLatest { today ->
        val dates = (-1L..5L).map { today.plusDays(it) }
        todoRepository.observeDateDotCounts(dates, ZoneId.systemDefault()).combine(
            MutableStateFlow(dates),
        ) { dots, list -> list to dots }
    }

    private val bannerFlow = combine(
        preferencesRepository.reliabilityBannerDismissedAtMsFlow,
        permissionRefreshTick,
    ) { dismissedAtMs, _ ->
        val report = reliabilityInspector.inspectAll()
        val missing = report.requiredMissingCount
        val suppressedByDismiss = (System.currentTimeMillis() - dismissedAtMs) < BANNER_DISMISS_MS
        (missing > 0 && !suppressedByDismiss) to missing
    }

    private val dndBannerFlow = combine(
        systemDndMonitor.snapshot,
        preferencesRepository.dndBannerDismissedDateIsoFlow,
        todayDateFlow,
    ) { dnd, dismissedIso, today ->
        dnd to (dismissedIso == today.toString())
    }

    val uiState: StateFlow<TodayUiState> = combine(
        todayDateFlow,
        selectedDateFlow,
        minuteTickerFlow,
        selectedDateFlow.flatMapLatest { date ->
            todoRepository.observeDaySnapshot(date, ZoneId.systemDefault())
        },
        combine(
            weekDatesFlow,
            todoRepository.observeTaskTagsMap(),
            bannerFlow,
            dndBannerFlow,
        ) { weekPair, tags, banner, dndPair ->
            TodayAuxBundle(weekPair, tags, banner, dndPair)
        },
    ) { today, selected, nowMs, snapshot, aux ->
        val (weekDates, dotCounts) = aux.weekPair
        val (showBanner, missingCount) = aux.bannerPair
        val (dndSnap, dndDismissed) = aux.dndPair
        TodayUiState(
            isLoaded = true,
            todayDate = today,
            selectedDate = selected,
            nowMs = nowMs,
            solarText = TodoFormatting.formatSolarHeader(selected),
            lunarText = TodoFormatting.formatLunarHeader(selected),
            dayCategory = holidayCalendarProvider.calendar.dayCategory(selected),
            weekDates = weekDates,
            dateDotCounts = dotCounts,
            snapshot = snapshot,
            attentionEntries = mergeRecurringAttentionItems(snapshot.overdueOrMissed),
            tagsByTaskId = aux.tagsByTaskId,
            showReliabilityBanner = showBanner,
            reliabilityMissingCount = missingCount,
            dndSnapshot = dndSnap,
            dndBannerDismissedToday = dndDismissed,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TodayUiState(
            dayCategory = holidayCalendarProvider.calendar.dayCategory(LocalDate.now()),
            weekDates = (-1L..5L).map { LocalDate.now().plusDays(it) },
        ),
    )

    init {
        registerDateTimeBroadcasts()
        startMidnightRolloverLoop()
        refreshDateAndExpand()
    }

    override fun onCleared() {
        runCatching { context.unregisterReceiver(dateTimeReceiver) }
    }

    private fun registerDateTimeBroadcasts() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        runCatching {
            context.registerReceiver(dateTimeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun startMidnightRolloverLoop() {
        viewModelScope.launch {
            while (true) {
                val zone = ZoneId.systemDefault()
                val now = System.currentTimeMillis()
                val nextMidnight = LocalDate.now(zone).plusDays(1)
                    .atStartOfDay(zone)
                    .toInstant()
                    .toEpochMilli()
                val waitMs = (nextMidnight - now + 500L).coerceIn(1_000L, 25 * 3600_000L)
                delay(waitMs)
                refreshDateAndExpand()
            }
        }
    }

    fun selectDate(date: LocalDate) {
        selectedDateFlow.value = date
    }

    fun jumpToToday() {
        val today = LocalDate.now()
        todayDateFlow.value = today
        selectedDateFlow.value = today
    }

    fun refreshDateAndExpand() {
        val prevToday = todayDateFlow.value
        val nowToday = LocalDate.now()
        if (prevToday != nowToday) {
            todayDateFlow.value = nowToday
            if (selectedDateFlow.value == prevToday) {
                selectedDateFlow.value = nowToday
            }
        }
        permissionRefreshTick.value++
        viewModelScope.launch {
            // P-03: Throttled expansion (only runs on day change or > 6h interval)
            todoRepository.expandRecurringWindowThrottled()
        }
    }

    fun dismissReliabilityBanner() {
        viewModelScope.launch {
            preferencesRepository.setReliabilityBannerDismissedAtMs(System.currentTimeMillis())
        }
    }

    fun dismissDndBannerToday() {
        viewModelScope.launch {
            preferencesRepository.setDndBannerDismissedDateIso(LocalDate.now().toString())
        }
    }

    private data class TodayAuxBundle(
        val weekPair: Pair<List<LocalDate>, Map<LocalDate, Int>>,
        val tagsByTaskId: Map<String, List<Tag>>,
        val bannerPair: Pair<Boolean, Int>,
        val dndPair: Pair<DndSnapshot, Boolean>,
    )

    fun openDetail(occurrenceId: String) {
        uiEventBus.emit(UiEvent.OpenOccurrenceDetail(occurrenceId))
    }

    fun openQuickAdd(date: LocalDate? = null) {
        uiEventBus.emit(UiEvent.OpenQuickAdd(mode = "task", initialDate = date))
    }

    fun syncNow() {
        viewModelScope.launch {
            uiEventBus.showMessage("正在与电脑同步…")
            syncEngine.syncNow("today_topbar")
        }
    }

    fun pullToRefresh() {
        refreshDateAndExpand()
        viewModelScope.launch {
            if (_isPullRefreshing.value) return@launch
            _isPullRefreshing.value = true
            try {
                todoRepository.expandRecurringWindow()
                timerLiveUpdateController.syncLiveTimerState()
                widgetUpdater.updateAllWidgets()
                if (syncEngine.isPaired()) {
                    syncEngine.syncNow("pull_to_refresh")
                }
            } finally {
                _isPullRefreshing.value = false
            }
        }
    }

    fun markDone(item: OccurrenceWithTask, extraOccurrenceIds: List<String> = emptyList()) {
        viewModelScope.launch {
            runCatching {
                val ids = listOf(item.occurrence.id) + extraOccurrenceIds
                val tokens = ids.mapNotNull { id -> todoRepository.markDoneWithUndo(id)?.second }
                timerLiveUpdateController.syncLiveTimerState()
                if (tokens.isNotEmpty()) {
                    val undo = if (tokens.size == 1) tokens.first() else UndoToken.BatchUndo(tokens)
                    val label = if (ids.size > 1) {
                        "已完成「${item.task.title}」等 ${ids.size} 项"
                    } else {
                        "已完成「${item.task.title}」"
                    }
                    uiEventBus.showMessage(message = label, undoToken = undo)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "完成失败")
            }
        }
    }

    fun markSkipped(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.markSkippedWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage("已跳过「${item.task.title}」", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "跳过失败")
            }
        }
    }

    fun snoozeMinutes(item: OccurrenceWithTask, minutes: Int) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.snoozeMinutesWithUndo(item.occurrence.id, minutes)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    val targetMs = res.first.snoozeUntilMs ?: res.first.scheduledAtMs
                    val label = targetMs?.let { TodoFormatting.formatEpochDateTime(it, ZoneId.systemDefault()) }
                        ?: "$minutes 分钟后"
                    uiEventBus.showMessage("已推迟至 $label", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "推迟失败")
            }
        }
    }

    fun snoozeTonight(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val nowMs = System.currentTimeMillis()
                val label = ReminderStateMachine.tonightSnoozeLabel(nowMs, item.task.timezone)
                val res = todoRepository.snoozeTonightWithUndo(item.occurrence.id, nowMs = nowMs, timezone = item.task.timezone)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage("已推迟至 $label", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "推迟失败")
            }
        }
    }

    fun rescheduleItem(item: OccurrenceWithTask, targetEpochMs: Long, label: String) {
        viewModelScope.launch {
            runCatching {
                if (item.task.triggerType == TriggerType.INBOX) {
                    val res = todoRepository.scheduleInboxTaskWithUndo(item.task.id, targetEpochMs)
                    if (res != null) {
                        uiEventBus.showMessage("已安排「${item.task.title}」至 $label", undoToken = res.second)
                    }
                } else {
                    val res = todoRepository.snoozeWithUndo(item.occurrence.id, targetEpochMs)
                    timerLiveUpdateController.syncLiveTimerState()
                    if (res != null) {
                        uiEventBus.showMessage("已改到 $label", undoToken = res.second)
                    }
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "安排时间失败")
            }
        }
    }

    fun deleteTask(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val token = todoRepository.softDeleteTaskWithUndo(item.task.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (token != null) {
                    uiEventBus.showMessage("已删除「${item.task.title}」", undoToken = token)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "删除失败")
            }
        }
    }

    fun batchDoneAttention() {
        viewModelScope.launch {
            runCatching {
                val allIds = uiState.value.snapshot.overdueOrMissed.map { it.occurrence.id }
                if (allIds.isEmpty()) return@launch
                val tokens = allIds.mapNotNull { id -> todoRepository.markDoneWithUndo(id)?.second }
                timerLiveUpdateController.syncLiveTimerState()
                if (tokens.isNotEmpty()) {
                    uiEventBus.showMessage(
                        message = "已批量完成 ${tokens.size} 项待处理提醒",
                        undoToken = UndoToken.BatchUndo(tokens),
                    )
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "批量完成失败")
            }
        }
    }

    fun batchSnoozeAttentionTonight() {
        viewModelScope.launch {
            runCatching {
                val items = uiState.value.snapshot.overdueOrMissed
                if (items.isEmpty()) return@launch
                val nowMs = System.currentTimeMillis()
                val label = ReminderStateMachine.tonightSnoozeLabel(nowMs, ZoneId.systemDefault().id)
                val tokens = items.mapNotNull { item ->
                    todoRepository.snoozeTonightWithUndo(item.occurrence.id, nowMs = nowMs, timezone = item.task.timezone)?.second
                }
                timerLiveUpdateController.syncLiveTimerState()
                if (tokens.isNotEmpty()) {
                    uiEventBus.showMessage(
                        message = "已将 ${tokens.size} 项推迟至 $label",
                        undoToken = UndoToken.BatchUndo(tokens),
                    )
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "批量推迟失败")
            }
        }
    }

    fun extendTimerMinutes(item: OccurrenceWithTask, minutes: Int) {
        viewModelScope.launch {
            runCatching {
                todoRepository.extendMinutes(item.occurrence.id, minutes)
                timerLiveUpdateController.syncLiveTimerState()
                widgetUpdater.updateAllWidgets()
                uiEventBus.showMessage("已为「${item.task.title}」延长 $minutes 分钟")
            }.onFailure { err ->
                uiEventBus.showError(err, "延长计时失败")
            }
        }
    }

    fun cancelActiveTimer(item: OccurrenceWithTask) {
        viewModelScope.launch {
            runCatching {
                val res = todoRepository.markSkippedWithUndo(item.occurrence.id)
                timerLiveUpdateController.syncLiveTimerState()
                if (res != null) {
                    uiEventBus.showMessage("已取消「${item.task.title}」", undoToken = res.second)
                }
            }.onFailure { err ->
                uiEventBus.showError(err, "取消计时失败")
            }
        }
    }

    companion object {
        private const val BANNER_DISMISS_MS = 24 * 3600_000L

        internal fun mergeRecurringAttentionItems(items: List<OccurrenceWithTask>): List<AttentionEntry> {
            if (items.isEmpty()) return emptyList()
            val grouped = LinkedHashMap<String, MutableList<OccurrenceWithTask>>()
            for (item in items) {
                val isRecurring = item.task.triggerType == TriggerType.RRULE ||
                    item.task.triggerType == TriggerType.WORKDAY ||
                    item.task.triggerType == TriggerType.LUNAR
                val key = if (isRecurring) "task:${item.task.id}" else "occ:${item.occurrence.id}"
                grouped.getOrPut(key) { ArrayList() }.add(item)
            }
            return grouped.values.map { list ->
                val sorted = list.sortedByDescending {
                    it.occurrence.snoozeUntilMs ?: it.occurrence.scheduledAtMs ?: 0L
                }
                AttentionEntry(
                    primary = sorted.first(),
                    duplicateOccurrenceIds = sorted.drop(1).map { it.occurrence.id },
                )
            }
        }
    }
}
