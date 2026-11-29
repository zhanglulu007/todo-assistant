package com.todoassistant.ui.today

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.HolidayCalendarProvider
import com.todoassistant.data.TodaySnapshot
import com.todoassistant.data.TodoRepository
import com.todoassistant.domain.DayCategory
import com.todoassistant.domain.SyncUiState
import com.todoassistant.reminder.TimerLiveUpdateController
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.widget.WidgetUpdater
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject

data class TodayUiState(
    val date: LocalDate = LocalDate.now(),
    val solarText: String = TodoFormatting.formatSolarHeader(LocalDate.now()),
    val lunarText: String = TodoFormatting.formatLunarHeader(LocalDate.now()),
    val dayCategory: DayCategory = DayCategory.WORKDAY,
    val snapshot: TodaySnapshot = TodaySnapshot(),
)

@HiltViewModel
class TodayViewModel @Inject constructor(
    private val todoRepository: TodoRepository,
    private val holidayCalendarProvider: HolidayCalendarProvider,
    private val syncEngine: SyncEngine,
    private val timerLiveUpdateController: TimerLiveUpdateController,
    private val widgetUpdater: WidgetUpdater,
) : ViewModel() {

    private val currentDateFlow = MutableStateFlow(LocalDate.now())

    private val _isPullRefreshing = MutableStateFlow(false)
    val isPullRefreshing: StateFlow<Boolean> = _isPullRefreshing.asStateFlow()

    val syncState: StateFlow<SyncUiState> = syncEngine.uiState

    val uiState: StateFlow<TodayUiState> = currentDateFlow.flatMapLatest { date ->
        val (startMs, endMs) = TodoRepository.localDayBoundsMs(date, ZoneId.systemDefault())
        todoRepository.observeTodaySnapshot(startMs, endMs).map { snapshot ->
            TodayUiState(
                date = date,
                solarText = TodoFormatting.formatSolarHeader(date),
                lunarText = TodoFormatting.formatLunarHeader(date),
                dayCategory = holidayCalendarProvider.calendar.dayCategory(date),
                snapshot = snapshot,
            )
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = TodayUiState(
            dayCategory = holidayCalendarProvider.calendar.dayCategory(LocalDate.now()),
        ),
    )

    init {
        refreshDateAndExpand()
    }

    fun refreshDateAndExpand() {
        val today = LocalDate.now()
        if (currentDateFlow.value != today) {
            currentDateFlow.value = today
        }
        viewModelScope.launch {
            todoRepository.expandRecurringWindow()
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            syncEngine.syncNow("today_topbar")
        }
    }

    fun pullToRefresh() {
        val today = LocalDate.now()
        if (currentDateFlow.value != today) {
            currentDateFlow.value = today
        }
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

    fun extendTimerMinutes(occurrenceId: String, minutes: Int) {
        viewModelScope.launch {
            todoRepository.extendMinutes(occurrenceId, minutes)
            timerLiveUpdateController.syncLiveTimerState()
            widgetUpdater.updateAllWidgets()
            if (syncEngine.isPaired()) {
                syncEngine.syncNow("today_timer_extend")
            }
        }
    }

    fun markDone(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.markDone(occurrenceId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun markSkipped(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.markSkipped(occurrenceId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun snoozeMinutes(occurrenceId: String, minutes: Int) {
        viewModelScope.launch {
            todoRepository.snoozeMinutes(occurrenceId, minutes)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun snoozeTonight(occurrenceId: String, timezone: String) {
        viewModelScope.launch {
            todoRepository.snoozeTonight(occurrenceId, timezone = timezone)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun reopen(occurrenceId: String) {
        viewModelScope.launch {
            todoRepository.reopen(occurrenceId)
            timerLiveUpdateController.syncLiveTimerState()
        }
    }

    fun toggleSubtask(taskId: String, subtaskId: String) {
        viewModelScope.launch {
            todoRepository.toggleSubtask(taskId, subtaskId)
        }
    }
}
