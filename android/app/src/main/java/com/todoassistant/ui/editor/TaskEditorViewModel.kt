package com.todoassistant.ui.editor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todoassistant.data.TaskDraft
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.CalendarMode
import com.todoassistant.domain.NagPolicy
import com.todoassistant.domain.RecurrenceEngine
import com.todoassistant.domain.SubtaskItem
import com.todoassistant.domain.Tag
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.UuidV7
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.inject.Inject

enum class RruleFrequency(val rfcName: String, val labelZh: String, val unitZh: String) {
    DAILY("DAILY", "每天", "天"),
    WEEKLY("WEEKLY", "每周", "周"),
    MONTHLY("MONTHLY", "每月", "月"),
    YEARLY("YEARLY", "每年", "年"),
}

enum class RruleWeekday(val rfcCode: String, val labelZh: String) {
    MO("MO", "一"),
    TU("TU", "二"),
    WE("WE", "三"),
    TH("TH", "四"),
    FR("FR", "五"),
    SA("SA", "六"),
    SU("SU", "日"),
}

private data class EditorComparableSnapshot(
    val title: String,
    val notes: String,
    val triggerType: TriggerType,
    val date: LocalDate,
    val time: LocalTime,
    val rruleFrequency: RruleFrequency,
    val rruleInterval: Int,
    val rruleWeekdays: Set<RruleWeekday>,
    val rruleMonthDay: Int,
    val rruleCountText: String,
    val intervalDays: Int,
    val timerMinutes: Int,
    val leadReminders: Set<Int>,
    val lunarMonth: Int,
    val lunarDay: Int,
    val lunarIsLeap: Boolean,
    val ackMode: AckMode,
    val nagIntervalMinutes: Int,
    val nagMaxCount: Int,
    val nagGraceMinutes: Int,
    val calendarMode: CalendarMode,
    val subtasks: List<SubtaskItem>,
    val selectedTagIds: Set<String>,
)

data class TaskEditorUiState(
    val isEditing: Boolean = false,
    val taskId: String? = null,
    val isLoading: Boolean = true,
    val isSaving: Boolean = false,
    val hasUnsavedChanges: Boolean = false,
    val title: String = "",
    val notes: String = "",
    val triggerType: TriggerType = TriggerType.ONCE,
    val date: LocalDate = LocalDate.now(),
    val time: LocalTime = LocalTime.of(9, 0),
    val timezone: String = ZoneId.systemDefault().id,
    // RRULE fields
    val rruleFrequency: RruleFrequency = RruleFrequency.WEEKLY,
    val rruleInterval: Int = 1,
    val rruleIntervalText: String = "1",
    val rruleWeekdays: Set<RruleWeekday> = setOf(RruleWeekday.MO, RruleWeekday.WE, RruleWeekday.FR),
    val rruleMonthDay: Int = LocalDate.now().dayOfMonth,
    val rruleMonthDayText: String = LocalDate.now().dayOfMonth.toString(),
    val rruleCountText: String = "",
    // Interval fields
    val intervalDays: Int = 7,
    val intervalDaysText: String = "7",
    // Timer fields
    val timerMinutes: Int = 30,
    val timerMinutesText: String = "30",
    // Deadline fields
    val leadReminders: Set<Int> = setOf(1440, 120),
    // Lunar fields
    val lunarMonth: Int = 8,
    val lunarDay: Int = 15,
    val lunarIsLeap: Boolean = false,
    // Reminder & calendar policy
    val ackMode: AckMode = AckMode.NOTIFY,
    val nagIntervalMinutes: Int = NagPolicy.DEFAULT_INTERVAL_MINUTES,
    val nagMaxCount: Int = NagPolicy.DEFAULT_MAX_COUNT,
    val nagGraceMinutes: Int = NagPolicy.DEFAULT_GRACE_MINUTES,
    val calendarMode: CalendarMode = CalendarMode.DISPLAY,
    // Subtasks & tags
    val subtasks: List<SubtaskItem> = emptyList(),
    val selectedTagIds: Set<String> = emptySet(),
    val archived: Boolean = false,
    val errorMessage: String? = null,
    val errorEventId: Int = 0,
) {
    val timeOfDayMinutes: Int
        get() = time.hour * 60 + time.minute

    fun buildRruleString(): String {
        val parts = ArrayList<String>()
        parts.add("FREQ=${rruleFrequency.rfcName}")
        val safeInterval = (rruleIntervalText.toIntOrNull() ?: rruleInterval).coerceIn(1, 99)
        if (safeInterval > 1) {
            parts.add("INTERVAL=$safeInterval")
        }
        when (rruleFrequency) {
            RruleFrequency.WEEKLY -> {
                val ordered = RruleWeekday.entries.filter { it in rruleWeekdays }
                if (ordered.isNotEmpty()) {
                    parts.add("BYDAY=${ordered.joinToString(",") { it.rfcCode }}")
                }
            }
            RruleFrequency.MONTHLY -> {
                val md = if (rruleMonthDay == -1) {
                    -1
                } else {
                    (rruleMonthDayText.toIntOrNull() ?: rruleMonthDay).coerceIn(1, 31)
                }
                parts.add("BYMONTHDAY=$md")
            }
            RruleFrequency.DAILY, RruleFrequency.YEARLY -> Unit
        }
        val count = rruleCountText.trim().toIntOrNull()
        if (count != null && count > 0) {
            parts.add("COUNT=$count")
        }
        return parts.joinToString(";")
    }
}

private fun TaskEditorUiState.toComparableSnapshot(): EditorComparableSnapshot =
    EditorComparableSnapshot(
        title = title,
        notes = notes,
        triggerType = triggerType,
        date = date,
        time = time,
        rruleFrequency = rruleFrequency,
        rruleInterval = rruleInterval,
        rruleWeekdays = rruleWeekdays,
        rruleMonthDay = rruleMonthDay,
        rruleCountText = rruleCountText,
        intervalDays = intervalDays,
        timerMinutes = timerMinutes,
        leadReminders = leadReminders,
        lunarMonth = lunarMonth,
        lunarDay = lunarDay,
        lunarIsLeap = lunarIsLeap,
        ackMode = ackMode,
        nagIntervalMinutes = nagIntervalMinutes,
        nagMaxCount = nagMaxCount,
        nagGraceMinutes = nagGraceMinutes,
        calendarMode = calendarMode,
        subtasks = subtasks,
        selectedTagIds = selectedTagIds,
    )

@HiltViewModel
class TaskEditorViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val todoRepository: TodoRepository,
    private val preferencesRepository: DevicePreferencesRepository,
) : ViewModel() {

    private val editingTaskId: String? = savedStateHandle.get<String>("taskId")?.takeIf { it.isNotBlank() }
    private val defaultTypeWire: String? = savedStateHandle.get<String>("defaultType")?.takeIf { it.isNotBlank() }

    private var initialSnapshot: EditorComparableSnapshot? = null

    private val _uiState = MutableStateFlow(TaskEditorUiState())
    val uiState: StateFlow<TaskEditorUiState> = _uiState.asStateFlow()

    val availableTags: StateFlow<List<Tag>> = todoRepository.observeTags().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = emptyList(),
    )

    init {
        viewModelScope.launch {
            if (editingTaskId != null) {
                loadExistingTask(editingTaskId)
            } else {
                initNewTask()
            }
        }
    }

    private fun updateForm(transform: (TaskEditorUiState) -> TaskEditorUiState) {
        _uiState.update { prev ->
            val next = transform(prev)
            val dirty = initialSnapshot != null && next.toComparableSnapshot() != initialSnapshot
            next.copy(hasUnsavedChanges = dirty)
        }
    }

    private suspend fun initNewTask() {
        val defaults = preferencesRepository.getDefaultReminderSettings()
        val initialType = defaultTypeWire?.let {
            runCatching { TriggerType.fromWireName(it) }.getOrNull()
        } ?: TriggerType.ONCE

        val nowZdt = ZonedDateTime.now()
        val defaultTarget = nowZdt.plusHours(1).withMinute(0).withSecond(0).withNano(0)
        val initialAck = if (initialType == TriggerType.TIMER) AckMode.CONFIRM else defaults.defaultAckMode

        val initial = TaskEditorUiState(
            isEditing = false,
            isLoading = false,
            triggerType = initialType,
            date = defaultTarget.toLocalDate(),
            time = defaultTarget.toLocalTime(),
            timezone = ZoneId.systemDefault().id,
            rruleMonthDay = defaultTarget.dayOfMonth,
            rruleMonthDayText = defaultTarget.dayOfMonth.toString(),
            ackMode = initialAck,
            nagIntervalMinutes = defaults.defaultNagIntervalMinutes,
            nagMaxCount = defaults.defaultNagMaxCount,
            calendarMode = defaults.defaultCalendarMode,
        )
        initialSnapshot = initial.toComparableSnapshot()
        _uiState.value = initial
    }

    private suspend fun loadExistingTask(taskId: String) {
        val task = todoRepository.getTaskById(taskId)
        if (task == null) {
            initNewTask()
            return
        }
        val tagIds = todoRepository.getTaskTagIds(taskId)
        val zone = RecurrenceEngine.safeZoneId(task.timezone)
        val dueZdt = task.dueAtMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
        val date = dueZdt?.toLocalDate() ?: LocalDate.now(zone)
        val time = when {
            task.timeOfDayMinutes != null -> LocalTime.of(task.timeOfDayMinutes / 60, task.timeOfDayMinutes % 60)
            dueZdt != null -> LocalTime.of(dueZdt.hour, dueZdt.minute)
            else -> LocalTime.of(9, 0)
        }
        val parsedRrule = parseRrule(task.rrule, date.dayOfMonth)
        val intervalDays = (task.intervalDays ?: 7).coerceIn(1, 365)
        val timerMinutes = (task.timerMinutes ?: 30).coerceIn(1, 1440)
        val monthDayText = if (parsedRrule.monthDay == -1) {
            date.dayOfMonth.toString()
        } else {
            parsedRrule.monthDay.coerceIn(1, 31).toString()
        }

        val initial = TaskEditorUiState(
            isEditing = true,
            taskId = task.id,
            isLoading = false,
            title = task.title,
            notes = task.notes,
            triggerType = task.triggerType,
            date = date,
            time = time,
            timezone = task.timezone,
            rruleFrequency = parsedRrule.frequency,
            rruleInterval = parsedRrule.interval,
            rruleIntervalText = parsedRrule.interval.toString(),
            rruleWeekdays = parsedRrule.weekdays,
            rruleMonthDay = parsedRrule.monthDay,
            rruleMonthDayText = monthDayText,
            rruleCountText = parsedRrule.count?.toString().orEmpty(),
            intervalDays = intervalDays,
            intervalDaysText = intervalDays.toString(),
            timerMinutes = timerMinutes,
            timerMinutesText = timerMinutes.toString(),
            leadReminders = task.leadReminders.toSet(),
            lunarMonth = task.lunarMonth ?: 8,
            lunarDay = task.lunarDay ?: 15,
            lunarIsLeap = task.lunarIsLeap,
            ackMode = task.ackMode,
            nagIntervalMinutes = task.nagPolicy.safeIntervalMinutes,
            nagMaxCount = task.nagPolicy.safeMaxCount,
            nagGraceMinutes = task.nagPolicy.safeGraceMinutes,
            calendarMode = task.calendarMode,
            subtasks = task.subtasks.sortedBy { it.sortOrder },
            selectedTagIds = tagIds,
            archived = task.archived,
        )
        initialSnapshot = initial.toComparableSnapshot()
        _uiState.value = initial
    }

    fun updateTitle(value: String) = updateForm { it.copy(title = value, errorMessage = null) }
    fun updateNotes(value: String) = updateForm { it.copy(notes = value) }

    fun selectTriggerType(type: TriggerType) = updateForm { state ->
        val nextAck = if (!state.isEditing && type == TriggerType.TIMER && state.ackMode == AckMode.NOTIFY) {
            AckMode.CONFIRM
        } else {
            state.ackMode
        }
        state.copy(triggerType = type, ackMode = nextAck)
    }

    // Preserve rruleMonthDay == -1 ("每月最后一天") when picking a start date!
    fun updateDate(date: LocalDate) = updateForm { state ->
        if (state.rruleMonthDay == -1) {
            state.copy(date = date)
        } else {
            state.copy(
                date = date,
                rruleMonthDay = date.dayOfMonth,
                rruleMonthDayText = date.dayOfMonth.toString(),
            )
        }
    }

    fun updateTime(hour: Int, minute: Int) = updateForm { it.copy(time = LocalTime.of(hour, minute)) }

    fun applyQuickPreset(date: LocalDate, time: LocalTime) = updateForm {
        it.copy(date = date, time = time)
    }

    fun updateRruleFrequency(freq: RruleFrequency) = updateForm { it.copy(rruleFrequency = freq) }

    fun updateRruleIntervalText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(2)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 99)
        state.copy(
            rruleIntervalText = digits,
            rruleInterval = parsed ?: state.rruleInterval,
        )
    }

    fun updateRruleInterval(interval: Int) = updateForm {
        val clamped = interval.coerceIn(1, 99)
        it.copy(rruleInterval = clamped, rruleIntervalText = clamped.toString())
    }

    fun toggleRruleWeekday(day: RruleWeekday) = updateForm { state ->
        val next = if (day in state.rruleWeekdays && state.rruleWeekdays.size > 1) {
            state.rruleWeekdays - day
        } else {
            state.rruleWeekdays + day
        }
        state.copy(rruleWeekdays = next)
    }

    fun updateRruleMonthDayText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(2)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 31)
        state.copy(
            rruleMonthDayText = digits,
            rruleMonthDay = parsed ?: if (state.rruleMonthDay == -1) state.date.dayOfMonth else state.rruleMonthDay,
        )
    }

    fun updateRruleMonthDay(day: Int) = updateForm { state ->
        if (day == -1) {
            state.copy(rruleMonthDay = -1)
        } else {
            val clamped = day.coerceIn(1, 31)
            state.copy(rruleMonthDay = clamped, rruleMonthDayText = clamped.toString())
        }
    }

    fun updateRruleCountText(text: String) = updateForm {
        it.copy(rruleCountText = text.filter { ch -> ch.isDigit() }.take(3))
    }

    fun updateIntervalDaysText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(3)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 365)
        state.copy(
            intervalDaysText = digits,
            intervalDays = parsed ?: state.intervalDays,
        )
    }

    fun updateIntervalDays(days: Int) = updateForm {
        val clamped = days.coerceIn(1, 365)
        it.copy(intervalDays = clamped, intervalDaysText = clamped.toString())
    }

    fun updateTimerMinutesText(raw: String) = updateForm { state ->
        val digits = raw.filter { it.isDigit() }.take(4)
        val parsed = digits.toIntOrNull()?.coerceIn(1, 1440)
        state.copy(
            timerMinutesText = digits,
            timerMinutes = parsed ?: state.timerMinutes,
        )
    }

    fun updateTimerMinutes(minutes: Int) = updateForm {
        val clamped = minutes.coerceIn(1, 1440)
        it.copy(timerMinutes = clamped, timerMinutesText = clamped.toString())
    }

    fun toggleLeadReminder(minutes: Int) = updateForm { state ->
        val next = if (minutes in state.leadReminders) state.leadReminders - minutes else state.leadReminders + minutes
        state.copy(leadReminders = next)
    }

    fun updateLunarMonth(month: Int) = updateForm { it.copy(lunarMonth = month.coerceIn(1, 12)) }
    fun updateLunarDay(day: Int) = updateForm { it.copy(lunarDay = day.coerceIn(1, 30)) }
    fun updateLunarIsLeap(isLeap: Boolean) = updateForm { it.copy(lunarIsLeap = isLeap) }

    fun selectAckMode(mode: AckMode) = updateForm { it.copy(ackMode = mode) }
    fun updateNagInterval(minutes: Int) = updateForm { it.copy(nagIntervalMinutes = minutes.coerceIn(1, 180)) }
    fun updateNagMaxCount(maxCount: Int) = updateForm { it.copy(nagMaxCount = maxCount.coerceIn(0, 30)) }
    fun updateNagGrace(minutes: Int) = updateForm { it.copy(nagGraceMinutes = minutes.coerceIn(0, 1440)) }
    fun selectCalendarMode(mode: CalendarMode) = updateForm { it.copy(calendarMode = mode) }

    fun addSubtask(title: String) {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return
        updateForm { state ->
            val nextItem = SubtaskItem(
                id = UuidV7.generate(),
                title = trimmed,
                done = false,
                sortOrder = state.subtasks.size,
            )
            state.copy(subtasks = state.subtasks + nextItem)
        }
    }

    fun toggleSubtaskDraft(subtaskId: String) = updateForm { state ->
        state.copy(
            subtasks = state.subtasks.map { if (it.id == subtaskId) it.copy(done = !it.done) else it },
        )
    }

    fun removeSubtaskDraft(subtaskId: String) = updateForm { state ->
        state.copy(
            subtasks = state.subtasks
                .filterNot { it.id == subtaskId }
                .mapIndexed { idx, item -> item.copy(sortOrder = idx) },
        )
    }

    fun toggleTag(tagId: String) = updateForm { state ->
        val next = if (tagId in state.selectedTagIds) state.selectedTagIds - tagId else state.selectedTagIds + tagId
        state.copy(selectedTagIds = next)
    }

    fun createAndSelectTag(name: String, colorHex: String) {
        viewModelScope.launch {
            val created = todoRepository.createOrGetTag(name, colorHex)
            updateForm { it.copy(selectedTagIds = it.selectedTagIds + created.id) }
        }
    }

    fun save(onSuccess: () -> Unit) {
        val state = _uiState.value
        val trimmedTitle = state.title.trim()
        if (trimmedTitle.isEmpty()) {
            _uiState.update {
                it.copy(
                    errorMessage = "请输入待办标题",
                    errorEventId = it.errorEventId + 1,
                )
            }
            return
        }
        if (state.isSaving) return

        val resolvedIntervalDays = (state.intervalDaysText.toIntOrNull() ?: state.intervalDays).coerceIn(1, 365)
        val resolvedTimerMinutes = (state.timerMinutesText.toIntOrNull() ?: state.timerMinutes).coerceIn(1, 1440)
        val resolvedCalendarMode = if (state.triggerType == TriggerType.INBOX || state.triggerType == TriggerType.TIMER) {
            CalendarMode.OFF
        } else {
            state.calendarMode
        }

        _uiState.update { it.copy(isSaving = true, errorMessage = null) }

        val zone = RecurrenceEngine.safeZoneId(state.timezone)
        val combinedEpochMs = ZonedDateTime.of(state.date, state.time, zone).toInstant().toEpochMilli()

        val draft = TaskDraft(
            title = trimmedTitle,
            notes = state.notes.trim(),
            triggerType = state.triggerType,
            rrule = if (state.triggerType == TriggerType.RRULE) state.buildRruleString() else null,
            intervalDays = if (state.triggerType == TriggerType.INTERVAL) resolvedIntervalDays else null,
            timerMinutes = if (state.triggerType == TriggerType.TIMER) resolvedTimerMinutes else null,
            dueAtMs = when (state.triggerType) {
                TriggerType.ONCE, TriggerType.RRULE, TriggerType.DEADLINE, TriggerType.INTERVAL -> combinedEpochMs
                TriggerType.TIMER, TriggerType.LUNAR, TriggerType.WORKDAY, TriggerType.INBOX -> null
            },
            timeOfDayMinutes = when (state.triggerType) {
                TriggerType.INTERVAL, TriggerType.LUNAR, TriggerType.WORKDAY -> state.timeOfDayMinutes
                else -> null
            },
            timezone = state.timezone,
            leadReminders = if (state.triggerType == TriggerType.DEADLINE) {
                state.leadReminders.sortedDescending()
            } else {
                emptyList()
            },
            lunarMonth = if (state.triggerType == TriggerType.LUNAR) state.lunarMonth else null,
            lunarDay = if (state.triggerType == TriggerType.LUNAR) state.lunarDay else null,
            lunarIsLeap = if (state.triggerType == TriggerType.LUNAR) state.lunarIsLeap else false,
            ackMode = state.ackMode,
            nagPolicy = NagPolicy(
                intervalMinutes = state.nagIntervalMinutes.coerceAtLeast(1),
                maxCount = state.nagMaxCount.coerceAtLeast(0),
                graceMinutes = state.nagGraceMinutes.coerceAtLeast(0),
            ),
            calendarMode = resolvedCalendarMode,
            subtasks = state.subtasks,
            tagIds = state.selectedTagIds,
            archived = state.archived,
        )

        viewModelScope.launch {
            runCatching {
                if (state.isEditing && state.taskId != null) {
                    todoRepository.updateTask(state.taskId, draft)
                } else {
                    todoRepository.createTask(draft)
                }
            }.onSuccess {
                _uiState.update { it.copy(isSaving = false, hasUnsavedChanges = false) }
                onSuccess()
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        errorMessage = err.message ?: "保存失败",
                        errorEventId = it.errorEventId + 1,
                    )
                }
            }
        }
    }

    fun toggleArchive(onDone: () -> Unit) {
        val taskId = _uiState.value.taskId ?: return
        val nextArchived = !_uiState.value.archived
        viewModelScope.launch {
            todoRepository.setTaskArchived(taskId, nextArchived)
            onDone()
        }
    }

    fun deleteTask(onDone: () -> Unit) {
        val taskId = _uiState.value.taskId ?: return
        viewModelScope.launch {
            todoRepository.softDeleteTask(taskId)
            onDone()
        }
    }

    private data class ParsedRrule(
        val frequency: RruleFrequency,
        val interval: Int,
        val weekdays: Set<RruleWeekday>,
        val monthDay: Int,
        val count: Int?,
    )

    private fun parseRrule(raw: String?, defaultMonthDay: Int): ParsedRrule {
        if (raw.isNullOrBlank()) {
            return ParsedRrule(
                frequency = RruleFrequency.WEEKLY,
                interval = 1,
                weekdays = setOf(RruleWeekday.MO, RruleWeekday.WE, RruleWeekday.FR),
                monthDay = defaultMonthDay,
                count = null,
            )
        }
        val parts = raw.removePrefix("RRULE:").split(";").mapNotNull { kv ->
            val idx = kv.indexOf('=')
            if (idx > 0) kv.substring(0, idx).uppercase() to kv.substring(idx + 1).uppercase() else null
        }.toMap()

        val freq = RruleFrequency.entries.firstOrNull { it.rfcName == parts["FREQ"] } ?: RruleFrequency.WEEKLY
        val interval = parts["INTERVAL"]?.toIntOrNull()?.coerceIn(1, 99) ?: 1
        val weekdays = parts["BYDAY"]?.split(",")
            ?.mapNotNull { code -> RruleWeekday.entries.firstOrNull { it.rfcCode == code.takeLast(2) } }
            ?.toSet()
            ?.takeIf { it.isNotEmpty() }
            ?: setOf(RruleWeekday.MO, RruleWeekday.WE, RruleWeekday.FR)
        val monthDay = parts["BYMONTHDAY"]?.toIntOrNull() ?: defaultMonthDay
        val count = parts["COUNT"]?.toIntOrNull()
        return ParsedRrule(freq, interval, weekdays, monthDay, count)
    }
}
